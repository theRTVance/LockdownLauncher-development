package com.rtvance.lockdownlauncher

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton

/**
 * Stage 23 "App Tray" (rewritten again — corrected 2026-07-22, reverting Stage 20's mistake):
 * a real icon-grid app drawer showing the **whitelist** — every app the parent has approved for
 * the current schedule — not, as Stage 20 briefly had it, every app installed on the device.
 *
 * ## Why Stage 20 was wrong, not just a style choice
 * Stage 20 changed this screen to list every installed launchable app (mirroring
 * [AppAssignmentActivity]'s picker) and PIN-gated it, reasoning that "app tray" meant "browse
 * everything on the phone." That was a real, two-part bug, not a design difference: (1) the
 * whitelist/default-deny engine is the entire point of this launcher — an app drawer that shows
 * unapproved apps undermines it structurally, not just stylistically; (2) the PIN requirement
 * that followed was **only needed because of mistake #1** — gating access to something that
 * bypasses the whitelist. A drawer that only ever shows already-approved apps bypasses nothing,
 * so it needs no PIN at all. Browsing literally every installed app for setup/reference purposes
 * is still available — that's exactly what [AppAssignmentActivity]'s picker already does
 * (PIN-gated there, correctly, since IT does let a parent change what a slot opens).
 *
 * ## What's shown
 * The union of:
 * - `category == "core"` (matches the main grid's fixed buttons)
 * - whatever [getActiveCalendarCategories] reports right now (church/afterhours)
 * - `category == "youtube"` if [ContextSettingsStore.isYoutubeAllowed]
 *
 * i.e. everything currently allowed, a superset of what fits on the fixed 6-slot grid. Real
 * icons (via [PackageManager.getApplicationIcon]) in a scrollable grid with live text search —
 * matching a standard Android app drawer's look, not Stage 20's plain vertical list of rows.
 *
 * When the device isn't provisioned yet, a "Set Up Device" entry is shown above the grid,
 * unconditionally, no gate — hands off to [MainActivity] to run the QR scan flow.
 *
 * Reachable via the "ALL APPS" button on MainActivity's grid, or Settings → All Apps. Only
 * ever launched internally — see `android:exported="false"` in `AndroidManifest.xml`.
 */
class AppTrayActivity : AppCompatActivity() {

    private lateinit var adapter: AppTrayAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_tray)

        findViewById<MaterialButton>(R.id.btn_app_tray_back).setOnClickListener {
            finish()
        }

        val setupContainer = findViewById<android.widget.LinearLayout>(R.id.container_setup_device)
        if (!ProvisioningStore.isProvisioned(this)) {
            val setupButton = MaterialButton(this)
            setupButton.text = getString(R.string.btn_setup_device_label)
            setupButton.setOnClickListener {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .putExtra(EXTRA_TRIGGER_SETUP, true)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
                finish()
            }
            setupContainer.addView(setupButton)
        }

        populateWhitelistGrid()
    }

    /**
     * Builds the icon grid from currently-allowed whitelist entries (see class KDoc for the
     * category union — computed via [AllowedAppsResolver.currentlyAllowedPackageNames], shared
     * with [LockdownAccessibilityService] as of Stage 29 so the two can't drift apart). No PIN
     * gate — see class KDoc for why that's correct here.
     */
    private fun populateWhitelistGrid() {
        val emptyMessage = findViewById<TextView>(R.id.text_app_tray_empty)
        val recyclerView = findViewById<RecyclerView>(R.id.recycler_app_tray)
        val searchBox = findViewById<EditText>(R.id.edit_app_search)

        val entries: List<AppTrayEntry> = if (TempUnlockStore.isAppBlockingDisabled(this) ||
            AllowedAppsResolver.allowsEveryInstalledApp(this)
        ) {
            // Tier 1 "Temporarily Disable App Blocking" — show every installed launchable app,
            // not just whitelist entries. See docs/superpowers/specs/2026-07-23-temp-disable-app-blocking-design.md.
            listInstalledLauncherApps(this).map { installedApp ->
                val icon = try {
                    packageManager.getApplicationIcon(installedApp.packageName)
                } catch (e: PackageManager.NameNotFoundException) {
                    null
                }
                AppTrayEntry(installedApp.label, installedApp.packageName, icon)
            }
        } else {
            val whitelist = WhitelistStore.load(this)
            val allowedPackageNames = AllowedAppsResolver.currentlyAllowedPackageNames(this)
            // distinctBy packageName: real bug fixed 2026-07-28 (user report: an app shows up
            // multiple times in the App Tray). Since one app can now belong to multiple
            // categories (each represented as its own AppEntry row sharing the same
            // packageName — see AppEntry's KDoc), a package matching allowedPackageNames could
            // have several rows here, one per category it's in, all equally "allowed" — without
            // this, every one of those rows became its own tray entry for the same app.
            val allowedApps = whitelist.apps
                .filter { it.packageName in allowedPackageNames }
                .distinctBy { it.packageName }

            // An approved-but-not-installed package (stale/guessed whitelist entry, or one
            // removed from the device after being whitelisted) is dropped: approval alone
            // shouldn't earn a tile; the app must actually be present on this device too.
            allowedApps.mapNotNull { entry ->
                if (packageManager.getLaunchIntentForPackage(entry.packageName) == null) {
                    return@mapNotNull null
                }
                val icon = try {
                    packageManager.getApplicationIcon(entry.packageName)
                } catch (e: PackageManager.NameNotFoundException) {
                    null
                }
                AppTrayEntry(entry.displayName, entry.packageName, icon)
            }
        }.sortedBy { it.label.lowercase() }

        if (entries.isEmpty()) {
            emptyMessage.text = "No apps are approved for the current schedule."
            emptyMessage.visibility = View.VISIBLE
            recyclerView.visibility = View.GONE
            searchBox.visibility = View.GONE
            return
        }

        adapter = AppTrayAdapter(entries) { tappedEntry ->
            launchTrayApp(tappedEntry)
        }

        recyclerView.layoutManager = GridLayoutManager(this, GRID_COLUMN_COUNT)
        recyclerView.adapter = adapter

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                adapter.filter(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    /**
     * Launches a single tray entry. When Tier 1 is active, every entry shown came from
     * [listInstalledLauncherApps] directly (see [populateWhitelistGrid]), so there is nothing to
     * re-check against the whitelist — the entry being on-screen at all already means it's
     * allowed for this session. When Tier 1 is not active, entries are whitelist-sourced and
     * already filtered by [AllowedAppsResolver.currentlyAllowedPackageNames] in
     * [populateWhitelistGrid], so no separate re-check is needed there either — this mirrors
     * [MainActivity.launchWhitelistedApp]'s "not installed" fallback handling either way.
     */
    private fun launchTrayApp(entry: AppTrayEntry) {
        val launchIntent = packageManager.getLaunchIntentForPackage(entry.packageName)
        if (launchIntent == null) {
            Toast.makeText(this, "${entry.label} is not installed on this device.", Toast.LENGTH_SHORT).show()
            return
        }

        RecentAppsStore.record(this, entry.packageName)
        startActivity(launchIntent)
    }

    companion object {
        /** Intent extra: tells [MainActivity] to call `startProvisioningFlow()` on this launch. */
        const val EXTRA_TRIGGER_SETUP = "trigger_setup"

        private const val GRID_COLUMN_COUNT = 4
    }
}
