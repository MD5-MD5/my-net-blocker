package com.myapps.netblocker

import android.content.Context

object NetBlockerPrefs {
    private const val PREFS_NAME = "net_blocker_prefs"
    private const val KEY_ENABLED = "firewall_enabled"
    private const val KEY_BLOCKED_APPS = "blocked_apps"
    private const val KEY_TEMP_ALLOWED = "temp_allowed_apps"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isFirewallEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setFirewallEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun getBlockedPackages(context: Context): MutableSet<String> {
        val saved = prefs(context).getStringSet(KEY_BLOCKED_APPS, emptySet()) ?: emptySet()
        return HashSet(saved)
    }

    fun setAppBlocked(context: Context, packageName: String, blocked: Boolean) {
        val current = getBlockedPackages(context)
        if (blocked) {
            current.add(packageName)
        } else {
            current.remove(packageName)
            clearTempAllow(context, packageName)
        }
        prefs(context).edit().putStringSet(KEY_BLOCKED_APPS, current).apply()
    }

    fun getTempAllowedMap(context: Context): MutableMap<String, Long> {
        val now = System.currentTimeMillis()
        val raw = prefs(context).getStringSet(KEY_TEMP_ALLOWED, emptySet()) ?: emptySet()
        val map = HashMap<String, Long>()
        var pruned = false
        for (entry in raw) {
            val parts = entry.split("|")
            if (parts.size == 2) {
                val pkg = parts[0]
                val expiry = parts[1].toLongOrNull() ?: 0L
                if (expiry > now) {
                    map[pkg] = expiry
                } else {
                    pruned = true
                }
            }
        }
        if (pruned) {
            saveTempAllowedMap(context, map)
        }
        return map
    }

    private fun saveTempAllowedMap(context: Context, map: Map<String, Long>) {
        val serialized = map.entries.map { "${it.key}|${it.value}" }.toSet()
        prefs(context).edit().putStringSet(KEY_TEMP_ALLOWED, serialized).apply()
    }

    fun setTempAllow(context: Context, packageName: String, durationMs: Long) {
        val map = getTempAllowedMap(context)
        map[packageName] = System.currentTimeMillis() + durationMs
        saveTempAllowedMap(context, map)
    }

    fun clearTempAllow(context: Context, packageName: String) {
        val map = getTempAllowedMap(context)
        if (map.remove(packageName) != null) {
            saveTempAllowedMap(context, map)
        }
    }

    fun getActiveBlockedPackages(context: Context): Set<String> {
        val blocked = getBlockedPackages(context)
        val tempAllowed = getTempAllowedMap(context)
        val now = System.currentTimeMillis()
        return blocked.filter { pkg ->
            val expiry = tempAllowed[pkg]
            expiry == null || expiry <= now
        }.toSet()
    }

    fun getNextTempExpiryMs(context: Context): Long? {
        val now = System.currentTimeMillis()
        return getTempAllowedMap(context).values.filter { it > now }.minOrNull()
    }
}
