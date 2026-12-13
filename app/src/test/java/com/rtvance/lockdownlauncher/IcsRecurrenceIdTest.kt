package com.rtvance.lockdownlauncher

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

/**
 * Regression for 2026-11-02: editing ONE occurrence of a recurring Google Calendar event makes
 * Google emit an override entry (same UID, RECURRENCE-ID) beside the recurring master, whose own
 * lines are unchanged. The master kept making Grounded active until 01:59 even though the parent
 * had ended that occurrence at 20:00. These are the real entries from that feed.
 */
class IcsRecurrenceIdTest {

    private val feed = "BEGIN:VCALENDAR\r\n" +
        "BEGIN:VEVENT\r\n" +
        "DTSTART;TZID=America/Denver:20261102T080000\r\n" +
        "DTEND;TZID=America/Denver:20261102T200000\r\n" +
        "UID:3g4lbqebl696pnisrmq5dobp6k@google.com\r\n" +
        "RECURRENCE-ID;TZID=America/Denver:20261102T080000\r\n" +
        "SUMMARY:Grounded\r\n" +
        "END:VEVENT\r\n" +
        "BEGIN:VEVENT\r\n" +
        "DTSTART;TZID=America/Denver:20261102T080000\r\n" +
        "DTEND;TZID=America/Denver:20261103T015900\r\n" +
        "RRULE:FREQ=DAILY;UNTIL=20261103T065959Z\r\n" +
        "UID:3g4lbqebl696pnisrmq5dobp6k@google.com\r\n" +
        "SUMMARY:Grounded\r\n" +
        "END:VEVENT\r\n" +
        "END:VCALENDAR\r\n"

    @Test
    fun overriddenOccurrence_endsAtTheOverrideTime_notTheMasters() {
        val events = parseIcsCalendar(feed)
        // 20:47 on Nov 2: the override ended at 20:00, so Grounded must NOT be active.
        assertEquals(emptySet<String>(), activeEventTitles(events, LocalDateTime.of(2026, 11, 2, 20, 47)))
    }

    @Test
    fun overrideItself_isStillActiveWhileItRuns() {
        val events = parseIcsCalendar(feed)
        assertEquals(setOf("Grounded"), activeEventTitles(events, LocalDateTime.of(2026, 11, 2, 15, 0)))
    }

    @Test
    fun otherOccurrences_ofTheMaster_areUnaffected() {
        val raw = feed.replace("UNTIL=20261103T065959Z", "UNTIL=20261107T065959Z")
        val events = parseIcsCalendar(raw)
        // Nov 3 at 09:00 is a normal occurrence of the daily master (08:00 -> next day 01:59).
        assertEquals(setOf("Grounded"), activeEventTitles(events, LocalDateTime.of(2026, 11, 3, 9, 0)))
    }

    @Test
    fun overrideWithDifferentUid_doesNotSuppressOtherEvents() {
        val other = feed.replaceFirst("UID:3g4lbqebl696pnisrmq5dobp6k@google.com", "UID:someone-else@google.com")
        val events = parseIcsCalendar(other)
        // Different UIDs: the master is untouched and still active at 20:47.
        assertEquals(setOf("Grounded"), activeEventTitles(events, LocalDateTime.of(2026, 11, 2, 20, 47)))
    }
}
