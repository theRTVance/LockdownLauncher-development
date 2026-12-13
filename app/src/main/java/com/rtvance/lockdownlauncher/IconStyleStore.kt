package com.rtvance.lockdownlauncher

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat

/**
 * Remembers whether the static icons (the Camera button and the Settings icon) should be WHITE or
 * BLACK. These are plain system glyphs, not real app icons, so they can't follow the app's own
 * colors. Real app icons are never changed by this setting.
 *
 * Default is white, which is how the icons looked before this setting existed. Stored in plain
 * SharedPreferences because it is cosmetic, not a secret, matching [BackgroundStore].
 *
 * Fail-safe: any preferences error falls back to white. This never throws.
 */
object IconStyleStore {

    private const val PREFS_NAME = "icon_style_prefs"
    private const val KEY_DARK_ICONS = "dark_icons"

    fun isDarkIcons(context: Context): Boolean = try {
        prefs(context).getBoolean(KEY_DARK_ICONS, false)
    } catch (e: Exception) {
        false
    }

    fun setDarkIcons(context: Context, dark: Boolean) {
        try {
            prefs(context).edit().putBoolean(KEY_DARK_ICONS, dark).apply()
        } catch (e: Exception) {
            // Losing this preference just means the icons stay at the default. Never crash over it.
        }
    }

    /** The glyph color for the current setting: black when [isDarkIcons], otherwise white. */
    fun glyphColor(context: Context): Int = if (isDarkIcons(context)) Color.BLACK else Color.WHITE

    /** A copy of the system drawable [resId], tinted to the current glyph color. Null if it can't load. */
    fun tintedGlyph(context: Context, resId: Int): Drawable? {
        val drawable = ContextCompat.getDrawable(context, resId) ?: return null
        val wrapped = DrawableCompat.wrap(drawable.mutate())
        DrawableCompat.setTint(wrapped, glyphColor(context))
        return wrapped
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
