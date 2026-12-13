package com.rtvance.lockdownlauncher

import android.content.Context

/**
 * Shared "what's currently allowed" logic, extracted from [AppTrayActivity]'s
 * `populateWhitelistGrid()` (Stage 23), which computed this union inline and was the only place
 * in the app that did. Extracted here so a second consumer — [LockdownAccessibilityService],
 * which needs the exact same set to decide whether a foreground app should be kicked back to
 * the launcher — can't silently drift out of sync with the App Tray's own idea of "allowed."
 * Two independent implementations of a default-deny allow-list is exactly the kind of
 * duplication this codebase's FUNCTIONS.md discipline exists to prevent.
 *
 * ## Fail-safe behavior
 * Like [WhitelistStore] and [getActiveCalendarCategories], this must never crash the app —
 * [LockdownAccessibilityService] in particular runs unattended in the background reacting to
 * arbitrary window-state-changed events, and a crash there would silently disable all of its
 * protection. Any failure loading the whitelist or calendar/context state is caught and treated
 * as "nothing extra is allowed right now" (falls back toward the empty set), not a crash.
 */
object AllowedAppsResolver {

    /**
     * Returns the set of package names currently allowed to be launched.
     *
     * **Tier 1 override**: if [TempUnlockStore.isAppBlockingDisabled] is true, this returns every
     * currently-installed launchable app's package name instead of computing the whitelist union
     * below at all — see the class this override was added for in
     * `docs/superpowers/specs/2026-07-23-temp-disable-app-blocking-design.md`.
     *
     * **Sync-health hard restriction (added 2026-08-01)**: checked next, after Tier-1 — if
     * [SyncHealthStore.isHardRestricted] is true (72+ hours of failed GitHub/calendar sync
     * despite real connectivity, per `docs/superpowers/specs/2026-08-01-token-health-and-device-logs-design.md`),
     * this short-circuits to `category == "core"` apps only, skipping every branch below. Tier-1
     * is deliberately checked first so a parent's in-the-moment PIN-gated unlock always wins over
     * this restriction.
     *
     * As of the keyword-mapping/modifier feature, the allowed PACKAGE set is computed one of two
     * ways depending on whether a parent-authored [KeywordMapping] has ever been synced to this
     * device (via [KeywordMappingStore] — the fetch/storage plumbing for that lives in
     * `UserConfigBundleSync.kt`):
     * - **Mapping available**: the package set is exactly [resolveAllowedAppPackages]'s result —
     *   this resolves directly to package names (the desktop pre-computes each rule's
     *   `allowedPackages` at bundle-build time — see that field's KDoc for why this replaced an
     *   earlier design where this function filtered [Whitelist.apps] by category live on every
     *   call). This REPLACES the old hardcoded [getActiveCalendarCategories] church/afterhours
     *   keyword logic entirely for that resolution.
     * - **No mapping yet** (never synced — e.g. older provisioning, or the bundle fetch hasn't
     *   completed once): falls back to the original, pre-existing, CATEGORY-based behavior —
     *   `{"core"} ∪ getActiveCalendarCategories()`, filtered against [Whitelist.apps] by
     *   category — so a device with no keyword mapping is exactly as permissive/restrictive as it
     *   was before this feature existed, per this codebase's "never regress a device to fully
     *   broken because a new optional feature hasn't loaded yet" discipline. This is the ONE
     *   remaining place in this function that still reasons about category at all.
     *
     * In both cases, YouTube is unioned in afterward if [ContextSettingsStore.isYoutubeAllowed] is
     * set — unchanged in effect from before, and NOT overridden by a fully-locked keyword-mapping
     * result — but resolved differently per branch: the legacy branch adds `"youtube"` to its
     * category set (as it always has); the keyword-mapping branch unions in the actual package
     * names of whatever [Whitelist.apps] entries are tagged `category == "youtube"` directly,
     * since that branch no longer filters by category for anything else. Flagging this explicitly:
     * an override rule with an empty `allowedPackages`/`allowedCategories` (e.g. "Sick") is
     * documented as "fully locked," but the on-device YouTube toggle still adds YouTube on top of
     * that regardless, exactly like it always has for the legacy calendar-category path. This
     * wasn't asked to change and was left as-is to avoid scope creep — worth the coordinator/user
     * double-checking that a "fully locked" override should truly still allow YouTube if the
     * toggle happens to be on.
     *
     * **2026-07-26**: a same-day change briefly made this skip category filtering entirely when
     * nothing is scheduled (every whitelisted app allowed regardless of category) — reverted the
     * same day after direct, sharp user correction: default-deny/blacklist-all-apps is a CORE,
     * non-negotiable principle of this whole app, and "nothing scheduled" must never become more
     * permissive than the deliberately-configured `{"core"}` floor. See
     * [resolveAllowedCategories]'s KDoc "Reverted 2026-07-26" note for the full story.
     *
     * **Then, same day, the real intended feature**: a per-app opt-in
     * ([AppEntry.availableWhenUnscheduled], defaulting to `false`) lets the parent explicitly mark
     * SPECIFIC apps as reachable during unscheduled time, independent of category — e.g. "YouTube:
     * Available" while most other apps stay unreachable outside School/Church/Homework/Chores/
     * Bedtime windows. This only applies when a keyword mapping is available AND nothing is
     * currently scheduled at all (detected via [resolveWinningRuleForSlots] returning `null` —
     * reused rather than re-derived, since that function already distinguishes "nothing scheduled"
     * from "a rule resolved to `{\"core\"}` on purpose," which [resolveAllowedCategories]'s return
     * value alone can't tell apart). Every opted-in app is unioned into the result on top of the
     * normal category-filtered set — never as a replacement for it, and never applied when
     * something IS actively scheduled (an active rule's own `allowed_categories` is authoritative
     * then, full stop, no unscheduled-time opt-ins layered on top).
     *
     * This does NOT include this app's own package, system UI, the IME, or any other
     * "must always work" package — those are a separate, narrower concern specific to
     * [LockdownAccessibilityService]'s own foreground-app check, not part of "what's on the
     * whitelist." Callers that need the broader "never kick this out" set should union this
     * result with their own always-allowed packages, not fold them into this function.
     *
     * @return the set of [AppEntry.packageName] values currently allowed; empty if the
     *   whitelist is empty/unloadable or nothing currently-active is allowed.
     */
    fun currentlyAllowedPackageNames(context: Context): Set<String> {
        // Fixed 2026-10-16, real user-reported bug ("apps that came preinstalled show in the app
        // tray... no of them should be in the list at all"): this never checked whether the
        // device was actually provisioned at all. An unprovisioned device falls through to
        // filtering `WhitelistStore`'s bundled `default_whitelist.json` seed (best-guess package
        // names like com.google.android.calendar/maps/tasks, NOT parent-authored data) by
        // category == "core" -- on any phone where one of those guesses happens to match a real
        // preinstalled app, it showed up as "currently allowed" before a parent had scanned a
        // single QR code. Default-deny is a core, non-negotiable principle of this whole app (see
        // this function's own KDoc history on the 2026-07-26 revert) -- "not provisioned yet"
        // must be the most restrictive state of all, not a state that falls back to bundled
        // guesses. Checked before even Tier 1, since an unprovisioned device realistically has no
        // legitimate PIN-gated unlock scenario to begin with.
        if (!ProvisioningStore.isProvisioned(context)) {
            return emptySet()
        }

        if (TempUnlockStore.isAppBlockingDisabled(context)) {
            // Tier 1 "Temporarily Disable App Blocking" — see
            // docs/superpowers/specs/2026-07-23-temp-disable-app-blocking-design.md. Every
            // installed app counts as allowed while this is active, which simultaneously fixes
            // both of this function's consumers: LockdownAccessibilityService's foreground-app
            // kickout check (nothing is ever "non-whitelisted" while this is true, so it never
            // fires) and AppTrayActivity's allow-list intersection (see Task 4 for the matching
            // display-side change needed there). Fails safe to the normal whitelist path below
            // if enumeration itself throws, same as every other branch in this function.
            return try {
                listInstalledLauncherApps(context).map { it.packageName }.toSet()
            } catch (e: Exception) {
                emptySet()
            }
        }

        if (ChoreLockStore.isLocked(context)) {
            // Chore lock (2026-11-21): a past-due chore beats every schedule rule (School,
            // Grounded, ...), both allow-all switches and the sync-health restriction below.
            // Checked after Tier 1 so a parent's PIN unlock still wins. If the parent has a
            // "Chores Due" rule, only ITS apps (the `chores` category) open; Commission is always
            // added so a forgotten category entry can never trap the child with no way to do the
            // chores. No such rule (older profile) = Commission only.
            return try {
                val mapping = KeywordMappingStore.load(context)
                val rule = mapping?.let { choresDueRule(it) }
                val ruleApps = if (rule != null) resolveRulePackages(rule, WhitelistStore.load(context)) else emptySet()
                ruleApps + ChoreLockStore.COMMISSION_PACKAGE
            } catch (e: Exception) {
                setOf(ChoreLockStore.COMMISSION_PACKAGE)
            }
        }

        if (allowsEveryInstalledApp(context)) {
            // "Allow all apps" (2026-11-21): the winning rule has allow_all, or this is a tablet
            // and the profile has tablet_allow_all. The chore lock above has already been handled.
            return try {
                listInstalledLauncherApps(context).map { it.packageName }.toSet()
            } catch (e: Exception) {
                emptySet()
            }
        }

        if (SyncHealthStore.isHardRestricted(context)) {
            // Sync-health escalation ladder's >=72h tier (MainActivity.checkSyncHealthEscalation,
            // added 2026-08-01) — the device hasn't been able to reach GitHub/gist OR the
            // lockdown calendar for 72+ hours despite having real connectivity, so this falls
            // back to a hard-restricted core-only set rather than trusting a possibly-stale
            // cached whitelist/calendar resolution indefinitely.
            //
            // Deliberately checked AFTER the Tier-1 temp-unlock branch above, not before —
            // resolved with the user 2026-08-02: a PIN-gated, in-the-moment parent action
            // outranks 3 days of failed background sync. If the parent is standing there with
            // Tier-1 enabled, this restriction never even gets evaluated.
            return try {
                WhitelistStore.load(context).apps
                    .filter { it.category == "core" }
                    .map { it.packageName }
                    .toSet()
            } catch (e: Exception) {
                emptySet()
            }
        }

        return try {
            val whitelist = WhitelistStore.load(context)

            val keywordMapping = KeywordMappingStore.load(context)
            var nothingCurrentlyScheduled = false
            val allowedPackages: Set<String> = if (keywordMapping != null) {
                val activeTitles = LockdownCalendarSync.getCachedActiveEventTitles(context)
                nothingCurrentlyScheduled = resolveWinningRuleForSlots(activeTitles, keywordMapping) == null
                val resolved = resolveAllowedAppPackages(activeTitles, keywordMapping, whitelist).toMutableSet()
                if (ContextSettingsStore.isYoutubeAllowed(context)) {
                    resolved += whitelist.apps.filter { it.category == "youtube" }.map { it.packageName }
                }
                resolved
            } else {
                val allowedCategories = mutableSetOf("core").apply { addAll(getActiveCalendarCategories(context)) }
                if (ContextSettingsStore.isYoutubeAllowed(context)) {
                    allowedCategories.add("youtube")
                }
                whitelist.apps.filter { it.category in allowedCategories }.map { it.packageName }.toSet()
            }

            // Per-app "available during unscheduled time" opt-in — see this function's KDoc.
            // Only unions in when NOTHING is scheduled at all; an actively-matched rule's own
            // allowed_categories is authoritative and this never layers on top of it.
            val unscheduledOptInPackages = if (nothingCurrentlyScheduled) {
                whitelist.apps
                    .filter { it.availableWhenUnscheduled }
                    .map { it.packageName }
                    .toSet()
            } else {
                emptySet()
            }

            allowedPackages + unscheduledOptInPackages
        } catch (e: Exception) {
            emptySet()
        }
    }

    /**
     * Keyword of the single rule currently winning for ringer/slot purposes (the same
     * [resolveWinningRuleForSlots] result [RingerModeController] uses), or null if no keyword
     * mapping has synced or nothing wins. Never throws. Used by the "GROUNDED" banner.
     */
    fun activeRuleKeyword(context: Context): String? = activeRule(context)?.keyword

    /** The single currently-winning [KeywordRule], or null. Never throws. */
    fun activeRule(context: Context): KeywordRule? {
        return try {
            val mapping = KeywordMappingStore.load(context) ?: return null
            resolveActiveRule(LockdownCalendarSync.getCachedActiveEventTitles(context), mapping, ChoreLockStore.isLocked(context))
        } catch (e: Exception) {
            null
        }
    }

    /**
     * True when "allow all" applies right now and the chore lock is not in force: this is a tablet
     * with the profile's `tablet_allow_all` on and nothing scheduled, or the winning rule has `allow_all` (see [allowsEveryAppNow]).
     * Used by [currentlyAllowedPackageNames] and by the App Tray. Never throws.
     */
    fun allowsEveryInstalledApp(context: Context): Boolean {
        return try {
            if (ChoreLockStore.isLocked(context)) return false
            val mapping = KeywordMappingStore.load(context)
            val winner = mapping?.let {
                resolveWinningRuleForSlots(LockdownCalendarSync.getCachedActiveEventTitles(context), it)
            }
            allowsEveryAppNow(TabletAllowAllStore.isEnabled(context), isTabletDevice(context), winner)
        } catch (e: Exception) {
            false
        }
    }
}
