package com.rtvance.lockdownlauncher

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.os.Process
import android.util.Log

/**
 * Custom [Application] subclass whose sole job (Stage 8, 5-crash failsafe) is to install a
 * process-wide uncaught-exception handler as early as possible.
 *
 * Why here and not in [MainActivity]: this is a HOME launcher, so a crash *anywhere* in the app
 * — not just inside MainActivity, and not just after MainActivity.onCreate() has run — needs to
 * count toward the failsafe threshold. [Application.onCreate] runs before any [android.app.Activity]
 * is created, so registering the handler here guarantees it's live before any app code (including
 * MainActivity's own onCreate) has a chance to run and crash. Doing this in MainActivity instead
 * would leave a window (process start, other early-initializing components, etc.) where crashes
 * would silently go uncounted.
 *
 * Why delegate to [previousHandler] rather than fully replacing it: we only want to *observe* and
 * count crashes, not take over Android's own crash handling/reporting (e.g. the system's default
 * handler, which shows the "app has stopped" dialog, writes to logcat/tombstones, and notifies
 * things like Play/vendor crash reporting where applicable). Swallowing the crash here would leave
 * the process in a broken-but-not-terminated state instead of actually dying and restarting, so
 * after incrementing the counter we always hand off to whatever handler was previously installed,
 * or fall back to the standard kill-process pattern if there wasn't one.
 */
class LockdownLauncherApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        // Fresh process always starts in full lockdown. Process death (kill, force-restart,
        // low-memory) can happen with the screen on, leaving TempUnlockStore flags set past
        // their intended lifetime since only ACTION_SCREEN_OFF clears them. Clear on every
        // process start to ensure the guarantee holds.
        TempUnlockStore.clearAll(this)

        registerReceiver(ScreenOffLockReceiver(), IntentFilter(Intent.ACTION_SCREEN_OFF))

        // Per-minute rule re-evaluation, even when the launcher is not on screen.
        MinuteTickReceiver.schedule(this)

        // Orientation (2026-11-21): phones stay portrait-locked as before (this used to be
        // android:screenOrientation="portrait" on every activity in the manifest); tablets
        // (smallest width >= 600dp) rotate freely so the landscape grid (layout-land) is usable.
        // Applied per activity as it is created, since a manifest attribute can't depend on size.
        // Also re-applied on resume (and honours the DeviceModeStore override), so changing the
        // mode in Settings takes effect without restarting the launcher.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private fun applyOrientation(activity: android.app.Activity) {
                activity.requestedOrientation = if (isTabletDevice(activity)) {
                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                } else {
                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
            }
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = applyOrientation(activity)
            override fun onActivityStarted(activity: android.app.Activity) {}
            override fun onActivityResumed(activity: android.app.Activity) = applyOrientation(activity)
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivityStopped(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })

        // Added 2026-10-16: must exist before FailsafeActivity's first
        // EmergencyModeNotifier.notifyChildClearedEmergencyMode() call.
        EmergencyModeNotifier.createChannel(this)

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // Counting must never prevent termination: if incrementCrashCount() or Log.e()
            // themselves throw (e.g. SharedPreferences access failing during a disk-full or
            // otherwise degraded crash), that secondary exception must not propagate out of
            // this handler uncaught — that would mask the original crash and leave the process
            // hung in an undefined, un-terminated state, exactly what delegating to the previous
            // handler / killing the process exists to avoid. The delegate/kill call is in
            // `finally` so it always runs regardless.
            try {
                val newCount = CrashCounterStore.incrementCrashCount(this)
                // AppLog.e (not plain Log.e) so a real crash feeds DeviceLogBuffer -- a crash is
                // exactly the kind of "real error" the 2026-08-01 diagnostic log pipeline exists
                // to surface to the parent. Still inside this same try block (not catch/finally)
                // so a logging failure here is caught by the secondary handler below rather than
                // ever risking blocking termination.
                AppLog.e(
                    this,
                    "LockdownLauncherApp",
                    "Uncaught exception on thread ${thread.name}; crash_count is now $newCount",
                    throwable
                )
            } catch (secondary: Throwable) {
                Log.e("LockdownLauncherApp", "Failed to record crash count", secondary)
            } finally {
                if (previousHandler != null) {
                    // Let the platform's own default handler (or whatever was installed before
                    // us) do its usual thing — we're only counting, not replacing crash handling.
                    previousHandler.uncaughtException(thread, throwable)
                } else {
                    // No prior handler existed; we're responsible for actually terminating the
                    // process ourselves, otherwise the crash would be "swallowed" and the app
                    // left running in an undefined, broken state instead of dying and restarting.
                    Process.killProcess(Process.myPid())
                    System.exit(10)
                }
            }
        }
    }
}
