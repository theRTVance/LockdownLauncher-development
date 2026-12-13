package com.rtvance.lockdownlauncher

import android.content.Context

/**
 * Two ephemeral, screen-off-cleared session flags backing the "Temporarily Disable App
 * Blocking" (Tier 1) and "Allow Uninstall / App Management Access" (Tier 2) Settings entries —
 * see `docs/superpowers/specs/2026-07-23-temp-disable-app-blocking-design.md`.
 *
 * Plain (unencrypted) SharedPreferences, matching [ContextSettingsStore]'s reasoning: these are
 * not credentials, just session toggles the parent sets after passing a PIN (and, for Tier 2, a
 * QR re-scan) gate elsewhere. [ScreenOffLockReceiver] is what actually enforces "temporary" —
 * this store itself has no timer and will stay set until [clearAll] is called or the process's
 * SharedPreferences are wiped (app data clear/uninstall).
 */
object TempUnlockStore {

    private const val PREFS_NAME = "temp_unlock_prefs"
    private const val KEY_APP_BLOCKING_DISABLED = "app_blocking_disabled"
    private const val KEY_APP_MANAGEMENT_UNLOCKED = "app_management_unlocked"

    /** Tier 1: true while whitelist enforcement and the Accessibility watchdog's foreground-app
     *  kickout are both suspended. Defaults to false (normal lockdown). */
    fun isAppBlockingDisabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_APP_BLOCKING_DISABLED, false)
    }

    fun setAppBlockingDisabled(context: Context, disabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_APP_BLOCKING_DISABLED, disabled).apply()
    }

    /** Tier 2: true while the Accessibility watchdog's uninstall/Accessibility-toggle-screen
     *  reactions are suspended (the default-Home-picker screen is NEVER suspended by this or
     *  any other flag — see class KDoc in LockdownAccessibilityService.kt). Defaults to false. */
    fun isAppManagementUnlocked(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_APP_MANAGEMENT_UNLOCKED, false)
    }

    fun setAppManagementUnlocked(context: Context, unlocked: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_APP_MANAGEMENT_UNLOCKED, unlocked).apply()
    }

    /** Clears both flags — called by [ScreenOffLockReceiver] on every screen-off/lock event. */
    fun clearAll(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_APP_BLOCKING_DISABLED, false)
            .putBoolean(KEY_APP_MANAGEMENT_UNLOCKED, false)
            .apply()
    }
}
