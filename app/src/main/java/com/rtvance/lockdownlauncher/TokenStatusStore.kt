package com.rtvance.lockdownlauncher

import android.content.Context
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Stage 11 hardening: on-device record of GitHub PAT expiration status, per CLAUDE.md's
 * "Token expiration — two-layer approach": (1) proactive — GitHub returns a
 * `github-authentication-token-expiration` header on every authenticated API response when the
 * token has an expiration set (fine-grained PATs always do); [recordExpirationHeader] parses
 * that and lets [isExpiringSoon] warn ahead of time. (2) reactive fallback — if a call ever
 * returns a hard 401 anyway, [markExpired] flags it so [MainActivity] can show the blocking
 * "Token Expired: Scan New QR Code" overlay.
 *
 * Called from [GistSyncClient] (a background network client), read from [MainActivity] (the UI
 * thread) — plain SharedPreferences, not secret data (an expiration timestamp and a boolean
 * flag, not a credential), same reasoning as [ContextSettingsStore]/[WhitelistStore].
 */
object TokenStatusStore {

    private const val TAG = "TokenStatusStore"
    private const val PREFS_NAME = "token_status"
    private const val KEY_EXPIRES_AT_MILLIS = "expires_at_millis"
    private const val KEY_EXPIRED = "expired"

    /** GitHub's documented format for this header, e.g. "2027-07-21 00:00:00 UTC". */
    private const val HEADER_DATE_FORMAT = "yyyy-MM-dd HH:mm:ss zzz"

    /**
     * Parses [headerValue] (the raw `github-authentication-token-expiration` response header,
     * or null if absent) and stores the resulting timestamp for [isExpiringSoon] to check
     * later. Parsing failures are logged and otherwise ignored — this is a proactive warning
     * feature, not a security boundary, so failing to parse a date must never block anything.
     */
    fun recordExpirationHeader(context: Context, headerValue: String?) {
        if (headerValue == null) return

        val parsed = try {
            SimpleDateFormat(HEADER_DATE_FORMAT, Locale.US).parse(headerValue)
        } catch (e: Exception) {
            Log.w(TAG, "Could not parse token expiration header '$headerValue'", e)
            null
        } ?: return

        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_EXPIRES_AT_MILLIS, parsed.time)
            .apply()
    }

    /**
     * Marks the token as definitively expired/revoked — called when a GitHub API call returns
     * a hard 401. This is the reactive fallback: [isExpired] drives the blocking "Token
     * Expired" overlay regardless of whether a proactive warning was ever shown.
     */
    fun markExpired(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_EXPIRED, true)
            .apply()
    }

    /** True if [markExpired] has been called and not yet [clear]ed. */
    fun isExpired(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_EXPIRED, false)
    }

    /**
     * True if the last recorded expiration header value is within [withinDays] of now.
     * Independent of [isExpired] — a token can be "expiring soon" long before it actually
     * expires.
     */
    fun isExpiringSoon(context: Context, withinDays: Int = 14): Boolean {
        val expiresAt = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_EXPIRES_AT_MILLIS, -1L)
        if (expiresAt < 0) return false

        val warningWindowMillis = TimeUnit.DAYS.toMillis(withinDays.toLong())
        return expiresAt - System.currentTimeMillis() in 0..warningWindowMillis
    }

    /**
     * Clears both the expired flag and the recorded expiration timestamp — called after a
     * successful re-provisioning (new QR scan), since the old token's status no longer applies
     * to whatever token was just scanned in.
     */
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_EXPIRES_AT_MILLIS)
            .remove(KEY_EXPIRED)
            .apply()
    }
}
