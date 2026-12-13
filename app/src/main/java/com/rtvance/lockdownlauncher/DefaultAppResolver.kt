package com.rtvance.lockdownlauncher

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.provider.Telephony
import android.telecom.TelecomManager

/**
 * Stage 13: resolves the device's actual current default app for a handful of "core" grid
 * slots (Phone, Messages) at runtime, instead of matching an exact package name from
 * a whitelist — which is fundamentally the wrong model for these specifically, the same
 * way it was wrong for Camera (see CameraLauncher's KDoc): there is no single package
 * name (or small enumerable set) that reliably identifies "the phone app" across real OEM
 * hardware — Motorola, Samsung, Pixel, and everyone else ship their own. Android actually
 * exposes a proper API for "what's the current default" for dialer and SMS (used by system
 * settings' own "Default apps" screen), so this uses that instead of an in-app reimplementation.
 *
 * Calendar deliberately does NOT get this treatment (reverted 2026-07-22) — the family's real
 * shared scheduling calendar is a specific app the parent chooses via the desktop app, not
 * whatever Android's on-device "default" resolution happens to land on. Real device testing
 * found 5 competing calendar apps with no forced default at all, confirming that "default app"
 * resolution is meaningless for this particular role even before the parent-control
 * requirement. Calendar goes through the ordinary whitelist path instead — see
 * [MainActivity.refreshCoreSystemButtons]'s KDoc.
 *
 * Each function returns the resolved package name, or null if nothing resolves (fails safe,
 * never throws — matches this codebase's "never crash the HOME launcher" discipline
 * throughout). Callers combine this with [Context.getRealAppIcon]/`packageManager.getApplicationLabel`
 * to show the actual installed app's real icon on the grid button, not a generic placeholder.
 */
object DefaultAppResolver {

    /** The device's current default phone/dialer app package, or null if none is set/resolvable. */
    fun getDefaultDialerPackage(context: Context): String? {
        return try {
            val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            telecomManager?.defaultDialerPackage
        } catch (e: Exception) {
            null
        }
    }

    /** The device's current default SMS/messaging app package, or null if none is set/resolvable. */
    fun getDefaultSmsPackage(context: Context): String? {
        return try {
            Telephony.Sms.getDefaultSmsPackage(context)
        } catch (e: Exception) {
            null
        }
    }

    /** The real, installed icon for [packageName], or null if it can't be loaded (e.g. package
     *  was uninstalled between resolving it and fetching its icon). */
    fun getRealAppIcon(context: Context, packageName: String): Drawable? {
        return try {
            context.packageManager.getApplicationIcon(packageName)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
    }
}
