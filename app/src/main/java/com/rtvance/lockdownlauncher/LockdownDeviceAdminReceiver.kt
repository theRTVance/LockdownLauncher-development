package com.rtvance.lockdownlauncher

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Minimal [DeviceAdminReceiver] used for exactly one thing: uninstall-protection friction. Once
 * this app is an active device admin, Android's own system Settings requires "deactivate admin"
 * before "uninstall" becomes available at all — a standing OS behavior for any active
 * DeviceAdminReceiver, needing no special policy flags to get it (see
 * `device_admin_policies.xml`'s KDoc, which declares an empty policy set on purpose).
 *
 * This app does not request password-quality, wipe, camera-disable, or any other
 * DevicePolicyManager capability, and never will unless a real need for one is identified —
 * requesting unused policies is disclosed to the user in Android's activation dialog and would
 * be misleading scope creep. Family Link already holds Device Owner on this device; this
 * lesser, non-Owner Device Admin tier is intentional, not a placeholder for something bigger.
 */
class LockdownDeviceAdminReceiver : DeviceAdminReceiver() {

    companion object {
        private const val TAG = "LockdownDeviceAdmin"

        fun componentName(context: Context): ComponentName =
            ComponentName(context, LockdownDeviceAdminReceiver::class.java)
    }

    override fun onEnabled(context: Context, intent: Intent) {
        Log.i(TAG, "Device admin activated.")
    }

    override fun onDisabled(context: Context, intent: Intent) {
        Log.w(TAG, "Device admin deactivated — uninstall-protection friction no longer applies.")
    }

    /**
     * Shown by Android in its own deactivation confirmation dialog when the parent (or anyone
     * with access to system Settings) attempts to turn off device admin for this app. This is
     * the only real gate this mechanism provides, so the wording is deliberately stern.
     */
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return "Disabling this will remove uninstall protection and allow this parental " +
            "control app to be removed from the device without the parent PIN."
    }
}
