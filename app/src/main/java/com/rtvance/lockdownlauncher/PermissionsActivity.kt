package com.rtvance.lockdownlauncher

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

/**
 * Added 2026-10-15, explicit user direction: the 4 "request a special permission" buttons
 * (Device Admin, Accessibility, Notification Access, Do-Not-Disturb Access) were previously
 * inline on [SettingsActivity] itself, each individually wrapped in its own [SettingsActivity]
 * `gatedBySettingsPin` call. Pulled out into this standalone submenu instead — reached via a
 * single "Permissions" button on [SettingsActivity], itself PIN-gated there — so entering the
 * PIN once unlocks the whole submenu rather than re-prompting per button. The 4 buttons here are
 * therefore NOT individually PIN-gated: getting into this screen at all already required the
 * PIN, the same "gate the door, not every room behind it" pattern [AppTrayActivity] uses once a
 * parent is past its own entry point.
 *
 * **Added 2026-10-16, explicit user request**: "Change Parent PIN" and "Set/Change Child PIN" —
 * see [PinGate.showChangePinFlow]'s own KDoc for why this is a distinct flow from the normal
 * bootstrap-vs-verify gate (it requires a PIN to already exist and replaces it, rather than only
 * ever setting one when none exists). These two DO still verify the current PIN themselves
 * inside [PinGate.showChangePinFlow] even though reaching this screen at all already required
 * the parent PIN — deliberate defense-in-depth for the one action that changes the credential
 * itself, not redundant by accident.
 *
 * Only ever launched internally (from [SettingsActivity]'s "Permissions" button), never from
 * outside the app — see `android:exported="false"` in `AndroidManifest.xml`.
 */
class PermissionsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_permissions)

        findViewById<MaterialButton>(R.id.btn_settings_device_admin).setOnClickListener {
            showDeviceAdminRationaleThenRequest(this)
        }

        findViewById<MaterialButton>(R.id.btn_settings_accessibility).setOnClickListener {
            showAccessibilityRationaleThenRequest(this)
        }

        findViewById<MaterialButton>(R.id.btn_settings_notification_access).setOnClickListener {
            showNotificationAccessRationaleThenRequest(this)
        }

        findViewById<MaterialButton>(R.id.btn_settings_dnd_access).setOnClickListener {
            showDoNotDisturbAccessRationaleThenRequest(this)
        }

        findViewById<MaterialButton>(R.id.btn_settings_change_parent_pin).setOnClickListener {
            showChangePinFlow(
                activity = this,
                store = PinStore,
                currentPinTitleRes = R.string.change_parent_pin_current_title,
                currentPinMessageRes = R.string.change_parent_pin_current_message,
                newPinTitleRes = R.string.change_parent_pin_new_title,
                newPinMessageRes = R.string.change_parent_pin_new_message,
                onChanged = {
                    Toast.makeText(this, R.string.change_parent_pin_done_message, Toast.LENGTH_SHORT).show()
                },
                onCancelledOrFailed = { /* stay on Permissions */ }
            )
        }

        findViewById<MaterialButton>(R.id.btn_settings_change_child_pin).setOnClickListener {
            if (!ChildPinStore.hasPinSet(this)) {
                // No child PIN set yet -- showChangePinFlow requires one to already exist (it's
                // a "replace the current one" flow, not a bootstrap), so bootstrap it directly
                // here via the normal set-on-first-use gate instead.
                showPinGate(
                    activity = this,
                    titleSetRes = R.string.child_pin_dialog_title_set,
                    messageSetRes = R.string.child_pin_dialog_message_set,
                    titleVerifyRes = R.string.child_pin_dialog_title_verify,
                    messageVerifyRes = R.string.child_pin_dialog_message_verify,
                    onVerified = {
                        Toast.makeText(this, R.string.change_child_pin_done_message, Toast.LENGTH_SHORT).show()
                    },
                    onCancelledOrFailed = { /* stay on Permissions */ },
                    store = ChildPinStore
                )
                return@setOnClickListener
            }

            showChangePinFlow(
                activity = this,
                store = ChildPinStore,
                currentPinTitleRes = R.string.change_child_pin_current_title,
                currentPinMessageRes = R.string.change_child_pin_current_message,
                newPinTitleRes = R.string.change_child_pin_new_title,
                newPinMessageRes = R.string.change_child_pin_new_message,
                onChanged = {
                    Toast.makeText(this, R.string.change_child_pin_done_message, Toast.LENGTH_SHORT).show()
                },
                onCancelledOrFailed = { /* stay on Permissions */ }
            )
        }

        findViewById<MaterialButton>(R.id.btn_permissions_back).setOnClickListener {
            finish()
        }
    }
}
