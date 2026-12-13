package com.rtvance.lockdownlauncher

import android.content.Context
import java.time.LocalDateTime

/**
 * In-memory "Not now" on the reading popup, so [MainActivity.onResume] doesn't relaunch it
 * immediately and the child can still use the other apps. It does NOT lift the SMS/dialer lock —
 * that stays until the rules are read or a parent unlocks. Process death clears it, which just
 * means the popup shows again.
 */
object RulesReadingSnooze {
    @Volatile
    private var untilMillis = 0L

    fun snooze(minutes: Int = 30, nowMillis: Long = System.currentTimeMillis()) {
        untilMillis = nowMillis + minutes * 60_000L
    }

    fun isSnoozed(nowMillis: Long = System.currentTimeMillis()): Boolean = nowMillis < untilMillis

    fun clear() { untilMillis = 0L }
}

/**
 * On-device state for the weekly rules reading: the synced config plus which week (identified by
 * its Saturday-10:00 start) was passed or parent-unlocked. Plain SharedPreferences — not secret.
 * Every method is best-effort and never throws; failures read as "no lock".
 */
object RulesReadingStore {
    private const val PREFS = "rules_reading"
    private const val KEY_CONFIG = "config_json"
    private const val KEY_PASSED = "passed_week_start"
    // New key (was a per-week marker, "parent_unlocked_week_start"; that old value is now ignored).
    private const val KEY_UNLOCKED_AT = "parent_unlocked_at"

    /** Saves the raw `rules_reading` JSON exactly as received (validated by the caller). */
    fun saveRaw(context: Context, json: String) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_CONFIG, json).apply()
        } catch (e: Exception) {
        }
    }

    /** Parent turned the feature off (bundle carried `rules_reading: null`). */
    fun saveDisabled(context: Context) =
        saveRaw(context, """{"enabled":false,"phone_rules":[],"house_rules":[],"parent_numbers":[]}""")

    fun load(context: Context): RulesReadingConfig? = try {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CONFIG, null)
            ?.let { parseRulesReadingConfig(it) }
    } catch (e: Exception) {
        null
    }

    fun markPassed(context: Context, now: LocalDateTime = LocalDateTime.now()) = markWeek(context, KEY_PASSED, now)

    /** Ends the parent unlock now (called on screen-off so the lock returns with the screen). */
    fun clearParentUnlock(context: Context) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_UNLOCKED_AT).commit()
        } catch (e: Exception) {
        }
    }

    /** Starts the [PARENT_UNLOCK_MINUTES]-minute parent unlock (stores the exact time, not the week). */
    fun markParentUnlocked(context: Context, now: LocalDateTime = LocalDateTime.now()) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_UNLOCKED_AT, now.toString()).commit()
        } catch (e: Exception) {
        }
    }

    // Last decision logged, so only CHANGES are written to the device log (this is called often).
    @Volatile
    private var lastLoggedReason: String? = "<never>"

    fun isLockActive(context: Context): Boolean {
        val reason: String? = try {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            lockInactiveReason(
                load(context),
                LocalDateTime.now(),
                prefs.getString(KEY_PASSED, null)?.let { LocalDateTime.parse(it) },
                prefs.getString(KEY_UNLOCKED_AT, null)?.let { LocalDateTime.parse(it) }
            )
        } catch (e: Exception) {
            "error reading lock state (failing open): ${e.javaClass.simpleName}"
        }
        if (reason != lastLoggedReason) {
            lastLoggedReason = reason
            // Diagnostic for the "phone completely unlocks by itself" report: every transition
            // is recorded with its exact cause.
            AppLog.w(context, "RulesReadingLock", if (reason == null) "Lock ACTIVE" else "Lock INACTIVE: $reason")
        }
        return reason == null
    }

    private fun markWeek(context: Context, key: String, now: LocalDateTime) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(key, RulesReadingSchedule.currentWeekStart(now).toString()).commit()
        } catch (e: Exception) {
        }
    }
}
