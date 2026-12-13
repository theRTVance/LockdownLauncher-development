package com.rtvance.lockdownlauncher

import org.json.JSONArray
import org.json.JSONObject

/**
 * A single app entry in a whitelist, defining which app is allowed and in which context.
 *
 * @property packageName the Android package name (e.g., "com.android.dialer")
 * @property displayName the human-readable app name (e.g., "Phone")
 * @property category the functional category restricting when the app is accessible;
 *          must be one of [VALID_CATEGORIES]
 * @property slot One of "tasks"/"navigation"/"chores", or null if this entry isn't tied to a
 *          grid-button slot at all. See SlotResolver.kt (a sibling file, built separately) for
 *          how this is consumed.
 * @property slotKeyword The calendar keyword this slot assignment applies under (matched against
 *          active lockdown-calendar event titles, same case-insensitive substring matching
 *          KeywordMapping.kt's resolveAllowedCategories() already uses) — mutually exclusive with
 *          [slotIsDefault] being true; null if this entry either isn't slot-tagged at all, or IS
 *          slot-tagged but as the slot's Default (see [slotIsDefault]) rather than tied to a
 *          keyword.
 * @property slotIsDefault True only for the one entry per slot that's the fallback used when no
 *          keyword-tagged entry for that slot is currently active. Mutually exclusive with
 *          [slotKeyword] being non-null. Defaults to false.
 * @property availableWhenUnscheduled Added 2026-07-26, explicit user direction: a real per-app
 *          opt-in, independent of [category]/[slot], controlling whether THIS SPECIFIC app is
 *          reachable during "unscheduled time" (no lockdown-calendar event currently active at
 *          all — see [AllowedAppsResolver.currentlyAllowedPackageNames]). Defaults to `false`
 *          ("Unavailable") to preserve this app's core default-deny principle — an app becomes
 *          reachable during unscheduled time ONLY if the parent explicitly flips this to `true`
 *          ("Available") for it, e.g. the user's own example: YouTube set to Available while
 *          most other apps stay Unavailable outside of School/Church/Homework/Chores/Bedtime
 *          windows. Deliberately NOT folded into the existing category/slot system — this is a
 *          distinct, narrower concept ("should this one app be reachable with nothing scheduled")
 *          that doesn't fit "which category is unlocked" or "which app fills this button slot."
 */
data class AppEntry(
    val packageName: String,
    val displayName: String,
    val category: String,
    val slot: String? = null,
    val slotKeyword: String? = null,
    val slotIsDefault: Boolean = false,
    val availableWhenUnscheduled: Boolean = false
)

/**
 * A complete whitelist profile, associating a profile name with a list of allowed apps.
 * The default-deny engine uses this to determine whether a given package may be launched.
 *
 * @property profileName the name of the child profile (e.g., "kids_basic")
 * @property apps the list of [AppEntry] objects that are allowed under this profile
 */
data class Whitelist(
    val profileName: String,
    val apps: List<AppEntry>
)

/**
 * Built-in default app categories. NO LONGER an enforced enum as of 2026-07-26 — real user gap:
 * "I have no way of editing categories, example adding or removing." [parseWhitelist] used to
 * reject the ENTIRE whitelist if any single [AppEntry] had a category outside this fixed set,
 * which made a parent-added custom category (via the desktop's new `config/categories.py`
 * persisted, user-editable category list) silently break sync on-device instead of just working.
 * Category is now a free-form string tag, the same posture [AppEntry.slot]/[AppEntry.slotKeyword]
 * already had — this constant is kept only as documentation of the built-in defaults, consulted
 * nowhere in parsing/validation anymore. Mirrors the desktop repo's equivalent relaxation in
 * `config/app_whitelist.py`'s `AppEntry.__post_init__`.
 */
val VALID_CATEGORIES = setOf("core", "school", "church", "afterhours", "youtube")

/**
 * Parses a JSON string into a [Whitelist].
 *
 * Expects a JSON object matching the shape:
 * ```json
 * {
 *   "profile_name": "kids_basic",
 *   "apps": [
 *     {"package_name": "com.android.dialer", "display_name": "Phone", "category": "core"},
 *     {"package_name": "com.example.tasks", "display_name": "Tasks", "category": "core",
 *      "slot": "tasks", "slot_keyword": "School", "slot_is_default": false}
 *   ]
 * }
 * ```
 *
 * `slot`/`slot_keyword`/`slot_is_default` are OPTIONAL — absent in older whitelist files written
 * before slot assignment existed, defaulting to null/null/false respectively when missing so no
 * migration is needed.
 *
 * Returns null if the JSON is malformed or any required key is missing/blank. This function does
 * not throw exceptions—designed to fail safely when parsing untrusted data (e.g., a corrupted
 * asset file). Category is a free-form string tag (not checked against [VALID_CATEGORIES]) as of
 * 2026-07-26 — see that constant's KDoc.
 *
 * @param json the JSON string to parse
 * @return a populated [Whitelist], or null if parsing fails
 */
fun parseWhitelist(json: String): Whitelist? {
    return try {
        val obj = JSONObject(json)

        // Ensure required top-level keys are present and non-null before reading them.
        // optString() would otherwise return the literal string "null" for a JSON null value.
        if (!obj.has("profile_name") || obj.isNull("profile_name")) {
            return null
        }
        if (!obj.has("apps") || obj.isNull("apps")) {
            return null
        }

        val profileName = obj.optString("profile_name", "").trim()
        if (profileName.isBlank()) {
            return null
        }

        val appsArray = obj.getJSONArray("apps")
        val entries = mutableListOf<AppEntry>()

        for (i in 0 until appsArray.length()) {
            val appObj = appsArray.getJSONObject(i)

            // Validate each app entry has required fields and they are non-null.
            if (!appObj.has("package_name") || appObj.isNull("package_name")) {
                return null
            }
            if (!appObj.has("display_name") || appObj.isNull("display_name")) {
                return null
            }
            if (!appObj.has("category") || appObj.isNull("category")) {
                return null
            }

            val packageName = appObj.optString("package_name", "").trim()
            val displayName = appObj.optString("display_name", "").trim()
            val category = appObj.optString("category", "").trim()

            // Fail if any field is blank.
            if (packageName.isBlank() || displayName.isBlank() || category.isBlank()) {
                return null
            }

            // Category is a free-form tag as of 2026-07-26 — no longer checked against
            // VALID_CATEGORIES (see that constant's KDoc for why).

            // Optional slot-assignment fields — absent in whitelist files written before this
            // feature existed, so absence must NOT fail the parse (unlike the required fields
            // above). Blank-after-trim is treated as equivalent to absent.
            val slot = if (appObj.has("slot") && !appObj.isNull("slot")) {
                appObj.optString("slot", "").trim().ifBlank { null }
            } else {
                null
            }
            val slotKeyword = if (appObj.has("slot_keyword") && !appObj.isNull("slot_keyword")) {
                appObj.optString("slot_keyword", "").trim().ifBlank { null }
            } else {
                null
            }
            val slotIsDefault = appObj.optBoolean("slot_is_default", false)
            // Added 2026-07-26: same "absent == default" contract as slot_is_default above —
            // whitelist files written before this feature existed simply lack this key.
            val availableWhenUnscheduled = appObj.optBoolean("available_when_unscheduled", false)

            entries.add(
                AppEntry(
                    packageName = packageName,
                    displayName = displayName,
                    category = category,
                    slot = slot,
                    slotKeyword = slotKeyword,
                    slotIsDefault = slotIsDefault,
                    availableWhenUnscheduled = availableWhenUnscheduled
                )
            )
        }

        Whitelist(
            profileName = profileName,
            apps = entries
        )
    } catch (e: Exception) {
        // Catch JSONException or any other parsing error; fail safely by returning null.
        null
    }
}

/**
 * Serializes a [Whitelist] to its JSON representation.
 *
 * Produces a compact JSON string matching the shape expected by [parseWhitelist].
 * This is the inverse operation: `parseWhitelist(serializeWhitelist(w)) == w`
 * (assuming the original whitelist was valid).
 *
 * @param whitelist the [Whitelist] to serialize
 * @return a JSON string representation
 */
fun serializeWhitelist(whitelist: Whitelist): String {
    val obj = JSONObject()
    obj.put("profile_name", whitelist.profileName)

    val appsArray = JSONArray()
    for (entry in whitelist.apps) {
        val appObj = JSONObject()
        appObj.put("package_name", entry.packageName)
        appObj.put("display_name", entry.displayName)
        appObj.put("category", entry.category)
        // Omit slot/slot_keyword entirely when null (optional field, omitted not null) —
        // matches this codebase's established convention (e.g. ProvisioningPayload.kt's
        // calendarIcsUrl handling).
        if (entry.slot != null) {
            appObj.put("slot", entry.slot)
        }
        if (entry.slotKeyword != null) {
            appObj.put("slot_keyword", entry.slotKeyword)
        }
        appObj.put("slot_is_default", entry.slotIsDefault)
        appObj.put("available_when_unscheduled", entry.availableWhenUnscheduled)
        appsArray.put(appObj)
    }

    obj.put("apps", appsArray)
    return obj.toString()
}

/**
 * Checks whether a given package name is allowed under a whitelist.
 *
 * Implements strict default-deny logic: returns true only if the package name
 * exactly matches an [AppEntry.packageName] in the whitelist. Any package not
 * explicitly listed is forbidden.
 *
 * @param whitelist the [Whitelist] to check against
 * @param packageName the Android package name to verify
 * @return true if packageName is in the whitelist, false otherwise
 */
fun isAllowed(whitelist: Whitelist, packageName: String): Boolean {
    return whitelist.apps.any { it.packageName == packageName }
}
