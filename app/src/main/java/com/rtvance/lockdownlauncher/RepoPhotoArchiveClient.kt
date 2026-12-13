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
 * Stage 33 (2026-07-23): pushes every photo to a `temp_photos/` staging folder in the parent's
 * private GitHub REPO (not the Gist — see [GistSyncClient]'s class KDoc for the split) via the
 * GitHub Contents API. This is the mechanism the spec (`Launcher_Build_Spec.pdf`, Component C
 * item 3, "Scheduled Weekly Photo Archiver") actually describes for preserving full photo
 * history: a scheduled Action zips/rotates whatever accumulates here, on a schedule — this class
 * is only responsible for getting photos INTO that staging folder, not for the archiving itself
 * (that's a `.github/workflows/weekly_archive.yml` file living in the repo, separate from this
 * app entirely).
 *
 * Unlike [GistSyncClient]'s message-JSON PATCHes (which always overwrite one fixed filename),
 * every call here creates a genuinely NEW file (`temp_photos/photo_<epochMillis>.avif`) — no
 * GET-before-PUT SHA lookup is needed the way an update would require, since a fresh, unique
 * filename can never collide with an existing one.
 *
 * Repo owner/name are parsed from [ProvisioningPayload.repoUrl] (shape
 * `https://api.github.com/repos/OWNER/REPO`), defensively stripping a trailing `.git` if present
 * — mirrors the desktop repo's `_parse_owner_repo()`/its own same-day `.git`-suffix bug fix, so
 * this side doesn't reintroduce the exact bug that was just found and fixed there.
 *
 * Same "never crash the HOME launcher" / must-be-called-off-main-thread contract as
 * [GistSyncClient] throughout.
 */
object RepoPhotoArchiveClient {

    private const val TAG = "RepoPhotoArchiveClient"
    private const val STAGING_FOLDER = "temp_photos"

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val httpClient = OkHttpClient()

    /**
     * Pushes [avifBytes] into the repo's `temp_photos/` folder under a new, uniquely-timestamped
     * filename. Returns `false` (not an error) if unprovisioned, if [ProvisioningPayload.repoUrl]
     * isn't in the expected shape, or on any network/API failure — never throws.
     *
     * Must be called off the main thread — same blocking-OkHttp-call contract as
     * [GistSyncClient].
     */
    fun pushPhotoToStaging(context: Context, avifBytes: ByteArray): Boolean =
        pushToStaging(context, "photo_${System.currentTimeMillis()}.avif", avifBytes)

    /**
     * Stage 37 (2026-10-11): pushes EVERY entry in a [MediaWatcher] batch to `temp_photos/`, not
     * just the newest photo. Each entry's filename is derived from its MediaStore kind and `_id`
     * ([stagingFilename]), so a retry of the same batch PUTs the same paths again. Those are
     * treated as already staged (see [pushToStaging]), so retries are safe and never duplicate.
     * Returns `false` on the first failed entry, so the caller leaves its dedup markers in place
     * and the whole batch is retried later. Entries with no `avifBase64` are skipped.
     *
     * Must be called off the main thread.
     */
    fun pushMediaEntries(context: Context, mediaJsonBytes: ByteArray): Boolean {
        val entries = try {
            JSONArray(String(mediaJsonBytes, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.e(TAG, "Media batch was not a valid JSON array; nothing staged", e)
            return false
        }
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            val avifBase64 = entry.optString("avifBase64", "")
            if (avifBase64.isEmpty()) continue
            val id = entry.optLong("id", -1L)
            if (id < 0L) {
                Log.e(TAG, "Media entry $i has no id; cannot name its staging file")
                return false
            }
            val avifBytes = Base64.decode(avifBase64, Base64.NO_WRAP)
            if (!pushToStaging(context, stagingFilename(entry.optString("kind", "media"), id), avifBytes)) {
                return false
            }
        }
        return true
    }

    /** Staging filename for one MediaStore row: `<kind>_<id>.avif`, with [kind] reduced to
     *  letters only so it can never contain a path separator. Pure, so it is unit-testable. */
    fun stagingFilename(kind: String, id: Long): String =
        "${kind.filter { it.isLetter() }.ifEmpty { "media" }}_$id.avif"

    private fun pushToStaging(context: Context, filename: String, avifBytes: ByteArray): Boolean {
        if (avifBytes.isEmpty()) {
            Log.w(TAG, "Refusing to push empty AVIF payload to repo staging")
            return false
        }

        val payload = ProvisioningStore.load(context) ?: return false
        val (owner, repo) = parseOwnerRepo(payload.repoUrl) ?: run {
            Log.w(TAG, "Could not parse owner/repo from repo_url: ${payload.repoUrl}")
            return false
        }

        val path = "$STAGING_FOLDER/$filename"

        return try {
            val body = JSONObject().apply {
                put("message", "Stage photo $filename")
                put("content", Base64.encodeToString(avifBytes, Base64.NO_WRAP))
            }

            val request = Request.Builder()
                .url("https://api.github.com/repos/$owner/$repo/contents/$path")
                .put(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .addHeader("Authorization", "token ${payload.githubToken}")
                .addHeader("Accept", "application/vnd.github+json")
                .build()

            httpClient.newCall(request).execute().use { response ->
                TokenStatusStore.recordExpirationHeader(
                    context,
                    response.header("github-authentication-token-expiration")
                )

                if (response.isSuccessful) {
                    true
                } else {
                    if (response.code == 401) {
                        TokenStatusStore.markExpired(context)
                    }
                    val snippet = response.body?.string()?.take(200).orEmpty()
                    // GitHub answers 422 "sha wasn't supplied" when the path already exists. For
                    // these deterministic filenames that means an earlier attempt already staged
                    // this exact item, so it counts as success and a retry does not duplicate it.
                    if (response.code == 422 && snippet.contains("sha")) {
                        return@use true
                    }
                    Log.e(TAG, "Repo staging push failed for $path: HTTP ${response.code} - $snippet")
                    false
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Repo staging push network error for $path: ${e.message}")
            false
        } catch (e: Exception) {
            Log.e(TAG, "Repo staging push unexpected error for $path: ${e.message}")
            false
        }
    }

    /**
     * Parses `https://api.github.com/repos/OWNER/REPO` into `(OWNER, REPO)`, defensively
     * stripping a trailing `.git` from REPO if present (see class KDoc). Returns null if
     * [repoUrl] isn't in the expected shape, rather than throwing.
     */
    private fun parseOwnerRepo(repoUrl: String): Pair<String, String>? {
        return try {
            val uri = android.net.Uri.parse(repoUrl)
            if (uri.host != "api.github.com") return null
            val segments = uri.pathSegments
            if (segments.size != 3 || segments[0] != "repos") return null
            val owner = segments[1]
            var repo = segments[2]
            if (repo.endsWith(".git", ignoreCase = true)) {
                repo = repo.dropLast(4)
            }
            if (owner.isBlank() || repo.isBlank()) return null
            owner to repo
        } catch (e: Exception) {
            null
        }
    }
}
