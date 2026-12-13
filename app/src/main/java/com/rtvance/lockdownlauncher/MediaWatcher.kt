package com.rtvance.lockdownlauncher

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Phase 5 (2026-07-24): a [ContentObserver] that watches BOTH
 * [MediaStore.Images.Media.EXTERNAL_CONTENT_URI] and [MediaStore.Video.Media.EXTERNAL_CONTENT_URI]
 * broadly — for ANY app that creates an image/video, not just the Camera button
 * ([SystemCamera.kt]) or MMS/notification-derived images ([SmsObserver]/
 * [MessageNotificationListenerService]) — and hands newly-seen items (as a JSON byte array,
 * each entry carrying the item's own AVIF-encoded preview bytes) to [onNewMediaJson].
 *
 * ## Relationship to [PhotoObserver] — sibling, not a replacement
 * [PhotoObserver] stays exactly as-is: it drives the Gist's single-snapshot `latest_photo.avif`
 * dashboard tile and the repo's `temp_photos/` full-history staging folder, both unchanged. This
 * class is a genuinely new, additive capability — real per-item dedup (mirroring [SmsObserver]'s
 * `_id`-marker pattern, not [PhotoObserver]'s looser "most recent + debounce" approach, since
 * under-syncing matters more here), the item's real originating app via
 * [MediaStore.MediaColumns.OWNER_PACKAGE_NAME], and video support (which [PhotoObserver] has
 * never had). Feeds a new, separate Gist file ([GistSyncClient.patchLatestMedia]) — kept distinct
 * from `latest_photo.avif`/`temp_photos/` for the same reason [SmsObserver] and
 * [MessageNotificationListenerService] write to separate files despite both being "message data":
 * two independent writers sharing one gist file is exactly the concurrent-PATCH 409 race already
 * found and fixed for the photo pipeline (see [PhotoObserver]'s KDoc).
 *
 * ## Video handling — a real extracted frame, not the file, not the OS thumbnail
 * Per explicit design decision: the actual video FILE is never synced by this class (a fast-follow
 * feature, gated to Wi-Fi-only, is a separate future task — nothing here uploads video bytes).
 * What IS synced is a single real decoded frame, extracted directly from the video via
 * [MediaMetadataRetriever.getFrameAtTime] at roughly 10% into its duration — deliberately NOT the
 * OS/app-provided thumbnail (`MediaStore.Video.Thumbnails`), which the user explicitly distrusts
 * as potentially misleading/stale. That frame then goes through the exact same downscale+AVIF
 * pipeline (`Bitmap.createScaledBitmap` to [DOWNSCALE_FACTOR] + [encodeToAvifTargetingSize]) as a
 * real photo, so both kinds of entries are visually equivalent previews to whatever reads them
 * back.
 *
 * ## Dedup — real markers, not a debounce (unlike [PhotoObserver])
 * Two separate `_id` markers (one per MediaStore table, since each has its own independent
 * auto-increment sequence) persisted the same way [SmsObserver] persists its SMS/MMS markers —
 * only advanced from inside [onNewMediaJson]'s `onResult(true)` callback, so a transient sync
 * failure re-includes these items next time instead of silently losing them. On first-ever
 * registration, each marker seeds to the CURRENT highest `_id` in that table (mirrors
 * [CallLogObserver]'s `initialMarker()`) — a device with years of existing photos/videos does not
 * get its entire camera roll reported as "new" the first time this observer fires; only genuinely
 * new items going forward are ever included, matching every other observer built this session.
 *
 * ## Permission handling — NOT this class's job
 * Requires `READ_MEDIA_IMAGES`/`READ_MEDIA_VIDEO` (API 33+) or `READ_EXTERNAL_STORAGE` (API
 * 31-32), granted or not — this class does not check/request them itself, matching every other
 * observer's established pattern. Without the relevant permission, the queries below simply
 * return no rows (or throw `SecurityException`, caught and treated as "nothing new") — silent
 * inertness, not a crash.
 *
 * ## Fail-safe behavior
 * Never throws out of [onChange] — a malformed/inaccessible row, an undecodable image, or a video
 * whose frame can't be extracted is skipped (that one item only), not fatal, matching every other
 * background-processing class in this codebase.
 */
class MediaWatcher(
    private val context: Context,
    /**
     * Invoked with the JSON bytes of every newly-detected image/video. Same explicit `onResult`
     * contract as [SmsObserver.onNewMessagesJson] — see that property's KDoc for why a callback
     * rather than a plain return value is required here (the real sync happens asynchronously on
     * the caller's own executor).
     */
    private val onNewMediaJson: (ByteArray, onResult: (Boolean) -> Unit) -> Unit
) : ContentObserver(backgroundHandler()) {

    /** Same downscale factor as [PhotoObserver], for the same reason: keeps AVIF-encoded preview
     *  bytes small enough for a JSON-embedded base64 payload. */
    private val DOWNSCALE_FACTOR = 0.25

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
     * Queries both MediaStore tables for rows newer than their respective markers, encodes each
     * into a JSON entry (with its AVIF preview), and — only if there's at least one new item —
     * invokes [onNewMediaJson], advancing both markers only from inside its `onResult(true)`
     * callback. Never throws.
     */
    private fun handleChange() {
        try {
            val resolver = context.contentResolver
            val lastImageId = MarkerStore.getLastImageId(context)
            val lastVideoId = MarkerStore.getLastVideoId(context)

            val newImages = readNewImages(resolver, lastImageId)
            val newVideos = readNewVideos(resolver, lastVideoId)

            if (newImages.isEmpty() && newVideos.isEmpty()) return

            val combined = JSONArray()
            var highestImageId = lastImageId
            var highestVideoId = lastVideoId

            for ((id, json) in newImages) {
                combined.put(json)
                if (id > highestImageId) highestImageId = id
            }
            for ((id, json) in newVideos) {
                combined.put(json)
                if (id > highestVideoId) highestVideoId = id
            }

            val jsonBytes = combined.toString().toByteArray(Charsets.UTF_8)
            val newHighestImageId = highestImageId
            val newHighestVideoId = highestVideoId

            onNewMediaJson(jsonBytes) { success ->
                if (success) {
                    try {
                        MarkerStore.setLastImageId(context, newHighestImageId)
                        MarkerStore.setLastVideoId(context, newHighestVideoId)
                    } catch (e: Throwable) {
                        Log.w(TAG, "Failed to persist advanced media markers", e)
                    }
                }
                // false, or onResult never called: markers stay put, naturally retried next onChange().
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Skipping media change event: failed to process", e)
        }
    }

    /**
     * Reads every image row with `_id` strictly greater than [afterId], oldest first, encoding
     * each into a downscaled-AVIF JSON entry. Any single row that fails to read/decode/encode is
     * skipped (logged, not fatal) rather than aborting the whole batch.
     */
    private fun readNewImages(resolver: ContentResolver, afterId: Long): List<Pair<Long, JSONObject>> {
        val results = mutableListOf<Pair<Long, JSONObject>>()
        try {
            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.OWNER_PACKAGE_NAME
            )
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Images.Media._ID} > ?",
                arrayOf(afterId.toString()),
                "${MediaStore.Images.Media._ID} ASC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                val dateIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_ADDED)
                val ownerIdx = cursor.getColumnIndex(MediaStore.Images.Media.OWNER_PACKAGE_NAME)
                if (idIdx < 0) return results

                while (cursor.moveToNext()) {
                    try {
                        val id = cursor.getLong(idIdx)
                        val uri = Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
                        val avifBytes = encodeImagePreview(uri) ?: continue

                        val json = JSONObject().apply {
                            put("kind", "image")
                            put("id", id) // Stage 37: names the repo staging file (see RepoPhotoArchiveClient.stagingFilename)
                            put("packageName", if (ownerIdx >= 0) cursor.getString(ownerIdx).orEmpty() else "")
                            // DATE_ADDED is in SECONDS since epoch (like CallLog's DATE, unlike
                            // SMS's milliseconds) — normalized to milliseconds here.
                            put("timestamp", (if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L) * 1000L)
                            put("avifBase64", Base64.encodeToString(avifBytes, Base64.NO_WRAP))
                        }
                        results.add(id to json)
                    } catch (e: Throwable) {
                        Log.w(TAG, "Skipping unreadable/unencodable image row", e)
                    }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to query images (missing media read permission?)", e)
        }
        return results
    }

    /**
     * Reads every video row with `_id` strictly greater than [afterId], oldest first, extracting
     * a real decoded frame (~10% into the video, see class KDoc "Video handling") and encoding it
     * the same downscaled-AVIF way as an image entry. Any single row that fails is skipped.
     */
    private fun readNewVideos(resolver: ContentResolver, afterId: Long): List<Pair<Long, JSONObject>> {
        val results = mutableListOf<Pair<Long, JSONObject>>()
        try {
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DATE_ADDED,
                MediaStore.Video.Media.OWNER_PACKAGE_NAME
            )
            resolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Video.Media._ID} > ?",
                arrayOf(afterId.toString()),
                "${MediaStore.Video.Media._ID} ASC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                val dateIdx = cursor.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
                val ownerIdx = cursor.getColumnIndex(MediaStore.Video.Media.OWNER_PACKAGE_NAME)
                if (idIdx < 0) return results

                while (cursor.moveToNext()) {
                    try {
                        val id = cursor.getLong(idIdx)
                        val uri = Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id.toString())
                        val avifBytes = encodeVideoFramePreview(uri) ?: continue

                        val json = JSONObject().apply {
                            put("kind", "video")
                            put("id", id) // Stage 37: names the repo staging file (see RepoPhotoArchiveClient.stagingFilename)
                            put("packageName", if (ownerIdx >= 0) cursor.getString(ownerIdx).orEmpty() else "")
                            put("timestamp", (if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L) * 1000L)
                            put("avifBase64", Base64.encodeToString(avifBytes, Base64.NO_WRAP))
                        }
                        results.add(id to json)
                    } catch (e: Throwable) {
                        Log.w(TAG, "Skipping unreadable/unencodable video row", e)
                    }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to query videos (missing media read permission?)", e)
        }
        return results
    }

    /**
     * Decodes, downscales to [DOWNSCALE_FACTOR], and AVIF-encodes the image at [uri]. Returns
     * null (never throws) if the stream can't be opened or the bytes don't decode as an image.
     *
     * **Fixed 2026-10-16** (same root cause as [SmsObserver.decodeAndCompressMmsImage] — see that
     * function's KDoc): this used to call `BitmapFactory.decodeStream(stream)` with no bounds at
     * all, fully decoding the image at its ORIGINAL resolution before downscaling — unlike
     * [SmsObserver] (sender-controlled MMS images), this watches every MediaStore insert from any
     * app, so an arbitrarily large source image (a scanned document, a downloaded wallpaper, etc.)
     * carried the same unbounded-peak-memory risk. Now a two-pass bounded decode -- a bounds-only
     * pass computes an `inSampleSize` that gets the decode within 2x of the eventual
     * [DOWNSCALE_FACTOR] target in each dimension (mirrors [PhotoObserver.decodeBitmap]'s fix
     * exactly, same final-output-preserving reasoning), then the existing `createScaledBitmap`
     * call below does the exact final scale from there.
     */
    private fun encodeImagePreview(uri: Uri): ByteArray? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val targetWidth = (bounds.outWidth * DOWNSCALE_FACTOR).toInt().coerceAtLeast(1)
        val targetHeight = (bounds.outHeight * DOWNSCALE_FACTOR).toInt().coerceAtLeast(1)

        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= targetWidth &&
            bounds.outHeight / (sampleSize * 2) >= targetHeight
        ) {
            sampleSize *= 2
        }

        val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bitmap = resolver.openInputStream(uri)
            ?.use { BitmapFactory.decodeStream(it, null, decodeOptions) }
            ?: return null

        val scaled = Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * DOWNSCALE_FACTOR).toInt().coerceAtLeast(1),
            (bitmap.height * DOWNSCALE_FACTOR).toInt().coerceAtLeast(1),
            true
        )
        bitmap.recycle()
        val avifBytes = encodeToAvifTargetingSize(scaled)
        scaled.recycle()
        return avifBytes
    }

    /**
     * Extracts a real decoded frame from the video at [uri] (~10% into its duration; falls back
     * to whatever [MediaMetadataRetriever.getFrameAtTime] returns for time 0 if duration can't be
     * read), then downscales+AVIF-encodes it identically to [encodeImagePreview]. Returns null
     * (never throws) if the retriever can't extract any frame at all (corrupt/unsupported video).
     *
     * **Fixed 2026-10-16** (user-flagged: "we are still going to have issues with video" — same
     * class of risk as [encodeImagePreview]'s fix, but [BitmapFactory.Options.inSampleSize] has
     * no equivalent on [MediaMetadataRetriever]). Uses
     * [MediaMetadataRetriever.getScaledFrameAtTime] (API 27+, always available — minSdk is 31)
     * when the video's own dimension metadata is readable, requesting the frame already
     * downscaled toward [DOWNSCALE_FACTOR] instead of ever fully decoding a native 4K/8K frame
     * (which [createScaledBitmap] below would otherwise have to decode first, exactly the
     * unbounded-peak-memory pattern [SmsObserver]/[encodeImagePreview] hit). Falls back to the
     * original full-frame [MediaMetadataRetriever.getFrameAtTime] if dimension metadata is
     * missing or the scaled call itself returns null — `createScaledBitmap` below still runs
     * unconditionally afterward for an exact final size either way.
     */
    private fun encodeVideoFramePreview(uri: Uri): ByteArray? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val frameTimeUs = (durationMs * 1000L * 10L) / 100L // ~10% into the video, in microseconds

            val videoWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val videoHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()

            val frame = (if (videoWidth != null && videoWidth > 0 && videoHeight != null && videoHeight > 0) {
                val targetWidth = (videoWidth * DOWNSCALE_FACTOR).toInt().coerceAtLeast(1)
                val targetHeight = (videoHeight * DOWNSCALE_FACTOR).toInt().coerceAtLeast(1)
                retriever.getScaledFrameAtTime(
                    frameTimeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    targetWidth,
                    targetHeight
                )
            } else {
                null
            })
                ?: retriever.getFrameAtTime(frameTimeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime()
                ?: return null

            val scaled = Bitmap.createScaledBitmap(
                frame,
                (frame.width * DOWNSCALE_FACTOR).toInt().coerceAtLeast(1),
                (frame.height * DOWNSCALE_FACTOR).toInt().coerceAtLeast(1),
                true
            )
            frame.recycle()
            val avifBytes = encodeToAvifTargetingSize(scaled)
            scaled.recycle()
            avifBytes
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to extract/encode video frame for $uri", e)
            null
        } finally {
            try {
                retriever.release()
            } catch (e: Throwable) {
                // release() itself failing must never propagate — this is cleanup, not core logic.
            }
        }
    }

    /**
     * Starts observing both [MediaStore.Images.Media.EXTERNAL_CONTENT_URI] and
     * [MediaStore.Video.Media.EXTERNAL_CONTENT_URI] (including descendant Uris) via this single
     * observer instance. Does not check/request any permission — see the class KDoc.
     */
    fun register() {
        context.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, this)
        context.contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, this)
    }

    /** Stops observing both tables. Safe to call even if [register] was never called. */
    fun unregister() {
        context.contentResolver.unregisterContentObserver(this)
    }

    /**
     * Persists the highest successfully-processed `_id` per MediaStore table, mirroring
     * [SmsObserver]'s two-marker `MarkerStore` (separate tables, separate `_id` sequences). Plain
     * (not encrypted) SharedPreferences — not secret data, just bookmarks.
     */
    private object MarkerStore {
        private const val PREFS_NAME = "media_watcher_prefs"
        private const val KEY_LAST_IMAGE_ID = "last_image_id"
        private const val KEY_LAST_VIDEO_ID = "last_video_id"

        fun getLastImageId(context: Context): Long =
            prefs(context).getLong(KEY_LAST_IMAGE_ID, initialImageMarker(context))

        fun setLastImageId(context: Context, id: Long) {
            prefs(context).edit().putLong(KEY_LAST_IMAGE_ID, id).apply()
        }

        fun getLastVideoId(context: Context): Long =
            prefs(context).getLong(KEY_LAST_VIDEO_ID, initialVideoMarker(context))

        fun setLastVideoId(context: Context, id: Long) {
            prefs(context).edit().putLong(KEY_LAST_VIDEO_ID, id).apply()
        }

        /** Mirrors [CallLogObserver]'s `initialMarker()` — seeds to the CURRENT highest `_id` on
         *  first-ever read so a device's entire existing photo library isn't reported as new. */
        private fun initialImageMarker(context: Context): Long =
            highestId(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Images.Media._ID)

        private fun initialVideoMarker(context: Context): Long =
            highestId(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media._ID)

        /**
         * **Fixed 2026-10-16, real confirmed bug** (same as [PhotoObserver.latestPhotoUri] --
         * see that function's KDoc for the verified `IllegalArgumentException: Invalid token
         * LIMIT` reproduction): appending ` LIMIT 1` to a raw MediaStore `sortOrder` string
         * throws on this provider. This threw on every first-ever call, which the catch below
         * turned into "seed the marker to 0" -- meaning [initialImageMarker]/[initialVideoMarker]
         * never actually seeded to the current highest `_id` as documented; every device's
         * ENTIRE existing photo/video library was reported as "new" on first use. `LIMIT` was
         * never load-bearing -- [moveToFirst] below already takes just the first (highest) row.
         */
        private fun highestId(context: Context, uri: Uri, idColumn: String): Long {
            return try {
                var highest = 0L
                context.contentResolver.query(
                    uri,
                    arrayOf(idColumn),
                    null,
                    null,
                    "$idColumn DESC"
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idIdx = cursor.getColumnIndex(idColumn)
                        if (idIdx >= 0) highest = cursor.getLong(idIdx)
                    }
                }
                highest
            } catch (e: Throwable) {
                0L
            }
        }

        private fun prefs(context: Context) =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    companion object {
        private const val TAG = "MediaWatcher"

        // Dedicated background thread, separate from every other observer's own — full-res image
        // decode + native AVIF encode (same cost PhotoObserver's KDoc documents) and video frame
        // extraction are both real, slow work that must never run on the UI thread or delay
        // unrelated observers.
        private val handlerThread by lazy {
            HandlerThread("MediaWatcherThread").also { it.start() }
        }

        private fun backgroundHandler(): Handler = Handler(handlerThread.looper)
    }
}
