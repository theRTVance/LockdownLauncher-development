package com.rtvance.lockdownlauncher

import android.content.Intent
import android.os.Bundle
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

/**
 * Stage 18: the reliable, always-reachable entry point for settings/utility actions that
 * deliberately do NOT live on the main grid — reached via a small persistent icon in
 * [R.id.btn_settings] (adding full-width utility buttons back onto the main grid was explicitly
 * rejected — settings belong here, not competing for space with the 6 assignable app slots).
 *
 * Hands off "Set Up Device" and "Change Background" to [MainActivity] via intent extras (see
 * [AppTrayActivity.EXTRA_TRIGGER_SETUP]/[MainActivity.EXTRA_TRIGGER_BACKGROUND_PICKER]) rather
 * than owning those flows itself — the QR camera permission launcher and the background image
 * picker launcher
 * are both already registered on [MainActivity] (required before STARTED, per
 * [QrScanLauncher]'s KDoc), so duplicating that registration here would be redundant.
 *
 * Only ever launched internally (via [R.id.btn_settings]), never from outside the app — see
 * `android:exported="false"` in `AndroidManifest.xml`.
 */
class SettingsActivity : AppCompatActivity() {

    // Registered eagerly (field initializer), per QrScanLauncher's KDoc constraint: this MUST
    // happen before this activity reaches STARTED, so it cannot be deferred into the button's
    // click listener.
    private val qrScanLauncherForAppManagement = QrScanLauncher(this) { rawScannedText ->
        handleAppManagementQrResult(rawScannedText)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        // Stage 29 (2026-07-23), explicit user direction: every option on this screen is
        // PIN-gated — a child holding the phone shouldn't be able to reach All Apps/Set Up
        // Device without the parent PIN, the same reasoning already applied to
        // AppAssignmentActivity and FailsafeActivity's Clear button. Each button below wraps its
        // real action in gatedBySettingsPin() instead of wiring it directly.
        //
        // "Device Settings" (Change Background/Ringtone/Notification Sound, pulled into their own
        // DeviceSettingsActivity submenu 2026-10-16, mirroring Permissions) is gated behind
        // ChildPinStore instead of the parent gatedBySettingsPin() — a separate, low-stakes PIN
        // the child can self-serve, not the parent one. See ChildPinStore's own KDoc.
        //
        // Second exception added 2026-07-27, explicit user direction: Pull Settings Now
        // (btn_settings_pull_now) is also unwrapped, PIN-free — it only fetches/applies the
        // latest already-parent-authored config from GitHub, it doesn't change device state in
        // any way a PIN gate would meaningfully protect, unlike every other button here.

        findViewById<MaterialButton>(R.id.btn_settings_all_apps).setOnClickListener {
            gatedBySettingsPin { startActivity(Intent(this, AppTrayActivity::class.java)) }
        }

        val setupButton = findViewById<MaterialButton>(R.id.btn_settings_setup_device)
        if (!ProvisioningStore.isProvisioned(this)) {
            setupButton.visibility = android.view.View.VISIBLE
            setupButton.setOnClickListener {
                gatedBySettingsPin {
                    startActivity(
                        Intent(this, MainActivity::class.java)
                            .putExtra(AppTrayActivity.EXTRA_TRIGGER_SETUP, true)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    )
                    finish()
                }
            }
        }

        // 2026-10-11: white/black static icons. Not PIN-gated: cosmetic only, same as Change Background.
        val iconStyleButton = findViewById<MaterialButton>(R.id.btn_settings_icon_style)
        fun refreshIconStyleLabel() {
            val choice = if (IconStyleStore.isDarkIcons(this)) R.string.icon_style_dark else R.string.icon_style_light
            iconStyleButton.text = getString(R.string.btn_icon_style_label, getString(choice))
        }
        refreshIconStyleLabel()
        iconStyleButton.setOnClickListener {
            IconStyleStore.setDarkIcons(this, !IconStyleStore.isDarkIcons(this))
            refreshIconStyleLabel()
        }

        // Added 2026-10-16, explicit user design direction: Change Background/Ringtone/
        // Notification Sound grouped into their own submenu (mirrors PermissionsActivity's
        // "gate the door once" pattern) instead of 3 separate top-level buttons. Gated behind
        // ChildPinStore, not the parent gatedBySettingsPin() -- a separate, low-stakes PIN the
        // child can self-serve. Bootstrap stays allowed here (the default) since there's nothing
        // dangerous about a child setting their own low-stakes PIN the first time they reach this.
        findViewById<MaterialButton>(R.id.btn_settings_device_settings).setOnClickListener {
            showPinGate(
                activity = this,
                titleSetRes = R.string.child_pin_dialog_title_set,
                messageSetRes = R.string.child_pin_dialog_message_set,
                titleVerifyRes = R.string.child_pin_dialog_title_verify,
                messageVerifyRes = R.string.child_pin_dialog_message_verify,
                onVerified = { startActivity(Intent(this, DeviceSettingsActivity::class.java)) },
                onCancelledOrFailed = { /* stay on Settings */ },
                store = ChildPinStore
            )
        }

        findViewById<MaterialButton>(R.id.btn_settings_permissions).setOnClickListener {
            gatedBySettingsPin { startActivity(Intent(this, PermissionsActivity::class.java)) }
        }

        setUpTempDisableButton()

        findViewById<MaterialButton>(R.id.btn_settings_app_management).setOnClickListener {
            gatedBySettingsPin { startAppManagementQrScan() }
        }

        findViewById<MaterialButton>(R.id.btn_settings_pull_now).setOnClickListener {
            pullSettingsNow()
        }

        findViewById<MaterialButton>(R.id.btn_settings_select_user_profile).setOnClickListener {
            gatedBySettingsPin {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_TRIGGER_USER_SELECTION, true)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
                finish()
            }
        }

        findViewById<MaterialButton>(R.id.btn_settings_chore_server).setOnClickListener {
            gatedBySettingsPin { showChoreServerDialog() }
        }

        // 2026-11-21: manual Auto -> Tablet -> Phone override, for a tablet whose screen size
        // isn't detected as one. Parent PIN. See DeviceModeStore.
        val deviceModeButton = findViewById<MaterialButton>(R.id.btn_settings_device_mode)
        fun refreshDeviceModeLabel() {
            val name = when (DeviceModeStore.get(this)) {
                DeviceMode.AUTO -> R.string.device_mode_auto
                DeviceMode.TABLET -> R.string.device_mode_tablet
                DeviceMode.PHONE -> R.string.device_mode_phone
            }
            deviceModeButton.text = getString(R.string.btn_settings_device_mode_label, getString(name))
        }
        refreshDeviceModeLabel()
        deviceModeButton.setOnClickListener {
            gatedBySettingsPin {
                DeviceModeStore.set(this, DeviceModeStore.get(this).next())
                refreshDeviceModeLabel()
                // Orientation follows on the next resume; MainActivity re-lays out on return.
                recreate()
            }
        }

        findViewById<MaterialButton>(R.id.btn_settings_back).setOnClickListener {
            finish()
        }
    }

    /**
     * Chore lock server address (2026-11-21): LAN or Tailscale base URL of the chore backend,
     * e.g. `http://192.168.1.50:3001`. A bundle's `chore_status_url` also sets it; this is the
     * manual path. Blank clears it (chore lock off). A new URL is asked right away.
     */
    private fun showChoreServerDialog() {
        val input = android.widget.EditText(this).apply {
            setText(ChoreLockStore.getBaseUrl(this@SettingsActivity).orEmpty())
            hint = "http://192.168.1.50:3001"
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.chore_server_dialog_title)
            .setMessage(R.string.chore_server_dialog_message)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (!ChoreLockStore.setBaseUrl(this, input.text.toString())) {
                    Toast.makeText(this, R.string.chore_server_invalid, Toast.LENGTH_LONG).show()
                } else {
                    Thread { ChoreLockStore.syncNow(this) }.start()
                    Toast.makeText(this, R.string.chore_server_saved, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Manual, unconditional "Pull Settings Now" — added 2026-07-26 per explicit user request,
     * since every automatic sync ([LockdownCalendarSync]/[UserConfigBundleSync]/
     * [RemoteWhitelistSync]/[InstalledAppsSync]) is internally rate-limited (10-15 min) and was
     * ALSO only ever re-triggered from [MainActivity.onResume]/its periodic timer — a parent who
     * just pushed a change from the desktop app has no way to force an immediate pull without
     * this. Calls each sync's `syncNow()` (bypasses the rate limit entirely), mirroring
     * [MainActivity.runAllSyncs]'s exact bundle-vs-legacy-whitelist branching logic so this
     * button can never diverge from what the automatic path actually does.
     */
    private fun pullSettingsNow() {
        if (!ProvisioningStore.isProvisioned(this)) {
            Toast.makeText(this, R.string.pull_settings_not_provisioned_message, Toast.LENGTH_LONG).show()
            return
        }

        Toast.makeText(this, R.string.pull_settings_in_progress_message, Toast.LENGTH_SHORT).show()

        Thread {
            try {
                LockdownCalendarSync.syncNow(this)

                val provisioningPayload = ProvisioningStore.load(this)
                val hasBundleSource = provisioningPayload?.userConfigBundleUrl != null ||
                    ProvisioningStore.getSelectedProfileName(this) != null
                if (hasBundleSource) {
                    UserConfigBundleSync.syncNow(this)
                } else {
                    RemoteWhitelistSync.syncNow(this)
                }

                InstalledAppsSync.syncNow(this)
                ChoreLockStore.syncNow(this)
            } catch (e: Exception) {
                android.util.Log.w("SettingsActivity", "Pull Settings Now failed: ${e.message}", e)
            }

            runOnUiThread {
                Toast.makeText(this, R.string.pull_settings_done_message, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    /**
     * Shows the shared [showPinGate] dialog (Stage 29) and only runs [action] if it passes;
     * cancel/failure just leaves this screen up (no destructive fallback needed here, unlike
     * [AppAssignmentActivity]/[FailsafeActivity] which finish() on failure — this screen has
     * nothing sensitive to hide by staying open).
     *
     * @param allowBootstrap see [showPinGate]'s KDoc — `false` for the one button
     *   ([setUpTempDisableButton]) dangerous enough that it must never be the first place a PIN
     *   gets created.
     */
    private fun gatedBySettingsPin(allowBootstrap: Boolean = true, action: () -> Unit) {
        showPinGate(
            activity = this,
            titleSetRes = R.string.settings_pin_dialog_title_set,
            messageSetRes = R.string.settings_pin_dialog_message_set,
            titleVerifyRes = R.string.app_assignment_pin_dialog_title_verify,
            messageVerifyRes = R.string.app_assignment_pin_dialog_message_verify,
            onVerified = action,
            onCancelledOrFailed = { /* stay on Settings */ },
            allowBootstrap = allowBootstrap
        )
    }

    /**
     * Tier 1 "Temporarily Disable App Blocking" — see
     * docs/superpowers/specs/2026-07-23-temp-disable-app-blocking-design.md. PIN-gated toggle:
     * each tap flips [TempUnlockStore.isAppBlockingDisabled] and updates this button's own label
     * to reflect the resulting state, so re-opening Settings while still active (before the
     * screen turns off) shows "Re-Enable App Blocking" instead of the initial label.
     */
    private fun setUpTempDisableButton() {
        val button = findViewById<MaterialButton>(R.id.btn_settings_temp_disable)
        refreshTempDisableButtonLabel(button)
        button.setOnClickListener {
            // allowBootstrap = false (fixed 2026-10-16, see showPinGate's KDoc): this is the one
            // button in the app that must never be the FIRST place a PIN gets created — a child
            // reaching it before the parent has ever set a real PIN must not be able to set it
            // themselves and immediately turn off all blocking.
            gatedBySettingsPin(allowBootstrap = false) {
                val nowDisabled = !TempUnlockStore.isAppBlockingDisabled(this)
                TempUnlockStore.setAppBlockingDisabled(this, nowDisabled)
                refreshTempDisableButtonLabel(button)
                val message = if (nowDisabled) {
                    R.string.temp_disable_enabled_message
                } else {
                    R.string.temp_disable_disabled_message
                }
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshTempDisableButtonLabel(button: MaterialButton) {
        button.setText(
            if (TempUnlockStore.isAppBlockingDisabled(this)) {
                R.string.btn_settings_temp_reenable_label
            } else {
                R.string.btn_settings_temp_disable_label
            }
        )
    }

    /**
     * Tier 2 "Allow Uninstall / App Management Access" — launches the existing QR scanner
     * (already used for initial provisioning) to require this device's own real provisioning QR
     * as a second factor, on top of the PIN [gatedBySettingsPin] already required to reach here.
     */
    private fun startAppManagementQrScan() {
        Toast.makeText(this, R.string.app_management_scan_prompt, Toast.LENGTH_LONG).show()
        qrScanLauncherForAppManagement.launch()
    }

    /**
     * Validates the scanned QR against this device's OWN stored provisioning (Task from
     * docs/superpowers/specs/2026-07-23-temp-disable-app-blocking-design.md: "must match stored
     * values, not just any validly-formatted QR" — proves possession of this device's real QR,
     * not a forged/different one). Any parse failure, scan cancellation, or field mismatch grants
     * nothing.
     */
    private fun handleAppManagementQrResult(rawScannedText: String?) {
        if (rawScannedText == null) return // scan cancelled

        val scannedPayload = parseProvisioningPayload(rawScannedText)
        val storedPayload = ProvisioningStore.load(this)

        val matches = scannedPayload != null &&
            storedPayload != null &&
            scannedPayload.githubToken == storedPayload.githubToken &&
            scannedPayload.gistId == storedPayload.gistId &&
            scannedPayload.repoUrl == storedPayload.repoUrl

        if (matches) {
            TempUnlockStore.setAppManagementUnlocked(this, true)
            Toast.makeText(this, R.string.app_management_unlock_success_message, Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, R.string.app_management_unlock_mismatch_message, Toast.LENGTH_LONG).show()
        }
    }
}
