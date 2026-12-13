package com.rtvance.lockdownlauncher

import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters

/** Pure schedule logic for the weekly rules-reading lock. No Android types. */
object RulesReadingSchedule {
    private val LOCK_START_TIME: LocalTime = LocalTime.of(10, 0)

    /** Most recent Saturday 10:00 at or before [now]; before Sat 10:00 this is the prior Saturday. */
    fun currentWeekStart(now: LocalDateTime): LocalDateTime {
        val candidate = now.toLocalDate()
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.SATURDAY))
            .atTime(LOCK_START_TIME)
        return if (candidate.isAfter(now)) candidate.minusDays(7) else candidate
    }
}

/**
 * Whether the child is currently locked out of SMS/dialer pending a rules reading. Fails open:
 * no config, disabled, no rules, or no parent numbers to call all mean "no lock".
 */
fun isLockActive(
    config: RulesReadingConfig?,
    now: LocalDateTime,
    passedWeekStart: LocalDateTime?,
    parentUnlockedAt: LocalDateTime?
): Boolean = lockInactiveReason(config, now, passedWeekStart, parentUnlockedAt) == null

/** Why the lock is NOT active right now, or null when it is. Logged by [RulesReadingStore] on
 *  every change so an unexpected unlock can be traced to its exact cause. */
fun lockInactiveReason(
    config: RulesReadingConfig?,
    now: LocalDateTime,
    passedWeekStart: LocalDateTime?,
    parentUnlockedAt: LocalDateTime?
): String? {
    if (config == null) return "no rules config"
    if (!config.enabled) return "feature off"
    if (config.allRules.isEmpty()) return "no rules entered"
    if (config.parentNumbers.isEmpty()) return "no parent numbers"
    if (RulesReadingSchedule.currentWeekStart(now) == passedWeekStart) return "rules passed this week"
    if (isParentUnlockActive(parentUnlockedAt, now)) return "parent unlock active"
    return null
}

/** Parent PIN unlock lasts [PARENT_UNLOCK_MINUTES] from when it was entered. A stamp in the
 *  future (clock wound back) counts as not unlocked, so rewinding can't extend it. */
const val PARENT_UNLOCK_MINUTES = 15L

fun isParentUnlockActive(parentUnlockedAt: LocalDateTime?, now: LocalDateTime): Boolean {
    if (parentUnlockedAt == null) return false
    return !now.isBefore(parentUnlockedAt) && now.isBefore(parentUnlockedAt.plusMinutes(PARENT_UNLOCK_MINUTES))
}
