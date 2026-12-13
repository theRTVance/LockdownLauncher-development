package com.rtvance.lockdownlauncher

import android.content.Context

/**
 * Resolves which single package name (if any) should currently back one of the three
 * keyword-assignable grid-button slots -- "tasks", "navigation", "chores" (Phone/Texts resolve
 * via [DefaultAppResolver]'s OS-default APIs, Calendar stays a fixed whitelist entry per the
 * Stage 14 decision documented in this repo's CLAUDE.md -- none of those three go through this
 * resolver at all).
 *
 * ## Algorithm
 * 1. Determine the single "winning" keyword rule right now via [resolveWinningRuleForSlots] (NOT
 *    [resolveAllowedCategories] -- that function unions all matching base rules together when no
 *    override is active, so there's no single winner in that case; [resolveWinningRuleForSlots]
 *    makes the explicit choice needed here -- see its own KDoc in KeywordMapping.kt).
 * 2. If there IS a winning rule: look for a whitelist [AppEntry] with `slot == slot` and
 *    `slotKeyword` case-insensitively equal to the winning rule's keyword. If found, return its
 *    packageName.
 * 3. If there's a winning rule but no entry matches its keyword for this slot: if the winning
 *    rule is "fully locked" (its `allowedCategories` is empty), return null -- do NOT fall back to
 *    the slot's Default in this case. This is a real, explicit product decision, confirmed
 *    directly with the user: an empty-allowedCategories override (e.g. a "School" rule enforcing
 *    a legal locked-phone requirement) must block EVERYTHING, including slot overrides AND the
 *    slot's own Default -- the only way anything gets through is a HIGHER-PRIORITY keyword
 *    (e.g. "Emergency Override") simultaneously active, which would then itself be the winning
 *    rule returned by [resolveWinningRuleForSlots] (its own higher priority already makes IT win
 *    instead, per that function's existing list-order logic) -- not a special-case bypass added
 *    here, it falls out naturally from step 1 already picking the right winner.
 * 4. If there's a winning rule with non-empty allowedCategories but no slot entry matches its
 *    keyword: fall through to step 5 (use the Default) -- a rule with real permissions granted
 *    just doesn't happen to override this specific slot, that's normal/expected, not a lockout.
 * 5. If there's NO winning rule at all (nothing currently active/scheduled), or step 4 fell
 *    through: look for a whitelist AppEntry with `slot == slot` and `slotIsDefault == true`. If
 *    found, return its packageName.
 * 6. Otherwise return null (expected/normal for an unconfigured slot -- e.g. a slot with no
 *    Default assigned yet). As of 2026-07-26, "chores" is treated identically to "tasks"/
 *    "navigation" in every respect, including having a real Default -- the embedded Chore PWA
 *    WebView this used to fall back to was removed entirely (see [MainActivity.wireGridButtons]'s
 *    KDoc); callers no longer have any special-case fallback for a null "chores" result.
 *
 * Never throws -- any lookup failure (unprovisioned, corrupt whitelist, never-synced keyword
 * mapping, etc.) degrades to null, matching this codebase's established fail-safe discipline for
 * every resolver ([AllowedAppsResolver], [DefaultAppResolver]).
 */
object SlotResolver {

    /**
     * Same algorithm/return value as [resolveSlotPackage], but returns the whole resolved
     * [AppEntry] rather than just its package name. Added 2026-07-26 so callers that also need
     * the entry's `displayName` (see [MainActivity.refreshWhitelistButtonIcons] — the grid
     * button's own LABEL, not just its icon, needs to track whichever app is currently resolved
     * for a slot, e.g. showing "Scriptures" instead of a static "Chores" while a Church override
     * is active) don't have to do a second, potentially-inconsistent whitelist lookup by package
     * name alone (which could theoretically match the wrong entry if two entries ever shared a
     * package name). [resolveSlotPackage] is now defined in terms of this function so the two can
     * never disagree.
     */
    fun resolveSlotEntry(context: Context, slot: String): AppEntry? {
        return try {
            val whitelist = WhitelistStore.load(context)
            val keywordMapping = KeywordMappingStore.load(context)

            val winningRule = if (keywordMapping != null) {
                val activeTitles = LockdownCalendarSync.getCachedActiveEventTitles(context)
                resolveActiveRule(activeTitles, keywordMapping, ChoreLockStore.isLocked(context))
            } else {
                null
            }

            if (winningRule != null) {
                val keywordMatch = whitelist.apps.firstOrNull {
                    it.slot == slot && it.slotKeyword?.equals(winningRule.keyword, ignoreCase = true) == true
                }
                if (keywordMatch != null) {
                    return keywordMatch
                }
                if (winningRule.allowedCategories.isEmpty()) {
                    // Fully locked -- block everything for this slot, including the Default.
                    // See step 3 in the KDoc above.
                    return null
                }
                // Fall through to the Default lookup below (step 4/5).
            }

            whitelist.apps.firstOrNull { it.slot == slot && it.slotIsDefault }
        } catch (e: Exception) {
            null
        }
    }

    fun resolveSlotPackage(context: Context, slot: String): String? {
        return resolveSlotEntry(context, slot)?.packageName
    }

    /**
     * True only when this slot is under an active fully-locked override (step 3 in the class
     * KDoc above) with no matching keyword entry of its own -- i.e. [resolveSlotEntry] returned
     * null SPECIFICALLY because everything for this slot is being deliberately blocked right now,
     * not merely because nothing has been configured for it.
     *
     * Added 2026-07-26: needed to fix a real bug where [MainActivity]'s built-in Maps/Tasks
     * fallback (used when a slot has no override AND no per-user Default configured — see
     * `SLOT_BUILTIN_DEFAULT_PACKAGE`'s KDoc) could NOT tell "genuinely unconfigured" apart from
     * "explicitly locked out" from a plain null return alone, which would have let Maps/Tasks
     * silently bypass a fully-locked override (e.g. a "School" rule with `allowedCategories`
     * empty) — a real violation of this app's core default-deny/lockout principle. Callers must
     * check this FIRST and skip any built-in-default fallback entirely when it's true.
     */
    fun isSlotFullyBlocked(context: Context, slot: String): Boolean {
        return try {
            val whitelist = WhitelistStore.load(context)
            val keywordMapping = KeywordMappingStore.load(context) ?: return false

            val activeTitles = LockdownCalendarSync.getCachedActiveEventTitles(context)
            val winningRule = resolveActiveRule(activeTitles, keywordMapping, ChoreLockStore.isLocked(context)) ?: return false

            val keywordMatch = whitelist.apps.any {
                it.slot == slot && it.slotKeyword?.equals(winningRule.keyword, ignoreCase = true) == true
            }
            !keywordMatch && winningRule.allowedCategories.isEmpty()
        } catch (e: Exception) {
            false
        }
    }
}
