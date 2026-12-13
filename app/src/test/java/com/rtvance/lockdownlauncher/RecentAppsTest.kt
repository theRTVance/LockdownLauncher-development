package com.rtvance.lockdownlauncher

import org.junit.Assert.assertEquals
import org.junit.Test

class RecentAppsTest {
    @Test
    fun launch_movesToFront_andOldestRotatesOut() {
        var h = emptyList<String>()
        for (p in listOf("a", "b", "c", "d", "e")) h = historyAfterLaunch(h, p, 4)
        assertEquals(listOf("e", "d", "c", "b"), h)
        assertEquals(listOf("c", "e", "d", "b"), historyAfterLaunch(h, "c", 4))
    }

    @Test
    fun pick_onlyAllowedInstalledAndNotSelf() {
        val h = listOf("self", "blocked", "a", "gone", "b", "c", "d", "e")
        val got = pickRecentApps(h, setOf("self", "a", "gone", "b", "c", "d", "e"), { it != "gone" }, "self", 4)
        assertEquals(listOf("a", "b", "c", "d"), got)
    }

    @Test
    fun pick_blockedAppReturnsWhenAllowedAgain() {
        val h = listOf("a", "b")
        assertEquals(listOf("b"), pickRecentApps(h, setOf("b"), { true }, "self"))
        assertEquals(listOf("a", "b"), pickRecentApps(h, setOf("a", "b"), { true }, "self"))
    }
}
