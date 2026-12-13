package com.rtvance.lockdownlauncher

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationManagerCompat

/**
 * Stage 32 (2026-07-23), explicit user direction: the 3 protection permissions (Device Admin,
 * Accessibility, Notification Access) never auto-prompt like ordinary runtime permissions do —
 * that was an intentional design choice, but it meant a parent could easily miss that they still
 * needed to go turn them on manually, with nothing telling them so. Extracted here (previously
 * duplicated as private functions inside `SettingsActivity`) so BOTH the manual Settings-screen
 * buttons AND [MainActivity]'s new auto-check-every-resume behavior share one implementation —
 * the same "a third call site is the trigger to stop duplicating" reasoning [PinGate.kt] already
 * used this same day.
 *
 * The live-status check functions below (`isDeviceAdminActive`/etc.) are what make the
 * auto-prompt possible at all: unlike ordinary permissions, there's no single simple API for
 * "is my accessibility service on" or "is my notification listener on" — each needs its own
 * real check, detailed per-function below.
 */

/** True if [LockdownDeviceAdminReceiver] is currently an active device admin. */
fun isDeviceAdminActive(context: Context): Boolean {
    return try {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        dpm.isAdminActive(LockdownDeviceAdminReceiver.componentName(context))
    } catch (e: Exception) {
        false
    }
}

/**
 * True if [LockdownAccessibilityService] is currently enabled. There is no direct "is my service
 * on" API — the standard, reliable technique is checking whether this service's flattened
 * component name appears in the colon-separated `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`
 * string, which is what Android's own Accessibility settings screen itself reads.
 */
fun isAccessibilityServiceEnabled(context: Context): Boolean {
    return try {
        val expected = android.content.ComponentName(context, LockdownAccessibilityService::class.java)
            .flattenToString()
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        enabledServices.split(':').any { it.equals(expected, ignoreCase = true) }
    } catch (e: Exception) {
        false
    }
}

/**
 * True if [MessageNotificationListenerService] currently has notification access.
 * [NotificationManagerCompat.getEnabledListenerPackages] is the standard AndroidX API for this
 * (checking package-level, not component-level, granularity — sufficient here since this app
 * only ever declares one listener service).
 */
fun isNotificationAccessEnabled(context: Context): Boolean {
    return try {
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    } catch (e: Exception) {
        false
    }
}

/**
 * True if this app currently has Do Not Disturb / Notification Policy access — needed for
 * [RingerModeController] to actually change the ringer mode/interruption filter. Same
 * `isNotificationPolicyAccessGranted` check [RingerModeController.apply] itself already makes
 * before doing anything; exposed here too so the Settings screen can show live on/off status the
 * same way it does for the other 3 protection permissions above.
 */
fun isDoNotDisturbAccessGranted(context: Context): Boolean {
    return try {
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        notificationManager.isNotificationPolicyAccessGranted
    } catch (e: Exception) {
        false
    }
}

// Fixed 2026-10-16, real bug found in an Opus-assisted review: each of the 4 functions below
// used to build-and-show a brand-new, non-cancelable AlertDialog on every call with no guard at
// all -- the exact bug class already found and fixed once for MainActivity's
// `tokenExpiredDialog` (see its KDoc). `promptForMissingProtectionPermissionsIfNeeded()` is
// documented to intentionally re-prompt on every `onResume()` while a permission is still
// missing, which is fine when the user has actually navigated away and back -- but repeated
// `onResume()` calls WITHOUT the dialog ever being dismissed (backgrounding via recents while it
// is still showing, a process-initiated Activity recreation) used to stack a new non-cancelable
// dialog on top of the old one every time, and orphan the old one's window
// (`WindowLeaked`) if the Activity was destroyed in between. Tracked here (module-level, shared
// by both auto-nag callers like MainActivity and direct button-tap callers like
// PermissionsActivity) rather than per-caller, so neither call site can duplicate this logic.
private var deviceAdminRationaleDialog: AlertDialog? = null
private var accessibilityRationaleDialog: AlertDialog? = null
private var notificationAccessRationaleDialog: AlertDialog? = null
private var dndAccessRationaleDialog: AlertDialog? = null

/** Dismisses any of the 4 permission-rationale dialogs still showing -- call from an Activity's
 *  `onDestroy()` (mirrors [MainActivity]'s own `tokenExpiredDialog` cleanup) so none of them can
 *  outlive the Activity that created them. */
fun dismissAllProtectionPermissionRationaleDialogs() {
    deviceAdminRationaleDialog?.dismiss(); deviceAdminRationaleDialog = null
    accessibilityRationaleDialog?.dismiss(); accessibilityRationaleDialog = null
    notificationAccessRationaleDialog?.dismiss(); notificationAccessRationaleDialog = null
    dndAccessRationaleDialog?.dismiss(); dndAccessRationaleDialog = null
}

/**
 * Explains Device Admin in plain language (matches
 * [MainActivity.showPermissionRationaleThenRequest]'s tone/pattern) before handing off to
 * Android's own "Activate device admin?" system dialog via [requestDeviceAdminActivation].
 */
fun showDeviceAdminRationaleThenRequest(activity: Activity) {
    if (deviceAdminRationaleDialog?.isShowing == true) return
    deviceAdminRationaleDialog = AlertDialog.Builder(activity)
        .setTitle(R.string.btn_settings_device_admin_label)
        .setMessage(
            "This lets Android require confirmation before this app can be uninstalled, " +
                "so it can't just be removed from Settings. It doesn't give this app any " +
                "other special power over the device — no password rules, no remote wipe, " +
                "no camera lockout — it only adds the \"deactivate admin first\" step Android " +
                "already applies to any active device admin app."
        )
        .setCancelable(false)
        .setPositiveButton("Continue") { _, _ -> requestDeviceAdminActivation(activity) }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}

/**
 * Explains the Accessibility Service in plain language before sending the parent to Android's
 * own Accessibility settings list — there's no API to deep-link directly to one specific
 * service's toggle, so the dialog tells them what to look for.
 */
fun showAccessibilityRationaleThenRequest(activity: Activity) {
    if (accessibilityRationaleDialog?.isShowing == true) return
    accessibilityRationaleDialog = AlertDialog.Builder(activity)
        .setTitle(R.string.btn_settings_accessibility_label)
        .setMessage(
            "This lets Lockdown Launcher notice if this device opens this app's own " +
                "uninstall screen, its own accessibility toggle, or the switch-launcher " +
                "screen, and back out of it automatically. It also notices if a " +
                "non-whitelisted app somehow reaches the foreground and sends the device " +
                "back to this launcher. This is a detection/reaction step, not an absolute " +
                "block — Wi-Fi, Bluetooth, and everything else in Settings keep working " +
                "completely normally.\n\nOn the next screen, find \"${activity.getString(R.string.app_name)}\" " +
                "in the list and turn it on."
        )
        .setCancelable(false)
        .setPositiveButton("Continue") { _, _ ->
            activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}

/**
 * Explains Do Not Disturb / Notification Policy access in plain language before sending the
 * parent to Android's own Do Not Disturb access settings list (same "no direct deep-link to one
 * specific app's toggle" limitation as Accessibility/Notification Access above). Added 2026-07-27
 * to support [RingerModeController], which needs this permission to actually change the ringer
 * mode/interruption filter for the new per-keyword Silent Mode/Vibrate/Allow Priority Calls
 * settings (e.g. "while Bedtime is active, silence the phone but still let priority calls
 * through").
 */
fun showDoNotDisturbAccessRationaleThenRequest(activity: Activity) {
    if (dndAccessRationaleDialog?.isShowing == true) return
    dndAccessRationaleDialog = AlertDialog.Builder(activity)
        .setTitle(R.string.btn_settings_dnd_access_label)
        .setMessage(
            "This lets Lockdown Launcher put the phone in silent or vibrate mode, and choose " +
                "which notifications still get through (for example, still allowing calls), " +
                "during specific keyword-driven times the parent sets up (like Bedtime). It " +
                "does not affect anything else in Settings.\n\nOn the next screen, find " +
                "\"${activity.getString(R.string.app_name)}\" in the list and turn it on."
        )
        .setCancelable(false)
        .setPositiveButton("Continue") { _, _ ->
            activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}

/**
 * Explains message monitoring in plain language before sending the parent to Android's
 * Notification Access settings list (same "no direct deep-link to one specific listener"
 * limitation as Accessibility Settings). See [MessageNotificationListenerService]'s KDoc for why
 * this exists alongside the `READ_SMS` permission rather than replacing it.
 */
fun showNotificationAccessRationaleThenRequest(activity: Activity) {
    if (notificationAccessRationaleDialog?.isShowing == true) return
    notificationAccessRationaleDialog = AlertDialog.Builder(activity)
        .setTitle(R.string.btn_settings_notification_access_label)
        .setMessage(
            "This lets Lockdown Launcher read message notifications from the default " +
                "texting app — including messages sent over RCS, which normally aren't " +
                "visible any other way — as part of this device's parental controls. It " +
                "does not change the default texting app or any of its features.\n\nOn the " +
                "next screen, find \"${activity.getString(R.string.app_name)}\" in the list and turn it on."
        )
        .setCancelable(false)
        .setPositiveButton("Continue") { _, _ ->
            activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}
