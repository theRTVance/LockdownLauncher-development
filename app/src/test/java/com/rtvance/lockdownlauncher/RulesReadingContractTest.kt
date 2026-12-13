package com.rtvance.lockdownlauncher

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parses a bundle produced by the REAL desktop serializer (src/test/resources/
 * rules_reading_bundle.json, generated from config/user_config_bundle.py) so the two halves can't
 * drift apart silently. Regenerate the fixture if the desktop contract changes.
 */
class RulesReadingContractTest {
    @Test fun desktopBundleRulesReadingParsesOnAndroid() {
        val text = javaClass.classLoader!!.getResource("rules_reading_bundle.json")!!.readText()
        val raw = JSONObject(text).getJSONObject("rules_reading").toString()
        val cfg = parseRulesReadingConfig(raw)!!
        assertTrue(cfg.enabled)
        assertEquals(listOf("this", "is wo rules", "Shoes off"), cfg.allRules)
        assertEquals(ParentNumber("Mom", "+15555550100"), cfg.parentNumbers.single())
    }
}
