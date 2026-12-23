package com.swift.obd

import android.content.Context

/**
 * Persists Bluetooth auto-launch settings and trigger device names/MACs.
 * Defaults to enabled with Pioneer head unit "DEH-S4250BT" preconfigured.
 */
object AutoLaunchPreferences {
    private const val PREFS_NAME = "swift_obd_prefs"
    private const val KEY_ENABLED = "auto_launch_enabled"
    private const val KEY_INITIALIZED = "auto_launch_initialized"
    private const val KEY_TRIGGERS = "auto_launch_triggers"
    private const val KEY_LAST_LAUNCH_MS = "auto_launch_last_ms"
    private const val DEBOUNCE_MS = 10_000L

    const val DEFAULT_TRIGGER_DEVICE = "DEH-S4250BT"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun getTriggers(context: Context): List<String> {
        val p = prefs(context)
        if (!p.getBoolean(KEY_INITIALIZED, false)) {
            val defaults = setOf(DEFAULT_TRIGGER_DEVICE)
            p.edit()
                .putBoolean(KEY_INITIALIZED, true)
                .putStringSet(KEY_TRIGGERS, defaults)
                .apply()
            return listOf(DEFAULT_TRIGGER_DEVICE)
        }
        return (p.getStringSet(KEY_TRIGGERS, emptySet()) ?: emptySet())
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .sortedBy { it.uppercase() }
    }

    fun addTrigger(context: Context, identifier: String): List<String> {
        val cleaned = identifier.trim()
        if (cleaned.isEmpty()) return getTriggers(context)
        val current = getTriggers(context).toMutableList()
        if (current.none { it.equals(cleaned, ignoreCase = true) }) {
            current.add(cleaned)
        }
        saveTriggers(context, current)
        return getTriggers(context)
    }

    fun removeTrigger(context: Context, identifier: String): List<String> {
        val cleaned = identifier.trim()
        val updated = getTriggers(context).filterNot { it.equals(cleaned, ignoreCase = true) }
        saveTriggers(context, updated)
        return getTriggers(context)
    }

    fun toggleTrigger(context: Context, identifier: String): List<String> {
        val cleaned = identifier.trim()
        if (cleaned.isEmpty()) return getTriggers(context)
        val current = getTriggers(context)
        return if (current.any { it.equals(cleaned, ignoreCase = true) }) {
            removeTrigger(context, cleaned)
        } else {
            addTrigger(context, cleaned)
        }
    }

    fun isTrigger(context: Context, name: String?, address: String?): Boolean {
        val triggers = getTriggers(context)
        val cleanName = name?.trim().orEmpty()
        val cleanAddr = address?.trim().orEmpty()
        return triggers.any { t ->
            (cleanName.isNotEmpty() && t.equals(cleanName, ignoreCase = true)) ||
                (cleanAddr.isNotEmpty() && t.equals(cleanAddr, ignoreCase = true))
        }
    }

    fun matchesDevice(context: Context, name: String?, address: String?): Boolean {
        if (!isEnabled(context)) return false
        return isTrigger(context, name, address)
    }

    fun consumeLaunchDebounce(context: Context): Boolean {
        val p = prefs(context)
        val now = System.currentTimeMillis()
        val last = p.getLong(KEY_LAST_LAUNCH_MS, 0L)
        if (now - last < DEBOUNCE_MS) return false
        p.edit().putLong(KEY_LAST_LAUNCH_MS, now).apply()
        return true
    }

    private fun saveTriggers(context: Context, items: List<String>) {
        prefs(context).edit()
            .putBoolean(KEY_INITIALIZED, true)
            .putStringSet(KEY_TRIGGERS, items.toSet())
            .apply()
    }
}
