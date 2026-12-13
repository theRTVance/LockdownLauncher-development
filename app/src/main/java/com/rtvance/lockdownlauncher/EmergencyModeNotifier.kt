package com.rtvance.lockdownlauncher

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * Posts a real system notification when the CHILD PIN (not the parent PIN) is used to clear
 * Emergency Mode — added 2026-10-16, explicit user direction: "let the childs pin reset the
 * emergency mode for up to 5 days. BUT put a notification that the parent needs to fix it in the
 * notification tray." See [FailsafeChildClearStore]'s KDoc for the grace-period mechanics this
 * notification accompanies.
 *
 * The notification is `setOngoing(true)` (not swipe-dismissable) and high priority — deliberately
 * hard to miss/ignore, since its whole purpose is to flag an unresolved problem to the parent,
 * not to quietly log it somewhere only they'd find if they went looking.
 */
object EmergencyModeNotifier {
    private const val CHANNEL_ID = "emergency_mode_child_clear"
    private const val NOTIFICATION_ID = 1001

    /** Called once from [LockdownLauncherApplication.onCreate] — notification channels must
     *  exist before the first [notifyChildClearedEmergencyMode] call that uses them. */
    fun createChannel(context: Context) {
        try {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Emergency Mode Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts when the child PIN is used to clear Emergency Mode instead of the parent PIN."
            }
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        } catch (e: Throwable) {
            // Never crash the HOME launcher over notification setup.
        }
    }

    /**
     * Posts the alert. Never throws — a missing POST_NOTIFICATIONS grant (e.g. the parent denied
     * it during front-loaded permission setup) would otherwise throw a SecurityException here,
     * which must not crash [FailsafeActivity], the app's own emergency screen.
     */
    fun notifyChildClearedEmergencyMode(context: Context) {
        try {
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("Emergency Mode cleared with child PIN")
                .setContentText("Please check this device — something is wrong.")
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        "Please check this device — something triggered Emergency Mode, and the " +
                            "child PIN was used to clear it instead of the parent PIN. This is only " +
                            "allowed for a limited number of days; the underlying problem should be " +
                            "looked at soon."
                    )
                )
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOngoing(true)
                .setAutoCancel(false)
                .build()
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (e: Throwable) {
            // Never crash the emergency screen over notification posting.
        }
    }
}
