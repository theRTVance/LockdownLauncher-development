package com.rtvance.lockdownlauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChoresDueRuleTest {

    private fun rule(keyword: String, role: KeywordRole, allowAll: Boolean = false) =
        KeywordRule(keyword = keyword, role = role, allowedCategories = emptyList(), allowAll = allowAll)

    private val mapping = KeywordMapping(
        "Alex",
        listOf(rule("Chores Due", KeywordRole.OVERRIDE), rule("Grounded", KeywordRole.OVERRIDE), rule("School", KeywordRole.BASE))
    )

    @Test
    fun choreLocked_choresDueWinsEvenOverGrounded() {
        assertEquals("Chores Due", resolveActiveRule(setOf("Grounded", "School"), mapping, choreLocked = true)!!.keyword)
    }

    @Test
    fun notLocked_choresDueIsNeverMatchedAgainstTheCalendar() {
        assertEquals("Grounded", resolveActiveRule(setOf("Grounded"), mapping, choreLocked = false)!!.keyword)
        // Even an event literally titled "Chores Due" does not activate it when the server says unlocked.
        assertNull(resolveActiveRule(setOf("Chores Due"), KeywordMapping("x", listOf(rule("Chores Due", KeywordRole.OVERRIDE))), choreLocked = false))
    }

    @Test
    fun locked_withoutAChoresDueRule_fallsBackToNormalWinner() {
        val old = KeywordMapping("Alex", listOf(rule("School", KeywordRole.BASE)))
        assertEquals("School", resolveActiveRule(setOf("School"), old, choreLocked = true)!!.keyword)
        assertNull(choresDueRule(old))
    }

    @Test
    fun choresDueLookupIsCaseInsensitive() {
        assertNotNull(choresDueRule(KeywordMapping("x", listOf(rule("  chores due ", KeywordRole.OVERRIDE)))))
    }

    @Test
    fun allowAll_roundTripsThroughJson_andDefaultsFalse() {
        val m = KeywordMapping("Alex", listOf(rule("Sick", KeywordRole.OVERRIDE, allowAll = true), rule("School", KeywordRole.BASE)))
        val back = parseKeywordMapping(serializeKeywordMapping(m))!!
        assertTrue(back.rules[0].allowAll)
        assertFalse(back.rules[1].allowAll)
        val old = parseKeywordMapping("""{"profile_name":"A","rules":[{"keyword":"School","role":"base","allowed_categories":[]}]}""")!!
        assertFalse(old.rules[0].allowAll)
    }

    @Test
    fun tabletAllowAll_onlyWhenNothingIsScheduled() {
        val school = rule("School", KeywordRole.BASE)
        assertTrue(allowsEveryAppNow(true, true, null))
        assertTrue(allowsEveryAppNow(true, true, rule("Unscheduled Time", KeywordRole.BASE)))
        assertFalse(allowsEveryAppNow(true, true, school)) // School is School on a tablet too
        assertFalse(allowsEveryAppNow(true, false, null))  // phones ignore the flag
        assertFalse(allowsEveryAppNow(false, true, null))
    }

    @Test
    fun ruleAllowAll_winsRegardlessOfDevice() {
        assertTrue(allowsEveryAppNow(false, false, rule("Sick", KeywordRole.OVERRIDE, allowAll = true)))
    }

    @Test
    fun ruleTabletAllowAll_opensOnlyOnATablet() {
        val afterSchool = KeywordRule(keyword = "After School", role = KeywordRole.BASE, allowedCategories = emptyList(), tabletAllowAll = true)
        assertTrue(allowsEveryAppNow(false, true, afterSchool))
        assertFalse(allowsEveryAppNow(false, false, afterSchool)) // her phone keeps the normal rule
        val back = parseKeywordMapping(serializeKeywordMapping(KeywordMapping("A", listOf(afterSchool))))!!
        assertTrue(back.rules[0].tabletAllowAll)
    }
}
