package com.rtvance.lockdownlauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Regression tests for the 2026-11-02 live-device bug: an "After School" event also activated the
 * "School" rule (plain substring match), whose silent_mode/allow_priority_calls then won ringer
 * resolution by list order and kept re-enabling Do Not Disturb on every onResume().
 */
class KeywordMatchingTest {

    private val school = KeywordRule("School", KeywordRole.BASE, listOf("school"), silentMode = true, allowPriorityCalls = true, allowedPackages = listOf("cal"))
    private val afterSchool = KeywordRule("After School", KeywordRole.BASE, listOf("afterhours"), allowedPackages = listOf("yt"))
    private val beforeSchool = KeywordRule("Before School", KeywordRole.OVERRIDE, listOf("before school"), allowedPackages = listOf("tasks"))
    private val sick = KeywordRule("Sick", KeywordRole.OVERRIDE, listOf("core"), allowedPackages = listOf("sickapp"))
    private val grounded = KeywordRule("Grounded", KeywordRole.OVERRIDE, listOf("grounded"), allowedPackages = listOf("g"))
    private val mapping = KeywordMapping("Alex", listOf(school, afterSchool, beforeSchool, sick, grounded))
    private val whitelist = Whitelist("Alex", emptyList())

    @Test
    fun afterSchoolEvent_doesNotActivateSchoolRule() {
        val winner = resolveWinningRuleForSlots(setOf("After School"), mapping)
        assertEquals("After School", winner?.keyword)
        assertEquals(setOf("yt"), resolveAllowedAppPackages(setOf("After School"), mapping, whitelist))
    }

    @Test
    fun plainSchoolEvent_stillActivatesSchoolRule() {
        assertEquals("School", resolveWinningRuleForSlots(setOf("School"), mapping)?.keyword)
    }

    @Test
    fun schoolWithSuffix_stillActivatesSchoolRule() {
        assertEquals("School", resolveWinningRuleForSlots(setOf("School - half day"), mapping)?.keyword)
    }

    @Test
    fun beforeSchoolOverride_doesNotAlsoActivateSchool() {
        assertEquals(setOf("tasks"), resolveAllowedAppPackages(setOf("Before School"), mapping, whitelist))
    }

    @Test
    fun independentKeywordsInOneTitle_areBothKept() {
        // "sick" is not a substring of "after school", so it must still match alongside it.
        val winner = resolveWinningRuleForSlots(setOf("Sick day after school"), mapping)
        assertEquals("Sick", winner?.keyword)
    }

    @Test
    fun separateEvents_schoolAndAfterSchoolBothActive_bothRulesStillMatch() {
        // Two distinct events, one titled exactly "School": the School rule is legitimately active.
        val packages = resolveAllowedAppPackages(setOf("School", "After School"), mapping, whitelist)
        assertEquals(setOf("cal", "yt"), packages)
    }

    @Test
    fun groundedOverride_replacesAfterSchoolApps() {
        val packages = resolveAllowedAppPackages(setOf("Grounded", "After School"), mapping, whitelist)
        assertEquals(setOf("g"), packages)
    }

    @Test
    fun nothingActive_noWinnerWithoutUnscheduledRule() {
        assertNull(resolveWinningRuleForSlots(emptySet(), mapping))
    }
}
