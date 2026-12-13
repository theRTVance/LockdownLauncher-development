package com.rtvance.lockdownlauncher

import android.app.Activity
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/**
 * Small reusable wrapper around [QrScanActivity] (Stage 17, CameraX-based), built on the modern
 * [androidx.activity.result.ActivityResultContracts]-based API.
 *
 * Used during Stage 3 (QR onboarding) to scan the provisioning payload produced by the parent
 * desktop app. This class does not parse or validate the scanned text in any way — it simply
 * hands back the raw scanned string (or `null` if the scan was cancelled/failed) via [onResult].
 * Parsing/validating that string into a provisioning payload is a separate concern handled
 * elsewhere (see `ProvisioningPayload.kt`).
 *
 * Usage: instantiate as a field in `onCreate()` (e.g.
 * `private val qrScanLauncher = QrScanLauncher(this) { raw -> ... }`), then call [launch] later,
 * e.g. from a button's click listener.
 *
 * IMPORTANT lifecycle constraint: per the AndroidX Activity Result API contract,
 * `registerForActivityResult` MUST be called unconditionally (not from inside a click listener,
 * coroutine, or other conditional/lazy code path) and BEFORE the hosting activity reaches the
 * STARTED lifecycle state. Registering it late (e.g. lazily on first call to [launch]) will throw
 * an `IllegalStateException` at runtime. This is why registration happens eagerly in the
 * constructor/property initializer below rather than inside [launch] itself — the activity
 * wiring this in must construct [QrScanLauncher] as a field (or in `onCreate()` before `super`
 * finishes moving the activity past CREATED), not defer construction until a scan is actually
 * needed.
 */
class QrScanLauncher(
    activity: AppCompatActivity,
    private val onResult: (String?) -> Unit
) {

    // Registered eagerly (field initializer, not inside launch()) to satisfy the
    // registerForActivityResult-before-STARTED constraint documented in the class KDoc above.
    private val scanLauncher: ActivityResultLauncher<Intent> =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val scannedText = if (result.resultCode == Activity.RESULT_OK) {
                result.data?.getStringExtra(QrScanActivity.EXTRA_SCANNED_TEXT)
            } else {
                null
            }
            onResult(scannedText)
        }

    private val hostActivity = activity

    /**
     * Launches the camera-based scan UI. Safe to call multiple times (e.g. from a "Scan QR code"
     * button click listener); each call starts a fresh scan session.
     */
    fun launch() {
        scanLauncher.launch(Intent(hostActivity, QrScanActivity::class.java))
    }
}
