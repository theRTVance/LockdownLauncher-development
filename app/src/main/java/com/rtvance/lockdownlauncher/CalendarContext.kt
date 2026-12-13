package com.rtvance.lockdownlauncher

import android.content.Context

// Note: AppWhitelist.kt's VALID_CATEGORIES also includes "school", which has no consumer
// here or anywhere else in the app — that's intentional, not a missed wiring step. "School"
// is just the plain default-locked grid per the spec; it needs no special calendar-triggered
// injection the way church/afterhours/youtube do.

/** Whitelist category activated when a currently-active calendar event's title
 *  contains "church" or "seminary" (case-insensitive). */
private const val CATEGORY_CHURCH = "church"

/** Whitelist category activated when a currently-active calendar event's title
 *  contains "free time", "after hours", or "afterhours" (case-insensitive). */
private const val CATEGORY_AFTERHOURS = "afterhours"

/** Title substrings (already lowercase) that activate [CATEGORY_CHURCH]. */
private val CHURCH_KEYWORDS = listOf("church", "seminary")

/** Title substrings (already lowercase) that activate [CATEGORY_AFTERHOURS]. */
private val AFTERHOURS_KEYWORDS = listOf("free time", "after hours", "afterhours")

/**
 * Determines which context-engine whitelist categories (a subset of `{"church",
 * "afterhours"}`) are currently active, based on the titles of events currently active on the
 * **lockdown calendar** — see [LockdownCalendarSync] — not the device's own local calendar.
 *
 * ## Why the device's local calendar is NOT used (corrected 2026-07-22)
 * The original Stage 6 design queried `CalendarContract.Instances` — whatever calendar
 * app/account is synced to the child's own phone. That was the wrong data source: it meant the
 * schedule driving the device's lockdown state could be influenced by the same device it was
 * supposed to be controlling (any app with calendar write access on the phone, or the child's
 * own calendar account, could add/remove events). The lockdown calendar is instead a completely
 * separate, parent-only-editable shared calendar (an ICS feed URL supplied during provisioning
 * — [ProvisioningPayload.calendarIcsUrl]) that the child never sees or can edit — only its
 * effects (which grid slots/apps are unlocked) are visible on the device. This is unrelated to
 * whatever app the "Calendar" grid button opens for the child's own normal calendar use (see
 * [MainActivity.refreshCoreSystemButtons]/[AppAssignmentActivity]) — that's a separate, ordinary
 * calendar app, chosen by the parent but otherwise normal.
 *
 * ## Matching rule (adjust the keyword lists above, not this doc, if the rule changes)
 * Every lockdown-calendar event instance whose time range currently contains "now" (including
 * recurrence — see [IcsRecurrence]) is inspected. Its title is lower-cased and checked for
 * substrings:
 * - contains "church" or "seminary" -> [CATEGORY_CHURCH] is added to the result.
 * - contains "free time", "after hours", or "afterhours" -> [CATEGORY_AFTERHOURS] is added.
 * A single event can activate both categories (e.g. a title containing both keywords), and
 * multiple concurrent events are unioned together. This function does NOT decide what to do
 * with these categories (e.g. injecting apps into the whitelist) -- that is a separate
 * consumer's responsibility; this function only reports which categories the calendar says
 * are active right now.
 *
 * ## Fail-safe behavior
 * Like [WhitelistStore], this function must never crash the app: this launcher runs as the
 * device's default HOME activity, and calendar-context checks are expected to run unattended
 * from `onResume()` on every launch/resume. Any failure reading the cached lockdown-calendar
 * data (never synced yet, corrupted cache, parse error) is caught and results in an empty set
 * being returned — the same "fail safe to the most restrictive state" posture used elsewhere in
 * this app. Network fetching to refresh the cache is a separate concern — see
 * [LockdownCalendarSync.syncIfStale] — this function only ever reads the local cache, never
 * performs I/O itself, so it's safe to call from the main thread.
 *
 * @return the subset of `{"church", "afterhours"}` currently active; empty if no lockdown
 *   calendar has been configured/synced yet, or no matching events are active right now.
 */
fun getActiveCalendarCategories(context: Context): Set<String> {
    return try {
        val activeTitles = LockdownCalendarSync.getCachedActiveEventTitles(context)
        val categories = mutableSetOf<String>()
        for (title in activeTitles) {
            categories.addAll(categoriesForTitle(title))
        }
        categories
    } catch (e: Exception) {
        emptySet()
    }
}

/**
 * Maps a single event [title] to the set of categories it activates, per the keyword rule
 * documented on [getActiveCalendarCategories]. Matching is case-insensitive and by simple
 * substring containment -- not a whole-word match, e.g. "Youth Seminary Prep" still matches
 * "seminary".
 */
private fun categoriesForTitle(title: String): Set<String> {
    val lowerTitle = title.lowercase()
    val categories = mutableSetOf<String>()

    if (CHURCH_KEYWORDS.any { keyword -> lowerTitle.contains(keyword) }) {
        categories.add(CATEGORY_CHURCH)
    }
    if (AFTERHOURS_KEYWORDS.any { keyword -> lowerTitle.contains(keyword) }) {
        categories.add(CATEGORY_AFTERHOURS)
    }

    return categories
}
