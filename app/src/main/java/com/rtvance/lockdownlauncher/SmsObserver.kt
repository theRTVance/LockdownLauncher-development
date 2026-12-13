package com.rtvance.lockdownlauncher

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stage 29 (2026-07-23): a [ContentObserver] that watches the SMS (`content://sms`) and MMS
 * (`content://mms`) providers for new messages, and hands newly-seen ones (as a JSON byte array)
 * to [onNewMessagesJson]. Mirrors [PhotoObserver]'s exact shape closely on purpose — same
 * dedicated-background-HandlerThread pattern (MMS part decoding, especially base64-encoding
 * image attachments, is real work that must not run on the UI thread), same
 * "this class knows nothing about GitHub/networking, only produces bytes via a callback"
 * decoupling, same "caller controls register()/unregister() lifecycle" contract.
 *
 * ## Why this needs real dedup, unlike [PhotoObserver]
 * [PhotoObserver] gets away with "most recently added row" because a missed/duplicate photo
 * sync is a minor, flagged, accepted gap. Re-sending the same text message repeatedly (or
 * missing one) is a worse failure mode for the feature's actual purpose. This class persists
 * the highest `_id` it has successfully processed for each of the SMS and MMS tables separately
 * (in plain — not secret — SharedPreferences) and only ever emits rows with a strictly higher
 * `_id`, advancing the stored marker only when the caller reports genuine success via the
 * `onResult` callback passed to [onNewMessagesJson] — see that property's KDoc for why this is
 * an explicit result callback rather than a plain return value.
 *
 * **Stage 29 bug, found by a Fable audit and fixed same-day (2026-07-23):** the first version of
 * this class advanced the marker as soon as [onNewMessagesJson] *returned*, not when the actual
 * sync succeeded. Since the wiring in `MainActivity` hands the bytes to a background executor
 * and returns immediately (`ExecutorService.execute()` returns once the task is *queued*, not
 * once it *finishes*), the marker was advancing before the network PATCH had even run — a
 * transient failure (offline, expired token, timeout) silently and permanently lost those
 * messages, since `latest_sms.json` is a delta overwrite, not an accumulating log. The `onResult`
 * callback below closes this gap: the marker only advances once the caller explicitly reports
 * `true`, however long that takes and however asynchronously it happens.
 *
 * [ContentObserver.onChange] is well known to fire more than once per logical change (and on
 * deletes/edits, not just genuine new-message-arrival) — the `_id`-based strictly-greater-than
 * check makes repeated/spurious firings naturally idempotent regardless of this callback timing.
 *
 * ## Permission handling — NOT this class's job
 * Requires `android.permission.READ_SMS`, granted or not — this class does not check/request it
 * itself, matching [PhotoObserver]'s own established pattern (permission handling is centralized
 * in whoever wires the observer up). Without it, the queries below simply return no rows or
 * throw `SecurityException` on `query()`, which is caught and treated as "nothing new," not a
 * crash.
 *
 * ## Fail-safe behavior
 * Never throws out of [onChange] — a malformed/unreadable message or MMS part is skipped, not
 * fatal, matching every other background-processing class in this codebase.
 */
class SmsObserver(
    private val context: Context,
    /**
     * Invoked with the JSON bytes of every newly-detected message. Takes an explicit `onResult`
     * callback (rather than a plain `Boolean` return value) because the caller's real sync work
     * is expected to happen asynchronously on its own executor/thread — `onResult` may be called
     * much later, from a different thread, once the actual network attempt finishes. Call it with
     * `true` only on genuine success; `false` (or never calling it at all, e.g. because the app
     * process died mid-sync) leaves the dedup marker where it was, so these same messages are
     * included again on the next `onChange()` instead of being silently dropped.
     */
    private val onNewMessagesJson: (ByteArray, onResult: (Boolean) -> Unit) -> Unit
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
     * Queries both providers for rows newer than the last-processed marker, builds a combined
     * JSON array, and — only if there's at least one new message — invokes [onNewMessagesJson],
     * advancing the markers only from inside its `onResult(true)` callback (see that property's
     * KDoc, and this class KDoc's "Stage 29 bug" note for why it's not advanced synchronously
     * here). Never throws; any failure is logged and treated as "nothing to do this time."
     */
    private fun handleChange() {
        try {
            val resolver = context.contentResolver
            val lastSmsId = MarkerStore.getLastSmsId(context)
            val lastMmsId = MarkerStore.getLastMmsId(context)

            val smsMessages = readNewSms(resolver, lastSmsId)
            val mmsMessages = readNewMms(resolver, lastMmsId)

            if (smsMessages.isEmpty() && mmsMessages.isEmpty()) return

            val combined = JSONArray()
            var highestSmsId = lastSmsId
            var highestMmsId = lastMmsId

            for ((id, json) in smsMessages) {
                combined.put(json)
                if (id > highestSmsId) highestSmsId = id
            }
            for ((id, json) in mmsMessages) {
                combined.put(json)
                if (id > highestMmsId) highestMmsId = id
            }

            val jsonBytes = combined.toString().toByteArray(Charsets.UTF_8)
            val newHighestSmsId = highestSmsId
            val newHighestMmsId = highestMmsId

            onNewMessagesJson(jsonBytes) { success ->
                if (success) {
                    try {
                        MarkerStore.setLastSmsId(context, newHighestSmsId)
                        MarkerStore.setLastMmsId(context, newHighestMmsId)
                    } catch (e: Exception) {
                        // Marker persistence itself failing must not throw back into the
                        // caller's completion thread — worst case these messages are simply
                        // re-included next onChange(), the same safe direction as a sync failure.
                        Log.w(TAG, "Failed to persist advanced SMS/MMS markers", e)
                    }
                }
                // false, or onResult never being called at all (e.g. the process died mid-sync):
                // markers stay put, these messages are naturally retried on the next onChange().
            }
        } catch (e: Exception) {
            Log.w(TAG, "Skipping SMS/MMS change event: failed to process", e)
        }
    }

    /**
     * Reads every `content://sms` row with `_id` strictly greater than [afterId], oldest first.
     * Never throws — callers are expected to catch and fail safe, but a missing READ_SMS
     * permission or a cursor error is caught internally too, returning an empty list rather than
     * propagating (this codebase's established "missing permission == silent inertness"
     * pattern, same as [PhotoObserver]).
     */
    private fun readNewSms(resolver: ContentResolver, afterId: Long): List<Pair<Long, JSONObject>> {
        val results = mutableListOf<Pair<Long, JSONObject>>()
        try {
            val projection = arrayOf("_id", "address", "body", "date", "type")
            resolver.query(
                SMS_URI,
                projection,
                "_id > ?",
                arrayOf(afterId.toString()),
                "_id ASC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex("_id")
                val addressIdx = cursor.getColumnIndex("address")
                val bodyIdx = cursor.getColumnIndex("body")
                val dateIdx = cursor.getColumnIndex("date")
                val typeIdx = cursor.getColumnIndex("type")
                if (idIdx < 0) return results

                while (cursor.moveToNext()) {
                    try {
                        val id = cursor.getLong(idIdx)
                        val json = JSONObject().apply {
                            put("kind", "sms")
                            put("address", if (addressIdx >= 0) cursor.getString(addressIdx).orEmpty() else "")
                            put("body", if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty() else "")
                            put("timestamp", if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L)
                            // SMS `type` column: 1 = inbox (received), 2 = sent. Anything else
                            // (drafts/outbox/etc.) is reported as-is rather than guessed.
                            val typeValue = if (typeIdx >= 0) cursor.getInt(typeIdx) else -1
                            put("direction", if (typeValue == 1) "received" else if (typeValue == 2) "sent" else "unknown")
                        }
                        results.add(id to json)
                    } catch (e: Exception) {
                        Log.w(TAG, "Skipping unreadable SMS row", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query SMS provider (missing READ_SMS permission?)", e)
        }
        return results
    }

    /**
     * Reads every `content://mms` row with `_id` strictly greater than [afterId], oldest first,
     * including each message's parts (text and — most importantly for parental monitoring —
     * image attachments, base64-encoded). Same never-throws contract as [readNewSms].
     */
    private fun readNewMms(resolver: ContentResolver, afterId: Long): List<Pair<Long, JSONObject>> {
        val results = mutableListOf<Pair<Long, JSONObject>>()
        try {
            val projection = arrayOf("_id", "date", "msg_box")
            resolver.query(
                MMS_URI,
                projection,
                "_id > ?",
                arrayOf(afterId.toString()),
                "_id ASC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex("_id")
                val dateIdx = cursor.getColumnIndex("date")
                val boxIdx = cursor.getColumnIndex("msg_box")
                if (idIdx < 0) return results

                while (cursor.moveToNext()) {
                    try {
                        val id = cursor.getLong(idIdx)
                        val json = JSONObject().apply {
                            put("kind", "mms")
                            // MMS `date` is in SECONDS since epoch (unlike SMS's milliseconds) —
                            // normalized to milliseconds here so both kinds share one unit.
                            put("timestamp", (if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L) * 1000L)
                            // msg_box: 1 = inbox (received), 2 = sent (mirrors SMS `type`'s values).
                            val boxValue = if (boxIdx >= 0) cursor.getInt(boxIdx) else -1
                            put("direction", if (boxValue == 1) "received" else if (boxValue == 2) "sent" else "unknown")
                            put("address", readMmsAddress(resolver, id))
                            put("parts", readMmsParts(resolver, id))
                        }
                        results.add(id to json)
                    } catch (e: Exception) {
                        Log.w(TAG, "Skipping unreadable MMS row", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query MMS provider (missing READ_SMS permission?)", e)
        }
        return results
    }

    /**
     * Best-effort sender/recipient address for an MMS message via its `addr` sub-table
     * (`content://mms/{id}/addr`). Address `type` 137 conventionally means "from" in this table;
     * anything else is treated as a "to" address. Returns the first address found, or an empty
     * string if none can be read — never throws.
     */
    private fun readMmsAddress(resolver: ContentResolver, mmsId: Long): String {
        return try {
            val addrUri = Uri.parse("content://mms/$mmsId/addr")
            resolver.query(addrUri, arrayOf("address", "type"), null, null, null)?.use { cursor ->
                val addressIdx = cursor.getColumnIndex("address")
                if (addressIdx < 0) return ""
                if (cursor.moveToFirst()) {
                    return cursor.getString(addressIdx).orEmpty()
                }
                ""
            } ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * Reads every part of an MMS message via `content://mms/{id}/part`. Text-type parts are
     * included as plain text; image-type parts are base64-encoded — this is the actual mechanism
     * by which received/sent picture messages become visible for monitoring, since plain
     * `READ_SMS`/the legacy SMS table alone never carries MMS attachments. Any part that can't
     * be read (missing data, decode failure) is skipped, not fatal.
     */
    /**
     * Decodes an MMS image part directly into a bounded-size [Bitmap] (never materializing a
     * full-resolution decode, regardless of the MMS sender's original size) and re-encodes it to
     * AVIF via [encodeToAvifTargetingSize] — calling the same shared function [PhotoObserver]
     * already uses, not a separate reimplementation. Fixes the real root cause of the
     * 2026-10-16 OOM regression: [readMmsParts] used to push the MMS attachment's raw,
     * full-resolution bytes straight to Base64 with no compression at all (unlike every other
     * image this app captures), which could be several MB for a single picture message.
     *
     * Two-pass decode: first pass reads bounds only ([BitmapFactory.Options.inJustDecodeBounds])
     * to compute [inSampleSize], second pass decodes already-downsampled via that
     * [BitmapFactory.Options.inSampleSize] — the decoded [Bitmap] itself never exceeds roughly
     * [MAX_DECODED_DIMENSION] in either dimension, so peak memory is bounded independent of how
     * large the untrusted sender-supplied source image is.
     */
    private fun decodeAndCompressMmsImage(resolver: ContentResolver, partContentUri: Uri): ByteArray? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(partContentUri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            while (bounds.outWidth / sampleSize > MAX_DECODED_DIMENSION ||
                bounds.outHeight / sampleSize > MAX_DECODED_DIMENSION
            ) {
                sampleSize *= 2
            }

            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val bitmap = resolver.openInputStream(partContentUri)
                ?.use { BitmapFactory.decodeStream(it, null, decodeOptions) }
                ?: return null

            val avifBytes = encodeToAvifTargetingSize(bitmap)
            bitmap.recycle()
            avifBytes
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to downscale/encode MMS image part", e)
            null
        }
    }

    private fun readMmsParts(resolver: ContentResolver, mmsId: Long): JSONArray {
        val parts = JSONArray()
        try {
            val partUri = Uri.parse("content://mms/$mmsId/part")
            resolver.query(partUri, arrayOf("_id", "ct", "text"), null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex("_id")
                val ctIdx = cursor.getColumnIndex("ct")
                val textIdx = cursor.getColumnIndex("text")
                if (idIdx < 0 || ctIdx < 0) return parts

                while (cursor.moveToNext()) {
                    try {
                        val partId = cursor.getLong(idIdx)
                        val contentType = cursor.getString(ctIdx).orEmpty()

                        when {
                            contentType.startsWith("text/") -> {
                                val text = if (textIdx >= 0) cursor.getString(textIdx) else null
                                if (!text.isNullOrBlank()) {
                                    parts.put(JSONObject().apply {
                                        put("type", "text")
                                        put("content", text)
                                    })
                                }
                            }
                            contentType.startsWith("image/") -> {
                                val partContentUri = Uri.parse("content://mms/part/$partId")
                                val avifBytes = decodeAndCompressMmsImage(resolver, partContentUri)
                                if (avifBytes != null && avifBytes.isNotEmpty()) {
                                    parts.put(JSONObject().apply {
                                        put("type", "image")
                                        put("contentType", "image/avif")
                                        put("base64", Base64.encodeToString(avifBytes, Base64.NO_WRAP))
                                    })
                                }
                            }
                            // Other content types (e.g. smil layout parts, vcards) are
                            // deliberately not captured — not relevant to parental monitoring's
                            // actual purpose, and every unhandled type is simply skipped rather
                            // than guessed at.
                        }
                    } catch (e: Throwable) {
                        // Real regression fixed 2026-10-16 (user report: "emergency mode" /
                        // 5-crash failsafe tripping on every device). This was `catch
                        // (e: Exception)`, which does NOT catch OutOfMemoryError -- Error is not
                        // a subclass of Exception in the JVM hierarchy. A large enough MMS image
                        // attachment (readBytes() + Base64.encodeToString() both allocate a
                        // full-size buffer) threw OOM here, which escaped uncaught, crashed this
                        // dedicated SmsObserverThread, and counted toward CrashCounterStore's
                        // 5-crash threshold -- reproducible on every device since any MMS with a
                        // large enough picture triggers it, not something device-specific. This
                        // class's own KDoc already promised "any part that can't be read... is
                        // skipped, not fatal" -- catching Throwable (not just Exception) is what
                        // actually keeps that promise for OOM, not just ordinary exceptions.
                        Log.w(TAG, "Skipping unreadable MMS part", e)
                    }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to read MMS parts for message $mmsId", e)
        }
        return parts
    }

    /**
     * Starts observing both `content://sms` and `content://mms` (including descendant Uris —
     * individual message rows) via this single observer instance. Does not check/request
     * READ_SMS itself — see the class KDoc's "Permission handling" section.
     */
    fun register() {
        context.contentResolver.registerContentObserver(SMS_URI, true, this)
        context.contentResolver.registerContentObserver(MMS_URI, true, this)
    }

    /** Stops observing both providers. Safe to call even if [register] was never called. */
    fun unregister() {
        context.contentResolver.unregisterContentObserver(this)
    }

    /**
     * Persists the highest successfully-processed `_id` for each provider, so [handleChange]
     * only ever emits genuinely new rows across repeated/spurious `onChange()` firings and
     * across process restarts. Plain (not encrypted) SharedPreferences — these are not secret
     * values, just bookmarks, matching [BackgroundStore]'s reasoning for the same choice.
     */
    private object MarkerStore {
        private const val PREFS_NAME = "sms_observer_prefs"
        private const val KEY_LAST_SMS_ID = "last_sms_id"
        private const val KEY_LAST_MMS_ID = "last_mms_id"

        fun getLastSmsId(context: Context): Long =
            prefs(context).getLong(KEY_LAST_SMS_ID, 0L)

        fun setLastSmsId(context: Context, id: Long) {
            prefs(context).edit().putLong(KEY_LAST_SMS_ID, id).apply()
        }

        fun getLastMmsId(context: Context): Long =
            prefs(context).getLong(KEY_LAST_MMS_ID, 0L)

        fun setLastMmsId(context: Context, id: Long) {
            prefs(context).edit().putLong(KEY_LAST_MMS_ID, id).apply()
        }

        private fun prefs(context: Context) =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    companion object {
        private const val TAG = "SmsObserver"

        /** Max width/height an MMS image part's decoded [android.graphics.Bitmap] is allowed to
         *  reach before [decodeAndCompressMmsImage] re-encodes it — bounds peak decode memory
         *  independent of the sender-supplied source size. */
        private const val MAX_DECODED_DIMENSION = 1024

        private val SMS_URI: Uri = Uri.parse("content://sms")
        private val MMS_URI: Uri = Uri.parse("content://mms")

        // A dedicated background thread, separate from PhotoObserver's own — MMS image-part
        // decoding/base64-encoding is real work that must not run on the UI thread, and keeping
        // this independent of PhotoObserver's thread means a burst of photo activity can't delay
        // message processing or vice versa. Lazily started on first use, shared across any
        // SmsObserver instances (there's normally only one).
        private val handlerThread by lazy {
            HandlerThread("SmsObserverThread").also { it.start() }
        }

        private fun backgroundHandler(): Handler = Handler(handlerThread.looper)
    }
}
