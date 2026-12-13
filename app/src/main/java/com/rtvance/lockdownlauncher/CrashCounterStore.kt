package com.rtvance.lockdownlauncher

import android.content.Context

/**
 * On-device store for uncaught exception tracking and failsafe state.
 *
 * This store persists the crash count in plain SharedPreferences. It is not involved
 * in installing the uncaught exception handler or resetting the counter after stable
 * runtime — those responsibilities belong to other components (e.g., a custom
 * Application class installs the exception handler, and a separate timer/observer
 * calls [resetCrashCount]). This store is pure persistence: it provides the API
 * that those components call.
 *
 * Why plain (unencrypted) SharedPreferences: the crash counter is not a secret —
 * it's a diagnostic flag indicating whether the launcher has been crashing repeatedly
 * and should enter an emergency mode. A compromised app running under the child's
 * UID could toggle this locally, but the failsafe UI itself will be hardcoded and
 * does not trust the user to change their context dynamically. In other words, crash
 * state is more akin to a cached metric than a secret, so plain SharedPreferences
 * is sufficient and avoids unnecessary Keystore overhead.
 */
object CrashCounterStore {

    const val FAILSAFE_THRESHOLD = 5

    private const val PREFS_NAME = "crash_counter"
    private const val KEY_CRASH_COUNT = "crash_count"

    /**
     * Increments the stored crash count by 1, persists it, and returns the new value.
     *
     * Uses the synchronous [android.content.SharedPreferences.Editor.commit] rather than
     * [android.content.SharedPreferences.Editor.apply] deliberately: `apply()` queues the disk
     * write asynchronously and returns immediately, but this function is called from inside
     * [LockdownLauncherApplication]'s uncaught-exception handler, which then immediately
     * delegates to the platform's crash-kill path — a path that does NOT wait for pending
     * `apply()` writes to flush. In a fast crash loop (crashing on/near launch — precisely the
     * scenario this failsafe exists for), the async write can lose the race against the process
     * being killed, silently dropping the increment and potentially preventing the counter from
     * ever reaching [FAILSAFE_THRESHOLD]. `commit()` blocks until the write completes, which is
     * an acceptable cost on a dying thread where blocking briefly longer doesn't matter.
     */
    fun incrementCrashCount(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val currentCount = prefs.getInt(KEY_CRASH_COUNT, 0)
        val newCount = currentCount + 1
        prefs.edit().putInt(KEY_CRASH_COUNT, newCount).commit()
        return newCount
    }

    /**
     * Resets the crash count to 0 (typically called after the app has run stably
     * for a threshold period without crashing).
     */
    fun resetCrashCount(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putInt(KEY_CRASH_COUNT, 0).apply()
    }

    /**
     * Reads the current crash count, defaulting to 0 if never incremented.
     */
    fun getCrashCount(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_CRASH_COUNT, 0)
    }

    /**
     * Convenience check: returns true if the failsafe should be active
     * (i.e., crash count meets or exceeds the threshold). This allows UI code
     * to check failsafe state with a single call.
     */
    fun isFailsafeActive(context: Context): Boolean {
        return getCrashCount(context) >= FAILSAFE_THRESHOLD
    }
}
