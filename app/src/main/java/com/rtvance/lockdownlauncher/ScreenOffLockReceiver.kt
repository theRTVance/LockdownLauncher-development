package com.rtvance.lockdownlauncher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Clears both [TempUnlockStore] flags the instant the screen turns off or locks — this is the
 * ONLY expiry mechanism for either tier (see the design spec: no timer, no
 * "stays open until you return to the launcher" behavior). `ACTION_SCREEN_OFF` is an
 * implicit-broadcast-restricted action that cannot be declared in the manifest (Android ignores
 * a manifest-registered receiver for it on API 26+) — it must be registered at runtime, which is
 * why [LockdownLauncherApplication.onCreate] registers an instance of this class directly rather
 * than adding a `<receiver>` entry to AndroidManifest.xml.
 *
 * Never throws: like every other component in this app that runs unattended
 * ([LockdownAccessibilityService], [PhotoObserver]), a crash here must not propagate — this
 * receiver's only job is a defensive clear, so any failure is logged and swallowed rather than
 * risking a process-wide crash from what is otherwise a very frequent system broadcast (every
 * screen-off, including ones unrelated to this app entirely).
 */
class ScreenOffLockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try {
            TempUnlockStore.clearAll(context)
        } catch (t: Throwable) {
            Log.w("ScreenOffLockReceiver", "Failed to clear TempUnlockStore on screen-off", t)
        }
        // Weekly rules-reading lock: a parent PIN unlock ends with the screen (2026-10-24), so the
        // reading popup and SMS/dialer lock come back on the next wake. Separate try so one
        // failure can't skip the other clear.
        try {
            // Also forget a "Not now"/Back snooze: otherwise the popup stays hidden after the
            // screen wakes even though the lock is back on.
            RulesReadingSnooze.clear()
            RulesReadingStore.clearParentUnlock(context)
        } catch (t: Throwable) {
            Log.w("ScreenOffLockReceiver", "Failed to clear rules-reading parent unlock on screen-off", t)
        }
    }
}
