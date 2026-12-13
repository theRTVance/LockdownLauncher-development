package com.rtvance.lockdownlauncher

import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import com.google.android.material.button.MaterialButton

/**
 * Added 2026-10-16, explicit user direction: Change Background/Change Ringtone/Change
 * Notification Sound grouped into their own submenu — reached via a single ChildPinStore-gated
 * "Device Settings" button on [SettingsActivity] — instead of 3 separate top-level buttons there.
 * Mirrors [PermissionsActivity]'s exact "gate the door once, not every room behind it" pattern:
 * the 3 buttons here are NOT individually PIN-gated, since reaching this screen at all already
 * required the child PIN.
 *
 * Only ever launched internally (from [SettingsActivity]'s "Device Settings" button), never from
 * outside the app — see `android:exported="false"` in `AndroidManifest.xml`.
 */
class DeviceSettingsActivity : AppCompatActivity() {

    /** Which RingtoneManager TYPE_* the most recently launched picker was for -- read back in
     *  [soundPickerLauncher]'s callback, since a single launcher/callback pair serves both
     *  Change Ringtone and Change Notification Sound. */
    private var pendingRingtoneType: Int = RingtoneManager.TYPE_RINGTONE

    // Registered eagerly (field initializer), per QrScanLauncher's KDoc constraint (an
    // ActivityResultLauncher must be registered before STARTED): this cannot be deferred into
    // the button's click listener.
    private val soundPickerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.let {
            IntentCompat.getParcelableExtra(it, RingtoneManager.EXTRA_RINGTONE_PICKED_URI, android.net.Uri::class.java)
        }
        if (result.resultCode == RESULT_OK && uri != null) {
            applyDefaultSound(uri)
        }
        // A null uri (including the user picking "Silent") or a cancelled picker is a valid,
        // deliberate choice -- RingtoneManager.EXTRA_RINGTONE_PICKED_URI is null for "Silent"
        // specifically, and setActualDefaultRingtoneUri(..., null) correctly sets no sound.
        else if (result.resultCode == RESULT_OK) {
            applyDefaultSound(null)
        }
    }

    /** Writes the chosen sound and tells the user whether it actually took (never silent). */
    private fun applyDefaultSound(uri: Uri?) {
        try {
            RingtoneManager.setActualDefaultRingtoneUri(this, pendingRingtoneType, uri)
            Toast.makeText(this, R.string.sound_changed_message, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            AppLog.w(applicationContext, "DeviceSettings", "Failed to set default sound: ${e.message}")
            Toast.makeText(this, R.string.sound_change_failed_message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_device_settings)

        findViewById<MaterialButton>(R.id.btn_settings_change_background).setOnClickListener {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_TRIGGER_BACKGROUND_PICKER, true)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
            finish()
        }

        findViewById<MaterialButton>(R.id.btn_settings_change_ringtone).setOnClickListener {
            launchSoundPicker(RingtoneManager.TYPE_RINGTONE)
        }

        findViewById<MaterialButton>(R.id.btn_settings_change_notification_sound).setOnClickListener {
            launchSoundPicker(RingtoneManager.TYPE_NOTIFICATION)
        }

        findViewById<MaterialButton>(R.id.btn_device_settings_back).setOnClickListener {
            finish()
        }
    }

    /**
     * Launches Android's own system ringtone/notification-sound picker for [ringtoneType]
     * ([RingtoneManager.TYPE_RINGTONE] or [RingtoneManager.TYPE_NOTIFICATION]) and persists
     * whatever the user picks as the device's actual default for that sound type.
     */
    private fun launchSoundPicker(ringtoneType: Int) {
        // Real bug fixed 2026-10-18 (user report: "the notification change doesn't change the
        // notification"): setActualDefaultRingtoneUri() silently does nothing without the
        // "Modify system settings" special permission (appops showed the write rejected).
        if (!Settings.System.canWrite(this)) {
            Toast.makeText(this, R.string.sound_needs_write_settings_message, Toast.LENGTH_LONG).show()
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                Toast.makeText(this, R.string.sound_write_settings_unavailable_message, Toast.LENGTH_LONG).show()
            }
            return
        }

        pendingRingtoneType = ringtoneType
        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, ringtoneType)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, false)
            putExtra(
                RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
                RingtoneManager.getActualDefaultRingtoneUri(this@DeviceSettingsActivity, ringtoneType)
            )
        }
        soundPickerLauncher.launch(intent)
    }
}
