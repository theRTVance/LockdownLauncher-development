package com.rtvance.lockdownlauncher

import android.content.Context
import java.util.concurrent.TimeUnit

/**
 * Tracks the 5-day grace period during which the CHILD PIN (not just the parent PIN) is allowed
 * to clear Emergency Mode — added 2026-10-16, explicit user direction: "let the childs pin
 * reset the emergency mode for up to 5 days. BUT put a notification that the parent needs to
 * fix it." A child stuck in Emergency Mode with no way to reach the parent shouldn't be
 * permanently locked out of their own phone while waiting on a PIN only the parent knows — but
 * this must not become a silent, permanent bypass of the parent PIN either, so it's both
 * time-limited AND loudly surfaced to the parent via a real system notification every time it's
 * actually used (see [FailsafeActivity.postChildClearNotification]).
 *
 * The grace window starts counting from the FIRST time the child PIN is ever used to clear
 * Emergency Mode (not from when Emergency Mode first triggered) — a device that's never had this
 * happen has an unlimited-duration allowance sitting unused, same as the window never having
 * started. Once started, 5 days is a hard ceiling: after it elapses, only the parent PIN works
 * again, forcing real parent attention if whatever's causing the crashes is still recurring that
 * long after the first occurrence.
 *
 * Resets (clears the whole window, not just extends it) whenever the PARENT PIN successfully
 * clears Emergency Mode — a parent intervening means the immediate problem is being looked at,
 * so a future, possibly-unrelated Emergency Mode trip gets its own fresh 5-day allowance rather
 * than inheriting an already-ticking clock from an earlier, unrelated incident.
 */
object FailsafeChildClearStore {
    private const val PREFS_NAME = "failsafe_child_clear_prefs"
    private const val KEY_FIRST_CHILD_CLEAR_AT = "first_child_clear_at_millis"

    private val GRACE_WINDOW_MILLIS = TimeUnit.DAYS.toMillis(5)

    /** True if the child PIN is still allowed to clear Emergency Mode right now — either it has
     *  never been used before (full allowance available), or it has been used but the 5-day
     *  window since the FIRST use hasn't elapsed yet. */
    fun isChildClearStillAllowed(context: Context): Boolean {
        return try {
            val firstClearAt = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_FIRST_CHILD_CLEAR_AT, -1L)
            if (firstClearAt < 0L) return true
            System.currentTimeMillis() - firstClearAt <= GRACE_WINDOW_MILLIS
        } catch (e: Exception) {
            true // Fail toward "the child isn't locked out of their own phone" -- see class KDoc.
        }
    }

    /** Records the first-ever child-PIN clear timestamp, if not already recorded. Never
     *  overwrites an existing timestamp -- the window always counts from the FIRST use. */
    fun recordChildClearIfAbsent(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.contains(KEY_FIRST_CHILD_CLEAR_AT)) {
                prefs.edit().putLong(KEY_FIRST_CHILD_CLEAR_AT, System.currentTimeMillis()).apply()
            }
        } catch (e: Exception) {
            // Never crash the HOME launcher's emergency screen over bookkeeping.
        }
    }

    /** Called when the PARENT PIN clears Emergency Mode -- resets the whole window so a future,
     *  possibly-unrelated incident gets its own fresh 5-day allowance. */
    fun resetOnParentClear(context: Context) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
        } catch (e: Exception) {
            // Never crash the HOME launcher's emergency screen over bookkeeping.
        }
    }
}
