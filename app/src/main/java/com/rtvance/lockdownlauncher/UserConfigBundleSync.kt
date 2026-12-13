package com.rtvance.lockdownlauncher

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Stage 35 (2026-07-23): fetches the parent's per-user config bundle (`<profile_name>.cfg`,
 * pushed to the same repo `config_url`/`whitelist_url` already live in, by the desktop app's
 * new "push bundle" feature) and applies both pieces it carries — the whitelist and the
 * lockdown-calendar ICS URL — in one fetch, superseding the older separate
 * [RemoteWhitelistSync]/fixed [ProvisioningPayload.calendarIcsUrl] mechanism for any device that
 * has picked a user profile (see [ProvisioningStore.getSelectedProfileName]).
 *
 * Expected bundle JSON shape (verbatim from the desktop side, do not deviate):
 * ```json
 * {
 *   "profile_name": "Alex",
 *   "calendar_ics_url": "https://...ics",
 *   "whitelist": { "profile_name": "Alex", "apps": [ {"package_name":..., "display_name":..., "category":...} ] },
 *   "default_apps": [ ... ],
 *   "keyword_mapping": { "profile_name": "Alex", "rules": [ {"keyword":..., "role":..., "allowed_categories":[...]} ] }
 * }
 * ```
 * `calendar_ics_url` and `keyword_mapping` are both JSON `null` (not omitted) when unset —
 * `keyword_mapping` added Stage 35 (2026-07-23), see [applyBundle]'s KDoc for why this field's
 * absence for most of Stage 32-34 meant the entire keyword-override feature was silently inert
 * on-device despite being fully built. `whitelist` is the exact same shape [parseWhitelist]
 * already parses, reused as-is rather than a second parser. `default_apps` is a derived
 * convenience (the `category=="core"` subset of `whitelist.apps`) that
 * [WhitelistStore]/[launchWhitelistedApp] already get for free by filtering the full whitelist —
 * intentionally not parsed here, there's no use for it this app doesn't already have.
 *
 * **Why this doesn't touch [LockdownCalendarSync] directly (it can't — a different worker session
 * owns [CalendarContext.kt]/[AllowedAppsResolver.kt]/[KeywordMapping.kt] in parallel, and
 * [LockdownCalendarSync.kt] itself was intentionally left out of scope for this change too):**
 * [LockdownCalendarSync.syncIfStale] reads `calendar_ics_url` straight out of
 * [ProvisioningStore.load], not from any parameter. So the clean, non-invasive way to feed it a
 * per-user URL is to let this object re-save the current [ProvisioningPayload] with
 * `calendarIcsUrl` replaced by whatever this bundle says — [LockdownCalendarSync] then picks that
 * up automatically on its own next call, completely unmodified. One accepted side effect,
 * documented rather than silently patched over: [LockdownCalendarSync] caches raw ICS text under
 * one fixed key with no awareness of which URL it came from, so switching the *effective* URL
 * (e.g. re-picking a different user profile) does not itself invalidate that cache — the old
 * cached calendar keeps being used as "last known good" until [LockdownCalendarSync] next
 * successfully fetches the new URL. This matches the existing fail-safe-to-last-known-good
 * direction used everywhere else in this pipeline, just with a slightly wider staleness window
 * than a URL-aware cache would have.
 *
 * **Which bundle URL gets fetched** (see [resolveBundleUrl]): [ProvisioningPayload.userConfigBundleUrl]
 * wins if the QR itself carried it (the desktop app already knew which child profile this device
 * was for at QR-generation time); otherwise falls back to deriving the same URL shape from
 * whichever profile [MainActivity]'s on-device picker recorded, for QR codes generated without a
 * profile pre-selected (older desktop version, or a deliberately generic QR).
 *
 * Mirrors [RemoteWhitelistSync]/[LockdownCalendarSync]'s exact pattern: blocking fetch (must be
 * backgrounded), rate-limited, fails safe by keeping the last successfully-applied state on any
 * failure (network error, HTTP error, malformed JSON). Rate limit is 15 minutes here, tighter
 * than those two files' 10-minute constants — per the user's explicit "checked at least 4 times
 * an hour" requirement for this specific feature, so this deliberately does NOT reuse their
 * constant.
 */
object UserConfigBundleSync {

    private const val TAG = "UserConfigBundleSync"
    private const val PREFS_NAME = "user_config_bundle_sync"
    private const val KEY_LAST_FETCH_MS = "last_fetch_ms"

    /** ~4x/hour, per the user's explicit requirement — tighter than the 10-minute constants
     *  RemoteWhitelistSync/LockdownCalendarSync use, deliberately not shared with them. */
    private const val MIN_FETCH_INTERVAL_MS = 15 * 60 * 1000L // 15 minutes

    private val httpClient = OkHttpClient()

    /**
     * Blocking fetch of `users.cfg` (the same `config_url` from the QR payload — a JSON array of
     * profile objects, mirroring the desktop repo's `config/users_cfg.py`'s `UserProfile` shape),
     * returning just the list of profile names for a picker. Never throws; returns an empty list
     * on any failure (network error, bad JSON, empty body) — callers must treat an empty result
     * as "couldn't load right now," not "no users exist."
     *
     * Not rate-limited like [syncIfStale] — this is a one-shot call made right after a QR scan
     * (see [MainActivity.promptForUserSelection]), not a recurring background sync.
     *
     * Real bug fixed 2026-07-26: this request sent no `Authorization` header at all — but
     * `raw.githubusercontent.com` returns a plain HTTP 404 (not 401) for an unauthenticated
     * request to a PRIVATE repo's file, indistinguishable from "the file doesn't exist." Every
     * device provisioned against this app's private config repo has therefore never been able
     * to successfully fetch `users.cfg` at all — confirmed live (reproduced the identical 404
     * both from a real device's logcat and via a bare `curl` with no token, then confirmed 200
     * with the token attached). `githubToken` is now a required parameter for this reason.
     */
    fun fetchAvailableUserNames(configUrl: String, githubToken: String): List<String> {
        return try {
            val request = Request.Builder()
                .url(configUrl)
                .addHeader("Authorization", "token $githubToken")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "users.cfg fetch failed: HTTP ${response.code}")
                    return emptyList()
                }
                val body = response.body?.string()
                if (body.isNullOrBlank()) {
                    Log.w(TAG, "users.cfg fetch returned an empty body")
                    return emptyList()
                }
                parseUserNames(body)
            }
        } catch (e: IOException) {
            Log.w(TAG, "users.cfg fetch network error: ${e.message}")
            emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "users.cfg fetch unexpected error: ${e.message}")
            emptyList()
        }
    }

    /**
     * Parses `users.cfg`'s JSON array of profile objects into just their `name` fields. Skips
     * (rather than fails on) any entry missing/blank on `name`, since only the name is needed
     * here — device_id/pin_hash/whitelist_ref are desktop-side concerns this app never reads.
     * Never throws.
     */
    private fun parseUserNames(json: String): List<String> {
        return try {
            val array = JSONArray(json)
            val names = mutableListOf<String>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                if (name.isNotBlank()) names.add(name)
            }
            names
        } catch (e: Exception) {
            Log.w(TAG, "users.cfg parse error: ${e.message}")
            emptyList()
        }
    }

    /**
     * Derives the raw-content URL for one profile's bundle file (`<profileName>.cfg`), hosted at
     * the repo root alongside `users.cfg` — same convention [ProvisioningPayload.configUrl]/
     * [ProvisioningPayload.whitelistUrl] already use. Derived by swapping [configUrl]'s final
     * path segment (normally `users.cfg`) for `<profileName>.cfg`, rather than reconstructing
     * from `repo_url` — `configUrl` is already a known-good raw.githubusercontent.com URL for
     * this exact repo/branch/directory, so this avoids a second, potentially-diverging URL
     * construction path.
     */
    /**
     * **Fixed 2026-10-16, cheap defensive guard from an Opus-assisted review**: [profileName]
     * used to be interpolated into this URL with zero validation. Real-world severity is low —
     * this app has no WebView/browser sink that opens the result; the URL is only ever used for
     * a plain `GET` whose response gets parsed as config text (already fail-safe on garbage
     * input), and [profileName] only ever comes from a parent-authored `users.cfg` list in the
     * first place, so exploiting this would require the parent's own GitHub repo already being
     * compromised — at which point far simpler attacks exist. Still a free, zero-cost guard
     * for a value no legitimate profile name would ever need: rejects any name containing a
     * path separator or `..`, returning null (the existing "nothing to sync" contract
     * [resolveBundleUrl] already handles) instead of building a bad URL.
     */
    fun deriveBundleUrl(configUrl: String, profileName: String): String? {
        if (profileName.isBlank() || profileName.any { it == '/' || it == '\\' } || profileName.contains("..")) {
            return null
        }
        val base = configUrl.substringBeforeLast('/', missingDelimiterValue = configUrl)
        return "$base/$profileName.cfg"
    }

    /**
     * Unconditional fetch+apply, bypassing the rate limit — used once, right after the parent
     * picks a profile in [MainActivity.showUserSelectionDialog], so the bundle takes effect
     * immediately instead of waiting for the next 15-minute-rate-limited [syncIfStale] window.
     * Still a blocking network call — must be invoked off the main thread.
     */
    fun syncNow(context: Context) {
        performSync(context)
    }

    /**
     * Rate-limited (15 min) fetch+apply — call every `onResume()`, mirrors
     * [RemoteWhitelistSync.syncIfStale]/[LockdownCalendarSync.syncIfStale] exactly. Silently does
     * nothing — not an error — if unprovisioned or no profile has been picked yet (see
     * [ProvisioningStore.getSelectedProfileName]).
     *
     * Blocking network call — must be invoked off the main thread.
     */
    fun syncIfStale(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastFetch = prefs.getLong(KEY_LAST_FETCH_MS, 0L)
        if (System.currentTimeMillis() - lastFetch < MIN_FETCH_INTERVAL_MS) return

        performSync(context)
    }

    /**
     * Resolves which bundle URL to fetch for this device, per [ProvisioningPayload.userConfigBundleUrl]'s
     * KDoc: the QR-supplied URL (desktop already knew the profile at generation time) wins if
     * present; otherwise falls back to deriving the same URL shape from whatever profile the
     * on-device picker recorded (see [MainActivity.showUserSelectionDialog]). Null if neither
     * source is available — nothing to sync yet.
     */
    private fun resolveBundleUrl(payload: ProvisioningPayload, context: Context): String? {
        payload.userConfigBundleUrl?.let { return it }
        val profileName = ProvisioningStore.getSelectedProfileName(context) ?: return null
        return deriveBundleUrl(payload.configUrl, profileName)
    }

    private fun performSync(context: Context) {
        val payload = ProvisioningStore.load(context) ?: return
        val bundleUrl = resolveBundleUrl(payload, context) ?: return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        try {
            // Same private-repo Authorization fix as fetchAvailableUserNames() above — this
            // request had the identical gap (no token, silent 404 against a private repo).
            val request = Request.Builder()
                .url(bundleUrl)
                .addHeader("Authorization", "token ${payload.githubToken}")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "Bundle fetch failed: HTTP ${response.code}")
                    return
                }

                val body = response.body?.string()
                if (body.isNullOrBlank()) {
                    Log.w(TAG, "Bundle fetch returned an empty body")
                    return
                }

                if (!applyBundle(context, body)) {
                    // Malformed remote content — do NOT overwrite the existing good
                    // whitelist/calendar state with garbage. Still record the fetch attempt time
                    // below so a permanently malformed bundle doesn't get retried every resume,
                    // matching RemoteWhitelistSync's identical behavior.
                    Log.w(TAG, "Bundle fetch succeeded but failed to parse; keeping existing state")
                }

                prefs.edit().putLong(KEY_LAST_FETCH_MS, System.currentTimeMillis()).apply()
            }
        } catch (e: IOException) {
            Log.w(TAG, "Bundle fetch network error: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "Bundle fetch unexpected error: ${e.message}")
        }
    }

    /**
     * Parses the bundle JSON and, on success, applies both pieces: overwrites [WhitelistStore]
     * wholesale via the shared `whitelist` sub-object (reusing [parseWhitelist], not a second
     * parser — see this file's class KDoc), and re-saves [ProvisioningStore]'s
     * [ProvisioningPayload.calendarIcsUrl] so [LockdownCalendarSync] picks up the per-user
     * calendar on its own next call. Returns true only if the whitelist sub-object was present
     * and valid; a bundle with a broken/missing whitelist is treated as fully invalid (not
     * "apply the calendar URL but skip the whitelist"), since a half-applied bundle could leave
     * the two out of sync with each other.
     */
    private fun applyBundle(context: Context, json: String): Boolean {
        return try {
            val obj = JSONObject(json)

            if (!obj.has("whitelist") || obj.isNull("whitelist")) {
                Log.w(TAG, "Bundle missing 'whitelist' object")
                return false
            }
            val parsedWhitelist = parseWhitelist(obj.getJSONObject("whitelist").toString())
            if (parsedWhitelist == null) {
                Log.w(TAG, "Bundle's 'whitelist' object failed to parse")
                return false
            }

            // Per the desktop worker's spec: present-but-JSON-null means "no lockdown calendar
            // configured for this user," not a parse failure — same optional-field handling
            // parseProvisioningPayload() already uses for this exact field.
            val calendarIcsUrl = if (obj.has("calendar_ics_url") && !obj.isNull("calendar_ics_url")) {
                obj.optString("calendar_ics_url", "").trim().takeIf { it.isNotBlank() }
            } else {
                null
            }

            // Stage 35 fix (2026-07-23), found by an Opus review: this bundle is the ONLY thing
            // that fetches a KeywordMapping onto the device at all — KeywordMappingStore.save()
            // previously had zero callers anywhere in the app, meaning the entire keyword-based
            // calendar override feature (KeywordMapping.kt/resolveAllowedCategories()) was fully
            // built but silently inert, since load() always returned null. Same present-but-null
            // optional-field handling as calendar_ics_url above — a bundle with no keyword
            // mapping defined yet is valid, not a parse failure.
            if (obj.has("keyword_mapping") && !obj.isNull("keyword_mapping")) {
                val keywordMapping = parseKeywordMapping(obj.getJSONObject("keyword_mapping").toString())
                if (keywordMapping != null) {
                    KeywordMappingStore.save(context, keywordMapping)
                } else {
                    Log.w(TAG, "Bundle's 'keyword_mapping' object failed to parse — leaving existing cached mapping in place")
                }
            }

            // Chore lock server (2026-11-21): optional `chore_status_url` (base URL). Absent or
            // null leaves the on-device Settings value alone rather than clearing it.
            if (obj.has("chore_status_url") && !obj.isNull("chore_status_url")) {
                val choreUrl = obj.optString("chore_status_url", "").trim()
                if (choreUrl.isNotBlank() && choreUrl != ChoreLockStore.getBaseUrl(context)) {
                    ChoreLockStore.setBaseUrl(context, choreUrl)
                }
            }

            // Profile-level tablet_allow_all (2026-11-21): a real boolean from the desktop; missing
            // or non-boolean (old bundle) = false, so turning it off propagates.
            TabletAllowAllStore.setEnabled(context, obj.optBoolean("tablet_allow_all", false))

            // Weekly rules-reading lock (2026-10-24). Present-but-null means the parent turned the
            // feature off; a field that is present but fails to parse keeps the cached config and
            // must NOT invalidate the rest of the bundle (same posture as keyword_mapping above).
            if (obj.has("rules_reading")) {
                if (obj.isNull("rules_reading")) {
                    RulesReadingStore.saveDisabled(context)
                } else {
                    val rawRules = obj.getJSONObject("rules_reading").toString()
                    if (parseRulesReadingConfig(rawRules) != null) {
                        RulesReadingStore.saveRaw(context, rawRules)
                    } else {
                        Log.w(TAG, "Bundle's 'rules_reading' object failed to parse — keeping cached config")
                    }
                }
            }

            WhitelistStore.save(context, parsedWhitelist)

            val currentPayload = ProvisioningStore.load(context)
            if (currentPayload != null) {
                ProvisioningStore.save(context, currentPayload.copy(calendarIcsUrl = calendarIcsUrl))
            }

            true
        } catch (e: Exception) {
            Log.w(TAG, "Bundle parse error: ${e.message}")
            false
        }
    }
}
