package com.rtvance.lockdownlauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The chore backend's per-child reply must never lock or unlock the wrong child. */
class ChoreStatusTest {

    @Test
    fun lockedReply_parses() {
        val s = parseChoreStatus("""{"child":"Alex","pastdue":2,"locked":true}""", "Alex")
        assertNotNull(s)
        assertEquals(2, s!!.pastDue)
        assertTrue(s.locked)
    }

    @Test
    fun zeroPastDue_isUnlocked() {
        val s = parseChoreStatus("""{"child":"Sam","pastdue":0,"locked":false}""", "Sam")
        assertFalse(s!!.locked)
    }

    @Test
    fun childNameMatchIsCaseInsensitive() {
        assertNotNull(parseChoreStatus("""{"child":"sam","pastdue":1,"locked":true}""", "Sam"))
    }

    @Test
    fun replyForAnotherChild_isRejected() {
        // Alex is locked; this device belongs to Sam -- must not apply.
        assertNull(parseChoreStatus("""{"child":"Alex","pastdue":2,"locked":true}""", "Sam"))
    }

    @Test
    fun missingLocked_fallsBackToPastDue() {
        assertTrue(parseChoreStatus("""{"child":"Alex","pastdue":1}""", "Alex")!!.locked)
        assertFalse(parseChoreStatus("""{"child":"Alex","pastdue":0}""", "Alex")!!.locked)
    }

    @Test
    fun allChildrenSummaryReply_isRejected() {
        // The no-?child= form: {"Alex":2,"Sam":0} has no "child" field.
        assertNull(parseChoreStatus("""{"Alex":2,"Sam":0}""", "Alex"))
    }

    @Test
    fun garbage_isRejected() {
        assertNull(parseChoreStatus(null, "Alex"))
        assertNull(parseChoreStatus("", "Alex"))
        assertNull(parseChoreStatus("<html>404</html>", "Alex"))
        assertNull(parseChoreStatus("""{"child":"Alex"}""", "Alex"))
        assertNull(parseChoreStatus("""{"child":"Alex","pastdue":-1}""", "Alex"))
        assertNull(parseChoreStatus("""{"child":"Alex","pastdue":null}""", "Alex"))
    }
}
