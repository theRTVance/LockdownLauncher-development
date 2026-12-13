package com.rtvance.lockdownlauncher

import android.content.Context

/**
 * On-device store for context engine feature flags and settings.
 *
 * Why plain (unencrypted) SharedPreferences, unlike [ProvisioningStore]: this store holds
 * only non-secret feature toggles like `youtube_allowed` — simple booleans that determine
 * which app categories the calendar context engine offers to the user. These values are
 * not credentials, not sensitive, and not worth protecting: the worst case is that a
 * malicious app (already running on the device under the child's user ID) could toggle
 * a feature on or off locally. The whitelist enforcement layer still gates whether the
 * app actually runs ([WhitelistStore] and `launchWhitelistedApp()` in MainActivity), so
 * even if a category is "offered" in the UI, the child cannot launch anything not in the
 * whitelist. Plain SharedPreferences is sufficient and avoids unnecessary Keystore/crypto
 * overhead for non-secret data.
 */
object ContextSettingsStore {

    private const val PREFS_NAME = "context_settings"
    private const val KEY_YOUTUBE_ALLOWED = "youtube_allowed"

    /**
     * Reads whether YouTube is currently allowed as a context engine category.
     * Defaults to `false` if never explicitly set (default-deny philosophy:
     * YouTube is unavailable unless the parent explicitly allows it).
     */
    fun isYoutubeAllowed(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_YOUTUBE_ALLOWED, false)
    }

    /**
     * Sets whether YouTube is allowed as a context engine category.
     */
    fun setYoutubeAllowed(context: Context, allowed: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_YOUTUBE_ALLOWED, allowed).apply()
    }
}
