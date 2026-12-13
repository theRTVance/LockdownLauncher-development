package com.rtvance.lockdownlauncher

import android.graphics.Bitmap
import com.radzivon.bartoshyk.avif.coder.HeifCoder

/**
 * Stage 9 spike: encodes a [Bitmap] to AVIF bytes for the photo pipeline
 * (see CLAUDE.md "Photo pipeline" — downscale to 25%, encode AVIF, ~10-15KB,
 * Base64 to GitHub Gist).
 *
 * Android's native `Bitmap.CompressFormat.AVIF` only exists on API 34+, but
 * this project's minSdk is 31 and the primary test device (Moto G Stylus) is
 * on API 31/32 — native AVIF is not usable here. Per the user's explicit
 * 2026-07-21 decision, this uses the third-party
 * `io.github.awxkee:avif-coder` library (github.com/awxkee/avif-coder,
 * published to Maven Central, no JitPack needed as of 2.2.x) instead of
 * falling back to WEBP or branching on API level. The library's
 * `HeifCoder.encodeAvif()` internally branches on `Build.VERSION.SDK_INT`
 * and works down to API 24, so it functions on the API 31/32 test device.
 *
 * This is a standalone spike proving the dependency resolves and the encode
 * call compiles/links — wiring into the actual photo-capture/ContentObserver
 * flow is a separate future task.
 */
fun encodeToAvif(bitmap: Bitmap, quality: Int = 25): ByteArray {
    return HeifCoder().encodeAvif(bitmap, quality = quality)
}

/**
 * Encodes [bitmap] to AVIF, adaptively lowering [quality] until the result fits under
 * [maxBytes] (per spec, ~10-15KB) or [minQuality] is reached, whichever comes first.
 *
 * A fixed `quality = 25` was the original default, but its actual output size depends on
 * photo content and has never been measured against real camera photos on real hardware (no
 * device available during development) — a fixed value risks landing well outside the spec's
 * ~10-15KB target either direction. This self-corrects instead of needing hand-tuning per
 * device/camera: it always produces *some* result (never fails), and gets as close to the
 * target as [minQuality] allows without needing on-device calibration first.
 */
fun encodeToAvifTargetingSize(
    bitmap: Bitmap,
    maxBytes: Int = 15_000,
    startQuality: Int = 25,
    minQuality: Int = 5,
    qualityStep: Int = 5
): ByteArray {
    var quality = startQuality
    var bytes = encodeToAvif(bitmap, quality)

    while (bytes.size > maxBytes && quality > minQuality) {
        quality = (quality - qualityStep).coerceAtLeast(minQuality)
        bytes = encodeToAvif(bitmap, quality)
    }

    return bytes
}
