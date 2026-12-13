package com.rtvance.lockdownlauncher

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.time.LocalDateTime

/**
 * Fetches and caches the parent-only-editable shared "lockdown calendar" (an ICS feed URL
 * supplied during provisioning — see [ProvisioningPayload.calendarIcsUrl]) that drives the
 * calendar-context engine ([CalendarContext.kt]/[getActiveCalendarCategories]).
 *
 * This replaces the original Stage 6 design, which read the DEVICE's own local
 * `CalendarContract` calendar via `READ_CALENDAR`. That was the wrong data source for a
 * lockdown schedule: the on-device calendar reflects whatever calendar app/account the child's
 * own phone happens to have, which the child could influence — undermining the entire point of
 * a parent-controlled schedule. This calendar is completely separate from whatever app the
 * "Calendar" grid button opens (see [MainActivity.refreshCoreSystemButtons]/
 * [AppAssignmentActivity]) — that one is for the child's own normal calendar use, chosen by the
 * parent but otherwise ordinary; this one the child never sees or interacts with directly at
 * all, only its effects (which grid slots/apps are unlocked).
 *
 * **Fails safe in the security-relevant direction.** If a fetch fails (no network, bad URL, the
 * calendar host being down), the LAST successfully-cached schedule keeps being used rather than
 * falling back to "no active context" — someone forcing the network offline should not be able
 * to unlock the device just by cutting connectivity. Only a device that has NEVER successfully
 * synced (e.g. brand new, still offline on first run) falls back to no active context, matching
 * this app's existing default-safe behavior everywhere else (e.g. [WhitelistStore.load]'s
 * empty/default-deny fallback).
 */
object LockdownCalendarSync {

    private const val TAG = "LockdownCalendarSync"
    private const val PREFS_NAME = "lockdown_calendar_cache"
    private const val KEY_RAW_ICS = "raw_ics"
    private const val KEY_LAST_FETCH_MS = "last_fetch_ms"

    /** Minimum time between fetch attempts — avoids hammering the calendar host on every onResume(). */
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
     * Fetches the current ICS feed and updates the cache on success, but only if the cache is
     * older than [MIN_FETCH_INTERVAL_MS] (or has never been fetched). Silently does nothing —
     * not an error — if the device isn't provisioned or wasn't given a calendar URL (the
     * calendar URL is an optional provisioning field; see [ProvisioningPayload]).
     *
     * Blocking network call — must be invoked off the main thread (mirrors [GistSyncClient]'s
     * same requirement/reasoning).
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
        val icsUrl = ProvisioningStore.load(context)?.calendarIcsUrl
        if (icsUrl.isNullOrBlank()) return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        try {
            val request = Request.Builder().url(icsUrl).build()
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body?.string()
                    // Real bug found 2026-07-26: a wrong (e.g. stale pre-fix) calendar_ics_url can
                    // return a real HTTP 200 with a non-blank body that ISN'T calendar data at all —
                    // confirmed live on a real device where a leftover public-HTML-view calendar
                    // link 200'd with a Google sign-in page's HTML. Previously any non-blank 200
                    // body was accepted and cached as "last known good," silently and permanently
                    // poisoning the cache with content that could never yield an active category —
                    // the exact "calendar isn't being looked at" symptom this was traced from. Now
                    // requires the body to actually look like ICS data before trusting it; a
                    // wrong-but-200 URL instead falls into the same "log and keep prior cache" path
                    // as a network/HTTP failure below.
                    if (!body.isNullOrBlank() && body.contains("BEGIN:VCALENDAR")) {
                        prefs.edit()
                            .putString(KEY_RAW_ICS, body)
                            .putLong(KEY_LAST_FETCH_MS, System.currentTimeMillis())
                            .apply()
                        SyncHealthStore.recordCalendarResult(context, true)
                    } else {
                        AppLog.w(context, TAG, "Lockdown calendar fetch returned HTTP 200 but the body isn't ICS data; keeping existing cache")
                        SyncHealthStore.recordCalendarResult(context, false)
                    }
                } else {
                    AppLog.w(context, TAG, "Lockdown calendar fetch failed: HTTP ${response.code}")
                    SyncHealthStore.recordCalendarResult(context, false)
                }
            }
        } catch (e: IOException) {
            // Network-level failure -- not reported to SyncHealthStore (see its class KDoc),
            // still logged for diagnostics.
            AppLog.w(context, TAG, "Lockdown calendar fetch network error: ${e.message}")
        } catch (e: Exception) {
            AppLog.w(context, TAG, "Lockdown calendar fetch unexpected error: ${e.message}")
        }
    }

    /**
     * Returns the titles of every event currently active per the last successfully cached
     * fetch — empty if never successfully synced (fail-safe default, not an error state). Pure
     * read of local cache, no network I/O (see [syncIfStale] for that); never throws.
     */
    fun getCachedActiveEventTitles(context: Context): Set<String> {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val rawIcs = prefs.getString(KEY_RAW_ICS, null) ?: return emptySet()
            activeEventTitles(parseIcsCalendar(rawIcs), LocalDateTime.now())
        } catch (e: Exception) {
            emptySet()
        }
    }
}
