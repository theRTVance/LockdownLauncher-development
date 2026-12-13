package com.rtvance.lockdownlauncher

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Unit tests for [syncHealthTierForElapsedMillis]'s tier-boundary math — the one piece of the
 * 2026-08-01 sync-health escalation ladder that's a plain, Context-free pure function, per the
 * design spec's Testing section ("straightforward unit-testable: given a fixed 'now', assert
 * tier 0/1/2 boundaries at 23h59m/24h/71h59m/72h").
 */
class SyncHealthTierTest {

    @Test
    fun justBefore24Hours_isNone() {
        val elapsed = TimeUnit.HOURS.toMillis(24) - 1
        assertEquals(SyncHealthTier.NONE, syncHealthTierForElapsedMillis(elapsed))
    }

    @Test
    fun exactly24Hours_isWarning() {
        val elapsed = TimeUnit.HOURS.toMillis(24)
        assertEquals(SyncHealthTier.WARNING, syncHealthTierForElapsedMillis(elapsed))
    }

    @Test
    fun justBefore72Hours_isWarning() {
        val elapsed = TimeUnit.HOURS.toMillis(72) - 1
        assertEquals(SyncHealthTier.WARNING, syncHealthTierForElapsedMillis(elapsed))
    }

    @Test
    fun exactly72Hours_isRestricted() {
        val elapsed = TimeUnit.HOURS.toMillis(72)
        assertEquals(SyncHealthTier.RESTRICTED, syncHealthTierForElapsedMillis(elapsed))
    }

    @Test
    fun wellPast72Hours_isRestricted() {
        val elapsed = TimeUnit.DAYS.toMillis(10)
        assertEquals(SyncHealthTier.RESTRICTED, syncHealthTierForElapsedMillis(elapsed))
    }

    @Test
    fun zeroElapsed_isNone() {
        assertEquals(SyncHealthTier.NONE, syncHealthTierForElapsedMillis(0L))
    }
}
