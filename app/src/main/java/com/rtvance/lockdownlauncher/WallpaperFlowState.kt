package com.rtvance.lockdownlauncher

import android.os.SystemClock

/**
 * Added 2026-10-16, in response to a background security review of [LockdownAccessibilityService]'s
 * `wallpaperPickerPackages` exemption: that exemption, as first written, made every detected
 * wallpaper-picker handler (e.g. Google Photos, which is frequently `FLAG_UPDATED_SYSTEM_APP` on
 * Pixel/Moto devices after a Play Store update) **permanently** exempt from the foreground-kickout
 * check -- not just while the parent-initiated wallpaper flow is actually in progress. Unlike
 * `ringtonePickerPackage` (almost always a single-purpose, nothing-else-to-do-with-it picker app),
 * a wallpaper-picker handler can be a general-purpose photo/gallery app the parent may genuinely
 * want blocked outside of this one flow -- a permanent exemption would have silently unwhitelisted
 * that whole app for any reason the child opened it, not just for picking a wallpaper.
 *
 * This object exists only to scope that exemption to a short window actually covering the flow:
 * [markActive] is called the instant [MainActivity.launchSetWallpaperFlow] fires the chooser
 * intent, and [isActive] is what [LockdownAccessibilityService] checks alongside package-name
 * membership in `wallpaperPickerPackages`. [ACTIVE_WINDOW_MILLIS] is deliberately generous (a
 * parent picking a photo, cropping/positioning it, and confirming can take a little while) without
 * being indefinite -- it naturally expires on its own, no explicit "flow finished" callback needed
 * (there's no reliable one: the chooser hands off to an arbitrary third-party app's own UI, whose
 * exact exit moment this app has no visibility into).
 *
 * In-process only (a plain object with a volatile field) -- [LockdownAccessibilityService] isn't
 * declared with its own `android:process` in the manifest, so it shares this app's single process
 * with [MainActivity] and sees the same in-memory state directly; no `SharedPreferences`/IPC needed.
 */
object WallpaperFlowState {
    private const val ACTIVE_WINDOW_MILLIS = 2 * 60 * 1000L

    @Volatile
    private var activeUntilElapsedRealtime: Long = 0L

    fun markActive() {
        activeUntilElapsedRealtime = SystemClock.elapsedRealtime() + ACTIVE_WINDOW_MILLIS
    }

    fun isActive(): Boolean {
        return SystemClock.elapsedRealtime() < activeUntilElapsedRealtime
    }
}
