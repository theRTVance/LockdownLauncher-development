package com.rtvance.lockdownlauncher

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Local, short-lived diagnostic log buffer -- added 2026-08-01 to close the evidence gap flagged
 * in `docs/superpowers/specs/2026-08-01-token-health-and-device-logs-design.md`: prior incident
 * reports could only be diagnosed by reading source code after the fact, since nothing captured
 * what actually happened on-device. Normally holds only the last hour of entries (rolling prune);
 * an error entry pins the buffer until it's uploaded, so the context leading up to a real problem
 * isn't lost. See [AppLog] for the logging call sites that feed this.
 *
 * Deliberately scoped, not a general telemetry framework: only the call sites this feature
 * actually needs write here (see [AppLog]'s own KDoc for the exact list) -- not an exhaustive
 * sweep of every `Log.e`/`Log.w` in the app.
 *
 * Backed by a plain JSON-lines file in the app's private files dir (not SharedPreferences -- an
 * append-heavy rolling log is a poor fit for SharedPreferences' whole-value-rewrite-on-every-edit
 * model), plus a small companion `SharedPreferences` flag for the pending-upload state. All
 * public methods are wrapped and never throw, matching this codebase's "a logging system failing
 * must never crash the HOME launcher" discipline -- doubly important here since a background
 * service (Accessibility) and the crash handler itself both write to this.
 */
object DeviceLogBuffer {
    private const val TAG = "DeviceLogBuffer"
    private const val LOG_FILE_NAME = "device_log.jsonl"
    private const val META_PREFS_NAME = "device_log_meta"
    private const val KEY_PENDING_UPLOAD = "pending_upload"

    private val PRUNE_WINDOW_MILLIS = TimeUnit.HOURS.toMillis(1)

    /** Added 2026-10-16, real user-reported gap: pruning (below) was skipped entirely while
     *  [hasPendingUpload] is true, by design -- but that meant genuinely unbounded on-device
     *  growth during a sustained outage, since nothing else capped it. This is a hard backstop
     *  that applies regardless of pending-upload status -- these are plain text log lines, so
     *  1 MB is a generous cap (explicit user direction: "since they are text that is a week"). */
    private const val MAX_FILE_SIZE_BYTES = 1_048_576L

    /**
     * Tag [AppLog] callers use for [LockdownAccessibilityService]'s tamper-detection reactions
     * specifically -- a dedicated constant rather than matching on message text, so
     * [hasTamperEntrySince] can identify these reliably regardless of how the human-readable
     * message wording changes later.
     */
    const val TAMPER_TAG = "TAMPER_DETECTED"

    private const val LEVEL_ERROR = "ERROR"
    private const val LEVEL_WARN = "WARN"

    private fun logFile(context: Context): File = File(context.filesDir, LOG_FILE_NAME)

    /**
     * Appends one entry and prunes anything older than 1 hour -- unless [hasPendingUpload] is
     * true, in which case pruning is skipped entirely so the buffer stays intact until
     * [clearPendingUploadAndReset] runs after a confirmed upload. [level] should be [LEVEL_ERROR]
     * (via [AppLog.e]) or [LEVEL_WARN] (via [AppLog.w]) -- called from [AppLog], not directly.
     */
    @Synchronized
    internal fun append(context: Context, level: String, tag: String, message: String) {
        try {
            val entry = JSONObject()
                .put("timestampMillis", System.currentTimeMillis())
                .put("level", level)
                .put("tag", tag)
                .put("message", message)

            logFile(context).appendText(entry.toString() + "\n")

            if (level == LEVEL_ERROR) {
                setPendingUpload(context, true)
            }

            if (!hasPendingUpload(context)) {
                pruneOldEntries(context)
            }
            // Hard size backstop, applied unconditionally (including while pending-upload is
            // true, when the time-based prune above is deliberately skipped) -- see
            // MAX_FILE_SIZE_BYTES's KDoc.
            enforceHardSizeCap(context)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to append device log entry", e)
        }
    }

    @Synchronized
    private fun pruneOldEntries(context: Context) {
        try {
            val file = logFile(context)
            if (!file.exists()) return

            val cutoff = System.currentTimeMillis() - PRUNE_WINDOW_MILLIS
            val kept = file.readLines().filter { line ->
                try {
                    JSONObject(line).optLong("timestampMillis", 0L) >= cutoff
                } catch (e: Exception) {
                    false // Drop unparseable lines rather than let them accumulate forever.
                }
            }
            file.writeText(if (kept.isEmpty()) "" else kept.joinToString("\n") + "\n")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to prune device log entries", e)
        }
    }

    /**
     * Trims the OLDEST lines (keeping the most recent, most actionable ones) until the file is
     * at or under [MAX_FILE_SIZE_BYTES], or does nothing if already under it. Added 2026-10-16 —
     * see that constant's KDoc for why this exists as a hard, pending-upload-independent
     * backstop rather than relying solely on [pruneOldEntries]'s time-based window.
     */
    @Synchronized
    private fun enforceHardSizeCap(context: Context) {
        try {
            val file = logFile(context)
            if (!file.exists() || file.length() <= MAX_FILE_SIZE_BYTES) return

            val lines = file.readLines()
            var keptBytes = 0L
            val kept = mutableListOf<String>()
            for (line in lines.asReversed()) {
                val lineBytes = line.toByteArray(Charsets.UTF_8).size + 1 // +1 for the newline
                if (keptBytes + lineBytes > MAX_FILE_SIZE_BYTES) break
                kept.add(line)
                keptBytes += lineBytes
            }
            kept.reverse()
            file.writeText(if (kept.isEmpty()) "" else kept.joinToString("\n") + "\n")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to enforce device log hard size cap", e)
        }
    }

    /**
     * True if any entry tagged [TAMPER_TAG] exists with `timestampMillis >= sinceMillis` -- read
     * by [MainActivity]'s sync-health escalation ladder at the >=72h tier to decide whether the
     * outage window coincided with a tamper attempt (forces a real reset) or not (soft,
     * self-lifting restriction).
     */
    @Synchronized
    fun hasTamperEntrySince(context: Context, sinceMillis: Long): Boolean {
        return try {
            val file = logFile(context)
            if (!file.exists()) return false
            file.readLines().any { line ->
                try {
                    val obj = JSONObject(line)
                    obj.optString("tag") == TAMPER_TAG && obj.optLong("timestampMillis", 0L) >= sinceMillis
                } catch (e: Exception) {
                    false
                }
            }
        } catch (e: Exception) {
            false
        }
    }

    /** True if an error-level entry is waiting to be uploaded to the gist (see [GistSyncClient.patchDeviceLog]). */
    fun hasPendingUpload(context: Context): Boolean {
        return try {
            context.getSharedPreferences(META_PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_PENDING_UPLOAD, false)
        } catch (e: Exception) {
            false
        }
    }

    private fun setPendingUpload(context: Context, pending: Boolean) {
        try {
            context.getSharedPreferences(META_PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_PENDING_UPLOAD, pending).apply()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to set pending-upload flag", e)
        }
    }

    /**
     * Renders the current buffer as a plain JSON array (re-encoding the local JSONL storage) for
     * [GistSyncClient.patchDeviceLog] to PATCH into the gist -- a JSON array, not raw JSONL text,
     * so the desktop side can parse it the same way as every other `fetch_latest_*` gist file
     * instead of needing JSONL-specific handling just for this one.
     */
    @Synchronized
    fun toUploadPayload(context: Context): String {
        val array = JSONArray()
        try {
            val file = logFile(context)
            if (file.exists()) {
                file.readLines().forEach { line ->
                    try {
                        array.put(JSONObject(line))
                    } catch (e: Exception) {
                        // Skip unparseable lines rather than fail the whole upload.
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to build device log upload payload", e)
        }
        return array.toString()
    }

    /** Called by [GistSyncClient.patchDeviceLog] only after a confirmed successful PATCH -- clears
     *  the pending flag and starts a fresh rolling window (matches this feature's "always the
     *  latest incident, not accumulated history" design). */
    @Synchronized
    fun clearPendingUploadAndReset(context: Context) {
        try {
            logFile(context).writeText("")
            setPendingUpload(context, false)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to reset device log buffer after upload", e)
        }
    }
}

/**
 * Thin wrapper: logs via [android.util.Log] exactly as before AND appends a structured entry to
 * [DeviceLogBuffer]. Scoped, deliberately, to the specific call sites this feature needs (per the
 * design spec's stated non-goal of an exhaustive sweep): [GistSyncClient]'s failure branches,
 * [LockdownCalendarSync]'s and `RemoteWhitelistSync`'s fetch-failure branches,
 * [LockdownLauncherApplication]'s crash handler, and [LockdownAccessibilityService]'s 3
 * tamper-detection reactions (via [DeviceLogBuffer.TAMPER_TAG]). Every other `Log.e`/`Log.w` call
 * site in the app is intentionally untouched.
 */
object AppLog {
    fun e(context: Context, tag: String, message: String, throwable: Throwable? = null) {
        if (throwable != null) Log.e(tag, message, throwable) else Log.e(tag, message)
        DeviceLogBuffer.append(context, "ERROR", tag, message)
    }

    fun w(context: Context, tag: String, message: String, throwable: Throwable? = null) {
        if (throwable != null) Log.w(tag, message, throwable) else Log.w(tag, message)
        DeviceLogBuffer.append(context, "WARN", tag, message)
    }
}
