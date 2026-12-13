package com.rtvance.lockdownlauncher

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesReadingScheduleTest {
    // 2026-10-24 is a Saturday.
    private val sat10 = LocalDateTime.of(2026, 10, 24, 10, 0)
    private val prevSat10 = LocalDateTime.of(2026, 10, 17, 10, 0)

    private fun cfg(
        enabled: Boolean = true,
        rules: List<String> = listOf("Shoes off"),
        parents: List<ParentNumber> = listOf(ParentNumber("Mom", "+15555550100"))
    ) = RulesReadingConfig(enabled, rules, emptyList(), parents)

    @Test fun satNineFiftyNineBelongsToPreviousWeek() {
        assertEquals(prevSat10, RulesReadingSchedule.currentWeekStart(LocalDateTime.of(2026, 10, 24, 9, 59)))
    }

    @Test fun satTenOclockStartsNewWeek() {
        assertEquals(sat10, RulesReadingSchedule.currentWeekStart(sat10))
    }

    @Test fun sundayAndFridayMapToExpectedWeeks() {
        assertEquals(sat10, RulesReadingSchedule.currentWeekStart(LocalDateTime.of(2026, 10, 25, 15, 0)))
        assertEquals(sat10, RulesReadingSchedule.currentWeekStart(LocalDateTime.of(2026, 10, 30, 23, 59)))
    }

    @Test fun lockActiveWhenEnabledAndNotPassed() {
        assertTrue(isLockActive(cfg(), sat10.plusHours(1), null, null))
    }

    @Test fun notLockedBeforeSaturdayTenAfterPassedLastWeek() {
        assertFalse(isLockActive(cfg(), LocalDateTime.of(2026, 10, 24, 9, 59), prevSat10, null))
    }

    @Test fun disabledOrNullConfigNeverLocks() {
        assertFalse(isLockActive(cfg(enabled = false), sat10, null, null))
        assertFalse(isLockActive(null, sat10, null, null))
    }

    @Test fun noParentNumbersMeansNoLock() {
        assertFalse(isLockActive(cfg(parents = emptyList()), sat10, null, null))
    }

    @Test fun noRulesMeansNoLock() {
        assertFalse(isLockActive(cfg(rules = emptyList()), sat10, null, null))
    }

    @Test fun passedThisWeekUnlocks() {
        assertFalse(isLockActive(cfg(), sat10.plusDays(2), sat10, null))
    }

    @Test fun parentUnlockHoldsForFifteenMinutes() {
        val unlockedAt = sat10.plusHours(5)
        assertFalse(isLockActive(cfg(), unlockedAt, null, unlockedAt))
        assertFalse(isLockActive(cfg(), unlockedAt.plusMinutes(14).plusSeconds(59), null, unlockedAt))
    }

    @Test fun parentUnlockExpiresAfterFifteenMinutes() {
        val unlockedAt = sat10.plusHours(5)
        assertTrue(isLockActive(cfg(), unlockedAt.plusMinutes(15), null, unlockedAt))
        assertTrue(isLockActive(cfg(), unlockedAt.plusHours(2), null, unlockedAt))
    }

    @Test fun parentUnlockStampedInTheFutureDoesNotUnlock() {
        // Clock wound back after unlocking must not extend the unlock.
        val unlockedAt = sat10.plusHours(5)
        assertTrue(isLockActive(cfg(), unlockedAt.minusMinutes(1), null, unlockedAt))
    }

    @Test fun inactiveReasonNamesTheExactCause() {
        assertEquals("no rules config", lockInactiveReason(null, sat10, null, null))
        assertEquals("feature off", lockInactiveReason(cfg(enabled = false), sat10, null, null))
        assertEquals("no rules entered", lockInactiveReason(cfg(rules = emptyList()), sat10, null, null))
        assertEquals("no parent numbers", lockInactiveReason(cfg(parents = emptyList()), sat10, null, null))
        assertEquals("rules passed this week", lockInactiveReason(cfg(), sat10.plusDays(1), sat10, null))
        assertEquals("parent unlock active", lockInactiveReason(cfg(), sat10.plusHours(5), null, sat10.plusHours(5)))
        assertEquals(null, lockInactiveReason(cfg(), sat10.plusHours(5), null, null))
    }

    @Test fun nextSaturdayReArmsAfterPass() {
        assertTrue(isLockActive(cfg(), sat10.plusDays(7), sat10, null))
    }
}
