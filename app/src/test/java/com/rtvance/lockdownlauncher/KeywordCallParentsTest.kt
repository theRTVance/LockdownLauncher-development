package com.rtvance.lockdownlauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Per-keyword "call parents instead of Phone/Texts" toggle (2026-11-02). The JSON key is the
 * optional `call_parents`. Absent means "use the default", which is ON only for a keyword named
 * Grounded, so a phone whose bundle predates the parent-app toggle keeps working as before.
 */
class KeywordCallParentsTest {

    private fun mapping(ruleJson: String) =
        parseKeywordMapping("""{"profile_name":"Alex","rules":[$ruleJson]}""")!!

    @Test
    fun absentFlag_parsesAsNull() {
        val rule = mapping("""{"keyword":"School","role":"base","allowed_categories":["school"]}""").rules[0]
        assertNull(rule.callParents)
    }

    @Test
    fun explicitTrueAndFalse_areParsed() {
        val t = mapping("""{"keyword":"School","role":"base","allowed_categories":[],"call_parents":true}""").rules[0]
        val f = mapping("""{"keyword":"Grounded","role":"override","allowed_categories":[],"call_parents":false}""").rules[0]
        assertEquals(true, t.callParents)
        assertEquals(false, f.callParents)
    }

    @Test
    fun serializeRoundTrip_preservesNullVersusValue() {
        val original = KeywordMapping("Alex", listOf(
            KeywordRule("A", KeywordRole.BASE, emptyList(), callParents = null),
            KeywordRule("B", KeywordRole.BASE, emptyList(), callParents = true),
            KeywordRule("C", KeywordRole.BASE, emptyList(), callParents = false)
        ))
        val back = parseKeywordMapping(serializeKeywordMapping(original))!!
        assertEquals(listOf(null, true, false), back.rules.map { it.callParents })
    }

    @Test
    fun explicitFlag_winsForAnyKeyword() {
        assertTrue(ruleCallsParents(KeywordRule("School", KeywordRole.BASE, emptyList(), callParents = true)))
        assertFalse(ruleCallsParents(KeywordRule("Grounded", KeywordRole.OVERRIDE, emptyList(), callParents = false)))
    }

    @Test
    fun noFlag_defaultsOnOnlyForGrounded() {
        assertTrue(ruleCallsParents(KeywordRule("Grounded", KeywordRole.OVERRIDE, emptyList())))
        assertTrue(ruleCallsParents(KeywordRule("grounded", KeywordRole.OVERRIDE, emptyList())))
        assertFalse(ruleCallsParents(KeywordRule("School", KeywordRole.BASE, emptyList())))
    }

    @Test
    fun noActiveRule_isFalse() {
        assertFalse(ruleCallsParents(null))
    }
}
