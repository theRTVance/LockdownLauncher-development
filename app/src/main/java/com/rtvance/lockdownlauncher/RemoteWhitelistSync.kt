package com.rtvance.lockdownlauncher

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Fetches the parent's remotely-pushed whitelist (see the desktop repo's `github_sync.py`'s
 * `push_whitelist_to_github()` / `gui/whitelist_tab.py`'s "Push to GitHub" button) and applies
 * it to [WhitelistStore], overwriting whatever whitelist this device was previously using.
 *
 * This is the piece that closes the gap the desktop repo's `CLAUDE.md` flagged repeatedly:
 * "editing a profile or whitelist in this app's GUI has zero effect on any already-provisioned
 * device." Before this, [WhitelistStore] only ever read its own bundled/local
 * `default_whitelist.json` asset or on-device overrides (e.g. [AppAssignmentActivity]) — nothing
 * connected it to the parent's desktop edits.
 *
 * Mirrors [LockdownCalendarSync]'s exact pattern for consistency (both are "periodically fetch
 * parent-controlled config over HTTPS, cache it, apply on success, fail safe on failure"):
 * rate-limited fetch, blocking network call that must be backgrounded, and — critically — the
 * same **fail-safe-in-the-security-relevant-direction** behavior: a fetch failure (offline, bad
 * URL, GitHub down) leaves [WhitelistStore] holding whatever it last successfully synced, rather
 * than falling back to the bundled default (which could be MORE permissive than what the parent
 * actually wants right now) or to empty (which would lock the child out of everything, including
 * apps the parent explicitly approved). Only a device that has never successfully synced a
 * remote whitelist keeps using its original bundled/local whitelist untouched — this class
 * simply never engages in that case, it doesn't overwrite anything.
 *
 * On-device overrides made via [AppAssignmentActivity] (long-press a grid button, pick an
 * installed app) are **not preserved across a remote sync** — a successful fetch here replaces
 * the whole on-device [WhitelistStore] wholesale, including any such local overrides. This is a
 * known, accepted precedence: the remote (parent-authored) whitelist wins. Documented as a
 * flagged, not-yet-resolved tension in the desktop repo's CLAUDE.md.
 */
object RemoteWhitelistSync {

    private const val TAG = "RemoteWhitelistSync"
    private const val PREFS_NAME = "remote_whitelist_sync"
    private const val KEY_LAST_FETCH_MS = "last_fetch_ms"

    /** Minimum time between fetch attempts — avoids hammering the host on every onResume(). */
    private const val MIN_FETCH_INTERVAL_MS = 10 * 60 * 1000L // 10 minutes

    private val httpClient = OkHttpClient()

    /**
     * Unconditional fetch+apply, bypassing the rate limit — added 2026-07-26 to back a manual
     * "Pull Settings Now" button (see [SettingsActivity]), mirroring [UserConfigBundleSync.syncNow]'s
     * exact pattern. Still a blocking network call — must be invoked off the main thread.
     */
    fun syncNow(context: Context) {
        performSync(context)
    }

    /**
     * Fetches the current remote whitelist and, on a successful parse, overwrites
     * [WhitelistStore]'s on-device whitelist with it. Only attempts this if the cache is older
     * than [MIN_FETCH_INTERVAL_MS] (or has never been fetched). Silently does nothing — not an
     * error — if the device isn't provisioned or wasn't given a whitelist URL (it's an optional
     * provisioning field; see [ProvisioningPayload.whitelistUrl]).
     *
     * Blocking network call — must be invoked off the main thread (mirrors [GistSyncClient]'s/
     * [LockdownCalendarSync]'s same requirement).
     */
    fun syncIfStale(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastFetch = prefs.getLong(KEY_LAST_FETCH_MS, 0L)
        if (System.currentTimeMillis() - lastFetch < MIN_FETCH_INTERVAL_MS) return

        performSync(context)
    }

    /** Extracted 2026-07-26 so [syncNow]/[syncIfStale] share one implementation — the rate-limit
     *  check is now purely [syncIfStale]'s concern, this function itself never checks it. */
    private fun performSync(context: Context) {
        val payload = ProvisioningStore.load(context) ?: return
        val whitelistUrl = payload.whitelistUrl
        if (whitelistUrl.isNullOrBlank()) return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        try {
            // Real bug fixed 2026-07-26: this request sent no Authorization header — but
            // raw.githubusercontent.com returns a plain 404 (not 401) for an unauthenticated
            // request to a PRIVATE repo's file, indistinguishable from "file doesn't exist."
            // Confirmed live via a real device's logcat + a bare curl reproduction (see
            // UserConfigBundleSync.fetchAvailableUserNames()'s KDoc for the full evidence chain
            // — this fetch had the identical gap).
            val request = Request.Builder()
                .url(whitelistUrl)
                .addHeader("Authorization", "token ${payload.githubToken}")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    AppLog.w(context, TAG, "Remote whitelist fetch failed: HTTP ${response.code}")
                    return
                }

                val body = response.body?.string()
                if (body.isNullOrBlank()) {
                    AppLog.w(context, TAG, "Remote whitelist fetch returned an empty body")
                    return
                }

                val parsed = parseWhitelist(body)
                if (parsed == null) {
                    // Malformed remote content (e.g. the parent's repo has a stray/corrupted
                    // file at this path) — do NOT overwrite the existing good whitelist with
                    // garbage. Record the fetch attempt time regardless, so a permanently
                    // malformed file doesn't get retried every single onResume().
                    AppLog.w(context, TAG, "Remote whitelist fetch succeeded but failed to parse; keeping existing whitelist")
                    prefs.edit().putLong(KEY_LAST_FETCH_MS, System.currentTimeMillis()).apply()
                    return
                }

                WhitelistStore.save(context, parsed)
                prefs.edit().putLong(KEY_LAST_FETCH_MS, System.currentTimeMillis()).apply()
            }
        } catch (e: IOException) {
            AppLog.w(context, TAG, "Remote whitelist fetch network error: ${e.message}")
        } catch (e: Exception) {
            AppLog.w(context, TAG, "Remote whitelist fetch unexpected error: ${e.message}")
        }
    }
}
