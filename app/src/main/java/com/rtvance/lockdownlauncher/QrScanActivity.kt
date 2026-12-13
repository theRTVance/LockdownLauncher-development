package com.rtvance.lockdownlauncher

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stage 17: in-app QR scanning via CameraX, replacing the earlier
 * `com.journeyapps:zxing-android-embedded` `CaptureActivity`-based scanner.
 *
 * **Why this replacement was necessary, not cosmetic.** zxing-android-embedded ships its own
 * camera-management stack (`com.journeyapps.barcodescanner.camera.CameraManager`, visible in
 * real device logcat as a completely separate log tag from anything CameraX-related) —
 * independent of, and unaware of, the phone's camera app (CameraLauncher)
 * elsewhere in this app. Two different camera abstractions competing for the same physical
 * camera hardware in one process is a real resource-contention risk, not just an inconsistency:
 * a `CAMERA_ERROR`/`"No cameras!"` failure seen during earlier real-device testing (2026-07-22)
 * is consistent with exactly this kind of contention. Standardizing on CameraX everywhere
 * — the same CameraX API the app already uses elsewhere — removes an entire class of
 * "which camera stack has the hardware right now" bugs, not just style-matches the rest of the
 * app.
 *
 * Uses `com.google.zxing:core` directly (the pure-Java barcode *decoding* library
 * zxing-android-embedded itself depends on internally) rather than the `-embedded` wrapper —
 * only the decode algorithm is reused, not its camera/UI layer, which is exactly what's being
 * replaced.
 *
 * Returns the scanned text via [EXTRA_SCANNED_TEXT] on `RESULT_OK`, or `RESULT_CANCELED` if the
 * user backs out or camera permission is denied. See [QrScanLauncher] for the caller-facing
 * wrapper around this activity.
 */
class QrScanActivity : AppCompatActivity() {

    private lateinit var cameraExecutor: ExecutorService
    private val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }

    // Guards against multiple in-flight analyzer callbacks (each running on cameraExecutor)
    // racing to finish() this activity more than once after a successful decode.
    private val finished = AtomicBoolean(false)

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                Toast.makeText(this, "Camera permission is required to scan the provisioning QR code.", Toast.LENGTH_LONG).show()
                finishCancelled()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_qr_scan)

        cameraExecutor = Executors.newSingleThreadExecutor()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val previewView = findViewById<PreviewView>(R.id.qr_preview_view)
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }

            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(cameraExecutor) { imageProxy -> analyzeFrame(imageProxy) }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
            } catch (e: Exception) {
                // Fail safe rather than crash, same posture as CameraLauncher.
                Toast.makeText(this, "Could not start the camera.", Toast.LENGTH_LONG).show()
                android.util.Log.e("QrScanActivity", "Failed to bind camera use cases", e)
                finishCancelled()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * Runs on [cameraExecutor] for every camera frame. Extracts the Y (luminance) plane —
     * sufficient for barcode decoding, no need for the U/V chroma planes — correcting for row
     * padding (`rowStride` isn't always exactly equal to `width`) and for the sensor's
     * [ImageProxy.getImageInfo]-reported rotation (a phone's back camera sensor is mounted
     * landscape-native; held portrait, frames commonly arrive already-rotated data that must be
     * un-rotated before handing it to zxing, or decoding silently never succeeds despite a
     * perfectly good QR code being in frame).
     */
    private fun analyzeFrame(imageProxy: ImageProxy) {
        try {
            if (finished.get()) return

            val yPlane = imageProxy.planes[0]
            val rowStride = yPlane.rowStride
            val width = imageProxy.width
            val height = imageProxy.height
            val buffer = yPlane.buffer

            val packed = if (rowStride == width) {
                val data = ByteArray(buffer.remaining())
                buffer.get(data)
                data
            } else {
                val data = ByteArray(width * height)
                val rowBytes = ByteArray(rowStride)
                for (row in 0 until height) {
                    buffer.position(row * rowStride)
                    val toRead = minOf(rowStride, buffer.remaining())
                    buffer.get(rowBytes, 0, toRead)
                    System.arraycopy(rowBytes, 0, data, row * width, width)
                }
                data
            }

            val (rotated, rotatedWidth, rotatedHeight) = rotateYuvByteArray(
                packed, width, height, imageProxy.imageInfo.rotationDegrees
            )

            val source = PlanarYUVLuminanceSource(
                rotated, rotatedWidth, rotatedHeight, 0, 0, rotatedWidth, rotatedHeight, false
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))

            val result = try {
                reader.decodeWithState(bitmap)
            } catch (e: NotFoundException) {
                null // no barcode in this frame — normal, keep scanning
            }

            if (result != null && finished.compareAndSet(false, true)) {
                runOnUiThread {
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_SCANNED_TEXT, result.text))
                    finish()
                }
            }
        } catch (e: Exception) {
            // Any other decode-path failure: never crash the scanner, just skip this frame.
            android.util.Log.w("QrScanActivity", "Frame analysis error (skipping frame)", e)
        } finally {
            reader.reset()
            imageProxy.close()
        }
    }

    private fun finishCancelled() {
        setResult(RESULT_CANCELED)
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }

    companion object {
        /** Intent extra on the RESULT_OK result Intent: the raw scanned text. */
        const val EXTRA_SCANNED_TEXT = "scanned_text"
    }
}

/**
 * Rotates a single-channel (luminance) byte plane by [rotationDegrees] (must be 0/90/180/270 —
 * any other value is treated as 0/no-op, since CameraX never reports anything else). Returns the
 * rotated bytes along with the resulting (width, height) — swapped for 90/270.
 */
private fun rotateYuvByteArray(data: ByteArray, width: Int, height: Int, rotationDegrees: Int): Triple<ByteArray, Int, Int> {
    return when (rotationDegrees) {
        90 -> {
            val rotated = ByteArray(data.size)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    rotated[x * height + (height - y - 1)] = data[y * width + x]
                }
            }
            Triple(rotated, height, width)
        }
        180 -> {
            val rotated = ByteArray(data.size)
            for (i in data.indices) {
                rotated[data.size - i - 1] = data[i]
            }
            Triple(rotated, width, height)
        }
        270 -> {
            val rotated = ByteArray(data.size)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    rotated[(width - x - 1) * height + y] = data[y * width + x]
                }
            }
            Triple(rotated, height, width)
        }
        else -> Triple(data, width, height)
    }
}
