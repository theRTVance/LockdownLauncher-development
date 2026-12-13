package com.rtvance.lockdownlauncher

import android.content.Context
import java.util.concurrent.TimeUnit

/** The 3 tiers of [SyncHealthStore]'s escalation ladder, purely a function of elapsed time since
 *  [SyncHealthStore.firstDualFailureAtMillis] — see [syncHealthTierForElapsedMillis]. Extracted as
 *  a top-level pure function (not buried inside [MainActivity]) specifically so the boundary math
 *  is a plain JVM-testable unit, no Android framework/Context dependency needed to verify it. */
enum class SyncHealthTier { NONE, WARNING, RESTRICTED }

/** 0h-24h: [SyncHealthTier.NONE] (silent). 24h-72h: [SyncHealthTier.WARNING] (one non-blocking
 *  toast). 72h+: [SyncHealthTier.RESTRICTED] (core-only apps, tamper-checked). See the design
 *  spec's escalation-ladder section for why these exact boundaries. */
fun syncHealthTierForElapsedMillis(elapsedMillis: Long): SyncHealthTier {
    val warningThreshold = TimeUnit.HOURS.toMillis(24)
    val restrictedThreshold = TimeUnit.HOURS.toMillis(72)
    return when {
        elapsedMillis < warningThreshold -> SyncHealthTier.NONE
        elapsedMillis < restrictedThreshold -> SyncHealthTier.WARNING
        else -> SyncHealthTier.RESTRICTED
    }
}

/**
 * Tracks whether the device's two GitHub-dependent sync channels — Gist telemetry
 * ([GistSyncClient]) and the lockdown calendar fetch ([LockdownCalendarSync]) — are currently
 * failing, and for how long, to drive [MainActivity]'s sync-health escalation ladder (added
 * 2026-08-01). Replaces the old "a single 401 anywhere means the token is permanently dead"
 * behavior with a connectivity-aware, outage-assuming ladder — see the design spec at
 * `docs/superpowers/specs/2026-08-01-token-health-and-device-logs-design.md`.
 *
 * Plain unencrypted `SharedPreferences`, same shape/never-throws discipline as
 * [PreOverrideAudioStateStore]/[TokenStatusStore] — this is session/health state, not a secret.
 *
 * ## The core signal: [firstDualFailureAtMillis]
 * Captured (once, capture-if-absent — never overwritten while already set) the first time BOTH
 * [gistCurrentlyFailing] and [calendarCurrentlyFailing] are true AND
 * [ConnectivityCheck.hasValidatedInternet] reports real connectivity. A single channel failing
 * alone is never enough — per explicit user direction, Gist telemetry failing alone is never a
 * problem worth escalating over (it doesn't affect lockdown enforcement, and "we assume outage
 * and continue with the schedule we have cached" is the correct response on its own). Only when
 * NEITHER channel can reach GitHub, while the device genuinely has a network path to try, does
 * this represent a real signal worth escalating on.
 *
 * ## Connectivity loss does NOT clear an in-progress failure window
 * This is a deliberate correction from this feature's own design notes (which loosely described
 * "connectivity lost" as a clearAll() trigger) — on reflection that would be a real security
 * hole in this app's actual threat model (a child evading restriction), since it would let
 * toggling airplane mode periodically reset an in-progress escalation clock indefinitely. Instead,
 * losing connectivity is a pure no-op: it neither captures a new failure window (can't confirm a
 * real problem exists without connectivity to test) NOR clears an already-captured one. Time
 * keeps passing in real wall-clock terms either way, since [firstDualFailureAtMillis] is a plain
 * timestamp, not an incrementing counter — only a genuine channel SUCCESS or re-provisioning ever
 * clears it. This matches "airplane mode should not make this fail, even if a week goes by" for
 * the *capture* side while closing the evasion loophole on the *clear* side.
 *
 * ## `hasEverSyncedSuccessfully` — gates the OLD immediate-lockout behavior
 * Per explicit user direction ("if it has been connected to git and gist... we assume an
 * outage"), the escalation ladder's whole premise is that a device with a proven track record
 * gets the benefit of the doubt on a new failure. A device that has NEVER successfully synced
 * even once (still mid-setup, or has been broken since day one) does NOT get that benefit — an
 * immediate hard failure there is more likely a real setup problem than a transient outage, so
 * [GistSyncClient]'s existing immediate [TokenStatusStore.markExpired] overlay path is only
 * skipped in favor of this gradual ladder once this flag is true. See [GistSyncClient]'s
 * `patchGistFile()` for the actual gating logic.
 */
object SyncHealthStore {
    private const val PREFS_NAME = "sync_health_prefs"
    private const val KEY_FIRST_DUAL_FAILURE_AT = "first_dual_failure_at_millis"
    private const val KEY_GIST_FAILING = "gist_currently_failing"
    private const val KEY_CALENDAR_FAILING = "calendar_currently_failing"
    private const val KEY_HARD_RESTRICTED = "is_hard_restricted"
    private const val KEY_HAS_EVER_SYNCED = "has_ever_synced_successfully"

    /** Reports a Gist telemetry sync attempt's real HTTP-level result (never call this for a
     *  network-level exception — see class KDoc). Success clears the whole failure window
     *  (proves GitHub/auth is reachable, even if the calendar channel is separately broken). */
    fun recordGistResult(context: Context, success: Boolean) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_GIST_FAILING, !success).apply()
            if (success) {
                onChannelSucceeded(context)
            } else {
                maybeCaptureDualFailure(context)
            }
        } catch (e: Exception) {
            // Never crash the HOME launcher over sync-health bookkeeping.
        }
    }

    /** Same contract as [recordGistResult], for the lockdown calendar fetch channel. */
    fun recordCalendarResult(context: Context, success: Boolean) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_CALENDAR_FAILING, !success).apply()
            if (success) {
                onChannelSucceeded(context)
            } else {
                maybeCaptureDualFailure(context)
            }
        } catch (e: Exception) {
            // Never crash the HOME launcher over sync-health bookkeeping.
        }
    }

    /** A real success on either channel proves the problem (if any) has resolved -- full reset,
     *  matching "if the problem resolves itself, I don't want to have to do anything." */
    private fun onChannelSucceeded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_HAS_EVER_SYNCED, true)
            .remove(KEY_FIRST_DUAL_FAILURE_AT)
            .putBoolean(KEY_HARD_RESTRICTED, false)
            .apply()
    }

    /** Captures [firstDualFailureAtMillis] (only if not already set) when both channels are
     *  failing AND real connectivity is confirmed. No-op (does NOT capture) if connectivity is
     *  missing/unconfirmed -- see class KDoc's "connectivity loss does not clear" section for why
     *  this is a one-way gate, not a pause/resume mechanism. */
    private fun maybeCaptureDualFailure(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val bothFailing = prefs.getBoolean(KEY_GIST_FAILING, false) &&
            prefs.getBoolean(KEY_CALENDAR_FAILING, false)
        if (!bothFailing) return
        if (!ConnectivityCheck.hasValidatedInternet(context)) return
        if (prefs.contains(KEY_FIRST_DUAL_FAILURE_AT)) return

        prefs.edit().putLong(KEY_FIRST_DUAL_FAILURE_AT, System.currentTimeMillis()).apply()
    }

    /** The timestamp the current failure window began, or null if no dual failure is currently
     *  being tracked (never started, or already resolved). */
    fun firstDualFailureAtMillis(context: Context): Long? {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.contains(KEY_FIRST_DUAL_FAILURE_AT)) {
                prefs.getLong(KEY_FIRST_DUAL_FAILURE_AT, 0L)
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** True once this device has completed at least one successful sync (either channel) since
     *  it was last provisioned -- see class KDoc for how this gates the old immediate-lockout
     *  behavior in [GistSyncClient]. */
    fun hasEverSyncedSuccessfully(context: Context): Boolean {
        return try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_HAS_EVER_SYNCED, false)
        } catch (e: Exception) {
            false
        }
    }

    /** Set by [MainActivity]'s escalation ladder at the >=72h tier (no tampering evidence found)
     *  -- read by [AllowedAppsResolver] to force core-only app resolution. Implicitly cleared
     *  the instant [onChannelSucceeded] fires, so recovery needs no separate unlock step. */
    fun setHardRestricted(context: Context, restricted: Boolean) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_HARD_RESTRICTED, restricted).apply()
        } catch (e: Exception) {
            // Never crash the HOME launcher.
        }
    }

    /** True if the >=72h core-only restriction is currently in effect. */
    fun isHardRestricted(context: Context): Boolean {
        return try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_HARD_RESTRICTED, false)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Full reset -- failure flags, the failure-window timestamp, the hard restriction, AND
     * [hasEverSyncedSuccessfully]. Called only on re-provisioning (a fresh QR scan): the new
     * token/repo relationship hasn't yet proven itself, so it should go back through the same
     * "no benefit of the doubt until the first real success" gate a brand-new device would.
     */
    fun clearAll(context: Context) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().apply()
        } catch (e: Exception) {
            // Never crash the HOME launcher.
        }
    }
}
