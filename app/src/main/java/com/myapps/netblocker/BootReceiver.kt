package com.myapps.netblocker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            if (NetBlockerPrefs.isFirewallEnabled(context) && VpnService.prepare(context) == null) {
                NetBlockerVpnService.startOrUpdate(context)
            }
        }
    }
}
