package com.rtvance.lockdownlauncher

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.util.Log

/**
 * To-the-minute scheduling (2026-11-21): the parent's rules must flip at the exact minute a calendar
 * event starts or ends. Which apps are allowed is already computed from the cached events against the
 * clock on every check; what lagged was the side effects (ringer, Do Not Disturb, volumes) that only ran
 * on the launcher's 2-minute tick while it was on screen. This receiver fires at the start of every
 * minute, even when the launcher is not showing, re-applies them, and schedules the next minute.
 * Uses an exact alarm when allowed, else an inexact one (may drift a little). No network. Never throws.
 */
class MinuteTickReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        try {
            if (ProvisioningStore.isProvisioned(context)) RingerModeController.apply(context)
        } catch (e: Throwable) {
            Log.w(TAG, "Minute tick failed", e)
        }
        schedule(context)
    }

    companion object {
        private const val TAG = "MinuteTick"

        /** Schedules the next tick at the start of the next minute. Re-scheduling replaces the old one. */
        fun schedule(context: Context) {
            try {
                val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pending = PendingIntent.getBroadcast(
                    context, 0, Intent(context, MinuteTickReceiver::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val now = System.currentTimeMillis()
                val next = now - now % 60_000L + 60_000L + 300L
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Could not schedule minute tick", e)
            }
        }
    }
}
