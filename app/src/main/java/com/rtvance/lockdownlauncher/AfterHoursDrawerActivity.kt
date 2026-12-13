package com.rtvance.lockdownlauncher

import android.os.Bundle
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

/**
 * Stage 6 "secondary drawer" for After-Hours Free Time mode.
 *
 * When the calendar context engine (a Stage 6 concern, wired from [MainActivity]) detects that
 * no School/Church context is currently active, the main grid exposes an entry point into this
 * activity instead. Unlike the main grid's fixed 6 buttons, this screen is fully data-driven: it
 * reads the current on-device [Whitelist] via [WhitelistStore.load] and dynamically builds one
 * button per [AppEntry] whose `category == "afterhours"`, so the set of apps shown here tracks
 * whatever the parent has approved without requiring a code change.
 *
 * This activity is only ever launched internally (via an explicit [android.content.Intent] from
 * [MainActivity]), never externally — see the `android:exported="false"` declaration in
 * `AndroidManifest.xml`.
 */
class AfterHoursDrawerActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_after_hours_drawer)

        findViewById<MaterialButton>(R.id.btn_afterhours_back).setOnClickListener {
            finish()
        }

        populateAfterHoursApps()
    }

    /**
     * Loads the current whitelist, filters it down to `category == "afterhours"` entries, and
     * adds one [MaterialButton] per entry into `container_apps`. Shows a "no apps approved yet"
     * message instead of an empty screen if there are none.
     */
    private fun populateAfterHoursApps() {
        val container = findViewById<LinearLayout>(R.id.container_apps)
        val whitelist = WhitelistStore.load(this)
        val afterHoursApps = whitelist.apps.filter { it.category == "afterhours" }

        if (afterHoursApps.isEmpty()) {
            val emptyMessage = TextView(this)
            emptyMessage.text = "No after-hours apps are approved yet."
            container.addView(emptyMessage)
            return
        }

        for (entry in afterHoursApps) {
            val button = MaterialButton(this)
            button.text = entry.displayName

            val layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            layoutParams.setMargins(8, 8, 8, 8)
            button.layoutParams = layoutParams

            button.setOnClickListener {
                launchAfterHoursApp(entry)
            }

            container.addView(button)
        }
    }

    /**
     * Launches a single after-hours whitelist entry, mirroring [MainActivity]'s
     * `launchWhitelistedApp()` failure handling:
     * - re-checks [AllowedAppsResolver.currentlyAllowedPackageNames] (the real, schedule-resolved
     *   set — same fix applied to [MainActivity.launchWhitelistedApp] the same day, for the same
     *   bare-whitelist-membership-vs-real-time-check mismatch bug) as defense in depth
     * - falls back to a "not installed" Toast if [android.content.pm.PackageManager] can't
     *   resolve a launch intent for the package
     */
    private fun launchAfterHoursApp(entry: AppEntry) {
        if (entry.packageName !in AllowedAppsResolver.currentlyAllowedPackageNames(this)) {
            Toast.makeText(this, "${entry.displayName} is not allowed right now.", Toast.LENGTH_SHORT).show()
            return
        }

        val launchIntent = packageManager.getLaunchIntentForPackage(entry.packageName)
        if (launchIntent == null) {
            Toast.makeText(this, "${entry.displayName} is not installed on this device.", Toast.LENGTH_SHORT).show()
            return
        }

        RecentAppsStore.record(this, entry.packageName)
        startActivity(launchIntent)
    }
}
