package com.rtvance.lockdownlauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WordMatcherTest {
    @Test fun identicalIsOne() {
        assertEquals(1.0, WordMatcher.accuracy("no phones at dinner", "no phones at dinner"), 0.0001)
    }

    @Test fun caseAndPunctuationIgnored() {
        assertEquals(1.0, WordMatcher.accuracy("No phones after 9pm!", "no phones after 9pm"), 0.0001)
    }

    @Test fun oneWrongWordOfTenIsBelowThreshold() {
        val a = WordMatcher.accuracy("a b c d e f g h i j", "a b c d e f g h i x")
        assertEquals(0.9, a, 0.0001)
        assertTrue(a < WordMatcher.PASS_THRESHOLD)
    }

    @Test fun oneWrongWordOfTwentyPasses() {
        val exp = (1..20).joinToString(" ") { "w$it" }
        val spoken = (1..19).joinToString(" ") { "w$it" } + " zzz"
        assertTrue(WordMatcher.accuracy(exp, spoken) >= WordMatcher.PASS_THRESHOLD)
    }

    @Test fun dictatedTimeFormatsStillMatch() {
        // Dictation typically writes "9 p.m." / "9 PM" for a rule typed "9pm".
        val rule = "No phones after 9pm!"
        assertEquals(1.0, WordMatcher.accuracy(rule, "no phones after 9 p.m."), 0.0001)
        assertEquals(1.0, WordMatcher.accuracy(rule, "No phones after 9 PM"), 0.0001)
        assertEquals(1.0, WordMatcher.accuracy("Bed at 9:00", "bed at 9:00"), 0.0001)
    }

    @Test fun allPunctuationIsIgnored() {
        assertEquals(1.0, WordMatcher.accuracy("No phones, at dinner; ever! (really?)", "no phones at dinner ever really"), 0.0001)
    }

    @Test fun curlyAndStraightApostrophesMatch() {
        assertEquals(1.0, WordMatcher.accuracy("Don’t run inside", "don't run inside"), 0.0001)
    }

    @Test fun emptySpokenIsZero() {
        assertEquals(0.0, WordMatcher.accuracy("shoes off", ""), 0.0001)
    }

    @Test fun extraSpokenWordsPenalized() {
        assertTrue(WordMatcher.accuracy("shoes off", "shoes off please and thank you") < 0.9)
    }
}
