package com.rtvance.lockdownlauncher

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * Remembers when a parent call was just placed from [showParentCallDialog], so
 * [LockdownAccessibilityService] doesn't bounce the dialer's in-call screen back to the launcher
 * in the instant before the system's audio mode reflects the call. In-memory only (same process
 * as the service); losing it on process death just means the audio-mode check decides alone.
 */
object ParentCallGrace {
    // Short on purpose: it only needs to bridge the instant before the audio mode reflects the
    // call. A long window would let her hang up and use the real dialer for free.
    private const val WINDOW_MS = 10_000L

    @Volatile
    private var lastPlacedMillis = 0L

    fun markPlaced() { lastPlacedMillis = System.currentTimeMillis() }

    fun isWithinGrace(): Boolean = System.currentTimeMillis() - lastPlacedMillis < WINDOW_MS
}

/**
 * While the weekly rules-reading lock is active the real dialer is blocked; this list of
 * parent shortcuts replaces it. Tapping a parent places the call directly (needs CALL_PHONE,
 * front-loaded at first launch). Never throws.
 */
fun showParentCallDialog(activity: AppCompatActivity, numbers: List<ParentNumber>) {
    // Last entry is always emergency calling: the real dialer is blocked while locked.
    val targets = numbers.map { (it.label.ifBlank { it.number }) to it.number } +
        (activity.getString(R.string.parent_call_emergency) to "911")
    AlertDialog.Builder(activity)
        .setTitle(R.string.parent_call_dialog_title)
        .setItems(targets.map { it.first }.toTypedArray()) { _, which ->
            try {
                ParentCallGrace.markPlaced()
                activity.startActivity(
                    Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(targets[which].second)))
                )
            } catch (e: Throwable) {
                Toast.makeText(activity, R.string.parent_call_failed, Toast.LENGTH_LONG).show()
            }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}
