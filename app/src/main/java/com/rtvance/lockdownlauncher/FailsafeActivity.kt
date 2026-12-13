package com.rtvance.lockdownlauncher

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * Stage 8 "5-crash failsafe" emergency UI, per the spec: "If crash_count >= 5, the launcher
 * bypasses all dynamic web components and loads a lightweight, hardcoded emergency UI
 * displaying only 4 core system intents: Phone, Calendar, Google Tasks, and Camera. Requires
 * Parent PIN to clear."
 *
 * Deliberately independent of [WhitelistStore]/[AppWhitelist] and every other dynamic
 * component in this app: every other button here launches a hardcoded, well-known Android
 * intent directly, not a whitelist lookup. The whole point of this screen is to keep working
 * even if something elsewhere in the app (whitelist parsing, calendar queries, the Chore
 * WebView, etc.) is the actual thing that's been crashing — routing through that same
 * machinery here would defeat the purpose.
 *
 * Camera is the one exception in spirit, not mechanism: like every other button here it launches
 * the real system camera app via an implicit intent — but via the modern, correct
 * [androidx.activity.result.contract.ActivityResultContracts.TakePicture] contract (Stage 22),
 * not a raw `ACTION_IMAGE_CAPTURE` intent. An earlier version of this button used exactly that
 * raw intent and had a real bug: it never supplied `MediaStore.EXTRA_OUTPUT` or handled a
 * result, so even though the camera app opened and a photo was taken, it was never actually
 * saved anywhere. `TakePicture()` closes that gap — see [SystemCamera.kt][createNewPhotoUri]'s
 * KDoc for the full history (this went in-app/CameraX for one stage, Stage 12, then back to the
 * real camera app at Stage 22 once it was clear the in-app rewrite was solving the wrong
 * problem — that fix was only ever needed for the QR scanner, see [QrScanActivity]'s KDoc).
 *
 * PIN bootstrap: see [PinStore]'s KDoc for the "set on first use" gap — there is currently no
 * other way a parent PIN could have been established, since no PIN provisioning/sync exists yet.
 */
class FailsafeActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_failsafe)

        findViewById<android.view.View>(R.id.btn_failsafe_phone).setOnClickListener {
            launchSafely(Intent(Intent.ACTION_DIAL))
        }

        findViewById<android.view.View>(R.id.btn_failsafe_calendar).setOnClickListener {
            launchSafely(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR)
            )
        }

        findViewById<android.view.View>(R.id.btn_failsafe_tasks).setOnClickListener {
            // Explicit package per spec ("Google Tasks" specifically, not a generic tasks app) —
            // there's no CATEGORY_APP_TASKS implicit intent category in the Android SDK.
            val tasksIntent = packageManager.getLaunchIntentForPackage("com.google.android.apps.tasks")
            if (tasksIntent != null) {
                startActivity(tasksIntent)
            } else {
                Toast.makeText(this, "Google Tasks is not installed on this device.", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<android.view.View>(R.id.btn_failsafe_camera).setOnClickListener {
            // 2026-10-11: opens the phone's own camera app, same as the main grid's Camera button.
            if (!CameraLauncher.openCameraApp(this)) {
                Toast.makeText(this, "No camera app found on this phone.", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<android.view.View>(R.id.btn_failsafe_clear).setOnClickListener {
            showPinDialog()
        }
    }

    /** Launches [intent] if something can resolve it, otherwise fails safe with a Toast instead of crashing. */
    private fun launchSafely(intent: Intent) {
        if (intent.resolveActivity(packageManager) != null) {
            startActivity(intent)
        } else {
            Toast.makeText(this, "No app available to handle this.", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * **Changed 2026-10-16, explicit user direction** ("let the childs pin reset the emergency
     * mode for up to 5 days. BUT put a notification that the parent needs to fix it"): if no
     * parent PIN exists yet, falls back to the standard [showPinGate] bootstrap flow (there's
     * nothing to try the child PIN against until a parent PIN is actually established). Once a
     * parent PIN exists, this is a custom dual-PIN check instead of [showPinGate] (which only
     * ever gates against ONE store) — the parent PIN always works; the child PIN ALSO works, but
     * only while [FailsafeChildClearStore.isChildClearStillAllowed] says the 5-day grace window
     * hasn't elapsed. A successful parent-PIN clear resets that window (see
     * [FailsafeChildClearStore]'s KDoc for why); a successful child-PIN clear records the first-
     * use timestamp (if not already recorded) and posts a real system notification via
     * [EmergencyModeNotifier] so the parent is alerted outside the app, every single time it's
     * used, not just once.
     */
    private fun showPinDialog() {
        if (!PinStore.hasPinSet(this)) {
            // No parent PIN established yet -- nothing for a child PIN to be an alternative TO.
            showPinGate(
                activity = this,
                titleSetRes = R.string.failsafe_pin_dialog_title_set,
                messageSetRes = R.string.failsafe_pin_dialog_message_set,
                titleVerifyRes = R.string.failsafe_pin_dialog_title_verify,
                messageVerifyRes = R.string.failsafe_pin_dialog_message_verify,
                onVerified = { onEmergencyModeCleared(clearedByChildPin = false) },
                onCancelledOrFailed = { /* stay on this screen */ },
                store = PinStore
            )
            return
        }

        val childClearAllowedNow = ChildPinStore.hasPinSet(this) &&
            FailsafeChildClearStore.isChildClearStillAllowed(this)

        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.failsafe_pin_dialog_title_verify)
            .setMessage(
                if (childClearAllowedNow) {
                    R.string.failsafe_pin_dialog_message_verify_dual
                } else {
                    R.string.failsafe_pin_dialog_message_verify
                }
            )
            .setView(input)
            .setCancelable(false)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val entered = input.text.toString()
                when {
                    PinStore.verifyPin(this, entered) -> {
                        FailsafeChildClearStore.resetOnParentClear(this)
                        onEmergencyModeCleared(clearedByChildPin = false)
                    }
                    childClearAllowedNow && ChildPinStore.verifyPin(this, entered) -> {
                        FailsafeChildClearStore.recordChildClearIfAbsent(this)
                        EmergencyModeNotifier.notifyChildClearedEmergencyMode(this)
                        onEmergencyModeCleared(clearedByChildPin = true)
                    }
                    else -> {
                        Toast.makeText(this, R.string.failsafe_pin_wrong, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Resets the crash counter and relaunches [MainActivity] fresh so its `onCreate()` re-checks
     * [CrashCounterStore.isFailsafeActive], sees it's now false, and proceeds with the normal
     * grid instead of routing back here. Shared by both the parent-PIN and child-PIN success
     * paths in [showPinDialog] — only the Toast wording differs.
     */
    private fun onEmergencyModeCleared(clearedByChildPin: Boolean) {
        CrashCounterStore.resetCrashCount(this)
        Toast.makeText(
            this,
            if (clearedByChildPin) R.string.failsafe_cleared_child_pin_message else R.string.failsafe_cleared_message,
            Toast.LENGTH_SHORT
        ).show()
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        finish()
    }
}
