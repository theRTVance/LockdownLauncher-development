package com.rtvance.lockdownlauncher

import android.content.Context
import android.content.Intent

/** A single installed, launchable app: real display label + package name. */
data class InstalledApp(val label: String, val packageName: String)

/**
 * Enumerates every installed app with a `CATEGORY_LAUNCHER` entry point — the same universe of
 * apps a normal Android app drawer shows. Extracted 2026-07-22 (Stage 24) from
 * [AppAssignmentActivity], which had this enumeration inline — now shared with
 * [InstalledAppsSync], which reports this same list up to GitHub for the desktop app to use.
 * Never throws — fails safe to an empty list.
 */
fun listInstalledLauncherApps(context: Context): List<InstalledApp> {
    val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolvedApps = try {
        context.packageManager.queryIntentActivities(launcherIntent, 0)
    } catch (e: Exception) {
        emptyList()
    }

    return resolvedApps
        .mapNotNull { resolveInfo ->
            try {
                val appInfo = resolveInfo.activityInfo.applicationInfo
                val label = context.packageManager.getApplicationLabel(appInfo).toString()
                InstalledApp(label, resolveInfo.activityInfo.packageName)
            } catch (e: Exception) {
                null
            }
        }
        .distinctBy { it.packageName }
        .sortedBy { it.label.lowercase() }
}
