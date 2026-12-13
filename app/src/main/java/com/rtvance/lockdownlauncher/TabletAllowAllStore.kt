package com.rtvance.lockdownlauncher

import android.content.Context

/**
 * Profile-level `tablet_allow_all` (2026-11-21), a top-level boolean in `<profile>.cfg`. On a
 * TABLET ([isTabletDevice]) the launcher then allows every installed app, ignoring the whitelist,
 * keyword/calendar rules and categories. Phones ignore it. The chore lock still wins. Always a real
 * boolean from the desktop so switching it OFF propagates; missing = false.
 */
object TabletAllowAllStore {
    private const val PREFS_NAME = "tablet_allow_all"
    private const val KEY_ENABLED = "enabled"

    fun isEnabled(context: Context): Boolean =
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)
        } catch (e: Exception) {
            false
        }

    // commit(): the accessibility service reads this from another thread.
    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).commit()
    }
}
