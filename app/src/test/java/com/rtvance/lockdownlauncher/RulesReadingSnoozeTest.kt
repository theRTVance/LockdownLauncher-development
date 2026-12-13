package com.rtvance.lockdownlauncher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesReadingSnoozeTest {
    @Test fun notSnoozedByDefault() {
        assertFalse(RulesReadingSnooze.isSnoozed(nowMillis = 1_000L))
        RulesReadingSnooze.clear()
    }

    @Test fun snoozedUntilTheWindowEnds() {
        RulesReadingSnooze.snooze(minutes = 30, nowMillis = 1_000L)
        assertTrue(RulesReadingSnooze.isSnoozed(nowMillis = 1_000L + 29 * 60_000L))
        assertFalse(RulesReadingSnooze.isSnoozed(nowMillis = 1_000L + 30 * 60_000L))
        RulesReadingSnooze.clear()
    }
}
