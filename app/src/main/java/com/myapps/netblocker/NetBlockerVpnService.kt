package com.myapps.netblocker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.FileInputStream
import java.io.FileOutputStream

class NetBlockerVpnService : VpnService() {

    companion object {
        const val ACTION_START_OR_UPDATE = "com.myapps.netblocker.ACTION_START_OR_UPDATE"
        const val ACTION_STOP = "com.myapps.netblocker.ACTION_STOP"
        const val ACTION_STATE_CHANGED = "com.myapps.netblocker.ACTION_STATE_CHANGED"
        private const val CHANNEL_ID = "net_blocker_channel"
        private const val NOTIFICATION_ID = 1001

        fun startOrUpdate(context: Context) {
            val intent = Intent(context, NetBlockerVpnService::class.java).apply {
                action = ACTION_START_OR_UPDATE
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, NetBlockerVpnService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var vpnInterface: ParcelFileDescriptor? = null
    private var drainThread: Thread? = null
    private var establishedBlockedUids: Set<Int> = emptySet()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val expiryRunnable = Runnable {
        if (NetBlockerPrefs.isFirewallEnabled(this)) {
            configureVpn()
            notifyUiChanged()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            NetBlockerPrefs.setFirewallEnabled(this, false)
            teardownVpn()
            stopForeground(STOP_FOREGROUND_REMOVE)
            notifyUiChanged()
            stopSelf()
            return START_NOT_STICKY
        }

        NetBlockerPrefs.setFirewallEnabled(this, true)
        val activeBlocked = NetBlockerPrefs.getActiveBlockedPackages(this)
        if (vpnInterface == null || resolveUids(activeBlocked) != establishedBlockedUids) {
            configureVpn()
        } else {
            // Tunnel already matches the blocked set; only refresh UI state.
            startForegroundWithNotification(activeBlocked.size)
            scheduleNextExpiry()
        }
        notifyUiChanged()
        return START_STICKY
    }

    private fun resolveUids(packages: Set<String>): Set<Int> {
        val uids = mutableSetOf<Int>()
        for (pkg in packages) {
            try {
                uids.add(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        packageManager.getPackageUid(pkg, PackageManager.PackageInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION")
                        packageManager.getPackageUid(pkg, 0)
                    }
                )
            } catch (_: Exception) {
            }
        }
        return uids
    }

    private fun configureVpn() {
        teardownVpn()

        val activeBlocked = NetBlockerPrefs.getActiveBlockedPackages(this)
        startForegroundWithNotification(activeBlocked.size)

        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(1500)
            .addAddress("10.0.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addAddress("fd00:1:fd00:1:fd00:1:fd00:1", 128)
            .addRoute("::", 0)

        if (activeBlocked.isEmpty()) {
            // Keep tunnel ready without touching any other app's internet
            try {
                builder.addAllowedApplication(packageName)
            } catch (_: PackageManager.NameNotFoundException) {
            }
        } else {
            var addedCount = 0
            for (pkg in activeBlocked) {
                try {
                    builder.addAllowedApplication(pkg)
                    addedCount++
                } catch (_: PackageManager.NameNotFoundException) {
                }
            }
            if (addedCount == 0) {
                try {
                    builder.addAllowedApplication(packageName)
                } catch (_: PackageManager.NameNotFoundException) {
                }
            }
        }

        vpnInterface = try {
            builder.establish()
        } catch (_: Exception) {
            null
        }
        establishedBlockedUids = if (vpnInterface != null) resolveUids(activeBlocked) else emptySet()

        val pfd = vpnInterface
        if (pfd != null) {
            drainThread = Thread {
                val buffer = ByteArray(4096)
                val input = FileInputStream(pfd.fileDescriptor)
                val output = FileOutputStream(pfd.fileDescriptor)
                try {
                    while (!Thread.currentThread().isInterrupted) {
                        val len = try {
                            input.read(buffer)
                        } catch (_: Exception) {
                            break
                        }
                        if (len < 0) break
                        if (len == 0) continue
                        try {
                            // Fail fast: reject so blocked apps stop retrying and the
                            // radio can sleep instead of silently dropping packets.
                            val reject = RejectPacketFactory.buildReject(buffer, len)
                            if (reject != null) output.write(reject)
                        } catch (_: Exception) {
                            // Malformed packet; keep draining.
                        }
                    }
                } finally {
                    try {
                        input.close()
                    } catch (_: Exception) {
                    }
                }
            }.apply {
                isDaemon = true
                name = "NetBlockerSinkhole"
                start()
            }
        }

        scheduleNextExpiry()
    }

    private fun scheduleNextExpiry() {
        mainHandler.removeCallbacks(expiryRunnable)
        val nextExpiry = NetBlockerPrefs.getNextTempExpiryMs(this) ?: return
        val delay = (nextExpiry - System.currentTimeMillis()).coerceAtLeast(1000L)
        mainHandler.postDelayed(expiryRunnable, delay)
    }

    private fun teardownVpn() {
        mainHandler.removeCallbacks(expiryRunnable)
        drainThread?.interrupt()
        drainThread = null
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null
        establishedBlockedUids = emptySet()
    }

    private fun startForegroundWithNotification(blockedCount: Int) {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Net Blocker Status",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows when My Net Blocker is actively blocking apps"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, NetBlockerVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusText = when (blockedCount) {
            0 -> "Active • No apps blocked yet"
            1 -> "Active • Blocking 1 app"
            else -> "Active • Blocking $blockedCount apps"
        }

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(0, "Turn Off", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun notifyUiChanged() {
        sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, NetBlockerTileService::class.java)
            )
        } catch (_: Exception) {
        }
    }

    override fun onRevoke() {
        NetBlockerPrefs.setFirewallEnabled(this, false)
        teardownVpn()
        stopForeground(STOP_FOREGROUND_REMOVE)
        notifyUiChanged()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        teardownVpn()
        super.onDestroy()
    }
}
