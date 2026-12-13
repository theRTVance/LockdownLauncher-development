package com.rtvance.lockdownlauncher

import android.content.Context

/**
 * Manual tablet/phone override (2026-11-21). Detection by screen size alone (smallest width
 * >= 600dp, see [isTabletDevice]) misses some real tablets -- an 8-inch Onn tablet reports under
 * 600dp -- so a parent can force the mode from Settings. [AUTO] keeps the size test.
 */
enum class DeviceMode { AUTO, TABLET, PHONE;
    /** The next mode in the Settings button's cycle. */
    fun next(): DeviceMode = values()[(ordinal + 1) % values().size]
}

object DeviceModeStore {
    private const val PREFS_NAME = "device_mode"
    private const val KEY_MODE = "mode"

    fun get(context: Context): DeviceMode =
        try {
            val name = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_MODE, null)
            DeviceMode.values().firstOrNull { it.name == name } ?: DeviceMode.AUTO
        } catch (e: Exception) {
            DeviceMode.AUTO
        }

    // commit(): read from other threads (accessibility service, resolver).
    fun set(context: Context, mode: DeviceMode) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_MODE, mode.name).commit()
    }
}
