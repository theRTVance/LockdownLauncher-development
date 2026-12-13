package com.rtvance.lockdownlauncher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The role a [KeywordRule] plays in [resolveAllowedCategories]'s two-layer modifier model (see
 * that function's KDoc for the full resolution algorithm). Mirrors the desktop repo's
 * `"base"`/`"override"` JSON strings exactly — do not rename the enum constants' [jsonValue]
 * without also updating the desktop side.
 */
enum class KeywordRole(val jsonValue: String) {
    /** Sets the locked-default category set when no override keyword is simultaneously active. */
    BASE("base"),

    /**
     * Replaces (not unions with — see [resolveAllowedCategories]) the base's category set
     * while its keyword is simultaneously active. May specify an empty [KeywordRule.allowedCategories]
     * list, which is semantically meaningful ("fully locked while this keyword is active"), not
     * "no rule."
     */
    OVERRIDE("override");

    companion object {
        /** Parses a JSON role string; null (not throw) if it doesn't match [BASE]/[OVERRIDE]. */
        fun fromJsonValue(value: String): KeywordRole? = values().firstOrNull { it.jsonValue == value }
    }
}

/**
 * What a winning [KeywordRule] does to Do Not Disturb (added 2026-11-05). Before this, DND was
 * forced on while a Silent/Vibrate rule won and forced OFF whenever a rule ended or a volume-only
 * rule won -- fighting the user in both directions. Now it is parent-chosen per rule and defaults
 * to [LEAVE]. Mirrors the desktop's `dnd_action` JSON strings -- keep [jsonValue]s in sync.
 *
 * The filter applied by [ENFORCE]/[ONCE] is Android's own: Priority (`allowPriorityCalls` true)
 * or total silence (false). Who gets through Priority is the phone's own setting; the launcher
 * never rewrites the notification policy.
 */
enum class DndAction(val jsonValue: String) {
    /** Never touch DND for this rule. Default, and what an absent/unknown JSON value means. */
    LEAVE("leave"),

    /** Apply the filter and re-apply it every tick, so turning DND off is undone (School). */
    ENFORCE("enforce"),

    /** Apply the filter once when the rule starts; later changes by the user are left alone. */
    ONCE("once"),

    /** Set DND off (all notifications) once when the rule starts. */
    OFF_ONCE("off_once");

    companion object {
        /** Unknown or missing values fall back to [LEAVE] (fail toward not touching DND). */
        fun fromJsonValue(value: String?): DndAction =
            values().firstOrNull { it.jsonValue == value } ?: LEAVE
    }
}

/**
 * Pure decision for [RingerModeController]: which interruption filter (if any) to set right now.
 * [alreadyAppliedForThisRule] is true when a once-style action already ran for the rule currently
 * winning. Returns null for "do nothing".
 */
fun dndFilterToApply(
    action: DndAction,
    allowPriorityCalls: Boolean,
    currentFilter: Int,
    alreadyAppliedForThisRule: Boolean
): Int? {
    val priorityOrNone = if (allowPriorityCalls) {
        android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY
    } else {
        android.app.NotificationManager.INTERRUPTION_FILTER_NONE
    }
    return when (action) {
        DndAction.LEAVE -> null
        DndAction.ENFORCE -> priorityOrNone.takeIf { it != currentFilter }
        DndAction.ONCE -> if (alreadyAppliedForThisRule) null else priorityOrNone
        DndAction.OFF_ONCE ->
            if (alreadyAppliedForThisRule) null
            else android.app.NotificationManager.INTERRUPTION_FILTER_ALL
    }
}

/**
 * A single keyword->categories rule. [keyword] is matched case-insensitively as a substring
 * against active lockdown-calendar event titles (see [LockdownCalendarSync.getCachedActiveEventTitles]),
 * the same matching style [CalendarContext.kt]'s `categoriesForTitle()` already uses for its
 * hardcoded church/afterhours keyword lists.
 */
data class KeywordRule(
    val keyword: String,
    val role: KeywordRole,
    val allowedCategories: List<String>,
    /**
     * The 3 "Advanced Settings" the desktop app's Keyword Mapping editor already lets the parent
     * configure per-rule (Silent Mode / Vibrate / Allow Priority Calls) — e.g. "while Bedtime is
     * active, put the phone in silent mode but still allow priority calls through." Consumed by
     * [RingerModeController.apply], NOT by [resolveAllowedCategories]/[resolveWinningRuleForSlots]
     * — these 3 fields are orthogonal to which apps/categories are allowed, purely a ringer-mode
     * side effect of whichever rule [resolveWinningRuleForSlots] already determines is winning.
     * All 3 default to `false` (silent/vibrate off, priority calls not specifically allowed) so an
     * older per-user bundle with none of these JSON keys present still parses identically to
     * before this feature existed.
     */
    val silentMode: Boolean = false,
    val vibrate: Boolean = false,
    val allowPriorityCalls: Boolean = false,
    /**
     * Deliberate, independent per-stream volume targets (0-100, percent of that stream's max) —
     * added 2026-08-01, separate from [silentMode]/[vibrate]. `null` means "don't touch this
     * stream," distinct from `0` ("set it to mute") — e.g. a rule can turn media volume down to a
     * sane level without silencing the phone at all. Applied by [RingerModeController.apply] via
     * `AudioManager.setStreamVolume`, restored via [PreOverrideAudioStateStore] when no rule with
     * any override (silent/vibrate/any of these 4 fields non-null) is currently winning.
     */
    val ringVolumePercent: Int? = null,
    val mediaVolumePercent: Int? = null,
    val alarmVolumePercent: Int? = null,
    val notificationVolumePercent: Int? = null,
    /**
     * The resolved, flat list of package names this rule unlocks — computed ONCE by the desktop
     * app at bundle-build time (`config/user_config_bundle.py`'s `_resolve_rule_packages()`) from
     * [allowedCategories] against the parent's current whitelist, and pushed here directly.
     *
     * Added 2026-07-28 per direct user correction of this feature's original design: resolving
     * `keyword -> categories -> apps` LIVE on the phone, every time an allow/deny check ran, was
     * unnecessary runtime work the device never needed to do, and was the root cause of a real bug
     * — one app tagged into multiple categories exists as multiple [AppEntry] rows sharing a
     * `packageName` (needed so the desktop can bulk-manage per-category membership), and anything
     * on this side that rendered a flat app list from `whitelist.apps` had to remember to dedupe by
     * package or it would show that app once per category (see [AppTrayActivity]'s
     * `distinctBy { it.packageName }` fix, which patched the symptom before this fixed the cause).
     * Category was only ever a PARENT-side authoring convenience; the phone never needed to know
     * about it for allow/deny decisions.
     *
     * Null (not empty list) means "this bundle predates the feature" — the field key is absent
     * from the JSON entirely, distinct from an empty list, which is a valid, meaningful resolved
     * result ("this rule's categories currently contain zero apps"). Callers ([resolveAllowedAppPackages])
     * must check for null specifically and fall back to the OLD live category-resolution against
     * [Whitelist] for that one rule, not treat null and empty the same way.
     */
    val allowedPackages: List<String>? = null,
    /**
     * Added 2026-11-02: when this rule is the winning one, the Phone and Texts grid buttons become
     * one-tap "Call <parent>" buttons (parents from the rules-reading config). Optional JSON key
     * `call_parents`. **null = "not set"**, which [ruleCallsParents] treats as ON only for a
     * keyword named Grounded, so a bundle that predates the parent-app toggle behaves as before.
     */
    val callParents: Boolean? = null,
    /** Added 2026-11-05: what this rule does to DND. See [DndAction]. JSON key `dnd_action`. */
    val dndAction: DndAction = DndAction.LEAVE,
    /**
     * Added 2026-11-21: "Allow ALL apps (overrides everything)" for this rule. JSON key `allow_all`,
     * missing = false. When this rule is the winning one, [AllowedAppsResolver] allows every
     * installed app and ignores [allowedCategories]/[allowedPackages]. Banner, call_parents, DND and
     * volumes on the rule still apply. The chore lock outranks it.
     */
    val allowAll: Boolean = false,
    /**
     * Added 2026-11-21: "Tablet only: allow ALL apps" for this rule (JSON `tablet_allow_all`, missing
     * = false). On a tablet, while this rule wins, nothing is blocked (same as [allowAll]); phones
     * ignore it. The chore lock outranks it.
     */
    val tabletAllowAll: Boolean = false
)

/**
 * A complete parent-authored keyword->mode mapping for one child profile. Delivered to the
 * device as part of the per-user config bundle (fetch/storage plumbing built by a parallel
 * worker in `UserConfigBundleSync.kt` — see [KeywordMappingStore] below for the integration
 * point that worker's fetch should call into).
 */
data class KeywordMapping(
    val profileName: String,
    val rules: List<KeywordRule>
)

/**
 * Reserved keyword for an optional, parent-authored "nothing currently scheduled" rule — added
 * 2026-07-26 per explicit user direction: "we have to have a automatically enabled un-removable
 * keyword for 'unscheduled time'." It is NOT matched against calendar event titles like a normal
 * keyword (there's no real "Unscheduled Time" calendar event) — instead
 * [resolveAllowedCategories]/[resolveWinningRuleForSlots] look for a rule with this exact keyword
 * (case-insensitive) and use it AS the fallback when no base/override rule matches anything
 * currently active, in place of the hardcoded `{"core"}` constant.
 *
 * **Corrected 2026-10-16, real cross-repo doc bug found while investigating a user question
 * about unscheduled-time behavior**: this previously claimed the desktop GUI "auto-creates it,
 * protected from deletion, the moment a profile's Allow List is opened — see the desktop repo's
 * `allow_list_tab.py`." Verified directly against that repo: **no such auto-creation exists
 * anywhere in it** — the string "Unscheduled Time" does not appear in the desktop codebase at
 * all. That auto-creation was apparently planned at some point but never actually built. In
 * practice this means: unless a parent happens to manually type a keyword rule with exactly this
 * text via the desktop's generic Add Keyword dialog (unlikely, and not something the UI prompts
 * for), no [KeywordMapping] will ever contain a rule matching this constant, so
 * [resolveWinningRuleForSlots] correctly falls through to `null` and [AllowedAppsResolver]'s
 * `nothingCurrentlyScheduled` flag correctly becomes true when nothing is scheduled — this
 * mechanism is backward-compatible/inert exactly as designed, not broken. The REAL, actually-
 * built mechanism for "which specific apps should be reachable when nothing is scheduled" is
 * [AppEntry.availableWhenUnscheduled] (a real per-app checkbox in the desktop's Allow List tab,
 * "Available during unscheduled time") — see that field's KDoc and
 * [AllowedAppsResolver.currentlyAllowedPackageNames]'s consuming logic, both confirmed working.
 */
const val UNSCHEDULED_TIME_KEYWORD = "Unscheduled Time"

/**
 * Parses a JSON string into a [KeywordMapping]. Expects the shape:
 * ```json
 * {
 *   "profile_name": "child_profile_1",
 *   "rules": [
 *     {"keyword": "School", "role": "base", "allowed_categories": ["core"]},
 *     {"keyword": "Sick", "role": "override", "allowed_categories": []}
 *   ]
 * }
 * ```
 * Mirrors [parseWhitelist]'s exact fail-safe style: never throws, returns null on any malformed
 * input (missing/null required keys, blank strings, an unrecognized `role` value). An empty
 * `allowed_categories` array on an individual rule is valid input, not an error — see
 * [KeywordRole.OVERRIDE]'s KDoc for why that's meaningful rather than treated as missing data.
 */
fun parseKeywordMapping(json: String): KeywordMapping? {
    return try {
        val obj = JSONObject(json)

        if (!obj.has("profile_name") || obj.isNull("profile_name")) return null
        if (!obj.has("rules") || obj.isNull("rules")) return null

        val profileName = obj.optString("profile_name", "").trim()
        if (profileName.isBlank()) return null

        val rulesArray = obj.getJSONArray("rules")
        val rules = mutableListOf<KeywordRule>()

        for (i in 0 until rulesArray.length()) {
            val ruleObj = rulesArray.getJSONObject(i)

            if (!ruleObj.has("keyword") || ruleObj.isNull("keyword")) return null
            if (!ruleObj.has("role") || ruleObj.isNull("role")) return null
            if (!ruleObj.has("allowed_categories") || ruleObj.isNull("allowed_categories")) return null

            val keyword = ruleObj.optString("keyword", "").trim()
            val roleRaw = ruleObj.optString("role", "").trim()
            if (keyword.isBlank() || roleRaw.isBlank()) return null

            val role = KeywordRole.fromJsonValue(roleRaw) ?: return null

            val categoriesArray = ruleObj.getJSONArray("allowed_categories")
            val categories = mutableListOf<String>()
            for (j in 0 until categoriesArray.length()) {
                // Empty array is valid (see KDoc above) -- an individual element being null/blank
                // is still treated as malformed input, same posture parseWhitelist() takes.
                val category = categoriesArray.optString(j, "").trim()
                if (category.isBlank()) return null
                categories.add(category)
            }

            // Silent Mode / Vibrate / Allow Priority Calls (added 2026-07-27) are OPTIONAL,
            // present-if-exists fields -- absent (older bundle, or a rule never touched in the
            // desktop's Advanced Settings panel) defaults to false, matching this file's existing
            // optional-field convention (e.g. calendar_ics_url in ProvisioningPayload.kt). NOT
            // included in the required-fields check above.
            val silentMode = ruleObj.optBoolean("silent_mode", false)
            val vibrate = ruleObj.optBoolean("vibrate", false)
            val allowPriorityCalls = ruleObj.optBoolean("allow_priority_calls", false)

            // Ring/Media/Alarm/Notification volume targets (added 2026-08-01) are OPTIONAL,
            // present-if-exists fields (same convention as silent_mode/vibrate above) -- absent
            // means null ("don't touch this stream"), not 0. An out-of-range value (not 0-100) is
            // treated as absent rather than failing the whole rule/mapping parse -- matches this
            // file's fail-safe posture toward synced, potentially-untrusted data.
            fun optVolumePercent(key: String): Int? {
                if (!ruleObj.has(key) || ruleObj.isNull(key)) return null
                val value = ruleObj.optInt(key, -1)
                return if (value in 0..100) value else null
            }
            val ringVolumePercent = optVolumePercent("ring_volume_percent")
            val mediaVolumePercent = optVolumePercent("media_volume_percent")
            val alarmVolumePercent = optVolumePercent("alarm_volume_percent")
            val notificationVolumePercent = optVolumePercent("notification_volume_percent")

            // allowed_packages (added 2026-07-28) is OPTIONAL and its ABSENCE is meaningfully
            // different from an empty array -- see KeywordRule.allowedPackages's KDoc. Only read
            // it as a real (possibly-empty) list when the key is actually present; otherwise leave
            // it null so resolveAllowedAppPackages() knows to fall back to live category
            // resolution for this specific rule.
            val allowedPackages = if (ruleObj.has("allowed_packages") && !ruleObj.isNull("allowed_packages")) {
                val packagesArray = ruleObj.getJSONArray("allowed_packages")
                (0 until packagesArray.length()).map { j -> packagesArray.optString(j, "").trim() }
                    .filter { it.isNotBlank() }
            } else {
                null
            }

            val callParents = if (ruleObj.has("call_parents") && !ruleObj.isNull("call_parents")) {
                ruleObj.optBoolean("call_parents", false)
            } else {
                null
            }

            rules.add(
                KeywordRule(
                    keyword = keyword,
                    role = role,
                    allowedCategories = categories,
                    silentMode = silentMode,
                    vibrate = vibrate,
                    allowPriorityCalls = allowPriorityCalls,
                    ringVolumePercent = ringVolumePercent,
                    mediaVolumePercent = mediaVolumePercent,
                    alarmVolumePercent = alarmVolumePercent,
                    notificationVolumePercent = notificationVolumePercent,
                    allowedPackages = allowedPackages,
                    callParents = callParents,
                    dndAction = DndAction.fromJsonValue(ruleObj.optString("dnd_action", "")),
                    allowAll = ruleObj.optBoolean("allow_all", false),
                    tabletAllowAll = ruleObj.optBoolean("tablet_allow_all", false)
                )
            )
        }

        KeywordMapping(profileName = profileName, rules = rules)
    } catch (e: Exception) {
        null
    }
}

/**
 * Serializes a [KeywordMapping] back to JSON (inverse of [parseKeywordMapping]). Used by
 * [KeywordMappingStore] for local caching.
 */
fun serializeKeywordMapping(mapping: KeywordMapping): String {
    val obj = JSONObject()
    obj.put("profile_name", mapping.profileName)

    val rulesArray = JSONArray()
    for (rule in mapping.rules) {
        val ruleObj = JSONObject()
        ruleObj.put("keyword", rule.keyword)
        ruleObj.put("role", rule.role.jsonValue)
        ruleObj.put("allowed_categories", JSONArray(rule.allowedCategories))
        // Always-present-key convention (mirrors allowed_categories above, and
        // serializeWhitelist()'s available_when_unscheduled) -- not conditionally omitted.
        ruleObj.put("silent_mode", rule.silentMode)
        ruleObj.put("vibrate", rule.vibrate)
        ruleObj.put("allow_priority_calls", rule.allowPriorityCalls)
        // Only written when non-null (null omits the key entirely) -- preserves the
        // null-vs-0 distinction described in KeywordRule's volume-field KDoc above.
        rule.ringVolumePercent?.let { ruleObj.put("ring_volume_percent", it) }
        rule.mediaVolumePercent?.let { ruleObj.put("media_volume_percent", it) }
        rule.alarmVolumePercent?.let { ruleObj.put("alarm_volume_percent", it) }
        rule.notificationVolumePercent?.let { ruleObj.put("notification_volume_percent", it) }
        // Only written when present (null omits the key entirely) -- preserves the
        // null-vs-empty-list distinction described in KeywordRule.allowedPackages's KDoc across
        // KeywordMappingStore's local cache save/load round trip.
        if (rule.allowedPackages != null) {
            ruleObj.put("allowed_packages", JSONArray(rule.allowedPackages))
        }
        rule.callParents?.let { ruleObj.put("call_parents", it) }
        ruleObj.put("dnd_action", rule.dndAction.jsonValue)
        ruleObj.put("allow_all", rule.allowAll)
        ruleObj.put("tablet_allow_all", rule.tabletAllowAll)
        rulesArray.put(ruleObj)
    }
    obj.put("rules", rulesArray)
    return obj.toString()
}

/**
 * Local on-device cache of the last-successfully-fetched [KeywordMapping], plain (unencrypted —
 * matches [WhitelistStore]'s posture; this isn't secret data) `SharedPreferences`.
 *
 * ## Integration point for the parallel per-user-config-bundle fetch worker
 * This app does not yet contain the network fetch for the keyword mapping — that plumbing is
 * being built separately in `UserConfigBundleSync.kt`. The expected contract: once that fetch
 * successfully retrieves and parses a `KeywordMapping` for the device's profile, it should call
 * [save] with it. This function/file deliberately does NOT perform any network I/O itself.
 *
 * ## Fail-safe behavior (mirrors [LockdownCalendarSync]/[RemoteWhitelistSync])
 * [save] should only ever be called after a successful fetch+parse. A fetch failure should
 * simply not call [save] -- [load] will then keep returning the last-known-good mapping rather
 * than the caller needing to write any "clear on failure" logic. A device that has never
 * received a mapping (older provisioning, or the bundle fetch hasn't completed once yet) has
 * [load] return null, which callers (see [AllowedAppsResolver.currentlyAllowedPackageNames])
 * must treat as "fall back to the legacy hardcoded [CalendarContext.kt] behavior," not as
 * "nothing is allowed."
 */
object KeywordMappingStore {
    private const val PREFS_NAME = "keyword_mapping_cache"
    private const val KEY_RAW_JSON = "raw_json"

    /** Persists [mapping] as the new last-known-good cached value. */
    fun save(context: Context, mapping: KeywordMapping) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_RAW_JSON, serializeKeywordMapping(mapping)).apply()
        } catch (e: Exception) {
            // Best-effort, matches this codebase's "never crash the HOME launcher over a local
            // cache write failure" discipline (e.g. WhitelistStore.load()'s seeding fallback).
        }
    }

    /** Reads the last cached [KeywordMapping]; null if never saved or the cache is unreadable/corrupt. */
    fun load(context: Context): KeywordMapping? {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val rawJson = prefs.getString(KEY_RAW_JSON, null) ?: return null
            parseKeywordMapping(rawJson)
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * The category-level resolution algorithm for this feature -- given the set of currently-active
 * lockdown-calendar event [activeTitles] (from [LockdownCalendarSync.getCachedActiveEventTitles])
 * and a parent-authored [mapping], computes the resolved set of allowed whitelist categories.
 *
 * **No longer [AllowedAppsResolver.currentlyAllowedPackageNames]'s actual allow/deny path as of
 * 2026-07-28** -- see [resolveAllowedAppPackages], which now does the real work by resolving
 * directly to package names (pre-computed by the desktop app, not filtered from [Whitelist.apps]
 * by category live on-device). This function is kept because its KDoc below documents real,
 * hard-won design history (the override-replaces-base decision, the default-deny-floor revert)
 * that [resolveAllowedAppPackages] inherits unchanged and cross-references rather than repeats,
 * and because [resolveWinningRuleForSlots] (still very much live, used by [SlotResolver] and
 * [resolveAllowedAppPackages] both) compares its own semantics against this function's by name in
 * several places below.
 *
 * ## FLAGGED FOR COORDINATOR CONFIRMATION -- this is the crux of the whole feature
 * Per this repo's CLAUDE.md (Stage 14): "a base keyword...sets a locked default, and a second
 * simultaneous/overlapping keyword...acts as an override on top of it" -- combined with today's
 * explicit requirement that an override's `allowed_categories` can be EMPTY and that must mean
 * "fully locked," strictly MORE restrictive than the base alone would have been. A plain UNION
 * of base + override categories can never satisfy that (union can only ever add permissions, not
 * remove them) -- so this implementation treats an active override as **fully REPLACING** the
 * base's resolved categories, not merging with them. Concretely: if "School" (base) grants
 * `["core"]` and "Sick" (override) is simultaneously active with `[]`, the resolved set is `{}`
 * (nothing allowed, not even core) -- NOT `{"core"}`. This is a real, security-relevant judgment
 * call reached by reasoning from the two pieces of guidance above, not something confirmed
 * verbatim from the user in these exact terms -- **please sanity-check this against what was
 * actually meant before treating it as final**, especially the "even 'core' gets revoked by an
 * empty override" consequence, which is a strong behavior (e.g. it would also block the Phone
 * button while "Sick" is active, unless the parent explicitly includes "core" in that rule's
 * `allowed_categories`).
 *
 * ## Multiple simultaneous overrides -- resolved by PRIORITY ORDER (2026-07-23 decision)
 * If more than one override rule's keyword is active at once (e.g. both "Sick" and "Seminary"
 * appear in active event titles simultaneously), the FIRST matching override in
 * [KeywordMapping.rules] wins outright -- its `allowed_categories` becomes the resolved set,
 * full stop, not merged/intersected with any other active override. [KeywordMapping.rules]'
 * list order IS the priority order (index 0 = highest priority) -- no separate priority number
 * field exists; the desktop `keyword_mapping_tab.py` editor's drag-and-drop reordering directly
 * produces this order. Explicit user direction, replacing an earlier intersection-based
 * ("most-restrictive-wins") first pass: "I guess we need to make a hierarchy for the words drag
 * and drop priority would be best."
 *
 * ## Multiple simultaneous base rules
 * If more than one base rule matches, their `allowed_categories` are UNIONed (not intersected) --
 * bases are additive floors, not restrictions, so there is no equivalent ambiguity here.
 *
 * ## No base rule active at all
 * If zero base rules match any currently-active title (e.g. no lockdown-calendar event is active
 * right now -- a weekend, a gap between events), this falls back to `{"core"}`, the same
 * default-deny floor [AllowedAppsResolver.currentlyAllowedPackageNames] already uses
 * unconditionally today -- NOT to an empty set, and NOT to "every whitelisted app." Reasoning:
 * "no schedule information available" should behave like "no lockdown calendar configured at
 * all" (today's fail-safe state), not like an active full lockout, which would make an
 * offline/never-synced device MORE restrictive than intended rather than falling back to a
 * known-safe baseline. **Reverted 2026-07-26**: a same-day change briefly made this return `null`
 * ("no category filter at all -- every whitelisted app allowed"), misreading a user request for
 * "when no calendar event is set that 'allowed' apps with no filter are allowed" as "unlock
 * everything" -- the user corrected this immediately and sharply: default-deny/blacklist-all-apps
 * is a CORE, non-negotiable principle of this whole app, and "no schedule" must never become more
 * permissive than a deliberately-configured "core" floor. Reverted in full; if a real "apps that
 * should always be reachable regardless of schedule" concept is wanted later, it needs its own
 * explicit category/tag the parent opts specific apps into -- not an implicit blanket unlock.
 *
 * **Formalized 2026-07-26**: exactly that "own explicit tag" now exists — see
 * [UNSCHEDULED_TIME_KEYWORD]'s KDoc. If [mapping] contains a rule with that exact keyword
 * (case-insensitive), its `allowedCategories` is used as the "nothing scheduled" fallback INSTEAD
 * of the hardcoded `{"core"}` below — giving the parent a real, editable, always-present place to
 * configure this state via the desktop GUI, rather than an invisible constant. A mapping with no
 * such rule (older, or never edited) falls through to the exact same `{"core"}` this always
 * returned — purely additive, not a behavior change for any device until the parent opts in by
 * editing that rule.
 *
 * @return the resolved set of whitelist category strings (may be empty -- see above).
 */
fun resolveAllowedCategories(activeTitles: Set<String>, mapping: KeywordMapping): Set<String> {
    val lowerTitles = activeTitles.map { it.lowercase() }

    // Priority order = list order (index 0 highest) -- the FIRST matching override wins
    // outright, full stop, not merged with any other simultaneously-active override. See the
    // KDoc above for why this replaced an earlier intersection-based approach.
    val firstMatchedOverride = mapping.rules.firstOrNull {
        it.role == KeywordRole.OVERRIDE && ruleIsActiveForTitles(it, lowerTitles, mapping.rules)
    }
    if (firstMatchedOverride != null) {
        return firstMatchedOverride.allowedCategories.toSet()
    }

    val matchedBases = mapping.rules.filter {
        it.role == KeywordRole.BASE && ruleIsActiveForTitles(it, lowerTitles, mapping.rules)
    }
    if (matchedBases.isNotEmpty()) {
        return matchedBases.flatMap { it.allowedCategories }.toSet()
    }

    val unscheduledTimeRule = mapping.rules.firstOrNull {
        it.keyword.equals(UNSCHEDULED_TIME_KEYWORD, ignoreCase = true)
    }
    return unscheduledTimeRule?.allowedCategories?.toSet() ?: setOf("core")
}

/**
 * Shared case-insensitive substring match used by both [resolveAllowedCategories] and
 * [resolveWinningRuleForSlots] to decide whether [rule]'s keyword is present in any of
 * [lowerTitles] (already-lowercased active event titles). Extracted so the two functions can
 * never drift apart on what "active" means for a rule -- do not duplicate this logic again.
 */
private fun ruleIsActiveForTitles(rule: KeywordRule, lowerTitles: List<String>, allRules: List<KeywordRule>): Boolean {
    val lowerKeyword = rule.keyword.lowercase()
    if (lowerKeyword.isBlank()) return false
    // "Chores Due" is driven only by the chore server (see resolveActiveRule), never the calendar.
    if (lowerKeyword.trim() == CHORES_DUE_KEYWORD.lowercase()) return false
    // Fixed 2026-11-02, real live-device bug: plain substring matching meant an "After School"
    // event ALSO activated the "School" rule (and "Before School" likewise), whose silent-mode /
    // priority-calls settings then won ringer resolution by list order and re-enabled Do Not
    // Disturb on every onResume(). A keyword now does NOT match a title when a LONGER rule keyword
    // that contains it (e.g. "after school" contains "school") also matches that same title --
    // the more specific rule owns the title. Unrelated keywords in one title ("Sick day after
    // school": "sick" is not inside "after school") still both match. A separate event titled
    // exactly "School" still activates the School rule, since the longer keyword isn't in it.
    val longerCoveringKeywords = allRules
        .map { it.keyword.lowercase() }
        .filter { it.length > lowerKeyword.length && it.contains(lowerKeyword) }
    return lowerTitles.any { title ->
        title.contains(lowerKeyword) && longerCoveringKeywords.none { title.contains(it) }
    }
}

/**
 * Determines the single "winning" keyword rule for slot-assignment purposes (see SlotResolver.kt,
 * a sibling file) -- DISTINCT from [resolveAllowedCategories]'s own resolution, which unions ALL
 * matching base rules together when no override is active (there is no single "winner" in that
 * case for category-visibility purposes). Slot assignment needs exactly one governing rule to
 * decide which keyword's slot-tagged app entry (if any) currently applies, so this function makes
 * an explicit, documented judgment call for that narrower purpose only:
 *
 * 1. If any OVERRIDE rule is active (same case-insensitive substring match against
 *    [activeTitles] as [resolveAllowedCategories] uses, via the shared [ruleIsActiveForTitles]
 *    helper), the first matching override by list order wins -- IDENTICAL to
 *    [resolveAllowedCategories]'s own override-priority logic, so slot resolution and category
 *    resolution always agree on which override governs when one is active.
 * 2. Otherwise, if any BASE rule is active, the FIRST matching base rule by list order is treated
 *    as the "winning" rule for slot purposes -- this is a genuine interpretation this function
 *    introduces (categories still union across ALL matching bases via [resolveAllowedCategories]
 *    unchanged; slot resolution just needs to pick one to be decisive). Since both base and
 *    override rules live in the same flat, single-priority-ordered [KeywordMapping.rules] list,
 *    this is a reasonable, consistent reading of "one shared keyword-priority hierarchy governs
 *    everything simultaneously active" -- but it has not been explicitly confirmed with the user
 *    in these exact terms and should be flagged for review if a real overlapping-multi-base-rule
 *    scenario ever surfaces in practice.
 * 3. If nothing is active at all: **as of 2026-07-26**, returns the [UNSCHEDULED_TIME_KEYWORD]
 *    rule if [mapping] has one (see that constant's KDoc) -- this lets the parent tag a slot entry
 *    with `slotKeyword == "Unscheduled Time"` and have it win here exactly like any other keyword,
 *    unifying "what fills this slot when nothing is scheduled" with the same mechanism as every
 *    other keyword instead of only the separate `slotIsDefault` flag. If no such rule exists
 *    (older/never-edited mapping), returns null exactly as before -- callers fall back to
 *    whatever their own "nothing scheduled" default is (e.g. [SlotResolver]'s `slotIsDefault`
 *    lookup, or [resolveAllowedCategories]'s `{"core"}` floor).
 *
 * @return the winning [KeywordRule], or null if no rule (base, override, or Unscheduled Time)
 *         currently matches.
 */
fun resolveWinningRuleForSlots(activeTitles: Set<String>, mapping: KeywordMapping): KeywordRule? {
    val lowerTitles = activeTitles.map { it.lowercase() }

    val firstMatchedOverride = mapping.rules.firstOrNull {
        it.role == KeywordRole.OVERRIDE && ruleIsActiveForTitles(it, lowerTitles, mapping.rules)
    }
    if (firstMatchedOverride != null) {
        return firstMatchedOverride
    }

    val matchedBase = mapping.rules.firstOrNull {
        it.role == KeywordRole.BASE && ruleIsActiveForTitles(it, lowerTitles, mapping.rules)
    }
    if (matchedBase != null) {
        return matchedBase
    }

    return mapping.rules.firstOrNull {
        it.keyword.equals(UNSCHEDULED_TIME_KEYWORD, ignoreCase = true)
    }
}

/**
 * Resolves a single [KeywordRule]'s package set — [KeywordRule.allowedPackages] directly when the
 * desktop has already computed it (the normal case for any bundle pushed since 2026-07-28), or a
 * one-time live fallback resolution against [whitelist] by category membership for an older bundle
 * that predates the field (null, not empty — see that field's KDoc). Never throws.
 */
internal fun resolveRulePackages(rule: KeywordRule, whitelist: Whitelist): Set<String> {
    rule.allowedPackages?.let { return it.toSet() }
    val categories = rule.allowedCategories.toSet()
    return whitelist.apps.filter { it.category in categories }.map { it.packageName }.toSet()
}

/**
 * Package-based counterpart to [resolveAllowedCategories] — added 2026-07-28 so
 * [AllowedAppsResolver] can look up the currently-allowed package set DIRECTLY, without filtering
 * [Whitelist.apps] by category at all. Identical override/base/union/[UNSCHEDULED_TIME_KEYWORD]
 * structure as [resolveAllowedCategories] (see that function's KDoc for the full reasoning behind
 * each rule), operating on resolved package sets ([resolveRulePackages]) instead of category-name
 * sets. The two functions MUST stay structurally identical — this is a deliberate parallel
 * implementation, not a refactor of [resolveAllowedCategories] itself, since that function is also
 * still used wherever only the category-level decision is needed (e.g. [SlotResolver] does not use
 * this at all, slot resolution has nothing to do with category/package unlocking).
 *
 * @return the resolved set of allowed package names (may be empty — see [resolveAllowedCategories]'s
 *         equivalent doc for why an empty result is a valid, meaningful "fully locked" state).
 */
fun resolveAllowedAppPackages(activeTitles: Set<String>, mapping: KeywordMapping, whitelist: Whitelist): Set<String> {
    val lowerTitles = activeTitles.map { it.lowercase() }

    val firstMatchedOverride = mapping.rules.firstOrNull {
        it.role == KeywordRole.OVERRIDE && ruleIsActiveForTitles(it, lowerTitles, mapping.rules)
    }
    if (firstMatchedOverride != null) {
        return resolveRulePackages(firstMatchedOverride, whitelist)
    }

    val matchedBases = mapping.rules.filter {
        it.role == KeywordRole.BASE && ruleIsActiveForTitles(it, lowerTitles, mapping.rules)
    }
    if (matchedBases.isNotEmpty()) {
        return matchedBases.flatMap { resolveRulePackages(it, whitelist) }.toSet()
    }

    val unscheduledTimeRule = mapping.rules.firstOrNull {
        it.keyword.equals(UNSCHEDULED_TIME_KEYWORD, ignoreCase = true)
    }
    if (unscheduledTimeRule != null) {
        return resolveRulePackages(unscheduledTimeRule, whitelist)
    }
    return whitelist.apps.filter { it.category == "core" }.map { it.packageName }.toSet()
}

/** Reserved rule name (case-insensitive): active whenever the chore server says the child is locked. */
const val CHORES_DUE_KEYWORD = "Chores Due"

/** The parent's "Chores Due" rule, or null for an older profile that has none. */
fun choresDueRule(mapping: KeywordMapping): KeywordRule? =
    mapping.rules.firstOrNull { it.keyword.trim().equals(CHORES_DUE_KEYWORD, ignoreCase = true) }

/**
 * The single rule in force right now: while [choreLocked], the "Chores Due" rule (it is not matched
 * against the calendar and outranks every other rule); otherwise [resolveWinningRuleForSlots].
 * Falls through to the normal winner when the profile has no "Chores Due" rule. Pure.
 */
fun resolveActiveRule(activeTitles: Set<String>, mapping: KeywordMapping, choreLocked: Boolean): KeywordRule? {
    if (choreLocked) choresDueRule(mapping)?.let { return it }
    return resolveWinningRuleForSlots(activeTitles, mapping)
}

/**
 * Whether every installed app is allowed, given the chore lock is NOT in force: the winning rule
 * has `allow_all`, or this is a tablet with `tablet_allow_all` and nothing is scheduled (no winning
 * rule, or only the "Unscheduled Time" default), or this is a tablet and the winning rule has its
 * own `tablet_allow_all`. Scheduled rules apply identically on tablets, so
 * School is School on every device. Precedence: Chores Due > active rule > tablet default. Pure.
 */
fun allowsEveryAppNow(tabletAllowAll: Boolean, isTablet: Boolean, winningRule: KeywordRule?): Boolean {
    val unscheduled = winningRule == null || winningRule.keyword.equals(UNSCHEDULED_TIME_KEYWORD, ignoreCase = true)
    if (tabletAllowAll && isTablet && unscheduled) return true
    if (isTablet && winningRule?.tabletAllowAll == true) return true
    return winningRule?.allowAll == true
}

/**
 * Whether [rule] (the currently winning rule, or null) turns the Phone/Texts buttons into "Call
 * <parent>" buttons. An explicit [KeywordRule.callParents] always wins; if it is unset, only a
 * keyword named Grounded defaults to ON. Pure for unit testing.
 */
fun ruleCallsParents(rule: KeywordRule?): Boolean {
    if (rule == null) return false
    return rule.callParents ?: rule.keyword.equals("grounded", ignoreCase = true)
}
