package com.rtvance.lockdownlauncher

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** A single parsed VEVENT: title + its first occurrence's start/end, plus an optional recurrence rule. */
data class IcsEvent(
    val title: String,
    val start: LocalDateTime,
    val end: LocalDateTime,
    val recurrence: IcsRecurrence?,
    /** Occurrence start times the calendar says to SKIP (RFC 5545 EXDATE). Compared by date. */
    val excludedStarts: Set<LocalDateTime> = emptySet(),
    /** iCalendar UID; an override entry shares its recurring master's UID. */
    val uid: String? = null,
    /** Set only on an override entry (RECURRENCE-ID): the original start of the occurrence it replaces. */
    val recurrenceIdStart: LocalDateTime? = null
)

/**
 * A deliberately narrow subset of RFC 5545's RRULE, covering only what real-world family/school
 * schedules built through an ordinary calendar app's UI actually produce: daily or weekly
 * recurrence, an optional day-of-week filter (weekly only), and an optional end date.
 *
 * EXDATE (skip one occurrence) IS supported as of 2026-11-02 -- a parent deleting "just today's"
 * After School/Grounded in the calendar app produces one, and ignoring it kept the lock running
 * for an occurrence the parent had removed.
 *
 * NOT supported (a documented limitation, not a bug): FREQ=MONTHLY/YEARLY, COUNT-based
 * termination, RDATE additions, BYSETPOS, or any other RRULE part. An unsupported FREQ
 * means the event is simply treated as non-recurring (only its first occurrence matters). An
 * unsupported part on an otherwise-supported DAILY/WEEKLY rule (e.g. COUNT alongside FREQ=WEEKLY)
 * is just ignored, meaning the event recurs for LONGER than intended, never shorter — the
 * fail-safe direction for a parental-lockdown feature (better a schedule locks a little too much
 * than not enough).
 */
data class IcsRecurrence(
    val frequency: Frequency,
    val interval: Int,
    val byDay: Set<DayOfWeek>?,
    val until: LocalDateTime?
) {
    enum class Frequency { DAILY, WEEKLY }
}

private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")
private val DATE_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

/**
 * Parses raw ICS (iCalendar) text into a list of [IcsEvent]s. Never throws — returns an empty
 * list on any malformed input, matching this codebase's "never crash the HOME launcher"
 * discipline; a malformed/unreachable lockdown calendar should degrade to "no special context
 * detected" (the plain default-locked grid), not crash.
 *
 * Handles RFC 5545 line folding (continuation lines starting with a space/tab) and both CRLF
 * and bare-LF line endings, since real-world ICS feeds are inconsistent about this.
 *
 * Timezone handling is intentionally simple: a trailing `Z` (UTC) is converted to the device's
 * local time zone for comparison against "now"; a `TZID` param or a floating (no zone marker)
 * time is treated as already being device-local wall-clock time. This is correct for the
 * expected common case (the family's shared calendar and the child's device are in the same
 * time zone) and only wrong if a parent authors an event while traveling in a different zone —
 * an accepted, documented simplification rather than pulling in a full IANA time zone database
 * dependency for an edge case.
 */
fun parseIcsCalendar(raw: String): List<IcsEvent> {
    return try {
        val lines = unfoldLines(raw)
        val events = mutableListOf<IcsEvent>()

        var inEvent = false
        var summary: String? = null
        var dtStart: LocalDateTime? = null
        var dtEnd: LocalDateTime? = null
        var rrule: IcsRecurrence? = null
        var exdates = mutableSetOf<LocalDateTime>()
        var uid: String? = null
        var recurrenceId: LocalDateTime? = null

        for (line in lines) {
            when {
                line == "BEGIN:VEVENT" -> {
                    inEvent = true
                    summary = null
                    dtStart = null
                    dtEnd = null
                    rrule = null
                    exdates = mutableSetOf()
                    uid = null
                    recurrenceId = null
                }
                line == "END:VEVENT" -> {
                    if (inEvent) {
                        val start = dtStart
                        val end = dtEnd
                        if (summary != null && start != null && end != null && end.isAfter(start)) {
                            events.add(IcsEvent(summary, start, end, rrule, exdates.toSet(), uid, recurrenceId))
                        }
                    }
                    inEvent = false
                }
                inEvent && line.startsWith("SUMMARY") -> summary = propertyValue(line)
                inEvent && line.startsWith("DTSTART") -> dtStart = parseIcsDateTime(line)
                inEvent && line.startsWith("DTEND") -> dtEnd = parseIcsDateTime(line)
                inEvent && line.startsWith("RRULE") -> rrule = parseRRule(propertyValue(line))
                inEvent && line.startsWith("EXDATE") -> exdates.addAll(parseExdates(line))
                inEvent && line.startsWith("UID") -> uid = propertyValue(line)
                inEvent && line.startsWith("RECURRENCE-ID") -> recurrenceId = parseIcsDateTime(line)
            }
        }

        applyRecurrenceOverrides(events)
    } catch (e: Exception) {
        emptyList()
    }
}

/**
 * Returns the titles of every event in [events] with an occurrence (base or recurring) whose
 * time range contains [now].
 */
fun activeEventTitles(events: List<IcsEvent>, now: LocalDateTime): Set<String> {
    return events.filter { isEventActiveAt(it, now) }.map { it.title }.toSet()
}

private fun isEventActiveAt(event: IcsEvent, now: LocalDateTime): Boolean {
    if (!now.isBefore(event.start) && now.isBefore(event.end) && !isExcluded(event, event.start.toLocalDate())) {
        return true // the base (first) occurrence
    }

    val recurrence = event.recurrence ?: return false
    if (now.isBefore(event.start)) return false
    if (recurrence.until != null && now.isAfter(recurrence.until)) return false

    val eventStartDate = event.start.toLocalDate()
    val nowDate = now.toLocalDate()
    val nowTime = now.toLocalTime()
    val startTime = event.start.toLocalTime()
    val endTime = event.end.toLocalTime()

    return if (endTime.isAfter(startTime)) {
        dateMatchesRecurrence(recurrence, eventStartDate, nowDate) && !isExcluded(event, nowDate) &&
            !nowTime.isBefore(startTime) && nowTime.isBefore(endTime)
    } else {
        // Fixed 2026-10-16, real bug confirmed by tracing the actual date arithmetic (not just
        // reported, verified): end <= start within the same wall-clock day means either (a) an
        // overnight window like a "Bedtime" rule (e.g. 21:00-06:00), or (b) an all-day/
        // VALUE=DATE event (start and end time-of-day both midnight). This used to only check
        // whether TODAY's occurrence (starting at [startTime] tonight) had begun -- which is
        // always false in the early-morning hours, since today's occurrence hasn't started yet
        // and YESTERDAY's occurrence (which is the one actually still running) was never
        // considered at all. This was a deterministic per-evaluation logic bug, not a staleness
        // issue -- polling more frequently asked the same wrong question every time and got the
        // same wrong answer every time; it did not self-correct.
        //
        // An occurrence beginning on date D now correctly runs from D@startTime through
        // (D+1)@endTime: `now` is covered if EITHER today's occurrence has already started, OR
        // yesterday's occurrence (checked against yesterday's date for recurrence-pattern
        // matching, e.g. a WEEKLY rule's day-of-week) hasn't yet reached its end time this
        // morning. For the all-day case (startTime == endTime == midnight), `nowTime.isBefore
        // (startTime)` is never true, so the "yesterday" branch always evaluates to false and
        // this reduces to exactly the original "treat as spanning the whole day" behavior --
        // no regression for that case.
        val todaysOccurrenceStarted = dateMatchesRecurrence(recurrence, eventStartDate, nowDate) &&
            !isExcluded(event, nowDate) && !nowTime.isBefore(startTime)
        val yesterdaysOccurrenceStillRunning =
            dateMatchesRecurrence(recurrence, eventStartDate, nowDate.minusDays(1)) &&
                !isExcluded(event, nowDate.minusDays(1)) && nowTime.isBefore(endTime)
        todaysOccurrenceStarted || yesterdaysOccurrenceStillRunning
    }
}

/** True if the occurrence of [event] that STARTS on [occurrenceDate] was excluded via EXDATE. */
private fun isExcluded(event: IcsEvent, occurrenceDate: java.time.LocalDate): Boolean =
    event.excludedStarts.any { it.toLocalDate() == occurrenceDate }

/** Parses one EXDATE line (possibly several comma-separated values) into occurrence start times. */
private fun parseExdates(line: String): List<LocalDateTime> {
    val params = propertyParams(line)
    return propertyValue(line).split(",").mapNotNull { value ->
        val v = value.trim()
        if (v.isEmpty()) null else parseIcsDateTime("EXDATE" + (if (params.isEmpty()) "" else ";$params") + ":" + v)
    }
}

/**
 * Whether [recurrence] produces an occurrence on [candidateDate], given the base event's own
 * first occurrence started on [eventStartDate]. Extracted 2026-10-16 from [isEventActiveAt]'s
 * previous inline `nowDate`-only version so the overnight-window fix above can evaluate this
 * against both today's and yesterday's date — behavior for a same-day (non-overnight) event is
 * unchanged, since that caller still passes `nowDate` exactly as before.
 */
private fun dateMatchesRecurrence(
    recurrence: IcsRecurrence,
    eventStartDate: java.time.LocalDate,
    candidateDate: java.time.LocalDate
): Boolean {
    return when (recurrence.frequency) {
        IcsRecurrence.Frequency.DAILY -> {
            val daysBetween = ChronoUnit.DAYS.between(eventStartDate, candidateDate)
            daysBetween >= 0 && daysBetween % recurrence.interval == 0L
        }
        IcsRecurrence.Frequency.WEEKLY -> {
            val weeksBetween = ChronoUnit.WEEKS.between(eventStartDate, candidateDate)
            val intervalMatches = weeksBetween >= 0 && weeksBetween % recurrence.interval == 0L
            val dayMatches = recurrence.byDay?.contains(candidateDate.dayOfWeek)
                ?: (candidateDate.dayOfWeek == eventStartDate.dayOfWeek)
            intervalMatches && dayMatches
        }
    }
}

private fun unfoldLines(raw: String): List<String> {
    val normalized = raw.replace("\r\n", "\n").replace("\r", "\n")
    val rawLines = normalized.split("\n")
    val unfolded = mutableListOf<String>()
    for (line in rawLines) {
        if ((line.startsWith(" ") || line.startsWith("\t")) && unfolded.isNotEmpty()) {
            unfolded[unfolded.size - 1] = unfolded.last() + line.substring(1)
        } else {
            unfolded.add(line)
        }
    }
    return unfolded
}

private fun propertyValue(line: String): String {
    val idx = line.indexOf(':')
    return if (idx >= 0) line.substring(idx + 1).trim() else ""
}

private fun propertyParams(line: String): String {
    val colonIdx = line.indexOf(':')
    val nameAndParams = if (colonIdx >= 0) line.substring(0, colonIdx) else line
    val semiIdx = nameAndParams.indexOf(';')
    return if (semiIdx >= 0) nameAndParams.substring(semiIdx + 1) else ""
}

private fun parseIcsDateTime(line: String): LocalDateTime? {
    val params = propertyParams(line)
    val value = propertyValue(line)
    if (value.isBlank()) return null

    return try {
        when {
            params.contains("VALUE=DATE") && !value.contains("T") ->
                LocalDate.parse(value, DATE_FORMAT).atStartOfDay()
            value.endsWith("Z") ->
                LocalDateTime.parse(value.dropLast(1), DATE_TIME_FORMAT)
                    .atZone(ZoneOffset.UTC)
                    .withZoneSameInstant(ZoneId.systemDefault())
                    .toLocalDateTime()
            else ->
                LocalDateTime.parse(value, DATE_TIME_FORMAT)
        }
    } catch (e: Exception) {
        null
    }
}

private fun parseRRule(value: String): IcsRecurrence? {
    val parts = value.split(";").mapNotNull {
        val kv = it.split("=", limit = 2)
        if (kv.size == 2) kv[0].trim().uppercase() to kv[1].trim() else null
    }.toMap()

    val frequency = when (parts["FREQ"]) {
        "DAILY" -> IcsRecurrence.Frequency.DAILY
        "WEEKLY" -> IcsRecurrence.Frequency.WEEKLY
        else -> return null
    }

    val interval = parts["INTERVAL"]?.toIntOrNull()?.takeIf { it > 0 } ?: 1

    val byDay = parts["BYDAY"]?.split(",")?.mapNotNull { dayToken ->
        when (dayToken.trim().uppercase()) {
            "MO" -> DayOfWeek.MONDAY
            "TU" -> DayOfWeek.TUESDAY
            "WE" -> DayOfWeek.WEDNESDAY
            "TH" -> DayOfWeek.THURSDAY
            "FR" -> DayOfWeek.FRIDAY
            "SA" -> DayOfWeek.SATURDAY
            "SU" -> DayOfWeek.SUNDAY
            else -> null
        }
    }?.toSet()?.takeIf { it.isNotEmpty() }

    val until = parts["UNTIL"]?.let { untilValue ->
        try {
            when {
                untilValue.endsWith("Z") ->
                    LocalDateTime.parse(untilValue.dropLast(1), DATE_TIME_FORMAT)
                        .atZone(ZoneOffset.UTC)
                        .withZoneSameInstant(ZoneId.systemDefault())
                        .toLocalDateTime()
                !untilValue.contains("T") ->
                    LocalDate.parse(untilValue, DATE_FORMAT).atTime(LocalTime.MAX)
                else ->
                    LocalDateTime.parse(untilValue, DATE_TIME_FORMAT)
            }
        } catch (e: Exception) {
            null
        }
    }

    return IcsRecurrence(frequency, interval, byDay, until)
}

/**
 * Added 2026-11-02: editing ONE occurrence of a recurring event makes Google emit an override entry
 * (same UID, with RECURRENCE-ID = the original start of the occurrence it replaces) next to the
 * recurring master, whose own lines are unchanged. The master must stop producing that occurrence
 * (otherwise it kept running past the time the parent ended it), while the override stays as its own
 * event. Treated exactly like an EXDATE on the master for that date.
 */
private fun applyRecurrenceOverrides(events: List<IcsEvent>): List<IcsEvent> {
    val overridesByUid = events
        .filter { it.uid != null && it.recurrenceIdStart != null }
        .groupBy({ it.uid!! }, { it.recurrenceIdStart!! })
    if (overridesByUid.isEmpty()) return events
    return events.map { event ->
        val replaced = if (event.recurrence != null && event.recurrenceIdStart == null) overridesByUid[event.uid] else null
        if (replaced.isNullOrEmpty()) event else event.copy(excludedStarts = event.excludedStarts + replaced)
    }
}
