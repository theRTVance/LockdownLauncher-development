package com.rtvance.lockdownlauncher

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import android.util.Log

/**
 * Opens the phone's own camera app as a normal app, the way tapping the camera icon does.
 *
 * Uses [MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA], which asks Android for the default camera
 * in still-photo mode. It is started with a plain startActivity(), not for a result, so the camera
 * app shows its normal viewfinder and does NOT show a "use this photo?" confirm step. The photo is
 * saved by the camera app itself, into the gallery.
 *
 * The caller must already have CAMERA permission. Without it, the camera app refuses to open.
 *
 * Returns false (never throws) if no camera app can be found, so the caller can show a message.
 */
object CameraLauncher {

    private const val TAG = "CameraLauncher"

    fun openCameraApp(context: Context): Boolean {
        return try {
            context.startActivity(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            true
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No camera app found to open", e)
            false
        }
    }
}
