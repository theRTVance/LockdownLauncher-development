package com.rtvance.lockdownlauncher

import android.content.Context
import android.media.AudioManager

/**
 * Captures the device's real ringer mode / per-stream volume levels the moment
 * [RingerModeController] is about to apply an override (silent/vibrate/a volume slider), and
 * restores them once no rule is overriding anything anymore. Added 2026-08-01 to fix a real bug:
 * [RingerModeController.apply] was stateless and always hardcoded `RINGER_MODE_NORMAL` when no
 * rule was winning, which silently overwrote whatever ringer mode/volume the phone genuinely had
 * before the override (e.g. a legitimately parent-set Vibrate, or a media volume the kid had
 * turned down themselves) instead of restoring it.
 *
 * Plain, unencrypted `SharedPreferences` — matches [BackgroundStore]/[ContextSettingsStore]'s
 * posture; this isn't secret data, just a short-lived numeric snapshot.
 *
 * ## Why "capture only if absent" is the whole point
 * Two overrides can be active back-to-back (e.g. a "School" base rule immediately followed by a
 * "Sick" override, both silencing the phone) without ever passing through a truly-unoverridden
 * state in between. If each override's `apply()` call re-captured "current" state unconditionally,
 * the second capture would snapshot the FIRST override's already-silenced state, and the eventual
 * restore would put the phone back into "School-silenced" instead of the real pre-School baseline.
 * [captureIfAbsent] only ever writes a snapshot when none is currently stored, so the stored
 * snapshot always reflects the state from before the *first* override in an unbroken chain, and
 * [restoreAndClear] is what finally closes that chain out.
 *
 * ## Survives process death by construction
 * SharedPreferences is the persistence layer itself, so a snapshot captured before an override
 * survives the launcher process being killed/restarted mid-override — [restoreAndClear] run from
 * a later process still restores the correct original values.
 */
object PreOverrideAudioStateStore {
    private const val PREFS_NAME = "pre_override_audio_state"
    private const val KEY_HAS_SNAPSHOT = "has_snapshot"
    private const val KEY_RINGER_MODE = "ringer_mode"
    private const val KEY_RING_VOLUME = "ring_volume"
    private const val KEY_MEDIA_VOLUME = "media_volume"
    private const val KEY_ALARM_VOLUME = "alarm_volume"
    private const val KEY_NOTIFICATION_VOLUME = "notification_volume"
    private const val KEY_INTERRUPTION_FILTER = "interruption_filter"
    private const val KEY_DND_TOUCHED = "dnd_touched"

    // Separate prefs file on purpose: restoreAndClear() wipes PREFS_NAME wholesale, and the
    // once-per-rule marker must outlive nothing but its own rule (cleared explicitly below).
    private const val DND_MARKER_PREFS = "dnd_once_marker"
    private const val KEY_DND_ONCE_RULE = "once_rule_keyword"

    /** Keyword of the rule whose once-style DND action already ran, or null. */
    fun dndOnceRuleApplied(context: Context): String? = try {
        context.getSharedPreferences(DND_MARKER_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DND_ONCE_RULE, null)
    } catch (e: Exception) {
        null
    }

    /** Records (or, with null, clears) the rule whose once-style DND action already ran. */
    fun setDndOnceRuleApplied(context: Context, keyword: String?) {
        try {
            val edit = context.getSharedPreferences(DND_MARKER_PREFS, Context.MODE_PRIVATE).edit()
            if (keyword == null) edit.remove(KEY_DND_ONCE_RULE) else edit.putString(KEY_DND_ONCE_RULE, keyword)
            edit.apply()
        } catch (e: Exception) {
            // Best-effort.
        }
    }

    /** Marks that this override chain changed DND, so restoreAndClear() should put it back. */
    fun markDndTouched(context: Context) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_DND_TOUCHED, true).apply()
        } catch (e: Exception) {
            // Best-effort.
        }
    }

    /**
     * Snapshots [audioManager]'s current ringer mode and the 4 stream volumes this app ever
     * touches (ring/media/alarm/notification) — but ONLY if no snapshot is already stored. See
     * this object's KDoc for why that gate is the entire correctness property of this class.
     * Never throws.
     */
    fun captureIfAbsent(context: Context, audioManager: AudioManager, currentInterruptionFilter: Int? = null) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_HAS_SNAPSHOT, false)) {
                return // Already have a pre-override baseline -- do not overwrite it.
            }
            prefs.edit()
                .putBoolean(KEY_HAS_SNAPSHOT, true)
                .putInt(KEY_RINGER_MODE, audioManager.ringerMode)
                .putInt(KEY_INTERRUPTION_FILTER, currentInterruptionFilter ?: -1)
                .putInt(KEY_RING_VOLUME, audioManager.getStreamVolume(AudioManager.STREAM_RING))
                .putInt(KEY_MEDIA_VOLUME, audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
                .putInt(KEY_ALARM_VOLUME, audioManager.getStreamVolume(AudioManager.STREAM_ALARM))
                .putInt(
                    KEY_NOTIFICATION_VOLUME,
                    audioManager.getStreamVolume(AudioManager.STREAM_NOTIFICATION)
                )
                .apply()
        } catch (e: Exception) {
            // Best-effort -- matches this codebase's "never crash the HOME launcher" discipline.
        }
    }

    /** Whether a pre-override snapshot is currently stored (i.e. an override is/was active). */
    fun hasSnapshot(context: Context): Boolean {
        return try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_HAS_SNAPSHOT, false)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Writes the stored snapshot's ringer mode + 4 stream volumes back to [audioManager], then
     * clears the snapshot -- but ONLY after every write succeeds, so a mid-restore exception
     * leaves the snapshot intact for the next [RingerModeController.apply] tick to retry, rather
     * than silently losing the real pre-override baseline forever. No-ops if [hasSnapshot] is
     * false. Never throws.
     */
    fun restoreAndClear(
        context: Context,
        audioManager: AudioManager,
        notificationManager: android.app.NotificationManager? = null
    ) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_HAS_SNAPSHOT, false)) {
                return
            }

            audioManager.ringerMode = prefs.getInt(KEY_RINGER_MODE, AudioManager.RINGER_MODE_NORMAL)
            audioManager.setStreamVolume(
                AudioManager.STREAM_RING,
                prefs.getInt(KEY_RING_VOLUME, audioManager.getStreamVolume(AudioManager.STREAM_RING)),
                0
            )
            audioManager.setStreamVolume(
                AudioManager.STREAM_MUSIC,
                prefs.getInt(KEY_MEDIA_VOLUME, audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)),
                0
            )
            audioManager.setStreamVolume(
                AudioManager.STREAM_ALARM,
                prefs.getInt(KEY_ALARM_VOLUME, audioManager.getStreamVolume(AudioManager.STREAM_ALARM)),
                0
            )
            audioManager.setStreamVolume(
                AudioManager.STREAM_NOTIFICATION,
                prefs.getInt(
                    KEY_NOTIFICATION_VOLUME,
                    audioManager.getStreamVolume(AudioManager.STREAM_NOTIFICATION)
                ),
                0
            )

            // Put DND back only if THIS chain changed it, and only if we know what it was.
            val savedFilter = prefs.getInt(KEY_INTERRUPTION_FILTER, -1)
            if (notificationManager != null && prefs.getBoolean(KEY_DND_TOUCHED, false) && savedFilter > 0) {
                notificationManager.setInterruptionFilter(savedFilter)
            }

            // Only clear once every write above has completed without throwing.
            prefs.edit().clear().apply()
        } catch (e: Exception) {
            // Leave the snapshot in place -- see this function's KDoc. Never crash the launcher.
        }
    }
}
