package com.rtvance.lockdownlauncher

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import kotlin.math.roundToInt

/**
 * Applies the currently-winning keyword rule's Silent Mode / Vibrate / Allow Priority Calls /
 * per-stream volume "Advanced Settings" (parent-authored on the desktop app — see [KeywordRule]'s
 * KDoc for all 7 fields) to the device's actual ringer mode, notification interruption filter,
 * and Ring/Media/Alarm/Notification stream volumes.
 *
 * **Updated 2026-08-01** to also capture and restore the device's real pre-override state via
 * [PreOverrideAudioStateStore], and to apply the 4 independent volume-percent fields — see that
 * object's KDoc for why "capture only once per unbroken override chain, restore on the way out"
 * is the correctness property this class now depends on. Before this change, [apply] was
 * stateless and always hardcoded `RINGER_MODE_NORMAL` when nothing was overriding, silently
 * discarding whatever the phone's real ringer mode/volumes were before the override started.
 *
 * Added 2026-07-27. This is a pure side-effect controller, not a new resolution algorithm — it
 * deliberately reuses [resolveWinningRuleForSlots] (the SAME "which single rule currently
 * governs" function [SlotResolver.kt] already uses) rather than writing a second, possibly-
 * diverging "what's active right now" determination. This mirrors [SlotResolver]'s own KDoc
 * discipline against exactly that kind of duplication.
 *
 * ## Why [resolveWinningRuleForSlots], not [resolveAllowedCategories]
 * [resolveAllowedCategories] unions ALL matching base rules together when no override is active —
 * there is no single "winner" in that case for category-visibility purposes, and rightly so
 * (bases are additive floors). But a ringer mode is not additive; the phone can only be in one
 * ringer mode at a time, so this needs the same single-winner semantics [SlotResolver] already
 * needed for the same underlying reason. Using [resolveWinningRuleForSlots] here keeps "which
 * rule governs the phone's behavior right now" consistent across slot assignment and ringer mode,
 * rather than introducing a third, subtly different notion of "active."
 *
 * ## Fail-safe behavior
 * - No Do Not Disturb access granted (`isNotificationPolicyAccessGranted` false) -> silent no-op.
 *   This permission is opt-in via a dedicated Settings button
 *   ([showDoNotDisturbAccessRationaleThenRequest]); this function does not nag for it — that's
 *   the Settings screen's job, matching how [PhotoObserver]/[SmsObserver] etc. don't nag for
 *   their own permissions either.
 * - No keyword mapping ever synced, or no rule currently wins (e.g. nothing scheduled and no
 *   "Unscheduled Time" rule configured), or the winning rule has no override fields set at all ->
 *   if a [PreOverrideAudioStateStore] snapshot exists (a prior override was applied and never
 *   restored), the real pre-override ringer mode/volumes are restored. **Corrected 2026-10-16**:
 *   if NO snapshot exists either, this is now a true no-op — the user's own ringer mode/Do Not
 *   Disturb state is left completely untouched. This used to unconditionally force
 *   `RINGER_MODE_NORMAL` + `INTERRUPTION_FILTER_ALL` even in this case ("same as before this
 *   class captured any state" — i.e. mirroring this class's own original, stateless, always-
 *   hardcode-NORMAL behavior from before the 2026-08-01 snapshot/restore work). In practice that
 *   meant fighting the user's own manually-set ringer mode/DND every single `onResume()` and
 *   every 2-minute periodic tick, even on a device where no rule was ever supposed to be
 *   overriding anything at all — a real, user-reported regression, not a deliberate design
 *   choice worth keeping. The only two reasons this function should ever touch audio state are
 *   (a) actively applying a winning rule's override, or (b) restoring a snapshot it itself
 *   captured — nothing else.
 * - Any exception anywhere in this path is swallowed — never let a ringer-mode side effect crash
 *   the HOME launcher, the same discipline every other resolver/controller in this codebase
 *   follows (see [SlotResolver], [AllowedAppsResolver]).
 *
 * Call from the main thread — this only touches `SharedPreferences`-backed local caches
 * ([KeywordMappingStore], [LockdownCalendarSync]'s cache) and two lightweight system-service
 * calls, no network I/O, so no backgrounding is needed (matches [SlotResolver]'s same posture).
 */
object RingerModeController {

    /**
     * Re-evaluates and applies the ringer mode / interruption filter for right now. Intended to
     * be called on the same cadence as every other "repaint from cache" step —
     * [MainActivity.refreshUiFromCache], itself invoked from both `onResume()` and the 2-minute
     * periodic sync tick.
     */
    fun apply(context: Context) {
        try {
            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!notificationManager.isNotificationPolicyAccessGranted) {
                return // No permission -- silently no-op, never crash, never nag here.
            }

            val keywordMapping = KeywordMappingStore.load(context)
            val winningRule = if (keywordMapping != null) {
                val activeTitles = LockdownCalendarSync.getCachedActiveEventTitles(context)
                resolveActiveRule(activeTitles, keywordMapping, ChoreLockStore.isLocked(context))
            } else {
                null
            }

            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

            // "Override active" now covers silent/vibrate AND any of the 4 independent volume
            // fields -- a rule that sets ONLY e.g. mediaVolumePercent (no silent/vibrate) still
            // needs a captured baseline to restore to once it stops winning. See
            // PreOverrideAudioStateStore's KDoc for why capture must happen before ANY override
            // side effect below, and restore must happen when NONE of these are true.
            val isOverrideActive = winningRule != null && (
                winningRule.silentMode ||
                    winningRule.vibrate ||
                    winningRule.ringVolumePercent != null ||
                    winningRule.mediaVolumePercent != null ||
                    winningRule.alarmVolumePercent != null ||
                    winningRule.notificationVolumePercent != null
                )

            val dndAction = winningRule?.dndAction ?: DndAction.LEAVE
            val managesDnd = dndAction != DndAction.LEAVE

            if (!isOverrideActive && !managesDnd) {
                PreOverrideAudioStateStore.setDndOnceRuleApplied(context, null)
                // Fixed 2026-10-16, real bug from an Opus-assisted review + explicit user
                // report: this used to fall through to the `when` block below even here, whose
                // `winningRule == null` (or no-silent/no-vibrate) branch unconditionally forced
                // RINGER_MODE_NORMAL + INTERRUPTION_FILTER_ALL -- fighting the user's own
                // manually-set ringer mode/Do Not Disturb every single time this ran (every
                // onResume + every 2-minute periodic tick), even when NOTHING was supposed to be
                // overriding anything at all. The only time this function should touch the
                // device's audio state at all is (a) actively applying a winning rule's
                // override, or (b) restoring a snapshot THIS class itself captured. Neither
                // applies here, so this is now a true no-op -- the user's own settings are left
                // alone.
                if (PreOverrideAudioStateStore.hasSnapshot(context)) {
                    // Restores DND only if an earlier rule in the chain changed it (2026-11-05:
                    // no longer forces INTERRUPTION_FILTER_ALL unconditionally).
                    PreOverrideAudioStateStore.restoreAndClear(context, audioManager, notificationManager)
                }
                return
            }

            // winningRule is non-null here: both isOverrideActive and managesDnd imply it.
            val rule = winningRule!!
            PreOverrideAudioStateStore.captureIfAbsent(
                context, audioManager, notificationManager.currentInterruptionFilter
            )

            if (isOverrideActive) {
                when {
                    rule.silentMode -> audioManager.ringerMode = AudioManager.RINGER_MODE_SILENT
                    rule.vibrate -> audioManager.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                    // Volume-only rule: normalize ringer mode. DND is no longer touched here --
                    // that is the rule's dndAction's job (this used to force DND off every tick).
                    else -> audioManager.ringerMode = AudioManager.RINGER_MODE_NORMAL
                }
                applyVolumeTargets(audioManager, rule)
            }

            applyDnd(context, notificationManager, rule, dndAction)
        } catch (e: Throwable) {
            // Never crash the HOME launcher over a ringer-mode side effect -- matches this
            // codebase's established fail-safe discipline for every resolver/controller. Widened
            // from `catch (e: Exception)` 2026-10-16 for the same reason as every other observer
            // touched this session.
        }
    }

    /**
     * Applies [rule]'s [DndAction] via the pure [dndFilterToApply]. Added 2026-11-05. Priority
     * means Android's own Priority mode: who gets through is the phone's own setting, so this
     * deliberately NEVER writes `notificationPolicy` (it used to overwrite it with
     * PRIORITY_SENDERS_ANY). Once-style actions are remembered per rule keyword so a later change
     * by the user (even turning DND off) is left alone until the rule ends.
     */
    private fun applyDnd(
        context: Context,
        notificationManager: NotificationManager,
        rule: KeywordRule,
        action: DndAction
    ) {
        val isOnceStyle = action == DndAction.ONCE || action == DndAction.OFF_ONCE
        val alreadyApplied = isOnceStyle &&
            PreOverrideAudioStateStore.dndOnceRuleApplied(context) == rule.keyword
        val target = dndFilterToApply(
            action, rule.allowPriorityCalls, notificationManager.currentInterruptionFilter, alreadyApplied
        )
        if (target != null) {
            PreOverrideAudioStateStore.markDndTouched(context)
            notificationManager.setInterruptionFilter(target)
        }
        // Marker only while a once-style rule wins; any other state clears it so the NEXT start
        // of a once rule applies again.
        PreOverrideAudioStateStore.setDndOnceRuleApplied(context, if (isOnceStyle) rule.keyword else null)
    }

    /**
     * Applies [rule]'s 4 independent Ring/Media/Alarm/Notification volume-percent targets (each
     * 0-100, null = "don't touch this stream" — see [KeywordRule]'s KDoc) via
     * `setStreamVolume`, scaled against that stream's actual `getStreamMaxVolume` (device/stream
     * dependent, not a fixed constant). Called unconditionally alongside the silent/vibrate/normal
     * ringer-mode branch above -- a rule can set volume targets with or without also silencing the
     * phone. `flags = 0` -- no UI toast/sound for this programmatic change, matching how every
     * other automated side effect in this app avoids surprising the child with system chrome.
     */
    private fun applyVolumeTargets(audioManager: AudioManager, rule: KeywordRule) {
        fun applyOne(percent: Int?, stream: Int) {
            if (percent == null) return
            val maxVolume = audioManager.getStreamMaxVolume(stream)
            val targetLevel = ((percent / 100.0) * maxVolume).roundToInt().coerceIn(0, maxVolume)
            audioManager.setStreamVolume(stream, targetLevel, 0)
        }
        applyOne(rule.ringVolumePercent, AudioManager.STREAM_RING)
        applyOne(rule.mediaVolumePercent, AudioManager.STREAM_MUSIC)
        applyOne(rule.alarmVolumePercent, AudioManager.STREAM_ALARM)
        applyOne(rule.notificationVolumePercent, AudioManager.STREAM_NOTIFICATION)
    }
}
