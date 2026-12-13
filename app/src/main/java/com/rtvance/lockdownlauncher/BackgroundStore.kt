package com.rtvance.lockdownlauncher

import android.content.Context

/**
 * Stage 14: stores the parent-picked custom background image's content URI as a plain string in
 * SharedPreferences. Not encrypted — this is a cosmetic setting, not a secret, unlike
 * [ProvisioningStore]'s GitHub token.
 */
object BackgroundStore {
    private const val PREFS_NAME = "background_prefs"
    private const val KEY_BACKGROUND_URI = "background_uri"

    /** The stored custom background URI as a string, or null if none has been set. */
    fun getBackgroundUri(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_BACKGROUND_URI, null)
    }

    /** Persists [uriString] as the custom background. */
    fun setBackgroundUri(context: Context, uriString: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_BACKGROUND_URI, uriString).apply()
    }

    /** Clears the custom background, reverting to the default. */
    fun clearBackgroundUri(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_BACKGROUND_URI).apply()
    }
}
