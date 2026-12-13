package com.rtvance.lockdownlauncher

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stage 29 -- reacts to (does not, and cannot, truly prevent) a child attempting to bypass this
 * launcher, since Family Link already holds Device Owner on this phone (see CLAUDE.md's OPEN
 * DECISION note): this app cannot use Device-Owner-tier APIs (`setPackagesSuspended`,
 * `addPersistentPreferredActivity`, user restrictions, etc.) to block anything at the OS
 * permission level. [LockdownDeviceAdminReceiver] (a different worker, built in parallel with
 * this one) only provides baseline uninstall-protection friction, not blocking. **This
 * Accessibility Service is therefore the only mechanism this app has to respond to a bypass
 * attempt at all** -- and even then, only by reacting to a screen that has *already become
 * visible* (performing BACK/HOME), not by preventing it from opening in the first place. A
 * sufficiently fast or persistent child, or one who understands the reaction and works around
 * it, can likely still get through in some cases. This is a deterrent/detection layer, not a
 * security boundary -- do not oversell it as one in any UI copy that references it.
 *
 * ## Critical scope boundary -- do not widen this
 * The parent using this app was explicit: general Settings (Wi-Fi, Bluetooth, everything else)
 * must keep working completely normally. A competing product's blanket "lock all of Settings"
 * behavior is exactly what was explicitly rejected -- it would force the parent to be physically
 * present for routine network setup. This service therefore intercepts **only** the 3 specific
 * screens documented on [reactToDangerousScreenIfAny], and the "kick out a non-whitelisted
 * foreground app" check via [AllowedAppsResolver] -- nothing else. **When a detection is
 * ambiguous, this code is written to fail OPEN (let it through), never fail closed (block a
 * legitimate screen)** -- over-blocking Settings is explicitly the worse failure mode here per
 * direct parent instruction, the opposite tradeoff from most of this app's whitelist-enforcement
 * code, which fails closed. Keep that asymmetry in mind if this file is ever touched again.
 *
 * ## Screen identification is a best-effort heuristic, not guaranteed
 * There is no public Android API that says "this is the App Info screen for package X" or "this
 * is the toggle screen for accessibility service Y" -- this class infers it from the foreground
 * window's reported class name plus a text search over the visible node tree (see
 * [nodeTreeContainsText]). These heuristics were written by reading AOSP's typical Settings
 * activity/fragment class names, not verified against the real Motorola-skinned Settings app on
 * the actual test device -- Motorola (like most OEMs) reskins Settings with its own package/class
 * names in many places, and the exact strings here (`InstalledAppDetails`,
 * `AccessibilityDetailsSettingsActivity`, `DefaultHomePicker`, etc.) will likely need real-device
 * tuning via `adb shell dumpsys accessibility` or similar once this actually ships to hardware.
 * This is expected and acceptable at this stage, not a hidden gap -- see the class's own report
 * back to the coordinator for specifics.
 *
 * ## Fail-safe / never-crash discipline
 * Like [PhotoObserver] and [WhitelistStore], this service must never throw out of an event
 * callback -- unlike those, a crash *here* is worse than usual: it would silently disable this
 * app's only bypass-reaction mechanism, and the system would likely just stop delivering events
 * to a crashed service without any obvious signal to the parent. [onAccessibilityEvent] wraps
 * all of its real logic in a try/catch for exactly this reason.
 */
class LockdownAccessibilityService : AccessibilityService() {

    /**
     * The most recent non-whitelisted foreground package this service has already reacted to
     * (sent Home), so a rapid run of window-state-changed events for the *same* still-open
     * disallowed screen doesn't spam repeated Home intents. Reset to null the moment any
     * always-permitted or whitelisted package is seen in the foreground, so a later, separate
     * attempt to reopen the same disallowed package is still reacted to. Not persisted --
     * intentionally scoped to this service instance's lifetime only.
     */
    private var lastKickedPackageName: String? = null

    /** True only while the most recent real foreground app was an allowed app (or a picker opened
     *  from one). Cleared the moment our launcher or any other app is foreground. Gates
     *  [isSystemPickerOpenedFromAllowedApp]. */
    private var pickerChainFromAllowedApp: Boolean = false

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            handleEvent(event)
        } catch (t: Throwable) {
            // See class KDoc's "Fail-safe / never-crash discipline" section -- a single
            // malformed/unexpected event (e.g. a node that disappears mid-inspection) must never
            // take this service down, since that would silently disable all of its protection.
            Log.w(TAG, "Ignoring accessibility event that could not be processed", t)
        }
    }

    override fun onInterrupt() {
        // No cleanup needed -- this service holds no long-lived resources beyond what the
        // platform already manages (rootInActiveWindow, etc. are queried fresh per event).
    }

    private fun handleEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val packageName = event.packageName?.toString()?.trim()
        if (packageName.isNullOrBlank()) return

        if (packageName == this.packageName) {
            // Our own launcher (or one of its internal Activities) is in the foreground -- this
            // is always fine, and it's also the signal that a previous kickout succeeded, so
            // clear the debounce guard.
            lastKickedPackageName = null
            pickerChainFromAllowedApp = false
            return
        }

        // 2026-07-26: reads the messaging app's on-screen content directly (both sent AND
        // received message text, via node bounds/alignment -- see captureMessagingScreenContent()'s
        // own KDoc) -- the real fix for a confirmed structural gap: MessageNotificationListenerService
        // can only ever see RECEIVED messages, since Android never posts a notification for a
        // message the user just sent, and this has nothing to do with READ_SMS/notification
        // permissions -- it's what an on-device screen-reader/accessibility app for blind users
        // already does to describe on-screen content, applied here to the messaging app
        // specifically. Checked on BOTH event types (unlike the dangerous-screen check above,
        // which only needs TYPE_WINDOW_CONTENT_CHANGED for OEM Settings fragment swaps) since new
        // messages arriving/being sent update the screen via content-changed events, not just a
        // full window-state change.
        if (packageName == DefaultAppResolver.getDefaultSmsPackage(applicationContext)) {
            captureMessagingScreenContent()
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (reactToDangerousScreenIfAny(event, packageName)) return
                reactToNonWhitelistedForegroundAppIfAny(packageName, event.className?.toString())
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // Deliberately restricted to the dangerous-screen check only, NOT the whitelist
                // kickout check -- see accessibility_service_config.xml's comment on why this
                // event type is even requested. Reusing it for the kickout check too would mean
                // re-running AllowedAppsResolver on every minor content change inside an
                // already-allowed app, for no benefit (that app's package hasn't changed).
                reactToDangerousScreenIfAny(event, packageName)
            }
        }
    }

    /**
     * Checks whether the current foreground window matches one of the 3 dangerous screens this
     * service is allowed to react to, and if so, performs [AccessibilityService.GLOBAL_ACTION_BACK]
     * to back out of it (BACK, not HOME, so the parent's/child's place in Settings otherwise isn't
     * disrupted -- consistent with the "don't touch the rest of Settings" scope boundary).
     *
     * Cheaply bails out immediately (no node-tree inspection at all) unless [packageName] looks
     * like a Settings-family package (`"settings"` appears in it, case-insensitively) -- all 3
     * dangerous screens live inside some Settings app; nothing else is a candidate, and this
     * check must stay cheap since it runs on every window-state/content-changed event system-wide.
     *
     * @return true if a dangerous screen was detected and reacted to (caller should not also run
     *   the whitelist-kickout check for this same event).
     *
     * Suspends the first two reactions (not the third) while [TempUnlockStore.isAppManagementUnlocked]
     * is true -- see docs/superpowers/specs/2026-07-23-temp-disable-app-blocking-design.md.
     */
    private fun reactToDangerousScreenIfAny(event: AccessibilityEvent, packageName: String): Boolean {
        if (!packageName.contains("settings", ignoreCase = true)) return false

        val className = event.className?.toString().orEmpty()
        val root = try {
            rootInActiveWindow
        } catch (e: Exception) {
            null
        }

        val appManagementUnlocked = TempUnlockStore.isAppManagementUnlocked(applicationContext)

        if (!appManagementUnlocked && isOwnAppInfoUninstallScreen(className, root)) {
            Log.i(TAG, "Detected this app's own App Info/uninstall screen -- backing out")
            // Tagged DeviceLogBuffer.TAMPER_TAG (added 2026-08-01) so MainActivity's sync-health
            // escalation ladder can tell, at its >=72h decision point, whether an outage window
            // coincided with an actual tamper attempt -- see DeviceLogBuffer.hasTamperEntrySince().
            AppLog.w(applicationContext, DeviceLogBuffer.TAMPER_TAG, "Uninstall screen reached; backed out")
            performGlobalAction(GLOBAL_ACTION_BACK)
            return true
        }

        if (!appManagementUnlocked && isOwnAccessibilityToggleScreen(className, root)) {
            Log.i(TAG, "Detected this service's own accessibility toggle screen -- backing out")
            AppLog.w(applicationContext, DeviceLogBuffer.TAMPER_TAG, "Accessibility toggle screen reached; backed out")
            performGlobalAction(GLOBAL_ACTION_BACK)
            return true
        }

        // Deliberately NOT gated on appManagementUnlocked or any other flag -- the default-Home-
        // app-picker screen must never be reachable via either tier of this feature, since
        // changing the default launcher is itself a way to fully defeat this app. See
        // docs/superpowers/specs/2026-07-23-temp-disable-app-blocking-design.md.
        if (isHomeAppPickerScreen(className, root)) {
            Log.i(TAG, "Detected the default-Home-app picker screen -- backing out")
            AppLog.w(applicationContext, DeviceLogBuffer.TAMPER_TAG, "Default-Home-app picker screen reached; backed out")
            performGlobalAction(GLOBAL_ACTION_BACK)
            return true
        }

        return false
    }

    /**
     * Best-effort match for the specific screen showing THIS app's own App Info (the path toward
     * Uninstall/Force Stop/Disable), not any other app's App Info screen -- other apps' App Info
     * screens are ordinary Settings functionality that must keep working. Matches on a known-name
     * class heuristic (real screens across AOSP/most OEMs use an Activity whose simple name
     * contains one of these) AND confirms this app's own label is visible in the node tree, since
     * the same Activity class renders for every app's App Info -- the class name alone can't tell
     * us WHICH app's screen this is.
     */
    private fun isOwnAppInfoUninstallScreen(className: String, root: AccessibilityNodeInfo?): Boolean {
        val classLower = className.lowercase()
        val classMatches = APP_INFO_CLASS_HINTS.any { classLower.contains(it) }
        if (!classMatches || root == null) return false

        val ownLabel = try {
            getString(R.string.app_name)
        } catch (e: Exception) {
            return false
        }
        return nodeTreeContainsText(root, ownLabel)
    }

    /**
     * Best-effort match for the specific per-service detail/toggle screen for THIS app's
     * accessibility service -- deliberately NOT matching the general Accessibility settings list
     * (which must remain reachable, since other accessibility services/settings the parent may
     * rely on live there too). Uses the same "class hint + this app's own label visible" pattern
     * as [isOwnAppInfoUninstallScreen]. If the coordinator later gives this service's `<service>`
     * manifest entry a distinct `android:label` (rather than falling back to the app's own
     * label), this text search should be updated to also look for that string -- see this class's
     * report back to the coordinator for this exact caveat.
     */
    private fun isOwnAccessibilityToggleScreen(className: String, root: AccessibilityNodeInfo?): Boolean {
        val classLower = className.lowercase()
        val classMatches = ACCESSIBILITY_TOGGLE_CLASS_HINTS.any { classLower.contains(it) }
        if (!classMatches || root == null) return false

        val ownLabel = try {
            getString(R.string.app_name)
        } catch (e: Exception) {
            return false
        }
        return nodeTreeContainsText(root, ownLabel)
    }

    /**
     * Best-effort match for the "change default Home app" picker
     * ([Settings.ACTION_HOME_SETTINGS] and its equivalents). Weaker signal than the other two:
     * many Settings implementations host this inside a generic "SubSettings"-style container
     * Activity with no screen-specific class name at all, so this also falls back to a text
     * search for "home app" wording on an otherwise-generic Settings sub-screen. That fallback is
     * intentionally narrow (English-only, exact OEM wording unverified) -- see this class's
     * report back to the coordinator; a false negative here (missing the screen) is the safe
     * failure direction and is expected sometimes, a false positive (backing out of an unrelated
     * generic settings sub-screen) is a much smaller/more tolerable cost than blocking Settings
     * broadly would be.
     */
    private fun isHomeAppPickerScreen(className: String, root: AccessibilityNodeInfo?): Boolean {
        val classLower = className.lowercase()
        if (HOME_PICKER_CLASS_HINTS.any { classLower.contains(it) }) return true

        if (root == null) return false
        if (!classLower.contains("subsettings") && !classLower.contains("settings\$")) return false
        return nodeTreeContainsText(root, "home app")
    }

    /**
     * The default-deny "kick a non-whitelisted foreground app back to this launcher" check.
     * Skipped entirely for [packageName]s covered by [isPackageAlwaysPermitted] (this app itself
     * is already filtered out earlier in [handleEvent]) or by
     * [AllowedAppsResolver.currentlyAllowedPackageNames] -- see that function's KDoc for the
     * exact union it computes; this is the same allow-list [AppTrayActivity] uses, not a second
     * copy of the logic.
     *
     * **Real-device bug found and fixed 2026-07-24, confirmed via live logcat during exact
     * reproduction:** [AllowedAppsResolver]'s Tier 1 ("Temporarily Disable App Blocking") bypass
     * sources its "everything" set from `listInstalledLauncherApps()`, which is scoped to apps
     * with a `CATEGORY_LAUNCHER` entry point -- correct for what the App Tray displays, but WRONG
     * for this check, since plenty of legitimate foreground packages have no launcher entry at
     * all (e.g. `com.google.android.soundpicker`, the system ringtone/sound picker invoked from
     * Settings -> Sounds -> Ringtone) and were therefore never in that set, Tier 1 or not --
     * confirmed via a reproducible `Non-whitelisted app in foreground
     * (com.google.android.soundpicker) -- returning to launcher` log line even with Tier 1
     * active. Tier 1 means "don't kick ANY foreground app home," not "expand the allow-list to
     * launcher-category apps," so this function now checks
     * [TempUnlockStore.isAppBlockingDisabled] directly and skips the whole kickout check --
     * independent of what [AllowedAppsResolver] returns -- rather than relying on that resolver's
     * package-name set to cover every possible foreground package.
     *
     * Reacts by [AccessibilityService.GLOBAL_ACTION_HOME] (not BACK -- there is no "back" that
     * makes sense here; the goal is simply "return to the launcher", which by definition is the
     * current default Home app, i.e. this app).
     *
     * **Fixed 2026-10-16, real severe bug, user-reported**: this function assumed "the current
     * default Home app is this app" in its own KDoc above but never actually verified it. The
     * Accessibility Service is enabled/disabled completely independently of which app is set as
     * the device's default HOME launcher -- if this app is NOT the active Home app (device setup
     * before switching launchers, Nova/stock launcher temporarily reinstated, a fresh/half-
     * provisioned device, etc.), this still fired on every single foreground-app change
     * system-wide, since nothing here ever checks that assumption. The practical effect: with
     * Accessibility enabled but this app not set as Home, literally every app on the phone got
     * kicked back to whatever launcher IS Home the instant it opened -- indistinguishable from
     * every app being broken, severe enough that the only escape was uninstalling this app
     * entirely.
     *
     * **Revised same day, after an automated security review flagged the first fix as a
     * fail-open enforcement bypass**: bailing out whenever this app isn't Home would ALSO mean
     * enforcement silently and permanently goes inert the moment a child successfully switches
     * the default launcher away from this app on an already-provisioned (i.e. meant to be fully
     * locked down) device -- a real bypass path, not just a theoretical one, that this change
     * would have opened. [isHomeAppPickerScreen] (above) is a complementary EARLIER line of
     * defense that tries to stop that switch from ever completing, but it's an explicitly
     * best-effort heuristic (documented as unverified against every OEM Settings skin) and must
     * fail OPEN on an ambiguous match per this app's own Settings-must-never-be-broadly-blocked
     * principle -- so it cannot be relied on as the ONLY defense here. The corrected logic below
     * distinguishes the two real scenarios instead of collapsing them into one "not Home" check:
     * - **Not yet provisioned** (this device has never completed QR setup) -- genuinely the
     *   setup scenario that broke the whole device tonight. Always skip the kickout check
     *   entirely; this app hasn't been asked to enforce anything yet.
     * - **Provisioned, but not currently Home** -- this should not normally be possible, so it's
     *   treated as tamper evidence (logged via [DeviceLogBuffer.TAMPER_TAG], same convention
     *   [isHomeAppPickerScreen] already uses) rather than silently doing nothing.
     *   [AccessibilityService.GLOBAL_ACTION_HOME] would hand control to whatever DID take over
     *   Home, not re-assert this app, so this explicitly launches [MainActivity] instead.
     *
     * Reacts by [AccessibilityService.GLOBAL_ACTION_HOME] (not BACK -- there is no "back" that
     * makes sense here; the goal is simply "return to the launcher", which by definition is the
     * current default Home app, i.e. this app) when this app IS confirmed to be Home; see above
     * for the provisioned-but-not-Home case, which reacts differently.
     */
    private fun reactToNonWhitelistedForegroundAppIfAny(packageName: String, className: String?) {
        if (!ProvisioningStore.isProvisioned(applicationContext)) {
            // Genuinely mid-setup (QR not yet scanned) -- see the "Revised same day" KDoc note
            // above. This app has not been asked to enforce anything yet.
            //
            // Fixed 2026-10-16, follow-up from a second automated security review: this used to
            // disable enforcement here with ZERO tamper logging, an asymmetry with the
            // provisioned-but-not-Home branch below (which does log). A device that has
            // previously synced successfully (SyncHealthStore.hasEverSyncedSuccessfully) but is
            // no longer provisioned didn't just fail to set up -- its provisioning was cleared
            // after genuinely working, which is itself suspicious and worth recording, even
            // though enforcement still can't safely continue without real provisioning data to
            // enforce against. A device that has never synced at all (the actual first-setup
            // scenario that broke tonight) logs nothing, exactly as before.
            if (SyncHealthStore.hasEverSyncedSuccessfully(applicationContext)) {
                AppLog.w(
                    applicationContext,
                    DeviceLogBuffer.TAMPER_TAG,
                    "Provisioning cleared on a device that had previously synced successfully"
                )
            }
            lastKickedPackageName = null
            return
        }

        // Weekly rules-reading lock: the default SMS app and default dialer are normally
        // always-permitted, so this must run BEFORE that check. Fails open on any doubt.
        if (isBlockedByRulesReadingLock(packageName)) {
            if (packageName == lastKickedPackageName) return
            Log.i(TAG, "Rules-reading lock active -- returning to launcher from $packageName")
            lastKickedPackageName = packageName
            performGlobalAction(GLOBAL_ACTION_HOME)
            return
        }

        if (isPackageAlwaysPermitted(packageName)) {
            lastKickedPackageName = null
            return
        }

        if (TempUnlockStore.isAppBlockingDisabled(applicationContext)) {
            lastKickedPackageName = null
            return
        }

        val allowed = AllowedAppsResolver.currentlyAllowedPackageNames(applicationContext)
        if (packageName in allowed) {
            lastKickedPackageName = null
            pickerChainFromAllowedApp = true
            return
        }

        if (isSystemPickerOpenedFromAllowedApp(packageName)) {
            lastKickedPackageName = null
            return
        }

        if (packageName == DefaultAppResolver.getDefaultDialerPackage(applicationContext) && isCallInProgress()) {
            lastKickedPackageName = null
            return // never kick the in-call screen -- she must be able to answer / hang up
        }

        if (packageName == lastKickedPackageName) return // already reacted to this one; avoid Home-intent spam

        if (!isThisAppCurrentHomeLauncher()) {
            // Provisioned AND no longer the active Home app -- see the "Revised same day" KDoc
            // note above for why this is treated as tamper evidence, not a reason to go quiet.
            Log.w(TAG, "Default Home app changed away from this app while provisioned -- reasserting")
            AppLog.w(
                applicationContext,
                DeviceLogBuffer.TAMPER_TAG,
                "Default Home app changed away from this app while provisioned ($packageName in foreground)"
            )
            lastKickedPackageName = packageName
            try {
                startActivity(
                    Intent(applicationContext, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to reassert MainActivity after Home-app change detected", e)
            }
            return
        }

        pickerChainFromAllowedApp = false
        Log.i(TAG, "Non-whitelisted app in foreground ($packageName) -- returning to launcher")
        lastKickedPackageName = packageName
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    /**
     * True only if this app is CURRENTLY the device's active default Home app -- the same
     * resolution Android itself performs to decide what opens on a Home press/gesture. Added
     * 2026-10-16 as the fix for [reactToNonWhitelistedForegroundAppIfAny]'s real bug -- see that
     * function's KDoc. Fails closed (returns false, i.e. "don't kick anything") on any resolution
     * failure, matching this service's established "never do anything surprising on an
     * uncertain/degraded read" posture elsewhere (e.g. [isPackageAlwaysPermitted]'s own
     * fail-open-for-detection-but-never-escalation design).
     */
    private fun isThisAppCurrentHomeLauncher(): Boolean {
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            resolved?.activityInfo?.packageName == packageName
        } catch (e: Throwable) {
            false
        }
    }

    /**
     * 2026-07-26: reads the messaging app's currently-visible text directly off the screen --
     * both SENT and RECEIVED messages, unlike [MessageNotificationListenerService] which
     * structurally can only ever see received ones (Android does not post a notification for a
     * message the user just sent). This is the same general technique a screen-reader/
     * accessibility app for blind users uses to describe on-screen content -- it works regardless
     * of whether the underlying message is classic SMS/MMS or RCS, since it reads what's actually
     * rendered, not app-private storage (RCS conversations in Google Messages live entirely in
     * that app's own database, invisible to [SmsObserver]'s `content://sms` approach).
     *
     * ## Direction heuristic -- best-effort, not guaranteed
     * There is no public API that says "this text node is an outgoing vs. incoming message
     * bubble." This classifies by horizontal position: a node whose bounds' horizontal midpoint
     * falls in the right half of the screen is treated as "sent," the left half as "received" --
     * a convention essentially every messaging app's bubble UI follows (including Google
     * Messages), but not something this code can verify against the real app without a connected
     * test device. Matches this class's established honesty about [nodeTreeContainsText]-style
     * heuristics elsewhere -- a documented, revisitable interpretation, not a guaranteed-correct
     * classification.
     *
     * Nodes that are [AccessibilityNodeInfo.isClickable] are skipped as a best-effort filter for
     * UI chrome (buttons, menu items) rather than actual message bubble text -- also unverified
     * against the real app, may need tuning once tested on real hardware.
     *
     * ## No real per-message timestamp
     * Unlike [SmsObserver]'s `_id`-based approach, on-screen content carries no timestamp at all
     * for most messages -- every entry in one capture uses the capture's own wall-clock time, not
     * a per-message send/receive time. Documented limitation, not a bug.
     *
     * ## Dedup -- only sync on genuine content change
     * [TYPE_WINDOW_CONTENT_CHANGED] fires on nearly any visual change (cursor blink, keyboard
     * animation, scroll), not just new messages. A hash of the captured (text, direction) pairs is
     * compared against the last-synced hash ([ScreenCaptureMarkerStore]); only a genuine change
     * triggers a sync and a screenshot capture.
     *
     * Never throws -- matches this whole class's "must never crash the Accessibility Service"
     * discipline (see class KDoc).
     */
    private fun captureMessagingScreenContent() {
        try {
            val root = try {
                rootInActiveWindow
            } catch (e: Exception) {
                null
            } ?: return

            val screenWidth = resources.displayMetrics.widthPixels
            val messages = mutableListOf<Pair<String, String>>() // (body, direction)
            val bounds = Rect()

            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0

            while (queue.isNotEmpty() && visited < MESSAGING_CAPTURE_MAX_NODES) {
                val node = queue.removeFirst()
                visited++

                try {
                    if (!node.isClickable) {
                        val text = node.text?.toString()
                        if (!text.isNullOrBlank()) {
                            node.getBoundsInScreen(bounds)
                            val midpoint = (bounds.left + bounds.right) / 2
                            val direction = if (midpoint > screenWidth / 2) "sent" else "received"
                            messages.add(text to direction)
                        }
                    }
                } catch (e: Exception) {
                    // Skip this one node's text; keep walking the rest of the tree.
                }

                for (i in 0 until node.childCount) {
                    val child = try {
                        node.getChild(i)
                    } catch (e: Exception) {
                        null
                    }
                    if (child != null) queue.add(child)
                }
            }

            if (messages.isEmpty()) return

            val contentHash = messages.joinToString("|") { "${it.first}~${it.second}" }.hashCode()
            if (contentHash == ScreenCaptureMarkerStore.getLastHash(applicationContext)) {
                return // unchanged since the last capture -- not a genuinely new/edited screen
            }
            ScreenCaptureMarkerStore.setLastHash(applicationContext, contentHash)

            val now = System.currentTimeMillis()
            val jsonArray = JSONArray()
            for ((body, direction) in messages) {
                jsonArray.put(
                    JSONObject().apply {
                        put("body", body)
                        put("direction", direction)
                        put("timestamp", now)
                    }
                )
            }

            onScreenMessagesJson(applicationContext, jsonArray.toString().toByteArray(Charsets.UTF_8))

            captureAndEncodeScreenshot()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to capture messaging screen content", e)
        }
    }

    /**
     * 2026-07-26: captures the current full screen (not cropped to individual message bubbles --
     * the parent can visually identify what's relevant) via [AccessibilityService.takeScreenshot],
     * encodes it via the same [encodeToAvifTargetingSize] pipeline [PhotoObserver]/[MediaWatcher]
     * already use, and hands the result to [onScreenshotEncoded]. Only called from
     * [captureMessagingScreenContent] when that function has already detected genuinely new
     * content -- not on every accessibility event.
     *
     * Will also capture non-message UI chrome (keyboard, toolbar, status bar) since it's a
     * whole-screen capture -- an accepted tradeoff for a first version, not a bug.
     *
     * [AccessibilityService.takeScreenshot] is asynchronous (API 30+, unconditionally available
     * at this app's minSdk 31) -- the result arrives on [screenshotExecutor], a small dedicated
     * background executor, never the accessibility event thread this function is called from.
     * The returned [AccessibilityService.ScreenshotResult] wraps a hardware buffer, which must be
     * converted to a software [Bitmap] (via [Bitmap.wrapHardwareBuffer] + [Bitmap.copy]) before
     * [encodeToAvifTargetingSize] (a CPU-side AVIF encoder) can read its pixels — the hardware
     * buffer itself is explicitly closed as soon as the software copy exists, matching Android's
     * documented ownership contract for it.
     *
     * Never throws out to the caller.
     */
    private fun captureAndEncodeScreenshot() {
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer, screenshot.colorSpace
                            )
                            screenshot.hardwareBuffer.close()
                            if (hardwareBitmap == null) return

                            val softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            hardwareBitmap.recycle()
                            if (softwareBitmap == null) return

                            val avifBytes = encodeToAvifTargetingSize(softwareBitmap)
                            softwareBitmap.recycle()
                            onScreenshotEncoded(applicationContext, avifBytes)
                        } catch (e: Throwable) {
                            // Widened from `catch (e: Exception)` 2026-10-16 -- same
                            // OOM-escapes-uncaught gap already fixed in SmsObserver/
                            // PhotoObserver/MediaWatcher. A screenshot is bounded by the display's
                            // own resolution (not arbitrary like an MMS/user photo), so this is
                            // unlikely to genuinely OOM on its own, but encodeToAvifTargetingSize
                            // retries up to 5 times at full screen resolution with no downscale
                            // first, and this fires on every detected messaging-screen change
                            // (see captureMessagingScreenContent's dedup note) -- cheap insurance
                            // against the same failure mode, not a claim this is high-risk.
                            Log.w(TAG, "Failed to encode captured screenshot", e)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "takeScreenshot() failed with errorCode=$errorCode")
                    }
                }
            )
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to request screenshot", e)
        }
    }

    /**
     * Persists the hash of the last-synced messaging-screen content (see
     * [captureMessagingScreenContent]'s "Dedup" section), mirroring [SmsObserver.MarkerStore]'s
     * plain-(not-encrypted)-SharedPreferences pattern -- not secret data, just a bookmark.
     */
    private object ScreenCaptureMarkerStore {
        private const val PREFS_NAME = "screen_capture_prefs"
        private const val KEY_LAST_HASH = "last_content_hash"

        fun getLastHash(context: Context): Int =
            prefs(context).getInt(KEY_LAST_HASH, 0)

        fun setLastHash(context: Context, hash: Int) {
            prefs(context).edit().putInt(KEY_LAST_HASH, hash).apply()
        }

        private fun prefs(context: Context) =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Weekly rules-reading lock: true when [packageName] is the default SMS app or default dialer
     * and the lock is active. Fails open on any error. **Known limits, accepted** (an app cannot
     * do better without becoming the SMS/dialer app): (1) "in a call" is judged by audio mode plus
     * a 10s grace after a parent call, so a VoIP app holding the audio mode leaves the dialer
     * open; (2) calls started from Contacts/Assistant never foreground the dialer and connect;
     * (3) SMS inline-reply from a notification, chat bubbles and voice-assistant texting never
     * foreground Messages, so they are not caught here.
     */
    private fun isBlockedByRulesReadingLock(packageName: String): Boolean {
        return try {
            if (packageName == this.packageName) return false
            // Chore lock (2026-11-21) blocks the same two apps, for the same reason.
            if (!RulesReadingStore.isLockActive(applicationContext) && !ChoreLockStore.isLocked(applicationContext)) return false
            val isSms = packageName == DefaultAppResolver.getDefaultSmsPackage(applicationContext)
            val isDialer = packageName == DefaultAppResolver.getDefaultDialerPackage(applicationContext)
            if (!isSms && !isDialer) return false
            if (isDialer && isCallInProgress()) return false
            true
        } catch (e: Throwable) {
            false // fail open
        }
    }

    /**
     * True while a call is happening (a recent parent call, or any non-normal audio mode: ringing,
     * in-call, VoIP). The dialer's in-call screen must never be kicked, or she could not answer or
     * hang up. Fails open (true) on error. Shared by the rules-reading lock and the schedule rules.
     */
    private fun isCallInProgress(): Boolean {
        return try {
            if (ParentCallGrace.isWithinGrace()) return true
            val audio = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
            audio.mode != android.media.AudioManager.MODE_NORMAL
        } catch (e: Throwable) {
            true
        }
    }

    /**
     * True for packages that must always be reachable regardless of the whitelist, matching the
     * scope boundary documented on the class KDoc: this app's own package (checked separately by
     * the caller before this function is ever reached, but included here too for safety), Settings
     * itself (by design/instruction -- Wi-Fi/Bluetooth/etc. must keep working; matched broadly via
     * a `"settings"` substring since the real test device is a Motorola and its Settings package
     * name is not confirmed to be exactly `com.android.settings`), system UI/status bar, the
     * current IME, the phone dialer/SMS apps this app's own Phone/Texts buttons use (via
     * [DefaultAppResolver], resolved live rather than hardcoded, matching how those buttons
     * themselves resolve the "real" app), and the camera app this app's own Camera button uses
     * (resolved live via [currentDefaultCameraPackage], plus a hardcoded fallback for the known
     * real test-device package in case dynamic resolution fails for any reason).
     *
     * **Stage 29 bug, found by a Fable audit and fixed same-day (2026-07-23):** this list
     * originally missed the system's own permission-grant dialog host
     * (`com.android.permissioncontroller` / `com.google.android.permissioncontroller` on GMS
     * devices) — a distinct package from every pattern already covered here. With that gap, this
     * service would `GLOBAL_ACTION_HOME` a runtime permission dialog off the screen the instant
     * it appeared, before the user could tap Allow/Deny — including this app's OWN front-loaded
     * Camera/Photos/SMS permission prompt (see `MainActivity.showPermissionRationaleThenRequest`)
     * and any permission prompt from a whitelisted app. Matched by substring like `"settings"`,
     * since the exact package can vary (AOSP vs. GMS-bundled PermissionController).
     *
     * **Real-device bug found and fixed 2026-07-24, confirmed via live logcat capture during
     * exact reproduction (not guessed):** `com.google.android.ext.services` (Android System
     * Intelligence / on-device text-classification and autofill-suggestion service) was missing
     * from this list too. It briefly becomes the reported foreground package the instant ANY
     * `EditText` gains focus and the keyboard renders predictive-text suggestions over it —
     * confirmed via a repeated, reproducible `LockdownA11yService: Non-whitelisted app in
     * foreground (com.google.android.ext.services) -- returning to launcher` log line firing on
     * every attempt to type into [showPinGate]'s PIN entry field. This silently killed every PIN
     * dialog in the app (Settings' two new temp-unlock buttons, [FailsafeActivity],
     * [AppAssignmentActivity]) the instant the user started typing, before they could ever submit
     * a PIN — not a bug in the PIN logic itself, a bug in this service kicking the dialog's host
     * Activity home mid-entry. Same root-cause class as the `permissioncontroller` fix above.
     */
    private fun isPackageAlwaysPermitted(packageName: String): Boolean {
        if (packageName == this.packageName) return true

        val lower = packageName.lowercase()
        if (lower.contains("settings")) return true
        if (lower.contains("systemui")) return true
        if (lower.contains("permissioncontroller")) return true
        if (lower.contains("packageinstaller")) return true
        if (lower.contains("ext.services")) return true
        if (lower == "android") return true // system resolver/disambiguation/permission dialogs
        // Added 2026-10-16, real bug confirmed via live logcat on this exact device while
        // chasing the "background picker -- no popup to select app" report: the chooser dialog
        // itself (`Intent.createChooser()`'s "Open with..." UI) is hosted by a SEPARATE system
        // package on this Android version, `com.android.intentresolver` -- not folded into plain
        // "android" the way it used to be on older Android releases. Without this, the chooser
        // itself got kicked home the instant it appeared, before the user could tap anything
        // inside it -- indistinguishable from "the popup never showed up" at all, and a more
        // fundamental block than wallpaperPickerPackages below (which only covers the app the
        // user picks FROM the chooser, not the chooser screen itself).
        if (lower.contains("intentresolver")) return true

        if (packageName == currentInputMethodPackage()) return true
        // Removed 2026-11-02, explicit parent requirement: the default dialer and default messaging
        // app were exempt here, so the schedule rules (School/Grounded/...) could never lock them.
        // They now follow the active rule like any other app; the only exception is an active call
        // (see isCallInProgress, applied in reactToNonWhitelistedForegroundAppIfAny).
        if (packageName == currentDefaultCameraPackage()) return true
        if (packageName == KNOWN_TEST_DEVICE_CAMERA_PACKAGE) return true
        if (packageName in shippedLauncherPackages) return true
        if (packageName == ringtonePickerPackage) return true
        if (packageName in wallpaperPickerPackages && WallpaperFlowState.isActive()) return true

        return false
    }

    /**
     * Added 2026-10-16, real user-reported bug confirmed live on a real Motorola device: its
     * shipped launcher (`com.motorola.launcher3`) hosts the device's Recents/app-switcher UI
     * (`com.android.quickstep.RecentsActivity`) itself, rather than SystemUI -- confirmed via
     * live logcat (`Non-whitelisted app in foreground (com.motorola.launcher3) -- returning to
     * launcher`) and `dumpsys activity activities` showing the exact resume-then-bounce sequence.
     * Plenty of OEMs bundle the task switcher into their own launcher package this way (the user:
     * "I hate the switcher on Onn tablets and you can't not use it"), so blocking "any app not on
     * the whitelist" was also blocking the device's entire task switcher as an unintended side
     * effect.
     *
     * Deliberately NOT hardcoded per-OEM package names (`com.motorola.launcher3`,
     * `com.android.launcher3`, whatever an Onn tablet uses, etc.) -- that would need updating for
     * every new device this app is ever installed on. Instead, identified dynamically: every app
     * that resolves `Intent.ACTION_MAIN`/`Intent.CATEGORY_HOME` (i.e. could be a Home launcher)
     * is a candidate; kept only if it's flagged `FLAG_SYSTEM` or `FLAG_UPDATED_SYSTEM_APP` (an
     * app pre-installed by the device manufacturer/carrier, possibly since updated via the Play
     * Store) -- that's "the shipped launcher(s)," regardless of which OEM or what they named
     * their package. A third-party launcher the child might install from the Play Store (Nova,
     * etc.) would NOT be a system app and is deliberately NOT exempted by this -- only the one
     * the device already came with.
     *
     * Computed once per service instance (a `lazy` val, not re-queried on every foreground-app
     * check) since the set of system launchers on a device doesn't realistically change during
     * one service lifetime. Fails closed (empty set, i.e. "exempt nothing extra") on any query
     * failure.
     */
    private val shippedLauncherPackages: Set<String> by lazy {
        try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.queryIntentActivities(homeIntent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .filter { pkg ->
                    try {
                        val appInfo = packageManager.getApplicationInfo(pkg, 0)
                        (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                            (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                    } catch (e: Throwable) {
                        false
                    }
                }
                .toSet()
        } catch (e: Throwable) {
            emptySet()
        }
    }

    /**
     * Added 2026-10-16, same root cause as [shippedLauncherPackages] above: `SettingsActivity`'s
     * new Change Ringtone/Change Notification Sound buttons (explicit user request) launch
     * `RingtoneManager.ACTION_RINGTONE_PICKER`, a system activity that isn't on the whitelist
     * (and never would be, on purpose — no legitimate reason to whitelist a vendor-specific
     * sound-picker package for general use). Without this, the picker would get treated as "just
     * another non-whitelisted app" and bounced the instant it opened — the exact same bug class
     * just fixed for the device's Recents/task-switcher UI. Resolved dynamically (not a
     * hardcoded package name, since different OEMs ship different sound-picker implementations —
     * e.g. the historical `com.google.android.soundpicker` bug this codebase already hit once,
     * Stage 24) and only exempted if it resolves to a system app, same safety bar as the
     * launcher exemption above.
     */
    private val ringtonePickerPackage: String? by lazy {
        try {
            val pickerIntent = Intent(android.media.RingtoneManager.ACTION_RINGTONE_PICKER)
            val resolved = packageManager.resolveActivity(pickerIntent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName ?: return@lazy null
            val appInfo = packageManager.getApplicationInfo(resolved, 0)
            val isSystemApp = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            if (isSystemApp) resolved else null
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * Added 2026-10-16, same root cause and bug class as [shippedLauncherPackages]/
     * [ringtonePickerPackage] above: user report "background picker is back to broken, no popup
     * to select app." `MainActivity.launchSetWallpaperFlow()` fires `Intent.ACTION_SET_WALLPAPER`
     * via `Intent.createChooser()` -- the chooser dialog itself is hosted by the "android" system
     * package (already exempted), so it displays fine, but whichever app the parent then taps
     * inside that chooser (a OEM "Wallpapers & style" app, Google Photos, a live-wallpaper picker,
     * etc.) is NOT on the whitelist, so this service's watchdog would bounce it the instant it
     * became the foreground app -- from the parent's perspective, indistinguishable from "the
     * popup never appeared," since it gets kicked back to the launcher before they can finish
     * picking an image.
     *
     * Plural (unlike [ringtonePickerPackage]'s single resolved package) because
     * `ACTION_SET_WALLPAPER` can be legitimately handled by several installed apps at once -- the
     * whole point of `createChooser()` is to let the parent pick among them, so every one of them
     * needs to be exempted, not just whichever `resolveActivity()` would arbitrarily prefer.
     * Resolved dynamically via [PackageManager.queryIntentActivities], kept only if system-app
     * flagged, same safety bar as the other two dynamic exemptions above.
     *
     * **Deliberately gated by [WallpaperFlowState.isActive], unlike [shippedLauncherPackages]/
     * [ringtonePickerPackage]'s permanent exemptions** -- a background security review correctly
     * flagged that a wallpaper-picker handler, unlike a single-purpose sound picker, can be a
     * general-purpose app the parent genuinely wants blocked otherwise (Google Photos is a common
     * example, and is frequently `FLAG_UPDATED_SYSTEM_APP` on Pixel/Moto devices after a Play
     * Store update -- exactly the flag this set already keys off of). An unconditional exemption
     * would have silently and permanently unwhitelisted that whole app for any reason the child
     * opened it, not just while actually picking a wallpaper. See [WallpaperFlowState]'s own KDoc
     * for the full reasoning.
     */
    private val wallpaperPickerPackages: Set<String> by lazy {
        try {
            val wallpaperIntent = Intent(Intent.ACTION_SET_WALLPAPER)
            packageManager.queryIntentActivities(wallpaperIntent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .filter { pkg ->
                    try {
                        val appInfo = packageManager.getApplicationInfo(pkg, 0)
                        (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                            (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                    } catch (e: Throwable) {
                        false
                    }
                }
                .toSet()
        } catch (e: Throwable) {
            emptySet()
        }
    }

    /**
     * System handlers of the standard "pick/save a file or photo" intents (photo picker,
     * Files/DocumentsUI, gallery) -- the screens an allowed app such as the chore app shows when
     * it asks for a picture. Resolved dynamically (OEMs differ) and kept only if system-flagged,
     * same bar as [ringtonePickerPackage].
     */
    private val systemPickerPackages: Set<String> by lazy {
        try {
            val intents = listOf(
                Intent("android.provider.action.PICK_IMAGES"),
                Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),
                Intent(Intent.ACTION_PICK).setType("image/*"),
                Intent(Intent.ACTION_GET_CONTENT).setType("image/*"),
            )
            intents.flatMap { packageManager.queryIntentActivities(it, 0) }
                .mapNotNull { it.activityInfo?.packageName }
                .filter { pkg ->
                    try {
                        val appInfo = packageManager.getApplicationInfo(pkg, 0)
                        (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                            (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                    } catch (e: Throwable) {
                        false
                    }
                }
                .toSet()
        } catch (e: Throwable) {
            emptySet()
        }
    }

    /**
     * Added 2026-11-14: an allowed app (e.g. the chore app) that opens the system photo/file
     * picker was having that picker kicked home, breaking uploads. Exempts [systemPickerPackages]
     * ONLY while the immediately preceding foreground app was an allowed app (or another picker
     * in the same chain); the launcher or any other app becoming foreground ends the exemption.
     * No timer, so Google Photos (often a picker handler) stays blocked when not reached from an
     * allowed app. Fails closed (false) on any doubt.
     */
    private fun isSystemPickerOpenedFromAllowedApp(packageName: String): Boolean {
        if (packageName !in systemPickerPackages) return false
        return pickerChainFromAllowedApp
    }

    /** The package name of the currently active input method (soft keyboard), or null if it
     *  can't be resolved. Read live rather than hardcoded -- an IME package is not knowable at
     *  build time, and the parent/child could change it. */
    private fun currentInputMethodPackage(): String? {
        return try {
            val value = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            value?.substringBefore('/')?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }

    /** The package name of the device's current default camera app (used to resolve
     *  [MediaStore.ACTION_IMAGE_CAPTURE]), or null if none resolves. This is the same "ask the
     *  OS, don't guess a package name" approach [SystemCamera.kt] itself uses for the Camera
     *  button -- so whatever app actually opens when the child taps Camera is automatically
     *  covered here too, without needing to keep two lists of camera packages in sync. */
    private fun currentDefaultCameraPackage(): String? {
        return try {
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "LockdownA11yService"

        /**
         * Set by whoever wires this service up (mirrors [MessageNotificationListenerService]'s
         * static-hook pattern -- an [AccessibilityService] is created/managed by the system, not
         * app code, so this can't be a constructor parameter). Invoked with newly-captured
         * on-screen message JSON bytes from [captureMessagingScreenContent].
         */
        var onScreenMessagesJson: (Context, ByteArray) -> Unit = { _, _ -> }

        /** Same static-hook pattern as [onScreenMessagesJson], for the AVIF-encoded screenshot
         *  bytes produced by [captureAndEncodeScreenshot]. */
        var onScreenshotEncoded: (Context, ByteArray) -> Unit = { _, _ -> }

        /** Bound BFS traversal cap for [captureMessagingScreenContent] -- higher than
         *  [nodeTreeContainsText]'s 400-node cap since a real messaging screen can plausibly show
         *  more visible text nodes (many short message bubbles) than a Settings screen. */
        private const val MESSAGING_CAPTURE_MAX_NODES = 1000

        /** Dedicated background executor for [AccessibilityService.takeScreenshot]'s async
         *  callback -- must never run on the accessibility event thread. Lazily shared across
         *  calls, mirroring every other background-work executor in this codebase
         *  (e.g. [PhotoObserver]'s `handlerThread`). */
        private val screenshotExecutor = Executors.newSingleThreadExecutor()

        /** Known real test-device Camera package (see CLAUDE.md Stage 22) -- kept as a fallback
         *  only; [currentDefaultCameraPackage] is the primary, device-agnostic resolution path. */
        private const val KNOWN_TEST_DEVICE_CAMERA_PACKAGE = "com.motorola.camera3"

        /** Class-name substrings (lowercase) that plausibly identify an "App Info" detail screen
         *  across AOSP and common OEM Settings implementations. Unverified against the real
         *  Motorola Settings app -- see class KDoc. */
        private val APP_INFO_CLASS_HINTS = listOf(
            "installedappdetails",
            "appinfodashboardactivity",
            "applicationsdetailsactivity"
        )

        /** Class-name substrings (lowercase) that plausibly identify the per-service
         *  accessibility toggle/detail screen (NOT the general Accessibility settings list).
         *  Unverified against the real Motorola Settings app -- see class KDoc. */
        private val ACCESSIBILITY_TOGGLE_CLASS_HINTS = listOf(
            "accessibilitydetailssettingsactivity",
            "toggleaccessibilityservicepreferencefragment",
            "accessibilityserviceactivity"
        )

        /** Class-name substrings (lowercase) that plausibly identify the default-Home-app picker
         *  screen. Unverified against the real Motorola Settings app -- see class KDoc. */
        private val HOME_PICKER_CLASS_HINTS = listOf(
            "defaulthomepicker",
            "homesettings",
            "requesteddefaultapp"
        )

        /**
         * Walks the visible accessibility node tree breadth-first (bounded to
         * [maxNodesToVisit], to keep this cheap and to guarantee termination even on a
         * pathological/very deep tree) looking for a node whose text or content description
         * contains [needle], case-insensitively.
         *
         * Deliberately does not call `AccessibilityNodeInfo.recycle()` on visited nodes: on API
         * 33+ `recycle()` is already a no-op, and on this app's minSdk of 31-32, calling it
         * incorrectly (e.g. on a node still referenced elsewhere, or twice) can itself throw --
         * a real risk this class's "never crash" discipline weighs as worse than the node-pool
         * leak risk of skipping it, especially given the bounded traversal size. Flagged as a
         * known, deliberate tradeoff, not an oversight -- worth revisiting with real-device
         * profiling if node-pool exhaustion warnings ever show up in logcat.
         */
        private fun nodeTreeContainsText(
            root: AccessibilityNodeInfo,
            needle: String,
            maxNodesToVisit: Int = 400
        ): Boolean {
            val needleLower = needle.lowercase()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0

            while (queue.isNotEmpty() && visited < maxNodesToVisit) {
                val node = queue.removeFirst()
                visited++

                val text = node.text?.toString()
                if (text != null && text.lowercase().contains(needleLower)) return true

                val description = node.contentDescription?.toString()
                if (description != null && description.lowercase().contains(needleLower)) return true

                for (i in 0 until node.childCount) {
                    val child = try {
                        node.getChild(i)
                    } catch (e: Exception) {
                        null
                    }
                    if (child != null) queue.add(child)
                }
            }
            return false
        }
    }
}
