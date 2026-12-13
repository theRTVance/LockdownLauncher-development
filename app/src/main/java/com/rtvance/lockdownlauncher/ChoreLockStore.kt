package com.rtvance.lockdownlauncher

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Result of one chore-server status call for one child (see [parseChoreStatus]). */
data class ChoreStatus(val child: String, val pastDue: Int, val locked: Boolean)

/**
 * Parses the chore backend's `GET /api/launcher/status?child=<name>` body, e.g.
 * `{"child":"Alex","pastdue":2,"locked":true}`. Returns null (never throws) when the body is
 * not that shape OR names a different child than [expectedChild] (case-insensitive) -- a reply
 * for the wrong child must never lock or unlock this one. `locked` wins when present; otherwise
 * `pastdue > 0` decides. Top-level so JVM unit tests can run it without Android.
 */
fun parseChoreStatus(json: String?, expectedChild: String): ChoreStatus? {
    if (json.isNullOrBlank()) return null
    return try {
        val obj = JSONObject(json)
        val child = obj.optString("child", "")
        if (!child.equals(expectedChild, ignoreCase = true)) return null
        if (!obj.has("pastdue") || obj.isNull("pastdue")) return null
        val pastDue = obj.optInt("pastdue", -1)
        if (pastDue < 0) return null
        val locked = if (obj.has("locked") && !obj.isNull("locked")) obj.optBoolean("locked", pastDue > 0) else pastDue > 0
        ChoreStatus(child, pastDue, locked)
    } catch (e: Exception) {
        null
    }
}

/**
 * Chore lock (2026-11-21): while the selected child has any past-due chore, the only app
 * reachable is Commission (plus the call-a-parent list; see [AllowedAppsResolver] and
 * `MainActivity.applyRulesReadingLockToButtons`). The state comes from the chore backend's
 * LAN/Tailscale-only `GET /api/launcher/status?child=<profile>` endpoint.
 *
 * ## Fail-safe direction (explicit user rule: a child who skips chores and leaves the house
 * stays locked)
 * - A failed call (offline, off-LAN, HTTP error, wrong child in the reply, bad JSON) KEEPS the last
 *   good state. Leaving the house never unlocks anything.
 * - A device that has never had a successful call for the CURRENT child is not locked.
 *
 * ## Multiple children
 * The cached state is stamped with the child it was fetched for. [isLocked] only honours it while
 * that child is still the device's selected profile, so switching a phone from Alex to Sam
 * never inherits Alex's lock, and the next call is made for the new child immediately.
 */
object ChoreLockStore {

    private const val TAG = "ChoreLockStore"
    private const val PREFS_NAME = "chore_lock"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_STATE_CHILD = "state_child"
    private const val KEY_STATE_LOCKED = "state_locked"
    private const val KEY_STATE_PASTDUE = "state_pastdue"
    private const val KEY_LAST_FETCH_MS = "last_fetch_ms"

    /** Native Commission app (see CLAUDE.md, 2026-11-05); the only app a locked child can open. */
    const val COMMISSION_PACKAGE = "com.rtvance.commission"

    private const val MIN_FETCH_INTERVAL_MS = 90 * 1000L // under the 2-minute periodic tick

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Server base URL (e.g. `http://192.168.1.50:3001`), or null if not configured. */
    fun getBaseUrl(context: Context): String? =
        prefs(context).getString(KEY_BASE_URL, null)?.takeIf { it.isNotBlank() }

    /**
     * Saves [url] (trailing slashes trimmed, must be http/https); blank clears it. Returns false
     * for an unusable URL. A changed URL drops the cached state and the rate limit so the next
     * sync asks the new server right away.
     */
    fun setBaseUrl(context: Context, url: String?): Boolean {
        val cleaned = url?.trim()?.trimEnd('/').orEmpty()
        if (cleaned.isNotEmpty() && !cleaned.startsWith("http://") && !cleaned.startsWith("https://")) return false
        val editor = prefs(context).edit()
        if (cleaned.isEmpty()) {
            editor.remove(KEY_BASE_URL)
        } else {
            editor.putString(KEY_BASE_URL, cleaned)
        }
        if (cleaned != getBaseUrl(context).orEmpty()) {
            editor.remove(KEY_STATE_CHILD).remove(KEY_STATE_LOCKED).remove(KEY_STATE_PASTDUE).remove(KEY_LAST_FETCH_MS)
        }
        editor.apply()
        return true
    }

    /** True only if a good status for the CURRENT selected child says locked. Never throws. */
    fun isLocked(context: Context): Boolean {
        return try {
            val child = ProvisioningStore.getSelectedProfileName(context) ?: return false
            val p = prefs(context)
            if (!child.equals(p.getString(KEY_STATE_CHILD, null), ignoreCase = true)) return false
            p.getBoolean(KEY_STATE_LOCKED, false)
        } catch (e: Exception) {
            false
        }
    }

    /** Past-due count cached for the current child, or 0. Never throws. */
    fun cachedPastDue(context: Context): Int {
        return try {
            val child = ProvisioningStore.getSelectedProfileName(context) ?: return 0
            val p = prefs(context)
            if (!child.equals(p.getString(KEY_STATE_CHILD, null), ignoreCase = true)) 0 else p.getInt(KEY_STATE_PASTDUE, 0)
        } catch (e: Exception) {
            0
        }
    }

    /** Rate-limited sync (about every 90s); blocking, call off the main thread. */
    fun syncIfStale(context: Context) {
        val last = prefs(context).getLong(KEY_LAST_FETCH_MS, 0L)
        if (System.currentTimeMillis() - last < MIN_FETCH_INTERVAL_MS) return
        syncNow(context)
    }

    /** Unconditional sync; blocking, call off the main thread. Never throws. */
    fun syncNow(context: Context) {
        try {
            if (!ProvisioningStore.isProvisioned(context)) return
            val baseUrl = getBaseUrl(context) ?: return
            val child = ProvisioningStore.getSelectedProfileName(context) ?: return
            val url = "$baseUrl/api/launcher/status?child=" + URLEncoder.encode(child, "UTF-8")

            // Stamp the attempt first so an unreachable server (off the home network) is not
            // retried on every resume.
            prefs(context).edit().putLong(KEY_LAST_FETCH_MS, System.currentTimeMillis()).apply()

            httpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "Chore status HTTP ${response.code}; keeping last state")
                    return
                }
                val status = parseChoreStatus(response.body?.string(), child)
                if (status == null) {
                    Log.w(TAG, "Chore status reply unusable; keeping last state")
                    return
                }
                // commit(), not apply(): the accessibility service reads this from another thread.
                prefs(context).edit()
                    .putString(KEY_STATE_CHILD, child)
                    .putBoolean(KEY_STATE_LOCKED, status.locked)
                    .putInt(KEY_STATE_PASTDUE, status.pastDue)
                    .commit()
                Log.i(TAG, "Chore status for $child: pastDue=${status.pastDue} locked=${status.locked}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Chore status sync failed (${e.javaClass.simpleName}); keeping last state")
        }
    }
}
