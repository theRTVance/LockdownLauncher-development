package com.rtvance.lockdownlauncher

import android.content.Context
import android.util.Base64
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Pushes device telemetry to the parent's private GitHub Gist by issuing an
 * in-place PATCH to the GitHub Gist API.
 *
 * Rationale (see `Launcher_Build_Spec.pdf` section 3.5 / Component C, and CLAUDE.md "Photo
 * pipeline" / "Cloud pipeline"): the Gist holds `latest_sms.json`, `latest_notifications.json`,
 * `latest_photo.avif`, and `device_heartbeat.json` as a real-time status dashboard. Every sync
 * **overwrites the file in place** inside the existing gist revision rather than creating a new
 * commit each time — a plain `git commit`-per-sync approach would bloat the gist's history
 * indefinitely, whereas PATCHing the same filename keeps the gist's history bounded and the API
 * response instant to read.
 *
 * Photo HISTORY (every photo, not just the latest) is a deliberately separate mechanism, per the
 * spec's own Component C item 3 ("Scheduled Weekly Photo Archiver") — every photo is pushed to a
 * `temp_photos/` staging folder in the private GitHub REPO (not this Gist) via
 * [RepoPhotoArchiveClient], and a scheduled Action zips/rotates that folder weekly. This class's
 * `latest_photo.avif` stays a single "what does the dashboard show right now" snapshot, exactly
 * as spec'd — an earlier version of this class wrongly conflated the two mechanisms into one
 * (writing a uniquely-named file per photo directly into THIS gist), found and reverted the same
 * day after re-reading the spec PDF directly rather than continuing to guess.
 *
 * Uses OkHttp (not `java.net.HttpURLConnection`) specifically because
 * `HttpURLConnection.setRequestMethod("PATCH")` is unreliable/inconsistent
 * across the JDK/Android network stack — PATCH was never in the JDK's
 * original allowed-method list. OkHttp supports PATCH natively and
 * predictably, and is the de facto standard HTTP client for Android.
 *
 * **Main-thread warning:** [patchPhoto] performs a *blocking* synchronous
 * network call (OkHttp's `execute()`, not `enqueue()`). Calling it directly
 * from the UI thread will throw `NetworkOnMainThreadException`. This is
 * intentional for this stage's scope — the caller (a future integration
 * step wiring this into the photo-capture pipeline, e.g. from
 * `PhotoObserver`) is responsible for invoking it from a background thread
 * or coroutine (e.g. `Dispatchers.IO`).
 */
object GistSyncClient {

    private const val TAG = "GistSyncClient"

    private const val PHOTO_GIST_FILENAME = "latest_photo.avif"
    private const val SMS_GIST_FILENAME = "latest_sms.json"
    private const val NOTIFICATION_MESSAGES_GIST_FILENAME = "latest_notifications.json"
    private const val CALLS_GIST_FILENAME = "latest_calls.json"
    private const val MEDIA_GIST_FILENAME = "latest_media.json"
    private const val SCREEN_MESSAGES_GIST_FILENAME = "latest_screen_messages.json"
    private const val SCREENSHOT_GIST_FILENAME = "latest_screenshot.avif"
    private const val DEVICE_LOG_GIST_FILENAME = "latest_device_log.json"

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val httpClient = OkHttpClient()

    /**
     * Shared rate-limit cooldown (2026-11-21). Real-device log: HTTP 403 "API rate limit
     * exceeded" on a Gist PATCH, repeating every ~5s for 90+ minutes. Cause: a failed sync leaves
     * every caller's dedup marker unmoved, so each notification post / 2-minute sweep / SMS change
     * retried at once, and each retry cost three API calls (GET gist, GET raw file, PATCH). With
     * the account's hourly budget already spent, that only deepened the hole. While this is in
     * the future, every Gist call returns false without touching the network; callers' markers
     * stay unmoved, so nothing is lost -- it is retried after the cooldown.
     */
    @Volatile
    private var rateLimitedUntilMs = 0L
    @Volatile
    private var consecutiveRateLimitHits = 0

    private const val MIN_BACKOFF_MS = 60_000L
    private const val MAX_BACKOFF_MS = 65 * 60_000L

    private fun isCoolingDown(): Boolean = System.currentTimeMillis() < rateLimitedUntilMs

    /** True for a GitHub rate-limit rejection (429, or 403 carrying rate-limit signals). */
    private fun isRateLimitResponse(response: okhttp3.Response, bodySnippet: String): Boolean {
        if (response.code == 429) return true
        if (response.code != 403) return false
        return response.header("X-RateLimit-Remaining") == "0" ||
            response.header("Retry-After") != null ||
            bodySnippet.contains("rate limit", ignoreCase = true)
    }

    /**
     * Starts a cooldown from [response]: Retry-After if sent, else X-RateLimit-Reset, else
     * exponential backoff (1 min doubling, capped just over GitHub's 1-hour window).
     */
    private fun startRateLimitCooldown(context: Context, response: okhttp3.Response) {
        val now = System.currentTimeMillis()
        consecutiveRateLimitHits++
        val backoff = (MIN_BACKOFF_MS shl (consecutiveRateLimitHits - 1).coerceAtMost(7))
            .coerceAtMost(MAX_BACKOFF_MS)
        val retryAfterMs = response.header("Retry-After")?.toLongOrNull()?.times(1000)
        val resetMs = response.header("X-RateLimit-Reset")?.toLongOrNull()?.times(1000)?.minus(now)
        val waitMs = (retryAfterMs ?: resetMs ?: backoff).coerceIn(MIN_BACKOFF_MS, MAX_BACKOFF_MS)
        rateLimitedUntilMs = now + waitMs
        AppLog.e(
            context, TAG,
            "GitHub rate limit hit (remaining=${response.header("X-RateLimit-Remaining")}); " +
                "pausing all Gist calls for ${waitMs / 1000}s"
        )
    }

    /**
     * Base64-encodes [avifBytes] and PATCHes them into the
     * `latest_photo.avif` entry of the provisioned gist, overwriting
     * whatever was there before — exactly matching the spec's "Overwrites `latest_photo.avif`
     * in-place, eliminating Git commit history bloat." See the class KDoc for where FULL photo
     * history lives instead (the repo's `temp_photos/` staging folder, a separate mechanism).
     *
     * Returns `false` (not an error) if the device has not yet been
     * provisioned (see [ProvisioningStore.load]) — there is nothing to sync
     * to yet. Returns `false` on any network error or non-2xx response;
     * this function never throws, matching this repo's "never crash the
     * HOME launcher" philosophy (see [ProvisioningStore] / `WhitelistStore`
     * KDoc for the same reasoning applied elsewhere in this codebase).
     *
     * Must be called off the main thread — see the class-level KDoc.
     */
    fun patchPhoto(context: Context, avifBytes: ByteArray): Boolean {
        // The GitHub Gist API treats a file entry with empty content as a request to DELETE
        // that file from the gist, not "set it to empty" — silently accepting empty bytes here
        // would wipe the dashboard entry instead of just failing to update it.
        if (avifBytes.isEmpty()) {
            Log.w(TAG, "Refusing to PATCH empty AVIF payload (would delete the gist file, not update it)")
            return false
        }
        return patchGistFile(context, PHOTO_GIST_FILENAME, Base64.encodeToString(avifBytes, Base64.NO_WRAP))
    }

    /**
     * Stage 29 (2026-07-23): PATCHes [smsJsonBytes] into the `latest_sms.json` entry of the
     * provisioned gist. **Fixed 2026-07-24** (see [mergeAndPatchJsonArrayFile]'s KDoc for the
     * real bug this closes) — [smsJsonBytes] is only this sync's NEW delta (per
     * [SmsObserver]'s marker-based design), merged with whatever was already in the gist file
     * rather than blindly overwriting it, so a second sync no longer destroys the first.
     *
     * Must be called off the main thread — see the class-level KDoc.
     */
    fun patchLatestSms(context: Context, smsJsonBytes: ByteArray): Boolean =
        mergeAndPatchJsonArrayFile(context, SMS_GIST_FILENAME, smsJsonBytes)

    /**
     * Stage 31 (2026-07-23): PATCHes [notificationJsonBytes] into a SEPARATE
     * `latest_notifications.json` entry — deliberately NOT the same file [patchLatestSms] uses.
     * [MessageNotificationListenerService] and [SmsObserver] are two independent sources of text
     * message data (notification-derived, including RCS, vs. the legacy SMS/MMS content
     * provider) that can fire close together in real use; sharing one gist file between two
     * independent writers is exactly the race that caused the real "Gist cannot be updated" HTTP
     * 409 bug found and fixed for the photo pipeline this same day (see [PhotoObserver]'s KDoc) —
     * avoided here by construction rather than by adding retry logic after the fact. **Fixed
     * 2026-07-24**: merges with existing content instead of overwriting — see
     * [mergeAndPatchJsonArrayFile].
     *
     * Must be called off the main thread — see the class-level KDoc.
     */
    fun patchLatestNotificationMessages(context: Context, notificationJsonBytes: ByteArray): Boolean =
        mergeAndPatchJsonArrayFile(context, NOTIFICATION_MESSAGES_GIST_FILENAME, notificationJsonBytes)

    /**
     * Stage 34 (2026-07-23): PATCHes [callsJsonBytes] into `latest_calls.json` — the desktop
     * side's matching `fetch_latest_calls()` (`github_sync.py`) reads this exact filename.
     * **Fixed 2026-07-24**: merges with existing content instead of overwriting — see
     * [mergeAndPatchJsonArrayFile].
     *
     * Must be called off the main thread — see the class-level KDoc.
     */
    fun patchLatestCalls(context: Context, callsJsonBytes: ByteArray): Boolean =
        mergeAndPatchJsonArrayFile(context, CALLS_GIST_FILENAME, callsJsonBytes)

    /**
     * Phase 5 (2026-07-24): PATCHes [mediaJsonBytes] into a SEPARATE `latest_media.json` entry —
     * [MediaWatcher]'s richer, per-item (image AND video, with real originating-app metadata)
     * capture, deliberately NOT shared with [patchPhoto]'s single-snapshot `latest_photo.avif` or
     * [RepoPhotoArchiveClient]'s repo-side `temp_photos/` archive (both Camera-sourced only, both
     * unchanged by this addition). Same merge-not-overwrite semantics as [patchLatestCalls] — see
     * [mergeAndPatchJsonArrayFile]'s KDoc.
     *
     * Must be called off the main thread — see the class-level KDoc.
     */
    fun patchLatestMedia(context: Context, mediaJsonBytes: ByteArray): Boolean =
        mergeAndPatchJsonArrayFile(context, MEDIA_GIST_FILENAME, mediaJsonBytes)

    /**
     * 2026-07-26: PATCHes [screenMessagesJsonBytes] into a SEPARATE `latest_screen_messages.json`
     * entry — [LockdownAccessibilityService]'s on-screen message-content capture (reads the
     * messaging app's rendered text directly, both sent AND received, closing the real gap that
     * [MessageNotificationListenerService] can only ever see received messages since Android
     * never posts a notification for a message the user just sent). Deliberately a distinct file
     * from `latest_sms.json`/`latest_notifications.json` — three independent writers sharing one
     * file is exactly the concurrent-PATCH race already found and fixed for the photo pipeline
     * (see [PhotoObserver]'s KDoc). Same merge-not-overwrite semantics as [patchLatestCalls] — see
     * [mergeAndPatchJsonArrayFile].
     *
     * Must be called off the main thread — see the class-level KDoc.
     */
    fun patchLatestScreenMessages(context: Context, screenMessagesJsonBytes: ByteArray): Boolean =
        mergeAndPatchJsonArrayFile(context, SCREEN_MESSAGES_GIST_FILENAME, screenMessagesJsonBytes)

    /**
     * 2026-07-26: PATCHes an AVIF-encoded full-screen screenshot (captured by
     * [LockdownAccessibilityService] when the messaging app's on-screen content changes) into
     * `latest_screenshot.avif`, overwriting whatever was there before — a single-snapshot file
     * exactly like [patchPhoto], NOT merged, since a screenshot has no "history" concept the way
     * message text entries do (each new screenshot supersedes the last, it isn't a log to append
     * to). Same empty-payload guard as [patchPhoto] for the same reason (an empty `content` field
     * is a GitHub Gist API DELETE request, not a no-op).
     *
     * Must be called off the main thread — see the class-level KDoc.
     */
    fun patchScreenshot(context: Context, avifBytes: ByteArray): Boolean {
        if (avifBytes.isEmpty()) {
            Log.w(TAG, "Refusing to PATCH empty screenshot payload (would delete the gist file, not update it)")
            return false
        }
        return patchGistFile(context, SCREENSHOT_GIST_FILENAME, Base64.encodeToString(avifBytes, Base64.NO_WRAP))
    }

    /**
     * Added 2026-08-01 for [DeviceLogBuffer]'s diagnostic pipeline: PATCHes [logJsonArrayText]
     * (already a plain JSON array string — see [DeviceLogBuffer.toUploadPayload]) into
     * `latest_device_log.json`, overwriting whatever was there before. Deliberately mirrors
     * [patchScreenshot]/[patchPhoto]'s single-snapshot overwrite-in-place shape, NOT
     * [mergeAndPatchJsonArrayFile]'s growing-array merge semantics used for SMS/calls/etc — this
     * file is always "the latest incident snapshot," not accumulated history (matches
     * [DeviceLogBuffer]'s own "1-hour rolling window, reset after a confirmed upload" design), so
     * there's no unbounded-growth concern here and no need to fold this into the
     * `github_archive.py` pull-and-prune pipeline built for the growing-array files.
     *
     * No empty-payload guard, unlike [patchPhoto]/[patchScreenshot] — an empty JSON array (`"[]"`)
     * is a legitimate "nothing to report" content for a log file, not a mistake, unlike an empty
     * binary image payload. [DeviceLogBuffer.hasPendingUpload] is what actually gates whether this
     * ever gets called at all (see [MainActivity]'s periodic sync tick), so in practice this is
     * only invoked when there's real content to send.
     *
     * Must be called off the main thread — see the class-level KDoc.
     */
    fun patchDeviceLog(context: Context, logJsonArrayText: String): Boolean {
        return patchGistFile(context, DEVICE_LOG_GIST_FILENAME, logJsonArrayText)
    }

    /**
     * **Real-device bug found and fixed 2026-07-24** (reported by the parent testing live:
     * "ONLY one of each item" ever showing up in the Dashboard, no matter how many real
     * texts/calls had happened): [SmsObserver]/[CallLogObserver]/[MessageNotificationListenerService]
     * each only ever hand this class their NEW delta since their own last-synced marker — by
     * design, so the same message/call is never re-sent. But the original [patchGistFile] call
     * these three used **fully replaces** the named gist file's content on every PATCH. Combined,
     * this meant: sync #1 writes `[messageA]`, sync #2 (a completely separate, later text/call)
     * writes `[messageB]`, and `messageA` is gone — not just unread, permanently overwritten,
     * even though nobody had looked at the Dashboard between the two syncs. `latest_photo.avif`
     * is correctly single-snapshot-only per the spec (a photo has no "history" concept here —
     * full photo history is [RepoPhotoArchiveClient]'s separate job), but `latest_sms.json`/
     * `latest_notifications.json`/`latest_calls.json` are meant to be logs the parent can catch
     * up on periodically, not a single-item mailbox that clobbers itself.
     *
     * Fixed by GETting the gist's current content for [filename] first, appending
     * [newEntriesJsonBytes]'s parsed entries to whatever was already there, then PATCHing the
     * merged array back — **no cap, by explicit design decision**: this Gist file is meant to
     * hold everything until something downloads/archives it away (the same "store it all, let a
     * separate mechanism clean up later" philosophy the spec always intended for photos via
     * [RepoPhotoArchiveClient]'s repo-side `temp_photos/` staging + a weekly archive job — that
     * job was never built, and neither is a comparable one for this data yet, but the fix here is
     * to stop destroying data, not to invent a new arbitrary retention policy). Adds one extra
     * GET per sync; an acceptable cost given how infrequently these observers actually fire
     * relative to normal app usage. If the GET fails or the existing content isn't valid JSON for
     * any reason, merges against an empty array rather than failing the whole sync (fail toward
     * "possibly duplicates a very old entry" over "silently drops today's real message" — the
     * same asymmetry [SmsObserver]'s own marker design already accepts).
     */
    private fun mergeAndPatchJsonArrayFile(context: Context, filename: String, newEntriesJsonBytes: ByteArray): Boolean {
        // Skip the two GETs as well as the PATCH while rate-limited.
        if (isCoolingDown()) return false
        if (newEntriesJsonBytes.isEmpty()) {
            Log.w(TAG, "Refusing to PATCH empty payload for $filename (would delete the gist file, not update it)")
            return false
        }

        val newEntries = try {
            JSONArray(String(newEntriesJsonBytes, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.e(TAG, "New entries for $filename were not a valid JSON array; refusing to merge/PATCH", e)
            return false
        }

        return try {
            val existing = fetchExistingGistArray(context, filename)
            // A rate-limited read returns an empty array; PATCHing a merge built on it would
            // overwrite the existing log with just the new delta.
            if (isCoolingDown()) return false
            val merged = JSONArray()
            for (i in 0 until existing.length()) merged.put(existing.opt(i))
            for (i in 0 until newEntries.length()) merged.put(newEntries.opt(i))

            patchGistFile(context, filename, merged.toString())
        } catch (e: Throwable) {
            // Added 2026-10-16, real gap found in an Opus-assisted review: these files grow
            // unbounded by explicit design (see this function's own earlier KDoc on
            // MAX_ROLLING_LOG_ENTRIES's removal) -- building `merged` and calling toString() on
            // it allocates roughly 4-6x the file's size in simultaneous peak heap, and this block
            // previously had NO catch at all, so an OOM here would escape straight to the crash
            // handler/failsafe counter. Catching here fails this one sync attempt (naturally
            // retried next time, since callers' dedup markers only advance on confirmed success)
            // instead of crashing the HOME launcher -- it does NOT solve "this will eventually
            // need a real rotation/archival mechanism," which is a separate, already-flagged gap.
            Log.e(TAG, "Failed to merge/PATCH $filename", e)
            false
        }
    }

    /**
     * Fetches the provisioned gist's current content for [filename] and parses it as a
     * [JSONArray]. Returns an empty array (never throws) if unprovisioned, the network call
     * fails, the file doesn't exist yet (first-ever sync), or its content isn't valid JSON array
     * text — every one of those is "nothing to merge with," not a fatal error, matching this
     * class's established "never crash the HOME launcher" contract.
     *
     * **Real bug found and fixed 2026-07-24, before it ever hit a real device**: the GitHub Gist
     * API's `GET /gists/{id}` response embeds each file's content **truncated to 1 MB**, with
     * `"truncated": true` set on the file entry once it's cut — a real, documented GitHub API
     * limit (confirmed via a live web search, not assumed), distinct from the much larger 100 MB
     * per-file storage limit. These log-type files (with base64-encoded MMS/notification images
     * embedded) can plausibly cross 1 MB with real family usage. Reading the embedded, possibly-
     * truncated `content` field directly (as an earlier version of this function did) would have
     * silently reintroduced the exact data-loss bug [mergeAndPatchJsonArrayFile] exists to fix,
     * just gated on file size instead of sync timing: a truncated JSON array fails to parse,
     * falls into this function's own "merge against empty" fallback, and the resulting PATCH
     * would overwrite the real, larger file with just the new delta. Fixed by following the file
     * entry's `raw_url` (a plain, unauthenticated-content file download, not embedded in a JSON
     * API response body) instead of trusting the possibly-truncated `content` field — `raw_url`
     * is not subject to this same 1 MB embedding limit.
     */
    private fun fetchExistingGistArray(context: Context, filename: String): JSONArray {
        val payload = ProvisioningStore.load(context) ?: return JSONArray()
        return try {
            val gistRequest = Request.Builder()
                .url("https://api.github.com/gists/${payload.gistId}")
                .get()
                .addHeader("Authorization", "token ${payload.githubToken}")
                .addHeader("Accept", "application/vnd.github+json")
                .build()

            val rawUrl = httpClient.newCall(gistRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    if (isRateLimitResponse(response, "")) startRateLimitCooldown(context, response)
                    return JSONArray()
                }
                val body = response.body?.string() ?: return JSONArray()
                val gistJson = JSONObject(body)
                val files = gistJson.optJSONObject("files") ?: return JSONArray()
                val fileEntry = files.optJSONObject(filename) ?: return JSONArray()
                fileEntry.optString("raw_url", "").takeIf { it.isNotBlank() } ?: return JSONArray()
            }

            val rawRequest = Request.Builder()
                .url(rawUrl)
                .get()
                // raw_url content is served plain, unauthenticated for a secret gist's known URL —
                // the auth header is harmless here but kept for consistency/private-gist safety.
                .addHeader("Authorization", "token ${payload.githubToken}")
                .build()

            httpClient.newCall(rawRequest).execute().use { response ->
                if (!response.isSuccessful) return JSONArray()
                val content = response.body?.string().orEmpty()
                if (content.isBlank()) JSONArray() else JSONArray(content)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch existing $filename content for merge; merging against empty", e)
            JSONArray()
        }
    }

    /**
     * Shared PATCH-a-gist-file implementation, extracted (Stage 29) so [patchPhoto] and
     * [patchLatestSms] don't each keep their own copy of the request-building/auth-header/
     * error-handling boilerplate. [content] is whatever the Gist API's `content` field should
     * be set to — callers are responsible for encoding it appropriately first (base64 for
     * binary data, raw text for JSON).
     *
     * Returns `false` (not an error) if unprovisioned. Returns `false` on any network error or
     * non-2xx response; never throws. Records the token-expiration header / 401 status via
     * [TokenStatusStore] on every call, same as the original [patchPhoto] always did.
     */
    private fun patchGistFile(context: Context, filename: String, content: String): Boolean {
        if (isCoolingDown()) return false
        val payload = ProvisioningStore.load(context) ?: return false

        return try {
            val fileEntry = JSONObject().put("content", content)
            val files = JSONObject().put(filename, fileEntry)
            val body = JSONObject().put("files", files)

            val request = Request.Builder()
                .url("https://api.github.com/gists/${payload.gistId}")
                .patch(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .addHeader("Authorization", "token ${payload.githubToken}")
                .addHeader("Accept", "application/vnd.github+json")
                .build()

            httpClient.newCall(request).execute().use { response ->
                // Stage 11: GitHub returns this header on every authenticated response once the
                // token has an expiration set (fine-grained PATs always do) — record it
                // regardless of success/failure so TokenStatusStore.isExpiringSoon() can warn
                // proactively, well before a hard 401 ever happens.
                TokenStatusStore.recordExpirationHeader(
                    context,
                    response.header("github-authentication-token-expiration")
                )

                if (response.isSuccessful) {
                    consecutiveRateLimitHits = 0
                    SyncHealthStore.recordGistResult(context, true)
                    true
                } else {
                    // Real HTTP response received (not a network-level exception) -- this is
                    // exactly the "we tried GitHub and got a real failure" signal
                    // SyncHealthStore.recordGistResult() needs, distinct from the IOException/
                    // generic-Exception catches below which must NOT touch it.
                    SyncHealthStore.recordGistResult(context, false)

                    // 2026-08-01: a single 401 used to ALWAYS mean "the token is confirmed
                    // dead," immediately showing MainActivity's blocking overlay -- found to be
                    // a real bug for an already-working device (a transient GitHub blip got
                    // treated identically to a genuinely revoked token). Per explicit user
                    // direction ("if it has been connected to git and gist... we assume an
                    // outage"), that immediate reaction is now reserved for a device that has
                    // NEVER proven a successful sync -- there, immediate feedback is still
                    // correct (more likely a real setup problem than a blip). A previously-
                    // working device instead goes through MainActivity's gradual sync-health
                    // escalation ladder (SyncHealthStore-driven), which only forces a hard
                    // reset if the outage lasts 72+ hours AND tampering was separately detected.
                    if (response.code == 401 && !SyncHealthStore.hasEverSyncedSuccessfully(context)) {
                        TokenStatusStore.markExpired(context)
                    }
                    val snippet = response.body?.string()?.take(200).orEmpty()
                    if (isRateLimitResponse(response, snippet)) startRateLimitCooldown(context, response)
                    AppLog.e(context, TAG, "Gist PATCH failed for $filename: HTTP ${response.code} - $snippet")
                    false
                }
            }
        } catch (e: IOException) {
            // Network-level failure (no response received) -- deliberately NOT reported to
            // SyncHealthStore (see its class KDoc: only a real HTTP response counts), but still
            // worth logging for diagnostics.
            AppLog.e(context, TAG, "Gist PATCH network error for $filename: ${e.message}")
            false
        } catch (e: Exception) {
            AppLog.e(context, TAG, "Gist PATCH unexpected error for $filename: ${e.message}")
            false
        }
    }
}
