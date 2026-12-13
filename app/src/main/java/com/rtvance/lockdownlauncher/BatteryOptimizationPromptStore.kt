package com.rtvance.lockdownlauncher

import android.content.Context

/**
 * Stage 11 hardening: tracks whether [MainActivity] has already shown the system's
 * "ignore battery optimizations" dialog once, so a parent declining it isn't re-prompted every
 * launch — the system dialog itself isn't something this app can suppress once shown, but
 * whether to show it again is under this app's control, and repeatedly asking is bad UX for a
 * decision the parent already made.
 *
 * Plain SharedPreferences: a single "have we asked" boolean, not sensitive data.
 */
object BatteryOptimizationPromptStore {

    private const val PREFS_NAME = "battery_optimization_prompt"
    private const val KEY_HAS_PROMPTED = "has_prompted"

    fun hasPrompted(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HAS_PROMPTED, false)
    }

    fun markPrompted(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HAS_PROMPTED, true)
            .apply()
    }
}
