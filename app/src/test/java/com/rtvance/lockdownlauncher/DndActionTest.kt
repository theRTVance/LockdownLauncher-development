package com.rtvance.lockdownlauncher

import android.app.NotificationManager.INTERRUPTION_FILTER_ALL as ALL
import android.app.NotificationManager.INTERRUPTION_FILTER_NONE as NONE
import android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY as PRIORITY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Per-rule Do Not Disturb action (2026-11-05): parse/default and the apply decision. */
class DndActionTest {

    private fun rule(json: String) = parseKeywordMapping(
        """{"profile_name":"Alex","rules":[{"keyword":"School","role":"base","allowed_categories":[]$json}]}"""
    )!!.rules[0]

    @Test
    fun absentOrUnknown_isLeave() {
        assertEquals(DndAction.LEAVE, rule("").dndAction)
        assertEquals(DndAction.LEAVE, rule(""","dnd_action":"bogus"""").dndAction)
    }

    @Test
    fun eachValue_parsesAndRoundTrips() {
        for (a in DndAction.values()) {
            val parsed = rule(""","dnd_action":"${a.jsonValue}"""")
            assertEquals(a, parsed.dndAction)
            val back = parseKeywordMapping(serializeKeywordMapping(KeywordMapping("Alex", listOf(parsed))))!!
            assertEquals(a, back.rules[0].dndAction)
        }
    }

    @Test
    fun leave_neverTouchesDnd() {
        assertNull(dndFilterToApply(DndAction.LEAVE, true, ALL, false))
        assertNull(dndFilterToApply(DndAction.LEAVE, false, NONE, false))
    }

    @Test
    fun enforce_reappliesOnlyWhenDifferent() {
        assertEquals(NONE, dndFilterToApply(DndAction.ENFORCE, false, ALL, true))
        assertNull(dndFilterToApply(DndAction.ENFORCE, false, NONE, true))
        assertEquals(PRIORITY, dndFilterToApply(DndAction.ENFORCE, true, ALL, false))
    }

    @Test
    fun once_appliesOnlyTheFirstTime() {
        assertEquals(PRIORITY, dndFilterToApply(DndAction.ONCE, true, ALL, false))
        // She turned it off mid-rule: already applied, so leave it off.
        assertNull(dndFilterToApply(DndAction.ONCE, true, ALL, true))
    }

    @Test
    fun offOnce_setsAllOnce() {
        assertEquals(ALL, dndFilterToApply(DndAction.OFF_ONCE, false, NONE, false))
        assertNull(dndFilterToApply(DndAction.OFF_ONCE, false, NONE, true))
    }
}
