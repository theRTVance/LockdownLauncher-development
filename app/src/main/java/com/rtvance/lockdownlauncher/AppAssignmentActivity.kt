package com.rtvance.lockdownlauncher

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * Stage 14 "assign what goes where": lets the parent explicitly pick which real installed app
 * fills a given whitelist-driven grid slot (Calendar/Tasks/Maps, and as of 2026-07-26, Chores),
 * rather than the app guessing a package name that may not match what's actually on this specific
 * device — the same class of problem already solved differently for Camera (CameraLauncher) and
 * Phone/Messages
 * ([DefaultAppResolver]), but those two fixes don't apply to Calendar/Tasks/Maps: there's no
 * "ask the system" API for them (see [MainActivity.refreshCoreSystemButtons]'s KDoc on why
 * Calendar specifically must stay parent-picked, not OS-default-resolved), so the parent must
 * choose directly. Reached via a long-press on the corresponding grid button
 * ([MainActivity.wireGridButtons]).
 *
 * PIN-gated on entry (mirrors [FailsafeActivity.showPinDialog]'s bootstrap-vs-verify pattern):
 * changing what a button opens is a device-configuration action a child holding the phone
 * shouldn't be able to do themselves, the same reasoning that gates [FailsafeActivity]'s Clear
 * button. A failed/cancelled PIN check just finishes the activity — no partial UI is shown.
 *
 * On selection, writes directly into [WhitelistStore] on this device (there is still no
 * desktop-to-device sync channel — see the desktop repo's CLAUDE.md "How this app talks to the
 * phone" — so this is a local, on-device override, not something the desktop app will see or
 * remember; re-provisioning or a future whitelist sync could still overwrite it).
 */
class AppAssignmentActivity : AppCompatActivity() {

    private lateinit var slotDisplayName: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_assignment)

        val extraSlotDisplayName = intent.getStringExtra(EXTRA_SLOT_DISPLAY_NAME)
        if (extraSlotDisplayName.isNullOrBlank()) {
            // Should never happen (only MainActivity launches this, always with the extra set),
            // but fail safe rather than proceed with a meaningless empty slot name.
            finish()
            return
        }
        slotDisplayName = extraSlotDisplayName

        findViewById<TextView>(R.id.text_app_assignment_title).text =
            getString(R.string.app_assignment_title, slotDisplayName)

        findViewById<android.view.View>(R.id.btn_app_assignment_cancel).setOnClickListener {
            finish()
        }

        showAssignmentPinGate()
    }

    /**
     * Shows the shared [showPinGate] dialog (Stage 29 — this call site and [FailsafeActivity]'s
     * used to each keep their own near-identical copy of this logic; see
     * [PinGate.kt][showPinGate]'s KDoc for why they're unified now). Cancel/failure finishes the
     * activity without revealing the app list. Named distinctly from the shared top-level
     * [showPinGate] function it wraps, to avoid a confusing same-name member/top-level pair.
     */
    private fun showAssignmentPinGate() {
        showPinGate(
            activity = this,
            titleSetRes = R.string.app_assignment_pin_dialog_title_set,
            messageSetRes = R.string.app_assignment_pin_dialog_message_set,
            titleVerifyRes = R.string.app_assignment_pin_dialog_title_verify,
            messageVerifyRes = R.string.app_assignment_pin_dialog_message_verify,
            onVerified = { populateInstalledApps() },
            onCancelledOrFailed = { finish() }
        )
    }

    /**
     * Lists every installed app that declares a launcher entry point (via [listInstalledLauncherApps],
     * shared with [InstalledAppsSync] — see Stage 24), one row per app with its real icon.
     * Tapping a row assigns that app to [slotDisplayName] and finishes.
     */
    private fun populateInstalledApps() {
        val container = findViewById<LinearLayout>(R.id.container_installed_apps)
        container.removeAllViews()

        val apps = listInstalledLauncherApps(this)

        if (apps.isEmpty()) {
            val emptyMessage = TextView(this)
            emptyMessage.text = "No installed apps found."
            container.addView(emptyMessage)
            return
        }

        for (app in apps) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 8, 0, 8) }
                setPadding(8, 16, 8, 16)
                isClickable = true
                isFocusable = true
            }

            val iconView = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(96, 96).apply { setMargins(0, 0, 24, 0) }
                setImageDrawable(
                    try {
                        packageManager.getApplicationIcon(app.packageName)
                    } catch (e: PackageManager.NameNotFoundException) {
                        null
                    }
                )
            }

            val labelView = TextView(this).apply {
                text = app.label
                textSize = 16f
                gravity = android.view.Gravity.CENTER_VERTICAL
            }

            row.addView(iconView)
            row.addView(labelView)
            row.setOnClickListener { assignApp(app.packageName, app.label) }

            container.addView(row)
        }
    }

    /**
     * Writes an [AppEntry] for [slotDisplayName] pointing at [packageName] into the on-device
     * whitelist, replacing any existing entry with the same display name (there should be at
     * most one — [displayName] is how [MainActivity.launchWhitelistedApp] looks entries up).
     * Preserves the existing entry's category if one existed, otherwise defaults to "core" (the
     * category Calendar/Tasks/Maps use by default; Chores, also reachable from here as of
     * 2026-07-26, isn't tied to a specific category).
     */
    private fun assignApp(packageName: String, appLabel: String) {
        val whitelist = WhitelistStore.load(this)
        val existingCategory = whitelist.apps.firstOrNull { it.displayName == slotDisplayName }?.category ?: "core"

        val updatedApps = whitelist.apps.filterNot { it.displayName == slotDisplayName } +
            AppEntry(packageName = packageName, displayName = slotDisplayName, category = existingCategory)

        WhitelistStore.save(this, whitelist.copy(apps = updatedApps))

        Toast.makeText(this, getString(R.string.app_assignment_assigned_message, slotDisplayName, appLabel), Toast.LENGTH_SHORT).show()
        finish()
    }

    companion object {
        /** Intent extra: which grid slot's [AppEntry.displayName] is being (re)assigned. */
        const val EXTRA_SLOT_DISPLAY_NAME = "slot_display_name"
    }
}
