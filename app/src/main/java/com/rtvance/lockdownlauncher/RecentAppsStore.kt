package com.rtvance.lockdownlauncher

import android.content.Context

/**
 * Tablets have no Phone/Texts; the same test locks phones to portrait. Honours the manual
 * [DeviceModeStore] override; in AUTO it is smallest width >= 600dp.
 */
fun isTabletDevice(context: Context): Boolean =
    when (DeviceModeStore.get(context)) {
        DeviceMode.TABLET -> true
        DeviceMode.PHONE -> false
        DeviceMode.AUTO -> context.resources.configuration.smallestScreenWidthDp >= 600
    }

/** [pkg] moved to the front of [history], de-duplicated, capped at [max] (oldest rotates out). Pure. */
fun historyAfterLaunch(history: List<String>, pkg: String, max: Int): List<String> =
    (listOf(pkg) + history.filter { it != pkg }).take(max)

/**
 * The up-to-[limit] most recent packages from [history] that are currently allowed, installed and
 * not this launcher. Filtering happens at display time, so an app that is blocked right now
 * simply does not show, and reappears when it is allowed again. Pure for unit testing.
 */
fun pickRecentApps(
    history: List<String>,
    allowed: Set<String>,
    isInstalled: (String) -> Boolean,
    ownPackage: String,
    limit: Int = 4
): List<String> =
    history.filter { it != ownPackage && it in allowed && isInstalled(it) }.distinct().take(limit)

/**
 * Tablet "recent apps" (2026-11-21): the last apps opened THROUGH this launcher (grid, App Tray,
 * After-Hours drawer). Apps opened some other way (a notification, another app) are not seen --
 * no usage-access permission is needed. Keeps a short history (more than the 4 shown) so that
 * when one is blocked there is still something to fill its slot.
 */
object RecentAppsStore {
    private const val PREFS_NAME = "recent_apps"
    private const val KEY_HISTORY = "history"
    private const val HISTORY_SIZE = 12
    const val SHOWN = 4

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun load(context: Context): List<String> =
        prefs(context).getString(KEY_HISTORY, "")!!.split('\n').filter { it.isNotBlank() }

    /** Records that [packageName] was just opened. Never throws. */
    fun record(context: Context, packageName: String) {
        try {
            if (packageName == context.packageName) return
            prefs(context).edit().putString(KEY_HISTORY, historyAfterLaunch(load(context), packageName, HISTORY_SIZE).joinToString("\n")).apply()
        } catch (e: Exception) {
            // best-effort convenience only
        }
    }

    /** Package names to show now, most recent first, limited by [allowed]. Never throws. */
    fun recent(context: Context, allowed: Set<String>): List<String> {
        return try {
            val pm = context.packageManager
            pickRecentApps(load(context), allowed, { pm.getLaunchIntentForPackage(it) != null }, context.packageName, SHOWN)
        } catch (e: Exception) {
            emptyList()
        }
    }
}
