package com.rtvance.lockdownlauncher

import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log

/**
 * Stage 9 photo pipeline (see CLAUDE.md "Photo pipeline"): a [ContentObserver] that watches
 * [MediaStore.Images.Media.EXTERNAL_CONTENT_URI] for newly-added photos, downscales each one
 * to 25% of its original width/height, encodes it to AVIF via [encodeToAvifTargetingSize] (see
 * `AvifEncoder.kt` — adaptively lowers quality to hit the spec's ~10-15KB target rather than
 * using a fixed quality untested against real photos), and hands the resulting bytes to
 * [onNewPhotoEncoded].
 *
 * ## Decoupling from the sync/upload path
 * This class does not know about GitHub, Gists, or networking at all -- it only produces
 * encoded AVIF bytes via the [onNewPhotoEncoded] callback. A future integration step (wiring
 * this callback to `GistSyncClient`) is deliberately out of scope here so the two pieces stay
 * independently testable/replaceable.
 *
 * ## Permission handling -- NOT this class's job
 * Reading photos via MediaStore requires `android.permission.READ_MEDIA_IMAGES` (API 33+) or
 * `android.permission.READ_EXTERNAL_STORAGE` (API 31-32, capped via `maxSdkVersion` in the
 * manifest). This class does not check or request either permission itself -- per the pattern
 * established by [CalendarContext] (`getActiveCalendarCategories`) and [QrScanLauncher],
 * permission-checking/requesting is centralized in whoever wires this observer up (e.g.
 * `MainActivity`), not duplicated here. If [register] is called without the permission
 * granted, [onChange] will still fire on MediaStore changes the observer can see, but the
 * actual `contentResolver` query/read inside [handlePhotoChange] will simply fail (return no
 * rows, or throw on `openInputStream`) -- that failure is caught below, so the net effect is
 * silent inertness, not a crash.
 *
 * ## Fail-safe behavior
 * Like [WhitelistStore] and [getActiveCalendarCategories], this class must never crash the
 * app: it runs unattended on a background photo-processing path in the default HOME launcher.
 * Any failure while querying MediaStore, opening/decoding a photo, scaling it, or encoding it
 * to AVIF is caught, logged, and skipped -- it never propagates out of [onChange].
 *
 * ## Lifecycle
 * This class does not register itself. Call [register] (e.g. from an `Activity`'s `onCreate`/
 * `onResume`) to start observing, and [unregister] (e.g. from `onPause`/`onDestroy`) to stop --
 * leaving it registered past the caller's lifecycle would leak the observer.
 *
 * @param context used to access the `ContentResolver`; an application or activity context is
 *   fine since this class does not hold a long-lived reference beyond what [context] itself
 *   already provides.
 * @param onNewPhotoEncoded invoked with the AVIF-encoded bytes of each newly detected photo.
 *   Must not throw; this class does not guard against exceptions raised by the callback itself.
 */
class PhotoObserver(
    private val context: Context,
    private val onNewPhotoEncoded: (ByteArray) -> Unit
) : ContentObserver(backgroundHandler()) {

    /** Fraction of original width/height each detected photo is downscaled to before encoding,
     *  per the Stage 9 spec ("downscale to 25%"). */
    private val DOWNSCALE_FACTOR = 0.25

    /**
     * Stage 31 fix (2026-07-23), real bug found via live logcat (`GistSyncClient: Gist PATCH
     * failed for latest_photo.avif: HTTP 409 - "Gist cannot be updated."`, logged twice at the
     * identical timestamp from two different threads): MediaStore/the OS commonly fires more
     * than one genuine `onChange()` notification for what a user experiences as "one photo" (the
     * 3 overloads below each independently call [handlePhotoChange] with no coordination between
     * them, and even a single overload can legitimately fire more than once per insert — e.g.
     * separate notifications for the row URI, the collection URI, and a thumbnail/cache update).
     * Each firing independently encoded and PATCHed the same photo, and two near-simultaneous
     * PATCHes to the same gist race — GitHub accepts one and rejects the other with a 409. This
     * debounce (last-processed resolved Uri + a short time window) collapses duplicate
     * notifications for the same underlying photo into a single encode-and-sync, the same
     * "don't double-fire for one logical event" reasoning [LockdownAccessibilityService] already
     * uses for its own `lastKickedPackageName` guard.
     */
    private var lastProcessedPhotoUri: Uri? = null
    private var lastProcessedAtMs: Long = 0L
    private val DEBOUNCE_WINDOW_MS = 3000L

    override fun onChange(selfChange: Boolean) {
        onChange(selfChange, null)
    }

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        handlePhotoChange(uri)
    }

    override fun onChange(selfChange: Boolean, uris: Collection<Uri>, flags: Int) {
        val uri = uris.firstOrNull()
        handlePhotoChange(uri)
    }

    /**
     * Attempts to locate the newly-changed/added photo (using [uri] directly if it points at a
     * specific row, otherwise falling back to the most recently added row in
     * [MediaStore.Images.Media.EXTERNAL_CONTENT_URI]), decode it, downscale it to
     * [DOWNSCALE_FACTOR] of its original dimensions, encode it to AVIF, and deliver the result
     * via [onNewPhotoEncoded].
     *
     * Never throws -- see the class KDoc's "Fail-safe behavior" section. Any failure anywhere
     * in this pipeline (missing permission, malformed/inaccessible file, decode failure, etc.)
     * is caught, logged, and treated as "nothing to do this time," not an error worth crashing
     * the HOME launcher over.
     */
    private fun handlePhotoChange(uri: Uri?) {
        try {
            val photoUri = uri ?: latestPhotoUri() ?: return

            val now = System.currentTimeMillis()
            if (photoUri == lastProcessedPhotoUri && now - lastProcessedAtMs < DEBOUNCE_WINDOW_MS) {
                // Same photo, seen again within the debounce window — a duplicate onChange()
                // notification for the same underlying insert (see this class's KDoc on
                // lastProcessedPhotoUri), not a genuinely new photo. Skip re-encoding/re-syncing.
                return
            }
            lastProcessedPhotoUri = photoUri
            lastProcessedAtMs = now

            val bitmap = decodeBitmap(photoUri) ?: return
            val scaled = Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * DOWNSCALE_FACTOR).toInt().coerceAtLeast(1),
                (bitmap.height * DOWNSCALE_FACTOR).toInt().coerceAtLeast(1),
                true
            )
            bitmap.recycle() // no longer needed once scaled; avoid native-heap pressure from full-res decodes
            val avifBytes = encodeToAvifTargetingSize(scaled)
            scaled.recycle()
            onNewPhotoEncoded(avifBytes)
        } catch (e: Throwable) {
            // Fail safe: a malformed/inaccessible photo (or a missing READ_MEDIA_IMAGES /
            // READ_EXTERNAL_STORAGE permission) must never crash the HOME launcher -- log and
            // skip, matching WhitelistStore/CalendarContext's established pattern.
            //
            // Widened from `catch (e: Exception)` 2026-10-16 -- real regression found in the
            // sibling SmsObserver/MediaWatcher classes: OutOfMemoryError is an Error, not an
            // Exception, so it used to escape this catch entirely and crash the HOME launcher's
            // process. decodeBitmap() below is also now a bounded decode (see its own KDoc) so
            // this path shouldn't realistically OOM anymore either, but the wider catch stays as
            // the same defense-in-depth now applied consistently across all 3 observers.
            Log.w(TAG, "Skipping photo change event: failed to process photo", e)
        }
    }

    /**
     * Queries [MediaStore.Images.Media.EXTERNAL_CONTENT_URI] for the single most recently
     * added row (`DATE_ADDED DESC`, then takes just the first row) and returns its content
     * [Uri], or null if the store is empty or the query otherwise yields nothing usable.
     *
     * **Fixed 2026-10-16, real confirmed bug**: this used to append ` LIMIT 1` directly to the
     * `sortOrder` string. Verified on a real device (`adb shell content query` against this
     * exact table/sort pattern) that MediaStore's provider throws
     * `IllegalArgumentException: Invalid token LIMIT` for a raw `LIMIT` in `sortOrder` — it must
     * go through `ContentResolver.QUERY_ARG_LIMIT` in a Bundle instead, which this legacy-style
     * `query()` overload doesn't support. Since [latestPhotoUri] only ever takes the first row
     * via [android.database.Cursor.moveToFirst] anyway, `LIMIT` was never load-bearing here —
     * simply dropping it fixes the crash with no behavior change. (Caller note below is now
     * more consequential than when written: every call to this function was throwing
     * unconditionally, which [handlePhotoChange]'s catch turned into "no photo processed, ever,
     * via this fallback path" rather than a visible failure.)
     *
     * Not wrapped in its own try/catch -- callers (currently only [handlePhotoChange]) are
     * expected to catch and fail safe, so this function is allowed to throw.
     */
    private fun latestPhotoUri(): Uri? {
        val projection = arrayOf(MediaStore.Images.Media._ID)
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"

        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            sortOrder
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idIndex = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                if (idIndex < 0) {
                    return null
                }
                val id = cursor.getLong(idIndex)
                return Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
            }
        }
        return null
    }

    /**
     * Opens and decodes [uri] into a [Bitmap] via the content resolver, or null if the stream
     * can't be opened or the bytes don't decode as an image. Not wrapped in its own try/catch --
     * callers are expected to catch and fail safe.
     *
     * **Fixed 2026-10-16** (same root cause as [SmsObserver.decodeAndCompressMmsImage]/
     * [MediaWatcher.encodeImagePreview] -- see either's KDoc): this used to decode the image at
     * its full original resolution with no bounds before [handlePhotoChange] downscaled it to
     * [DOWNSCALE_FACTOR], which meant peak memory depended on the camera's own photo resolution
     * rather than being bounded ahead of time. Now a two-pass bounded decode -- a bounds-only
     * pass computes an `inSampleSize` that gets the decode within 2x of the eventual
     * [DOWNSCALE_FACTOR] target in each dimension (the coarsest power-of-2 `inSampleSize` the
     * decoder supports), then [handlePhotoChange]'s existing `createScaledBitmap` call does the
     * exact final scale from there -- same final output as before, just without ever fully
     * decoding the original resolution in between.
     */
    private fun decodeBitmap(uri: Uri): Bitmap? {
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
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOptions) }
    }

    companion object {
        private const val TAG = "PhotoObserver"

        // A dedicated background thread for this observer's callbacks. Deliberately NOT the
        // main looper: onChange()/handlePhotoChange() do a full-resolution Bitmap decode, a
        // scale, and a native AVIF encode (commonly 1-3+ seconds for the encode alone) — running
        // that on the UI thread would jank the launcher on every photo and risks an ANR if
        // several changes queue up back-to-back. Lazily started on first use and shared across
        // any PhotoObserver instances (there's normally only one), since starting a new
        // HandlerThread per instance would be wasteful and MainActivity only ever creates one.
        private val handlerThread by lazy {
            HandlerThread("PhotoObserverThread").also { it.start() }
        }

        private fun backgroundHandler(): Handler = Handler(handlerThread.looper)
    }

    /**
     * Starts observing [MediaStore.Images.Media.EXTERNAL_CONTENT_URI] for changes (including
     * descendant Uris, e.g. individual photo rows). Does not check/request any permission --
     * see the class KDoc's "Permission handling" section. Callers control this observer's
     * lifecycle explicitly; call [unregister] to avoid leaking it.
     */
    fun register() {
        context.contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            true,
            this
        )
    }

    /** Stops observing. Safe to call even if [register] was never called. */
    fun unregister() {
        context.contentResolver.unregisterContentObserver(this)
    }
}
