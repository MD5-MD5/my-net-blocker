package com.myapps.netblocker

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_AUTO_START = "extra_auto_start"
        private const val TEN_MINUTES_MS = 10 * 60 * 1000L
    }

    private lateinit var masterSwitch: MaterialSwitch
    private lateinit var statusTitle: TextView
    private lateinit var statusSubtitle: TextView
    private lateinit var searchInput: TextInputEditText
    private lateinit var chipBlockedOnly: Chip
    private lateinit var chipShowSystem: Chip
    private lateinit var recyclerView: RecyclerView
    private lateinit var loadingBar: ProgressBar
    private lateinit var emptyView: TextView

    private lateinit var adapter: AppAdapter
    private val allApps = mutableListOf<AppEntry>()
    private val executor = Executors.newSingleThreadExecutor()
    private var suppressMasterListener = false

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            NetBlockerVpnService.startOrUpdate(this)
            updateMasterHeader()
        } else {
            NetBlockerPrefs.setFirewallEnabled(this, false)
            updateMasterHeader()
            Toast.makeText(this, "VPN permission is required to block apps", Toast.LENGTH_LONG).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Optional notification permission */ }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncAppStatesFromPrefs()
            updateMasterHeader()
            applyFilter()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        masterSwitch = findViewById(R.id.switchMaster)
        statusTitle = findViewById(R.id.tvStatusTitle)
        statusSubtitle = findViewById(R.id.tvStatusSubtitle)
        searchInput = findViewById(R.id.etSearch)
        chipBlockedOnly = findViewById(R.id.chipBlockedOnly)
        chipShowSystem = findViewById(R.id.chipShowSystem)
        recyclerView = findViewById(R.id.rvApps)
        loadingBar = findViewById(R.id.progressLoading)
        emptyView = findViewById(R.id.tvEmpty)

        adapter = AppAdapter(
            onToggleBlock = { entry, isBlocked ->
                NetBlockerPrefs.setAppBlocked(this, entry.packageName, isBlocked)
                entry.isBlocked = isBlocked
                if (!isBlocked) entry.tempAllowExpiryMs = null

                if (isBlocked && !NetBlockerPrefs.isFirewallEnabled(this)) {
                    requestAndStartVpn()
                } else if (NetBlockerPrefs.isFirewallEnabled(this)) {
                    NetBlockerVpnService.startOrUpdate(this)
                }
                updateMasterHeader()
                applyFilter()
            },
            onToggleTempPause = { entry ->
                val now = System.currentTimeMillis()
                val isCurrentlyPaused = entry.tempAllowExpiryMs != null && entry.tempAllowExpiryMs!! > now
                if (isCurrentlyPaused) {
                    NetBlockerPrefs.clearTempAllow(this, entry.packageName)
                    entry.tempAllowExpiryMs = null
                    Toast.makeText(this, "Re-blocked ${entry.label}", Toast.LENGTH_SHORT).show()
                } else {
                    NetBlockerPrefs.setTempAllow(this, entry.packageName, TEN_MINUTES_MS)
                    entry.tempAllowExpiryMs = System.currentTimeMillis() + TEN_MINUTES_MS
                    Toast.makeText(this, "Allowed ${entry.label} for 10 minutes", Toast.LENGTH_SHORT).show()
                }
                if (NetBlockerPrefs.isFirewallEnabled(this)) {
                    NetBlockerVpnService.startOrUpdate(this)
                }
                updateMasterHeader()
                applyFilter()
            }
        )

        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        masterSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressMasterListener) return@setOnCheckedChangeListener
            if (isChecked) {
                requestAndStartVpn()
            } else {
                NetBlockerVpnService.stop(this)
                updateMasterHeader()
            }
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applyFilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        chipBlockedOnly.setOnCheckedChangeListener { _, _ -> applyFilter() }
        chipShowSystem.setOnCheckedChangeListener { _, _ -> applyFilter() }

        requestNotificationPermissionIfNeeded()
        updateMasterHeader()
        loadInstalledApps()

        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true) {
            requestAndStartVpn()
        }
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(NetBlockerVpnService.ACTION_STATE_CHANGED)
        ContextCompat.registerReceiver(this, stateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        syncAppStatesFromPrefs()
        updateMasterHeader()
        applyFilter()
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: Exception) {
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun requestAndStartVpn() {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            NetBlockerVpnService.startOrUpdate(this)
            updateMasterHeader()
        }
    }

    private fun updateMasterHeader() {
        val enabled = NetBlockerPrefs.isFirewallEnabled(this)
        val activeCount = NetBlockerPrefs.getActiveBlockedPackages(this).size
        val totalBlocked = NetBlockerPrefs.getBlockedPackages(this).size
        val pausedCount = (totalBlocked - activeCount).coerceAtLeast(0)

        suppressMasterListener = true
        masterSwitch.isChecked = enabled
        suppressMasterListener = false

        statusTitle.text = if (enabled) "Protection ON" else "Protection OFF"
        statusSubtitle.text = when {
            !enabled && totalBlocked == 0 -> "Turn on and toggle any app below to block its internet"
            !enabled -> "$totalBlocked app(s) selected • Flip switch to activate"
            activeCount == 0 && pausedCount > 0 -> "$pausedCount app(s) temporarily paused"
            activeCount == 0 -> "Running • Toggle any app below to block it"
            pausedCount > 0 -> "Blocking $activeCount app(s) • $pausedCount paused"
            else -> "Blocking internet for $activeCount app(s)"
        }
    }

    private fun loadInstalledApps() {
        loadingBar.visibility = View.VISIBLE
        recyclerView.visibility = View.GONE

        executor.execute {
            val pm = packageManager
            val installed = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            val blocked = NetBlockerPrefs.getBlockedPackages(this)
            val tempAllowed = NetBlockerPrefs.getTempAllowedMap(this)

            val loaded = installed
                .filter { it.packageName != packageName }
                .map { appInfo ->
                    val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                        (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                    val label = try {
                        pm.getApplicationLabel(appInfo).toString()
                    } catch (_: Exception) {
                        appInfo.packageName
                    }
                    val icon = try {
                        pm.getApplicationIcon(appInfo)
                    } catch (_: Exception) {
                        ContextCompat.getDrawable(this, R.drawable.ic_shield)!!
                    }
                    AppEntry(
                        packageName = appInfo.packageName,
                        label = label,
                        icon = icon,
                        isSystem = isSystem,
                        isBlocked = blocked.contains(appInfo.packageName),
                        tempAllowExpiryMs = tempAllowed[appInfo.packageName]
                    )
                }

            runOnUiThread {
                allApps.clear()
                allApps.addAll(loaded)
                loadingBar.visibility = View.GONE
                recyclerView.visibility = View.VISIBLE
                applyFilter()
            }
        }
    }

    private fun syncAppStatesFromPrefs() {
        val blocked = NetBlockerPrefs.getBlockedPackages(this)
        val tempAllowed = NetBlockerPrefs.getTempAllowedMap(this)
        for (app in allApps) {
            app.isBlocked = blocked.contains(app.packageName)
            app.tempAllowExpiryMs = tempAllowed[app.packageName]
        }
    }

    private fun applyFilter() {
        val query = searchInput.text?.toString()?.trim()?.lowercase() ?: ""
        val blockedOnly = chipBlockedOnly.isChecked
        val showSystem = chipShowSystem.isChecked

        val filtered = allApps.filter { app ->
            val matchesSystem = showSystem || !app.isSystem || app.isBlocked
            val matchesBlocked = !blockedOnly || app.isBlocked
            val matchesQuery = query.isEmpty() ||
                app.label.lowercase().contains(query) ||
                app.packageName.lowercase().contains(query)
            matchesSystem && matchesBlocked && matchesQuery
        }.sortedWith(
            compareByDescending<AppEntry> { it.isBlocked }
                .thenBy { it.label.lowercase() }
        )

        adapter.submitList(filtered)
        emptyView.visibility = if (filtered.isEmpty() && loadingBar.visibility == View.GONE) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }
}
