package com.rtvance.lockdownlauncher

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Secure on-device store for [ProvisioningPayload].
 *
 * Why encrypted storage: the payload scanned from the onboarding QR code
 * contains a GitHub Personal Access Token (PAT) with write access to the
 * parent's private monitoring repo/Gist. That token is a secret credential,
 * not just configuration — if it leaked (e.g. via a rooted device reading
 * plain `SharedPreferences` XML out of `/data/data/<pkg>/shared_prefs/`), an
 * attacker could read or tamper with the family's monitoring data. This
 * object wraps [EncryptedSharedPreferences] backed by a Keystore-derived
 * [MasterKey] (AES256-GCM) so both preference keys and values are encrypted
 * at rest, instead of persisting the token in plaintext.
 */
object ProvisioningStore {

    private const val TAG = "ProvisioningStore"
    private const val PREFS_FILE_NAME = "secure_provisioning_prefs"

    private const val KEY_GITHUB_TOKEN = "github_token"
    private const val KEY_GIST_ID = "gist_id"
    private const val KEY_REPO_URL = "repo_url"
    private const val KEY_CONFIG_URL = "config_url"
    private const val KEY_CALENDAR_ICS_URL = "calendar_ics_url"
    private const val KEY_WHITELIST_URL = "whitelist_url"
    private const val KEY_SELECTED_PROFILE_NAME = "selected_profile_name"
    private const val KEY_USER_CONFIG_BUNDLE_URL = "user_config_bundle_url"

    /**
     * Builds (or opens) the encrypted [SharedPreferences] instance used for
     * provisioning data. A fresh [MasterKey] is derived/retrieved from the
     * Android Keystore on every call, then used to open the AES256-SIV
     * (key encryption) / AES256-GCM (value encryption) preference file.
     *
     * The Keystore-derived MasterKey never leaves this device, so the prefs
     * file is excluded from backup/device-transfer (see data_extraction_rules.xml
     * and backup_rules.xml) to avoid restoring an undecryptable file onto a new
     * device. As a second line of defense — since this is a HOME launcher and
     * cannot afford to crash on boot — if opening the store ever still fails
     * (corrupted file, Keystore reset, etc.), the corrupted file is wiped and
     * recreated empty rather than propagating the exception, which simply
     * puts the device back into the normal "needs provisioning" state.
     */
    private fun getEncryptedPrefs(context: Context): SharedPreferences {
        return try {
            openEncryptedPrefs(context)
        } catch (e: Exception) {
            context.deleteSharedPreferences(PREFS_FILE_NAME)
            openEncryptedPrefs(context)
        }
    }

    private fun openEncryptedPrefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            context,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    /**
     * Persists [payload]'s fields to encrypted storage, overwriting any
     * previously stored provisioning data. [ProvisioningPayload.calendarIcsUrl] is optional —
     * a null value simply removes any previously stored one (e.g. re-provisioning with an
     * older QR code that predates this field).
     */
    fun save(context: Context, payload: ProvisioningPayload) {
        val editor = getEncryptedPrefs(context).edit()
            .putString(KEY_GITHUB_TOKEN, payload.githubToken)
            .putString(KEY_GIST_ID, payload.gistId)
            .putString(KEY_REPO_URL, payload.repoUrl)
            .putString(KEY_CONFIG_URL, payload.configUrl)

        if (payload.calendarIcsUrl != null) {
            editor.putString(KEY_CALENDAR_ICS_URL, payload.calendarIcsUrl)
        } else {
            editor.remove(KEY_CALENDAR_ICS_URL)
        }

        if (payload.whitelistUrl != null) {
            editor.putString(KEY_WHITELIST_URL, payload.whitelistUrl)
        } else {
            editor.remove(KEY_WHITELIST_URL)
        }

        if (payload.userConfigBundleUrl != null) {
            editor.putString(KEY_USER_CONFIG_BUNDLE_URL, payload.userConfigBundleUrl)
        } else {
            editor.remove(KEY_USER_CONFIG_BUNDLE_URL)
        }

        editor.apply()
    }

    /**
     * Reads back a previously saved [ProvisioningPayload].
     *
     * Returns null if any of the four REQUIRED fields is missing — this is the
     * expected, non-error state before the device has been provisioned via
     * QR scan (i.e. first launch), not a failure condition. `calendarIcsUrl`
     * missing does NOT block this — it's optional (see [ProvisioningPayload]).
     *
     * **Fixed 2026-10-16, real gap found in an Opus-assisted review**: this had no try/catch of
     * its own, unlike every other store in this codebase. [getEncryptedPrefs]'s own wipe-and-
     * retry fallback only covers the FIRST [openEncryptedPrefs] failure — a second failure (e.g.
     * Keystore genuinely unavailable, direct-boot/locked state) propagates straight out of this
     * function. [isProvisioned] calls this directly, and [MainActivity.onCreate] calls
     * [isProvisioned] unguarded before `setContentView` — a persistent Keystore failure would
     * have meant a crash on every single launch, straight into the 5-crash failsafe. Treating any
     * such failure as "not provisioned" (null) is the correct fail-safe reading here regardless:
     * if the store genuinely can't be read, there is no usable provisioning data either way.
     */
    fun load(context: Context): ProvisioningPayload? {
        return try {
            val prefs = getEncryptedPrefs(context)

            val githubToken = prefs.getString(KEY_GITHUB_TOKEN, null)
            val gistId = prefs.getString(KEY_GIST_ID, null)
            val repoUrl = prefs.getString(KEY_REPO_URL, null)
            val configUrl = prefs.getString(KEY_CONFIG_URL, null)
            val calendarIcsUrl = prefs.getString(KEY_CALENDAR_ICS_URL, null)
            val whitelistUrl = prefs.getString(KEY_WHITELIST_URL, null)
            val userConfigBundleUrl = prefs.getString(KEY_USER_CONFIG_BUNDLE_URL, null)

            if (githubToken == null || gistId == null || repoUrl == null || configUrl == null) {
                return null
            }

            ProvisioningPayload(
                githubToken = githubToken,
                // Self-heals an already-stored full-URL value from before this fix existed (see
                // normalizeGistId()'s KDoc) — a device that scanned a bad QR before 2026-07-22
                // doesn't need a rescan, this cleans it up on every read.
                gistId = normalizeGistId(gistId),
                // Same self-healing treatment added 2026-07-26 for a stray trailing ".git" suffix —
                // see normalizeRepoUrl()'s KDoc for the real bug this closes (a Tier-2 QR-match
                // false mismatch if this device's stored repoUrl predates the desktop-side fix for
                // that suffix, even though parseProvisioningPayload() now also normalizes on a fresh
                // scan — this covers what's already stored, not just what gets scanned from now on).
                repoUrl = normalizeRepoUrl(repoUrl),
                configUrl = configUrl,
                calendarIcsUrl = calendarIcsUrl,
                whitelistUrl = whitelistUrl,
                userConfigBundleUrl = userConfigBundleUrl
            )
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to load provisioning data; treating as unprovisioned", e)
            null
        }
    }

    /**
     * Wipes all stored provisioning data. Used by the future "Token
     * Expired: Scan New QR Code" flow to force re-onboarding after a GitHub
     * PAT is rotated or revoked.
     */
    fun clear(context: Context) {
        getEncryptedPrefs(context).edit()
            .remove(KEY_GITHUB_TOKEN)
            .remove(KEY_GIST_ID)
            .remove(KEY_REPO_URL)
            .remove(KEY_CONFIG_URL)
            .remove(KEY_CALENDAR_ICS_URL)
            .remove(KEY_WHITELIST_URL)
            .remove(KEY_SELECTED_PROFILE_NAME)
            .remove(KEY_USER_CONFIG_BUNDLE_URL)
            .apply()
    }

    /**
     * Convenience check: true if a complete [ProvisioningPayload] is
     * currently stored (equivalent to `load(context) != null`).
     */
    fun isProvisioned(context: Context): Boolean {
        return load(context) != null
    }

    /**
     * Stage 35 (2026-07-23): the parent-picked user/profile name this device belongs to (e.g.
     * "Alex"), chosen from a picker shown after a successful QR scan (see
     * [MainActivity.showUserSelectionDialog]) — NOT part of the QR payload itself, since the
     * payload is the same for every device onboarded from one parent repo and can't know in
     * advance which child it'll be scanned onto. Stored here (same encrypted store as the rest
     * of provisioning, per the existing "one storage mechanism" convention) rather than a second
     * store, so it survives exactly as long as the rest of the provisioning data and is wiped by
     * [clear] the same way. [UserConfigBundleSync] reads this to derive which `<profile_name>.cfg`
     * bundle URL to fetch.
     */
    fun saveSelectedProfileName(context: Context, profileName: String) {
        getEncryptedPrefs(context).edit().putString(KEY_SELECTED_PROFILE_NAME, profileName).apply()
    }

    /** Reads back the profile name saved by [saveSelectedProfileName], or null if none has been picked yet. */
    fun getSelectedProfileName(context: Context): String? {
        return getEncryptedPrefs(context).getString(KEY_SELECTED_PROFILE_NAME, null)
    }
}
