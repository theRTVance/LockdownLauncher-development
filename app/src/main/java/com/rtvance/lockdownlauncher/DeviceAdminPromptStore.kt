package com.rtvance.lockdownlauncher

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent

/**
 * Stage 29 cleanup (2026-07-23), found by a Fable audit: this file originally also defined a
 * `DeviceAdminPromptStore` object (`hasPrompted()`/`markPrompted()`, mirroring
 * [BatteryOptimizationPromptStore]'s "ask once" pattern) — but unlike the battery-optimization
 * prompt, this flow is never auto-triggered from `MainActivity.onCreate()`; it only ever runs
 * when the parent deliberately taps a `SettingsActivity` button, and
 * [requestDeviceAdminActivation] below already no-ops if device admin is already active. There
 * was never a "nagged on every launch" problem for that store to solve, so it was built,
 * documented, and never called anywhere — removed rather than force-wired to a call site that
 * doesn't need it, per this repo's "don't add unused stuff" convention.
 */

/**
 * Fires the system's "Activate device admin?" dialog for [LockdownDeviceAdminReceiver] if it
 * isn't already active. Intended to be called from a Settings-screen button
 * (`SettingsActivity`), not automatically — unlike the battery-optimization prompt, this isn't
 * auto-triggered from `MainActivity.onCreate()`, since activating device admin is a more
 * deliberate parent action best offered as an explicit menu item rather than another dialog
 * stacked into first-launch onboarding.
 *
 * No-ops (returns without launching anything) if device admin is already active.
 */
fun requestDeviceAdminActivation(activity: Activity) {
    val dpm = activity.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    val componentName = LockdownDeviceAdminReceiver.componentName(activity)

    if (dpm.isAdminActive(componentName)) {
        return
    }

    val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
        putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, componentName)
        putExtra(
            DevicePolicyManager.EXTRA_ADD_EXPLANATION,
            "Prevents this app from being uninstalled without the parent PIN."
        )
    }
    activity.startActivity(intent)
}
