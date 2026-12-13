package com.rtvance.lockdownlauncher

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.provider.CallLog
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stage 34 (2026-07-23): a [ContentObserver] that watches `content://call_log/calls` for new
 * calls and hands newly-seen ones (as a JSON byte array) to [onNewCallsJson]. Mirrors
 * [SmsObserver]'s exact shape closely on purpose — same dedicated-background-HandlerThread
 * pattern, same `_id`-based dedup with marker-advance-only-on-confirmed-sync-success (see that
 * class's KDoc "Stage 29 bug" section for why this specific pattern exists — the same real bug
 * it fixed applies equally here), same "this class knows nothing about GitHub/networking, only
 * produces bytes via a callback" decoupling, same "caller controls register()/unregister()
 * lifecycle" contract.
 *
 * ## Scope: new calls going forward only, not a full history dump
 * On first registration, this does NOT walk the device's entire pre-existing call history — it
 * only starts tracking from whatever the highest existing `_id` is at registration time, and
 * reports calls strictly newer than that from then on. Matches every other observer in this
 * codebase ([SmsObserver], [PhotoObserver]) — confirmed as the intended scope directly with the
 * user before building this ("new calls going forward... matches every other observer built this
 * session").
 *
 * ## Contact name resolution — deliberately minimal, NOT a contacts export
 * Privacy requirement: contacts are never read, only who was called and messaged. This class
 * reads ONLY [CallLog.Calls.CACHED_NAME] — a name the system itself already resolved and stored
 * in the call log entry at call time (from whatever the device's default Phone/Dialer app looked
 * up when the call happened) — via the same `READ_CALL_LOG` permission this whole class already
 * needs, nothing more. It deliberately does NOT request `READ_CONTACTS` or query
 * `ContactsContract` directly — that would mean this app can look up ANY contact by number, a
 * meaningfully bigger privacy footprint than "what name was already attached to this call." If
 * `CACHED_NAME` is null (a contact wasn't resolved at call time, or the caller isn't a saved
 * contact), the raw number is reported with no name — never a live contacts query as a fallback.
 *
 * ## Permission handling — NOT this class's job
 * Requires `android.permission.READ_CALL_LOG`, granted or not — this class does not check/
 * request it itself, matching every other observer's established pattern (permission handling is
 * centralized in whoever wires the observer up). Without it, the query below simply returns no
 * rows or throws `SecurityException`, which is caught and treated as "nothing new," not a crash.
 *
 * ## Fail-safe behavior
 * Never throws out of [onChange] — a malformed/unreadable row is skipped, not fatal, matching
 * every other background-processing class in this codebase.
 */
class CallLogObserver(
    private val context: Context,
    /**
     * Invoked with the JSON bytes of every newly-detected call. Takes an explicit `onResult`
     * callback (not a plain return value) for the same reason [SmsObserver.onNewMessagesJson]
     * does — see that property's KDoc.
     */
    private val onNewCallsJson: (ByteArray, onResult: (Boolean) -> Unit) -> Unit
) : ContentObserver(backgroundHandler()) {

    override fun onChange(selfChange: Boolean) {
        handleChange()
    }

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        handleChange()
    }

    override fun onChange(selfChange: Boolean, uris: Collection<Uri>, flags: Int) {
        handleChange()
    }

    /**
     * Queries for call-log rows newer than the last-processed marker, builds a JSON array, and
     * — only if there's at least one new call — invokes [onNewCallsJson], advancing the marker
     * only from inside its `onResult(true)` callback (see [SmsObserver]'s KDoc for why not
     * synchronously here). Never throws.
     */
    private fun handleChange() {
        try {
            val resolver = context.contentResolver
            val lastId = MarkerStore.getLastCallId(context)

            val newCalls = readNewCalls(resolver, lastId)
            if (newCalls.isEmpty()) return

            val combined = JSONArray()
            var highestId = lastId
            for ((id, json) in newCalls) {
                combined.put(json)
                if (id > highestId) highestId = id
            }

            val jsonBytes = combined.toString().toByteArray(Charsets.UTF_8)
            val newHighestId = highestId

            onNewCallsJson(jsonBytes) { success ->
                if (success) {
                    try {
                        MarkerStore.setLastCallId(context, newHighestId)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to persist advanced call-log marker", e)
                    }
                }
                // false, or onResult never called: marker stays put, naturally retried next onChange().
            }
        } catch (e: Exception) {
            Log.w(TAG, "Skipping call log change event: failed to process", e)
        }
    }

    /**
     * Reads every `content://call_log/calls` row with `_id` strictly greater than [afterId],
     * oldest first. Never throws — a missing READ_CALL_LOG permission or a cursor error is
     * caught internally, returning an empty list rather than propagating (this codebase's
     * established "missing permission == silent inertness" pattern).
     */
    private fun readNewCalls(resolver: ContentResolver, afterId: Long): List<Pair<Long, JSONObject>> {
        val results = mutableListOf<Pair<Long, JSONObject>>()
        try {
            val projection = arrayOf(
                CallLog.Calls._ID,
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION,
                CallLog.Calls.TYPE
            )
            resolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                "${CallLog.Calls._ID} > ?",
                arrayOf(afterId.toString()),
                "${CallLog.Calls._ID} ASC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(CallLog.Calls._ID)
                val numberIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER)
                val nameIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE)
                val durationIdx = cursor.getColumnIndex(CallLog.Calls.DURATION)
                val typeIdx = cursor.getColumnIndex(CallLog.Calls.TYPE)
                if (idIdx < 0) return results

                while (cursor.moveToNext()) {
                    try {
                        val id = cursor.getLong(idIdx)
                        val json = JSONObject().apply {
                            put("number", if (numberIdx >= 0) cursor.getString(numberIdx).orEmpty() else "")
                            // Null (no cached name) is reported as JSON null, not an empty string
                            // or omitted key — the Dashboard needs to distinguish "no name known"
                            // from "name is the empty string," and JSONObject.put(key, null-ish)
                            // via NULL sentinel makes that explicit rather than ambiguous.
                            val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                            put("contactName", name ?: JSONObject.NULL)
                            put("timestamp", if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L)
                            put("durationSeconds", if (durationIdx >= 0) cursor.getLong(durationIdx) else 0L)
                            val typeValue = if (typeIdx >= 0) cursor.getInt(typeIdx) else -1
                            put("direction", callTypeToDirection(typeValue))
                        }
                        results.add(id to json)
                    } catch (e: Exception) {
                        Log.w(TAG, "Skipping unreadable call log row", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query call log (missing READ_CALL_LOG permission?)", e)
        }
        return results
    }

    /** Maps [CallLog.Calls.TYPE]'s int constants to a readable string; unrecognized/future type
     *  values (e.g. a new OEM-added type) fall back to "unknown" rather than guessing. */
    private fun callTypeToDirection(type: Int): String = when (type) {
        CallLog.Calls.INCOMING_TYPE -> "incoming"
        CallLog.Calls.OUTGOING_TYPE -> "outgoing"
        CallLog.Calls.MISSED_TYPE -> "missed"
        CallLog.Calls.VOICEMAIL_TYPE -> "voicemail"
        CallLog.Calls.REJECTED_TYPE -> "rejected"
        CallLog.Calls.BLOCKED_TYPE -> "blocked"
        else -> "unknown"
    }

    /** Starts observing `content://call_log/calls` (including descendant Uris — individual call
     *  rows). Does not check/request READ_CALL_LOG itself — see the class KDoc. */
    fun register() {
        context.contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, this)
    }

    /** Stops observing. Safe to call even if [register] was never called. */
    fun unregister() {
        context.contentResolver.unregisterContentObserver(this)
    }

    /**
     * Persists the highest successfully-processed call-log `_id`, mirroring
     * [SmsObserver]'s own `MarkerStore`. Plain (not encrypted) SharedPreferences — not secret
     * data, just a bookmark.
     */
    private object MarkerStore {
        private const val PREFS_NAME = "call_log_observer_prefs"
        private const val KEY_LAST_CALL_ID = "last_call_id"

        fun getLastCallId(context: Context): Long =
            prefs(context).getLong(KEY_LAST_CALL_ID, initialMarker(context))

        fun setLastCallId(context: Context, id: Long) {
            prefs(context).edit().putLong(KEY_LAST_CALL_ID, id).apply()
        }

        /**
         * On first-ever read (no marker stored yet), seeds the marker to the CURRENT highest
         * `_id` in the call log rather than 0 — matching this class's documented "new calls
         * going forward only" scope. Without this, a device with years of existing call history
         * would report its ENTIRE history as "new" the first time this observer's onChange()
         * fires, which is explicitly not the intended scope. Best-effort: if the query fails for
         * any reason, falls back to 0 (meaning the next real change would report all history —
         * an acceptable, rare, fail-safe-toward-more-data edge case, not a crash risk).
         */
        private fun initialMarker(context: Context): Long {
            return try {
                var highest = 0L
                context.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls._ID),
                    null,
                    null,
                    "${CallLog.Calls._ID} DESC LIMIT 1"
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idIdx = cursor.getColumnIndex(CallLog.Calls._ID)
                        if (idIdx >= 0) highest = cursor.getLong(idIdx)
                    }
                }
                highest
            } catch (e: Exception) {
                0L
            }
        }

        private fun prefs(context: Context) =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    companion object {
        private const val TAG = "CallLogObserver"

        // Dedicated background thread, separate from PhotoObserver's/SmsObserver's own — same
        // "independent work shouldn't delay unrelated work" reasoning as SmsObserver's KDoc.
        private val handlerThread by lazy {
            HandlerThread("CallLogObserverThread").also { it.start() }
        }

        private fun backgroundHandler(): Handler = Handler(handlerThread.looper)
    }
}
