package com.rtvance.lockdownlauncher

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

/** EXDATE ("skip this one occurrence") support, from the real 2026-11-02 After School / Grounded events. */
class IcsExdateTest {

    private fun ics(vararg eventLines: String) =
        "BEGIN:VCALENDAR\r\n" + eventLines.joinToString("\r\n") + "\r\nEND:VCALENDAR\r\n"

    private val afterSchoolWithExdate = ics(
        "BEGIN:VEVENT",
        "DTSTART;TZID=America/Denver:20260812T144500",
        "DTEND;TZID=America/Denver:20260812T213000",
        "RRULE:FREQ=WEEKLY;WKST=SU;BYDAY=WE,MO,TU,TH,FR",
        "EXDATE;TZID=America/Denver:20261102T144500",
        "SUMMARY:After School",
        "END:VEVENT"
    )

    @Test
    fun excludedOccurrence_isNotActive() {
        val events = parseIcsCalendar(afterSchoolWithExdate)
        // Monday 2026-11-02 18:59 -- would be active without the EXDATE.
        assertEquals(emptySet<String>(), activeEventTitles(events, LocalDateTime.of(2026, 11, 2, 18, 59)))
    }

    @Test
    fun nonExcludedOccurrence_isStillActive() {
        val events = parseIcsCalendar(afterSchoolWithExdate)
        // Tuesday 2026-11-03 18:59.
        assertEquals(setOf("After School"), activeEventTitles(events, LocalDateTime.of(2026, 11, 3, 18, 59)))
    }

    @Test
    fun excludedFirstOccurrence_isNotActive() {
        val raw = ics(
            "BEGIN:VEVENT",
            "DTSTART:20261102T060000",
            "DTEND:20261102T115900",
            "RRULE:FREQ=DAILY",
            "EXDATE:20261102T060000",
            "SUMMARY:Grounded",
            "END:VEVENT"
        )
        val events = parseIcsCalendar(raw)
        assertEquals(emptySet<String>(), activeEventTitles(events, LocalDateTime.of(2026, 11, 2, 9, 0)))
        assertEquals(setOf("Grounded"), activeEventTitles(events, LocalDateTime.of(2026, 11, 3, 9, 0)))
    }

    @Test
    fun multipleCommaSeparatedExdates_areAllHonored() {
        val raw = ics(
            "BEGIN:VEVENT",
            "DTSTART:20261101T060000",
            "DTEND:20261101T115900",
            "RRULE:FREQ=DAILY",
            "EXDATE:20261102T060000,20261103T060000",
            "SUMMARY:Grounded",
            "END:VEVENT"
        )
        val events = parseIcsCalendar(raw)
        assertEquals(emptySet<String>(), activeEventTitles(events, LocalDateTime.of(2026, 11, 2, 9, 0)))
        assertEquals(emptySet<String>(), activeEventTitles(events, LocalDateTime.of(2026, 11, 3, 9, 0)))
        assertEquals(setOf("Grounded"), activeEventTitles(events, LocalDateTime.of(2026, 11, 4, 9, 0)))
    }
}
