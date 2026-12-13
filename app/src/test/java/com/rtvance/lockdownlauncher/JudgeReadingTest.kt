package com.rtvance.lockdownlauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JudgeReadingTest {
    private val rules = listOf("Do not spam messages.", "I will Text when I leave and when I arrive", "Do Not Lie")

    /** Scores come from a table keyed by the heard sentence; anything unlisted scores 0. */
    private fun sim(vararg scores: Triple<String, String, Double>) = object : SentenceSimilarity {
        override fun similarity(a: String, b: String): Double =
            scores.firstOrNull { (x, y, _) -> (x == a && y == b) || (x == b && y == a) }?.third ?: 0.0
    }

    @Test fun wordMatchPassesWithoutTheModel() {
        val v = judgeReading(null, rules[0], "do not spam messages", rules)
        assertTrue(v.passed)
        assertEquals("words match", v.reason)
        assertNull(v.gist)
    }

    @Test fun differentWordsSameMeaningPasses() {
        val heard = "I will not send excessive messages"
        val s = sim(Triple(rules[0], heard, 0.90))
        val v = judgeReading(s, rules[0], heard, rules)
        assertTrue(v.reason, v.passed)
    }

    @Test fun meaningPassMarkIsEightyFivePercent() {
        assertEquals(0.85, GIST_PASS_THRESHOLD, 0.0)
        val heard = "I promise not to flood people with texts"
        assertTrue(judgeReading(sim(Triple(rules[0], heard, 0.85)), rules[0], heard, rules).passed)
        assertFalse(judgeReading(sim(Triple(rules[0], heard, 0.84)), rules[0], heard, rules).passed)
    }

    @Test fun belowThresholdFails() {
        val heard = "I like bananas"
        val v = judgeReading(sim(Triple(rules[0], heard, GIST_PASS_THRESHOLD - 0.01)), rules[0], heard, rules)
        assertFalse(v.passed)
    }

    @Test fun negationMismatchFailsEvenWhenSimilar() {
        val heard = "I will send lots of messages"
        val v = judgeReading(sim(Triple(rules[0], heard, 0.97)), rules[0], heard, rules)
        assertFalse(v.passed)
        assertTrue(v.reason, v.reason.contains("not/no"))
    }

    @Test fun readingADifferentRuleFails() {
        val heard = "never tell a lie"
        val s = sim(Triple(rules[0], heard, 0.88), Triple(rules[2], heard, 0.95))
        val v = judgeReading(s, rules[0], heard, rules)
        assertFalse(v.passed)
        assertEquals("closer to a different rule", v.reason)
    }

    @Test fun duplicateRuleTextDoesNotCountAsADifferentRule() {
        val dup = listOf(rules[0], rules[0])
        val heard = "no spamming please not ever"
        val v = judgeReading(sim(Triple(rules[0], heard, 0.90)), rules[0], heard, dup)
        assertTrue(v.reason, v.passed)
    }

    @Test fun negationDetectionHandlesContractionsAndCurlyApostrophes() {
        assertTrue(hasNegation("Don’t spam"))
        assertTrue(hasNegation("you cannot lie"))
        assertFalse(hasNegation("I will text when I leave"))
    }

    @Test fun noModelAndNoWordMatchFailsSafely() {
        val v = judgeReading(null, rules[0], "something else entirely", rules)
        assertFalse(v.passed)
        assertEquals("meaning check unavailable", v.reason)
    }
}
