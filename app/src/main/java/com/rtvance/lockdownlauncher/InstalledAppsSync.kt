package com.rtvance.lockdownlauncher

import android.content.Context
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Stage 24: pushes this device's installed-app inventory (package name + display label for
 * every app with a launcher entry point — see [listInstalledLauncherApps]) to the parent's
 * private Gist, closing the "installed-app-inventory" gap flagged repeatedly throughout this
 * project's build notes — this is what lets the desktop app's Whitelist Editor show a real
 * picker of what's actually installed on a SPECIFIC device instead of the parent guessing/
 * typing package names blind.
 *
 * Mirrors [GistSyncClient.patchPhoto]'s PATCH-in-place pattern (overwrites the same gist file
 * every sync, no history bloat) and [LockdownCalendarSync]/[RemoteWhitelistSync]'s
 * rate-limiting — this list rarely changes app-to-app, so there's no need to push it on every
 * resume like the calendar/whitelist fetches.
 */
object InstalledAppsSync {

    private const val TAG = "InstalledAppsSync"
    private const val GIST_FILENAME = "installed_apps.json"
    private const val PREFS_NAME = "installed_apps_sync"
    private const val KEY_LAST_SYNC_MS = "last_sync_ms"

    /** This list changes rarely (only on app install/uninstall) — no need to push it often. */
    private const val MIN_SYNC_INTERVAL_MS = 60 * 60 * 1000L // 1 hour

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val httpClient = OkHttpClient()

    /**
     * Unconditional push, bypassing the rate limit — added 2026-07-26 to back a manual
     * "Pull Settings Now" button (see [SettingsActivity]), mirroring [UserConfigBundleSync.syncNow]'s
     * exact pattern. Still a blocking network call — must be invoked off the main thread.
     */
    fun syncNow(context: Context) {
        performSync(context)
    }

    /**
     * Pushes the current installed-app list to the provisioned Gist, but only if the last push
     * was more than [MIN_SYNC_INTERVAL_MS] ago (or never happened). Silently does nothing — not
     * an error — if the device isn't provisioned.
     *
     * Blocking network call — must be invoked off the main thread (mirrors [GistSyncClient]'s
     * same requirement).
     */
    fun syncIfStale(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastSync = prefs.getLong(KEY_LAST_SYNC_MS, 0L)
        if (System.currentTimeMillis() - lastSync < MIN_SYNC_INTERVAL_MS) return

        performSync(context)
    }

    /** Extracted 2026-07-26 so [syncNow]/[syncIfStale] share one implementation — the rate-limit
     *  check is now purely [syncIfStale]'s concern, this function itself never checks it. */
    private fun performSync(context: Context) {
        val payload = ProvisioningStore.load(context) ?: return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        try {
            val appsJson = JSONArray()
            for (app in listInstalledLauncherApps(context)) {
                appsJson.put(
                    JSONObject()
                        .put("package_name", app.packageName)
                        .put("display_name", app.label)
                )
            }
            val contentJson = JSONObject().put("apps", appsJson).toString()

            val fileEntry = JSONObject().put("content", contentJson)
            val files = JSONObject().put(GIST_FILENAME, fileEntry)
            val body = JSONObject().put("files", files)

            val request = Request.Builder()
                .url("https://api.github.com/gists/${payload.gistId}")
                .patch(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .addHeader("Authorization", "token ${payload.githubToken}")
                .addHeader("Accept", "application/vnd.github+json")
                .build()

            httpClient.newCall(request).execute().use { response ->
                TokenStatusStore.recordExpirationHeader(
                    context,
                    response.header("github-authentication-token-expiration")
                )

                if (response.isSuccessful) {
                    prefs.edit().putLong(KEY_LAST_SYNC_MS, System.currentTimeMillis()).apply()
                } else {
                    if (response.code == 401) {
                        TokenStatusStore.markExpired(context)
                    }
                    Log.w(TAG, "Installed-apps sync failed: HTTP ${response.code}")
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Installed-apps sync network error: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "Installed-apps sync unexpected error: ${e.message}")
        }
    }
}
