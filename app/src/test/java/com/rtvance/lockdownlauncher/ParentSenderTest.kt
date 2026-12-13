package com.rtvance.lockdownlauncher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Texts from the parents in the rules-reading call-a-parent list are never removed. Matching is by
 * PHONE NUMBER ONLY (last 10 digits). A notification never carries the number itself, so the
 * listener resolves the sender's contact to numbers first (READ_CONTACTS, sender only) and passes
 * those numbers in here. Names never match.
 */
class ParentSenderTest {

    private val parents = listOf(ParentNumber("Daddy", "+1 (555) 010-2000"), ParentNumber("Mommy", "555-010-3000"))

    @Test
    fun matchesByNumber_ignoringFormattingAndCountryCode() {
        assertTrue(isParentSender(listOf("tel:+15550102000"), parents))
        assertTrue(isParentSender(listOf("(555) 010-3000"), parents))
        assertTrue(isParentSender(listOf("+1 555-010-2000"), parents))
    }

    @Test
    fun anyOfSeveralNumbersForTheSameContact_matches() {
        assertTrue(isParentSender(listOf("555-999-8888", "(555) 010-2000"), parents))
    }

    @Test
    fun names_neverMatch() {
        assertFalse(isParentSender(listOf("Mommy"), parents))
        assertFalse(isParentSender(listOf("  daddy "), parents))
        assertFalse(isParentSender(listOf("R.T. \"Daddy\" Vance"), parents))
    }

    @Test
    fun otherNumbers_areNotParents() {
        assertFalse(isParentSender(listOf("tel:+15559998888"), parents))
        assertFalse(isParentSender(listOf("555-010-2001"), parents))
    }

    @Test
    fun blankOrEmpty_isNotAParent() {
        assertFalse(isParentSender(emptyList(), parents))
        assertFalse(isParentSender(listOf("", "  "), parents))
        assertFalse(isParentSender(listOf("5550102000"), emptyList()))
    }

    @Test
    fun shortNumbers_neverMatch() {
        // "911" or a short code must not collide with a real 10-digit parent number, and a parent
        // entry with fewer than 10 digits never matches anything.
        assertFalse(isParentSender(listOf("911"), parents))
        assertFalse(isParentSender(listOf("5550"), listOf(ParentNumber("Daddy", "5550"))))
    }

    @Test
    fun contactLookupKey_isExtractedFromTheContactUri() {
        assertTrue(contactLookupKey("content://com.android.contacts/contacts/lookup/3152i4bb197fd0eb39aa6.1782r39/39") == "3152i4bb197fd0eb39aa6.1782r39")
        assertTrue(contactLookupKey("tel:+15550102000") == null)
        assertTrue(contactLookupKey("") == null)
    }
}
