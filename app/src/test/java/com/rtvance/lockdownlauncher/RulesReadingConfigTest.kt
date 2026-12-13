package com.rtvance.lockdownlauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesReadingConfigTest {
    @Test fun parsesContractShape() {
        val json = """{"enabled":true,"phone_rules":["No phone at dinner"],"house_rules":["Shoes off"],
            "parent_numbers":[{"label":"Mom","number":"+15555550100"}]}"""
        val cfg = parseRulesReadingConfig(json)!!
        assertTrue(cfg.enabled)
        assertEquals(listOf("No phone at dinner", "Shoes off"), cfg.allRules)
        assertEquals(ParentNumber("Mom", "+15555550100"), cfg.parentNumbers.single())
    }

    @Test fun blankRulesAndNumbersAreDropped() {
        val json = """{"enabled":true,"phone_rules":["  ","a b"],"house_rules":[""],
            "parent_numbers":[{"label":"Dad","number":"  "}]}"""
        val cfg = parseRulesReadingConfig(json)!!
        assertEquals(listOf("a b"), cfg.allRules)
        assertTrue(cfg.parentNumbers.isEmpty())
    }

    @Test fun malformedJsonIsNull() {
        assertNull(parseRulesReadingConfig("{not json"))
    }

    @Test fun missingParentNumbersIsEmptyList() {
        val cfg = parseRulesReadingConfig("""{"enabled":false,"phone_rules":[],"house_rules":[]}""")
        assertNotNull(cfg)
        assertFalse(cfg!!.enabled)
        assertTrue(cfg.parentNumbers.isEmpty())
    }
}
