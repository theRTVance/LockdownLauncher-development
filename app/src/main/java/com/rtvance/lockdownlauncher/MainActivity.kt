package com.rtvance.lockdownlauncher

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.GestureDetector
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors

/**
 * Stage 9 (hardened): the runtime permission(s) needed to read newly-added photos, which
 * depend on API level:
 * - API 34+: both READ_MEDIA_IMAGES (full access) and READ_MEDIA_VISUAL_USER_SELECTED (the
 *   "Select Photos" partial-access option) are requested together — either one being granted
 *   is treated as sufficient (see [hasAnyPhotoPermission]). Without requesting the partial
 *   one too, a parent choosing "Select Photos" instead of "Allow all" would silently leave
 *   photo monitoring permanently off, since checking only READ_MEDIA_IMAGES reads as denied.
 * - API 33: only READ_MEDIA_IMAGES exists.
 * - API 31-32 (this app's minSdk): READ_EXTERNAL_STORAGE.
 * See AndroidManifest.xml's matching `<uses-permission>` entries.
 */
private fun photoPermissionsToRequest(): Array<String> = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
    )
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES
    )
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

/**
 * Phase 5 (2026-07-24): `READ_MEDIA_VIDEO` only exists as a distinct permission on API 33+ — on
 * API 31-32 (this app's minSdk), [Manifest.permission.READ_EXTERNAL_STORAGE] (already requested
 * by [photoPermissionsToRequest]) covers video the same way it covers images, so there is nothing
 * additional to request there. Kept separate from [photoPermissionsToRequest] rather than folded
 * in, since [hasAnyPhotoPermission] specifically means "can PhotoObserver read images" and mixing
 * video permission into that check would make it report true/false for the wrong feature.
 */
private fun videoPermissionsToRequest(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
    } else {
        emptyArray()
    }

/** Stage 8: how long the app must run without crashing before the crash counter resets. */
private const val CRASH_RESET_STABLE_MS = 60_000L

/** Fixed 2026-07-26: how often to re-check all parent-config syncs while the launcher stays
 *  resumed (see [MainActivity.periodicSyncRunnable]'s KDoc) — shorter than any individual sync's
 *  own internal rate-limit (10-15 min), so a stale cache gets picked up within a couple of
 *  minutes of its cooldown elapsing, not only whenever onResume() next happens to fire. */
private const val PERIODIC_SYNC_INTERVAL_MS = 60 * 1000L // 1 minute (2026-11-21: to-the-minute rule changes)

/** Delay until just after the next minute boundary, so the periodic tick lands on :00 each minute. */
private fun millisToNextMinute(): Long {
    val now = System.currentTimeMillis()
    return PERIODIC_SYNC_INTERVAL_MS - now % PERIODIC_SYNC_INTERVAL_MS + 300L
}


/**
 * Stage 14: true once [MainActivity.startProvisioningFlow] has been auto-triggered from
 * [MainActivity.onCreate] at least once this process's lifetime. Top-level (not an instance
 * field), so it survives MainActivity being recreated within the same process — without this,
 * every onCreate() re-entry while still unprovisioned would auto-relaunch the QR scanner again,
 * which is exactly the "scanner launching constantly" bug reported 2026-07-22 (and the likely
 * root cause of a separate camera-crash report the same day: a QR scan repeatedly re-grabbing
 * the camera hardware can leave it in a state where a later, unrelated in-app camera open
 * fails with a low-level `CAMERA_ERROR`, confirmed via real device logcat — historical context;
 * the Camera button no longer touches the camera hardware directly at all as of Stage 22, see
 * [SystemCamera.kt][createNewPhotoUri]). Resets on a fresh process (e.g. reboot, force-stop), so the device still gets one
 * automatic prompt per fresh start; further attempts are user-initiated only, via the "Set Up
 * Device" entry inside [AppTrayActivity] (shown first in its list whenever unprovisioned) —
 * deliberately NOT a main-grid button (removed 2026-07-22 per explicit user direction: setup/
 * settings-type actions belong in the app drawer, not competing for space with the 6 assignable
 * app slots).
 */
private var hasAutoTriggeredProvisioningThisProcess = false

/**
 * Maps each grid button to the [AppEntry.displayName] it should look up in the current
 * [Whitelist] — data-driven rather than hardcoded package names, so swapping which real app
 * fills a slot (e.g. a different dialer) only requires updating the whitelist data, not code.
 *
 * Phone/Messages are intentionally NOT here (Stage 13) — Android exposes a real "current
 * default app" API for these two specifically (see [DefaultAppResolver]), so they're resolved
 * dynamically at runtime instead of matched against a guessed package name in the whitelist,
 * the same way Chores/Camera already bypass this lookup for their own reasons.
 *
 * Calendar, Tasks, and Maps remain here — Calendar was briefly moved to dynamic resolution too
 * (Stage 13's first pass) but reverted per explicit user decision 2026-07-22: unlike Phone/SMS,
 * which apps everyone unambiguously wants "the" system default for, a family's real shared
 * scheduling calendar is a SPECIFIC app the parent chooses, not whatever the OS happens to
 * consider "default" on the kid's device — and real device testing that same day found 5
 * different calendar-registering apps installed with no forced default at all, which would
 * have let the kid pick which calendar opens via the OS's own disambiguation UI, not what the
 * parent intended. Calendar/Tasks/Maps all need the parent to explicitly pick a real package —
 * either a manual whitelist entry today, or (once built) the planned installed-app-inventory +
 * icon picker from the desktop app, which this decision escalated from "nice to have" to
 * "needed for Calendar specifically" — see this repo's CLAUDE.md and the desktop repo's
 * CLAUDE.md for the requirement handed off to that session.
 */
private val BUTTON_DISPLAY_NAMES = mapOf(
    R.id.btn_calendar to "Calendar",
    R.id.btn_tasks to "Tasks",
    R.id.btn_navigation to "Maps",
    // Added 2026-07-26: btn_chores used to be wired directly to the embedded ChorePwaActivity
    // WebView (Stage 7), which was removed entirely in favor of the parent installing the Chore
    // PWA as a real app via Chrome (a WebAPK) and assigning it to this slot like any other app --
    // see SlotResolver.kt/AppAssignmentActivity's KDoc. Chores now goes through the exact same
    // whitelist/slot resolution path as Tasks/Navigation, with no special-casing left at all.
    R.id.btn_chores to "Chores"
)

/**
 * Slot name (see [SlotResolver]/[AppEntry.slot]) for the [BUTTON_DISPLAY_NAMES] buttons that are
 * keyword-assignable via the Stage 35 slot mechanism -- Tasks, Navigation, and (as of 2026-07-26)
 * Chores. Calendar is deliberately absent: per the Stage 14 decision documented above, Calendar
 * never consults [SlotResolver] and always resolves via the plain whitelist path
 * ([launchWhitelistedApp]/[refreshWhitelistButtonIcons]'s fallback branch).
 */
private val SLOT_FOR_BUTTON = mapOf(
    R.id.btn_tasks to "tasks",
    R.id.btn_navigation to "navigation",
    R.id.btn_chores to "chores"
)

/**
 * Real bug fixed 2026-07-26 (user report: "maps is not defaulting when nothing is set"): once a
 * real per-user whitelist syncs in (see [RemoteWhitelistSync]/[UserConfigBundleSync]), it
 * overwrites [WhitelistStore] WHOLESALE, replacing the bundled `default_whitelist.json` seed
 * entirely — so [wireGridButtons]/[refreshWhitelistButtonIcons]'s old fallback (searching the
 * CURRENT whitelist for an entry whose `displayName` happens to equal the generic button label,
 * e.g. "Maps") silently found nothing the moment a real per-user whitelist (built via the
 * desktop's Allow List tab) didn't happen to include an app literally named "Maps" — which is the
 * normal case, since a parent adds the apps they actually care about, not filler placeholders for
 * slots they haven't customized. Confirmed live: a real synced whitelist with Phone/YouTube/
 * Calculator/etc. but no "Maps" entry left Navigation permanently dead.
 *
 * These are each slot's BUILT-IN identity — "Navigation" fundamentally means Maps, "Tasks"
 * fundamentally means Google Tasks — independent of whatever the parent's per-user whitelist does
 * or doesn't contain, used only once [SlotResolver] AND the whitelist-name lookup both come back
 * empty (i.e. no keyword override, no per-user Default, and no whitelist entry named after the
 * slot either). Not a default-deny violation: this isn't an arbitrary unlisted app sneaking
 * through, it's the specific, fixed app this specific button has always represented by design —
 * the exact same two packages `default_whitelist.json` already ships as this app's own seed data.
 * Chores deliberately has NO entry here, matching [SlotResolver]'s existing "no Default option"
 * design for that slot (it isn't a real installed Play Store app to default to).
 */
private val SLOT_BUILTIN_DEFAULT_PACKAGE = mapOf(
    "navigation" to "com.google.android.apps.maps",
    "tasks" to "com.google.android.apps.tasks"
)

class MainActivity : AppCompatActivity() {

    // Registered eagerly (field initializers), not lazily inside a click handler — the
    // AndroidX Activity Result API requires registerForActivityResult to be called
    // unconditionally before the activity reaches STARTED, or it throws at runtime.
    private val qrScanLauncher = QrScanLauncher(this) { rawScannedText ->
        onQrScanned(rawScannedText)
    }

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                qrScanLauncher.launch()
            } else {
                Toast.makeText(
                    this,
                    "Camera permission is required to scan the provisioning QR code.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }


    private val crashResetHandler = Handler(Looper.getMainLooper())
    private val crashResetRunnable = Runnable { CrashCounterStore.resetCrashCount(this) }

    /**
     * Fixed 2026-07-26, real bug found live (user report: "it has been more than 10 minutes with
     * the keyword filter set to church and the launcher homescreen hasn't been updated"): every
     * sync call ([LockdownCalendarSync]/[UserConfigBundleSync]/[RemoteWhitelistSync]/
     * [InstalledAppsSync]) was only ever triggered from [onResume] — correct for a normal app,
     * but this is a HOME launcher, whose MainActivity typically stays resumed indefinitely once
     * the child is just looking at the home screen with nothing else opened. [onResume] simply
     * never fires again in that state, so the internal 10/15-minute rate-limited syncs never got
     * a chance to actually re-run, no matter how long the phone sat idle. [periodicSyncHandler]
     * re-invokes the exact same sync calls on a fixed interval WHILE resumed (started in
     * [onResume], stopped in [onPause] — identical lifecycle pattern to [crashResetHandler] right
     * above), so staying on the home screen no longer freezes every parent-authored config
     * change until the next time the launcher happens to background/foreground.
     */
    private val periodicSyncHandler = Handler(Looper.getMainLooper())
    private val periodicSyncRunnable: Runnable = Runnable {
        MessageNotificationListenerService.rebindIfNeeded(this)
        MessageNotificationListenerService.sweepIfNeeded()
        runAllSyncs()
        refreshUiFromCache()
        checkSyncHealthEscalation()
        // Self-reschedules — safe to reference periodicSyncRunnable inside its own initializer
        // lambda since the field lookup only happens when this Runnable actually executes
        // (later), by which point the property is fully assigned.
        periodicSyncHandler.postDelayed(periodicSyncRunnable, millisToNextMinute())
    }

    /**
     * Stage 33 (2026-07-23), explicit user direction: replaced this app's own custom
     * decode-and-stretch-to-fit background logic (Stage 14's `pickBackgroundImageLauncher`/
     * `applyCustomBackground()`/`BackgroundStore`, all removed) with Android's own native
     * "Set Wallpaper" flow — `Intent.ACTION_SET_WALLPAPER` opens the real system picker/cropper
     * (source picker, then crop/position/fit UI), the same one every other launcher uses,
     * instead of reinventing a worse version of it. Since this app IS the HOME launcher, the
     * system wallpaper set this way shows through automatically once the theme declares
     * `windowShowWallpaper` (see `styles.xml`) and the grid root has no opaque background of its
     * own — no custom bitmap loading/storage/downsampling code needed at all.
     *
     * A long-press on empty grid space triggers this. Attached to [R.id.main_grid_root] via
     * [android.view.View.setOnTouchListener] in [onCreate]. Because the grid's child buttons
     * consume their own touch events (standard Android touch dispatch — a parent's
     * OnTouchListener only sees events children didn't consume), this only fires from a
     * long-press starting on the grid's padding/margins, not one that starts on a button — so
     * it never interferes with ordinary button taps or AppAssignmentActivity's own per-button
     * long-click handling. This is the only gesture this app detects anywhere (Stage 30: all
     * swipe-based entry points were removed permanently — see [AppTrayActivity]'s KDoc for the
     * "ALL APPS" button that replaced them).
     *
     * `by lazy`, not an eager field initializer: [GestureDetector]'s constructor calls
     * `ViewConfiguration.get(context)` -> `context.getResources()`, and field initializers run
     * during the Activity's Kotlin constructor — before `attachBaseContext()` has run — so
     * `getResources()` NPEs at that point. `by lazy` defers construction to first access
     * (inside [onCreate], well after attach), which is safe. Found via real-device logcat: a
     * `FATAL EXCEPTION` on every launch after this field was first added eagerly.
     */
    private val backgroundLongPressGestureDetector by lazy { GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
        override fun onLongPress(e: MotionEvent) {
            launchSetWallpaperFlow()
        }
    }) }

    /**
     * Fires Android's own "Set Wallpaper" flow — lets the user pick a source (Gallery, etc.) and
     * gives them the OS's native crop/fit/stretch UI, rather than this app silently
     * force-stretching whatever image they pick. Fails safe with a Toast if no app on the device
     * can handle it (should never happen on a real device, but matches this codebase's
     * never-assume-an-implicit-intent-resolves discipline).
     *
     * Explicit user direction (2026-07-26): "do not allow the app to set a default wallpaper
     * app." Launching `ACTION_SET_WALLPAPER` directly would let Android show its normal
     * "Just once / Always" disambiguation dialog if more than one app on the device can handle
     * it — picking "Always" silently makes that app the permanent default handler for this
     * action going forward, with no further picker shown on later taps. Wrapping the intent in
     * [Intent.createChooser] forces the plain one-time chooser every single time instead, with
     * no "Always" option offered at all — no handler can ever become a silently-remembered
     * default via this button.
     */
    private fun launchSetWallpaperFlow() {
        val intent = Intent(Intent.ACTION_SET_WALLPAPER)
        if (intent.resolveActivity(packageManager) != null) {
            WallpaperFlowState.markActive()
            startActivity(Intent.createChooser(intent, "Set Wallpaper"))
        } else {
            Toast.makeText(this, "No wallpaper picker available on this device.", Toast.LENGTH_SHORT).show()
        }
    }

    // Stage 11: only nag about an expiring-soon token once per process, not on every onResume
    // (the non-blocking warning is meant to be a one-time heads-up, not a repeated interruption
    // — unlike the blocking "Token Expired" overlay, which intentionally re-shows every resume
    // until the parent actually rescans).
    private var hasShownExpiringSoonWarning = false

    // Stage 9: single background thread for GistSyncClient's blocking network calls, so photo
    // syncs never run on the main thread (NetworkOnMainThreadException) and never overlap each
    // other (a single-thread executor serializes them, avoiding out-of-order PATCH races if
    // photos arrive close together).
    private val syncExecutor = Executors.newSingleThreadExecutor()

    private val photoObserver = PhotoObserver(this) { avifBytes ->
        // PhotoObserver's callback runs on its own long-lived background HandlerThread,
        // independent of this Activity's lifecycle — a callback can still be in flight (e.g.
        // mid-encode) when onDestroy() runs (Activity recreation on rotation, backgrounding
        // mid-encode, etc.) and calls syncExecutor.shutdown(). Submitting to a shut-down
        // executor throws RejectedExecutionException, uncaught, on that background thread —
        // catch and drop it rather than letting a benign lifecycle race count as a crash.
        try {
            syncExecutor.execute { GistSyncClient.patchPhoto(this, avifBytes) }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.w("MainActivity", "Dropped photo sync: executor already shut down", e)
        }

        // Stage 37 (2026-10-11): the repo temp_photos/ push moved to mediaWatcher below. It now
        // stages EVERY image, not just this newest one, and this callback would otherwise upload
        // the same photo twice.
    }

    // Stage 29 fix (2026-07-23), found by a Fable audit: unlike photoObserver above (which has
    // no dedup to protect), this callback must report the PATCH's REAL outcome via onResult, not
    // just whether the sync task was successfully queued — SmsObserver only advances its dedup
    // markers once onResult(true) fires, specifically so a transient network/token failure can't
    // silently and permanently drop a message. See SmsObserver's class KDoc "Stage 29 bug" note.
    private val smsObserver = SmsObserver(this) { smsJsonBytes, onResult ->
        try {
            syncExecutor.execute {
                val success = GistSyncClient.patchLatestSms(this, smsJsonBytes)
                onResult(success)
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.w("MainActivity", "Dropped SMS sync: executor already shut down", e)
            onResult(false)
        }
    }

    // Stage 34 (2026-07-23): mirrors smsObserver immediately above exactly — same real-outcome
    // onResult reporting, same shared syncExecutor.
    private val callLogObserver = CallLogObserver(this) { callsJsonBytes, onResult ->
        try {
            syncExecutor.execute {
                val success = GistSyncClient.patchLatestCalls(this, callsJsonBytes)
                onResult(success)
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.w("MainActivity", "Dropped call log sync: executor already shut down", e)
            onResult(false)
        }
    }

    // Phase 5 (2026-07-24): mirrors smsObserver/callLogObserver exactly — same real-outcome
    // onResult reporting, same shared syncExecutor. See MediaWatcher's KDoc for why this is a new,
    // additive observer rather than a change to photoObserver above.
    private val mediaWatcher = MediaWatcher(this) { mediaJsonBytes, onResult ->
        // Stage 37 (2026-10-11): every image/video in the batch goes to the repo's temp_photos/
        // folder first (the full history the parent's nightly pull reads from). The gist update
        // runs only after that succeeds. Both steps are retry-safe, so a failure at either step
        // leaves the markers unmoved and the whole batch is retried on the next change.
        try {
            syncExecutor.execute {
                val stagedOk = RepoPhotoArchiveClient.pushMediaEntries(this, mediaJsonBytes)
                val success = stagedOk && GistSyncClient.patchLatestMedia(this, mediaJsonBytes)
                onResult(success)
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.w("MainActivity", "Dropped media sync: executor already shut down", e)
            onResult(false)
        }
    }

    /**
     * Stage 31: wires [MessageNotificationListenerService]'s static hook (a
     * `NotificationListenerService` is created/managed by the system, so it can't take a
     * constructor callback like [smsObserver]/[photoObserver] do) to the same shared
     * [syncExecutor] used by every other sync path in this Activity, so a notification-derived
     * message sync can never race the photo/SMS syncs it shares that executor with. Set in
     * [onCreate] — idempotent, safe to (re)assign on every Activity creation.
     */
    private fun wireMessageNotificationListenerSync() {
        // Fixed 2026-10-16: now reports the PATCH's real outcome via onResult, mirroring
        // smsObserver/callLogObserver immediately above -- MessageNotificationListenerService's
        // markSeen() only advances on confirmed success, so a transient failure here must not be
        // silently swallowed (see that class's onNewMessagesJson KDoc for the data-loss bug this
        // closes).
        MessageNotificationListenerService.onNewMessagesJson = { ctx, jsonBytes, onResult ->
            try {
                syncExecutor.execute {
                    val success = try {
                        GistSyncClient.patchLatestNotificationMessages(ctx, jsonBytes)
                    } catch (e: Throwable) {
                        android.util.Log.w("MainActivity", "Notification-message sync threw", e)
                        false
                    }
                    onResult(success)
                }
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                android.util.Log.w("MainActivity", "Dropped notification-message sync: executor already shut down", e)
                onResult(false)
            }
        }
    }

    /**
     * 2026-07-26: wires [LockdownAccessibilityService]'s two static hooks (same
     * "system-managed instance, can't take a constructor callback" reasoning as
     * [wireMessageNotificationListenerSync] above) — the on-screen message-content capture (both
     * sent and received text, closing the gap [MessageNotificationListenerService] structurally
     * can't) and the accompanying full-screen screenshot capture. Both submit to the same shared
     * [syncExecutor] as every other sync path in this Activity. Set in [onCreate] — idempotent,
     * safe to (re)assign on every Activity creation.
     */
    private fun wireScreenMessagesCaptureSync() {
        LockdownAccessibilityService.onScreenMessagesJson = { ctx, jsonBytes ->
            try {
                syncExecutor.execute { GistSyncClient.patchLatestScreenMessages(ctx, jsonBytes) }
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                android.util.Log.w("MainActivity", "Dropped screen-message sync: executor already shut down", e)
            }
        }
        LockdownAccessibilityService.onScreenshotEncoded = { ctx, avifBytes ->
            try {
                syncExecutor.execute { GistSyncClient.patchScreenshot(ctx, avifBytes) }
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                android.util.Log.w("MainActivity", "Dropped screenshot sync: executor already shut down", e)
            }
        }
    }

    /**
     * Stage 28 (2026-07-23): every permission a grid button might need, requested together in
     * one prompt on first launch, instead of each feature lazily requesting its own the first
     * time it's tapped. Fixes a real crash found on real hardware: the Camera button used to
     * assume it needed no permission check at all (see [launchCameraCapture]'s old comment,
     * corrected below) and called the camera launch unconditionally — on a freshly
     * reset device, CAMERA hadn't been granted yet, and the Motorola camera app's own activity
     * enforces that the *calling* app hold CAMERA permission before it'll even start, throwing
     * an uncaught `SecurityException` that crashed the whole launcher on the very first tap
     * (confirmed via real-device logcat, not assumed). Front-loading also matters because a
     * child could otherwise dismiss one lazy per-feature prompt and permanently and silently
     * break just that one button, with no retry path short of a full reinstall.
     */
    private fun permissionsToFrontLoad(): Array<String> =
        photoPermissionsToRequest() + videoPermissionsToRequest() + Manifest.permission.CAMERA +
            Manifest.permission.READ_SMS + Manifest.permission.READ_CALL_LOG +
            Manifest.permission.POST_NOTIFICATIONS + Manifest.permission.RECORD_AUDIO +
            Manifest.permission.CALL_PHONE + Manifest.permission.READ_CONTACTS

    /**
     * Stage 28 (2026-07-23), explicit user request: explain in plain language what each
     * permission is for and why the app needs it BEFORE the system prompt appears — required by
     * Play Store policy for anything beyond the most obvious permissions, and just good practice
     * for a parental-control app a child is the one physically tapping "Allow"/"Deny" on. Shown
     * once, right before [frontLoadedPermissionsLauncher] fires; the system's own per-permission
     * prompts still follow immediately after (Android doesn't let an app skip those), this is
     * purely the plain-language explanation layer in front of them.
     */
    private fun showPermissionRationaleThenRequest(missing: Array<String>) {
        val explanation = buildString {
            if (Manifest.permission.CAMERA in missing) {
                append("• Camera — to scan the parent setup QR code, and for the Camera button to take photos.\n\n")
            }
            if (missing.any { it in photoPermissionsToRequest() || it in videoPermissionsToRequest() }) {
                append("• Photos & Videos — so new photos and videos can be monitored as part of this device's parental controls.\n\n")
            }
            if (Manifest.permission.READ_SMS in missing) {
                append("• Texts — so new text messages (including pictures sent/received) can be monitored as part of this device's parental controls. This does not change your default texting app or its features.\n\n")
            }
            if (Manifest.permission.READ_CALL_LOG in missing) {
                append("• Call Log — so new calls (number, contact name if already known, and when) can be monitored as part of this device's parental controls.\n\n")
            }
            if (Manifest.permission.READ_CONTACTS in missing) {
                append("• Contacts — so a text from a parent can be recognised by phone number and kept visible. Only the sender of an incoming text is looked up; nothing is stored or uploaded.\n\n")
            }
            if (Manifest.permission.RECORD_AUDIO in missing) {
                append("• Microphone — so the weekly house-rules reading can listen to the rules being read aloud.\n\n")
            }
            if (Manifest.permission.CALL_PHONE in missing) {
                append("• Phone calls — so the call-a-parent shortcuts can place a call directly.\n\n")
            }
            if (Manifest.permission.POST_NOTIFICATIONS in missing) {
                append("• Notifications — so the parent can be alerted if Emergency Mode is ever cleared using the child PIN instead of the parent PIN.\n\n")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Permissions Needed")
            .setMessage(explanation.trim())
            .setCancelable(false)
            .setPositiveButton("Continue") { _, _ ->
                frontLoadedPermissionsLauncher.launch(missing)
            }
            .show()
    }

    private val frontLoadedPermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            if (results.filterKeys { it in photoPermissionsToRequest() }.values.any { it }) {
                // Either full (READ_MEDIA_IMAGES) or partial (READ_MEDIA_VISUAL_USER_SELECTED)
                // access is enough to register — both are real, usable MediaStore access.
                photoObserver.register()
            }
            if (results[Manifest.permission.READ_SMS] == true) {
                smsObserver.register()
            }
            if (results[Manifest.permission.READ_CALL_LOG] == true) {
                callLogObserver.register()
            }
            // Phase 5: MediaWatcher covers both images and video, so it registers on either
            // photo-permission grant (API 31-32's READ_EXTERNAL_STORAGE, or 33+'s READ_MEDIA_IMAGES)
            // or the video-specific grant (API 33+'s READ_MEDIA_VIDEO) — matching hasAnyPhotoPermission()'s
            // same "any relevant grant is enough to register" reasoning. A permission this device
            // doesn't have simply yields no rows for that table (see MediaWatcher's KDoc), never a crash.
            if (results.filterKeys { it in photoPermissionsToRequest() || it in videoPermissionsToRequest() }.values.any { it }) {
                mediaWatcher.register()
            }
            // No further action needed for CAMERA here even on denial: the Camera button's own
            // click handler (see wireGridButtons) re-checks and re-requests on demand, and the
            // QR "Set Up Device" flow does the same independently via cameraPermissionLauncher.
            // This combined launcher's only job is to ask for everything up front in one shot;
            // it doesn't need to be the only path that can ever grant these permissions.
            //
            // This callback is also where the auto-provisioning trigger runs when this launcher
            // WAS used (see onCreate) — it must not fire until this request has fully resolved,
            // since a QR-scan camera-permission request launched while this one is still pending
            // is exactly what crashed the app (Stage 28).
            maybeAutoStartProvisioningFlow()
        }

    /**
     * Stage 14's original auto-trigger logic, extracted (Stage 28) so it can be called from two
     * places that must never run at the same time as [frontLoadedPermissionsLauncher]'s own
     * launch: immediately in [onCreate] if no permissions needed requesting, or from that
     * launcher's callback once its request has resolved either way.
     */
    private fun maybeAutoStartProvisioningFlow() {
        val triggeredBySetupButton = intent.getBooleanExtra(AppTrayActivity.EXTRA_TRIGGER_SETUP, false)
        if (!ProvisioningStore.isProvisioned(this) &&
            (triggeredBySetupButton || !hasAutoTriggeredProvisioningThisProcess)
        ) {
            hasAutoTriggeredProvisioningThisProcess = true
            startProvisioningFlow()
        }
    }

    private fun hasAnyPhotoPermission(): Boolean =
        photoPermissionsToRequest().any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    // Set when onCreate() redirects to FailsafeActivity and calls finish(). Necessary because
    // calling finish() from onCreate() does NOT prevent onStart()/onResume() from still being
    // dispatched on this same instance before onPause()/onDestroy() follow — a well-known
    // Android lifecycle quirk. Without this guard, onResume() below would still run
    // updateContextualUi()/checkTokenStatus(), which call findViewById() on views from a
    // layout that setContentView() was never called for on this redirect path (it's skipped
    // in the branch below) — those lookups return null despite the non-null Kotlin type,
    // and touching them (e.g. `.visibility = ...`) throws a NullPointerException. That
    // secondary crash would hit right as the failsafe screen is supposed to be taking over,
    // undermining the one subsystem that most needs to not fail.
    private var redirectingToFailsafe = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Stage 8: checked before anything else, before even inflating the normal grid layout.
        // If something in this app has crashed CrashCounterStore.FAILSAFE_THRESHOLD times,
        // hand off to FailsafeActivity's hardcoded emergency UI instead of proceeding normally
        // — see FailsafeActivity's KDoc for why it's kept independent of everything below this
        // check (whitelist, calendar engine, Chore WebView, etc. are exactly what might be the
        // actual thing that's been crashing).
        if (CrashCounterStore.isFailsafeActive(this)) {
            redirectingToFailsafe = true
            startActivity(
                Intent(this, FailsafeActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
            finish()
            return
        }

        setContentView(R.layout.activity_main)

        // 2026-10-11: show the installed version at the bottom so it's easy to confirm which build
        // is on the phone. Reads the real values from the package manager, never hardcoded here.
        showVersionLabel()

        // Stage 30: the "ALL APPS" button is the only way into AppTrayActivity — see that
        // activity's KDoc. No gesture-based entry point exists anywhere in this app.
        findViewById<android.view.View>(R.id.btn_apps).setOnClickListener {
            startActivity(Intent(this, AppTrayActivity::class.java))
        }

        // Stage 30 fix (2026-07-23), real bug found live on both test devices: a plain swipe on
        // empty grid space was opening the background image picker (showing a "recent photos"
        // grid) — NOT the OS Overview/Recents screen this was originally, wrongly, assumed to
        // be. Root cause: GestureDetector's built-in long-press cancellation depends on properly
        // tracking ACTION_MOVE, but this listener always returns `false`, and for a touch that
        // starts on truly empty space (no button under it), returning `false` on ACTION_DOWN can
        // stop this listener from reliably receiving the rest of that gesture's MOVE/UP events —
        // leaving a pending long-press timer free to fire mid-swipe with no cancellation ever
        // reaching it — CONFIRMED via real-device logcat 2026-07-23 (com.rtvance.lockdownlauncher
        // started android.intent.action.OPEN_DOCUMENT to DocumentsUI's PickActivity during a
        // swipe), and a first fix attempt that only added slop-based ACTION_CANCEL logic was
        // NOT enough — that logic lived inside this same listener, so if the listener never
        // receives ACTION_MOVE at all, the cancellation code never runs either. The real cause:
        // per standard Android touch dispatch, returning `false` for ACTION_DOWN tells the
        // framework "I'm not handling this gesture," so no further MOVE/UP/CANCEL events for
        // that pointer are delivered to this listener at all — GestureDetector's internal
        // long-press timer (scheduled the moment it sees ACTION_DOWN) then fires unconditionally
        // ~500ms later regardless of how far the finger has since moved, because nothing is left
        // to cancel it. Fixed by returning `true` for ACTION_DOWN specifically, guaranteeing this
        // listener keeps receiving the rest of the gesture — safe to do because this listener
        // only ever runs for touches no button already claimed (standard child-first hit-testing
        // decides that before this callback runs at all), so it can't steal a button's own touch.
        var backgroundGestureDownX = 0f
        var backgroundGestureDownY = 0f
        val backgroundGestureTouchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        findViewById<android.view.View>(R.id.main_grid_root).setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    backgroundGestureDownX = event.x
                    backgroundGestureDownY = event.y
                    backgroundLongPressGestureDetector.onTouchEvent(event)
                    return@setOnTouchListener true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - backgroundGestureDownX
                    val dy = event.y - backgroundGestureDownY
                    if (kotlin.math.hypot(dx, dy) > backgroundGestureTouchSlop) {
                        val cancelEvent = MotionEvent.obtain(event)
                        cancelEvent.action = MotionEvent.ACTION_CANCEL
                        backgroundLongPressGestureDetector.onTouchEvent(cancelEvent)
                        cancelEvent.recycle()
                    } else {
                        backgroundLongPressGestureDetector.onTouchEvent(event)
                    }
                }
                else -> backgroundLongPressGestureDetector.onTouchEvent(event)
            }
            false
        }

        findViewById<android.view.View>(R.id.btn_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // Stage 9: register the photo observer immediately if permission is already granted
        // (e.g. a prior run), otherwise request it once. Registered here (onCreate), not
        // onResume/onPause, since a ContentObserver has no benefit from being torn down and
        // rebuilt every time the launcher regains foreground — it's cheap to leave registered
        // for the activity's lifetime and unregister once in onDestroy.
        if (hasAnyPhotoPermission()) {
            photoObserver.register()
        }
        // Stage 29: same "register immediately if already granted" pattern as photoObserver
        // just above — READ_SMS is one of the permissions frontLoadedPermissionsLauncher below
        // requests, so a fresh install won't have it yet; the callback registers it once granted.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED) {
            smsObserver.register()
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
            callLogObserver.register()
        }
        // Phase 5: same "register immediately if already granted" pattern — see the
        // frontLoadedPermissionsLauncher callback above for why either a photo or video grant is
        // sufficient to register this observer.
        val hasAnyMediaPermission = (photoPermissionsToRequest() + videoPermissionsToRequest()).any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        if (hasAnyMediaPermission) {
            mediaWatcher.register()
        }
        // Stage 28 fix (2026-07-23): the front-loaded permission request and the QR-flow's own
        // camera permission request must NEVER be in flight at the same time — the Activity
        // Result API throws if launch() is called on a second contract while another is still
        // pending, which is exactly what crashed the launcher right after the previous fix
        // (confirmed live: permission dialog -> crash -> back in -> another permission prompt
        // that the QR scanner then stomped on). So: if permissions are missing, request them
        // first and defer the auto-provisioning trigger to the callback below; only run it
        // immediately here if nothing needed to be requested at all.
        val missingFrontLoadedPermissions = permissionsToFrontLoad().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missingFrontLoadedPermissions.isNotEmpty()) {
            showPermissionRationaleThenRequest(missingFrontLoadedPermissions.toTypedArray())
        } else {
            maybeAutoStartProvisioningFlow()
        }

        if (intent.getBooleanExtra(EXTRA_TRIGGER_BACKGROUND_PICKER, false)) {
            launchSetWallpaperFlow()
        }

        maybeTriggerUserSelectionFromIntent()

        wireGridButtons()
        wireMessageNotificationListenerSync()
        wireScreenMessagesCaptureSync()
        requestBatteryOptimizationExemptionIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        // Handles the case where MainActivity was already running (e.g. still on top of the
        // task) when AppTrayActivity's "Set Up Device" button or SettingsActivity's "Change
        // Background" button fired — Android reuses this instance via onNewIntent() rather than
        // a fresh onCreate() in that case (see the FLAG_ACTIVITY_SINGLE_TOP/CLEAR_TOP flags both
        // callers launch with).
        if (!ProvisioningStore.isProvisioned(this) &&
            intent.getBooleanExtra(AppTrayActivity.EXTRA_TRIGGER_SETUP, false)
        ) {
            startProvisioningFlow()
        }

        if (intent.getBooleanExtra(EXTRA_TRIGGER_BACKGROUND_PICKER, false)) {
            launchSetWallpaperFlow()
        }

        maybeTriggerUserSelectionFromIntent()
    }

    /**
     * Handles [EXTRA_TRIGGER_USER_SELECTION], set by [SettingsActivity]'s "Select User Profile"
     * button — see that extra's own KDoc for why this needed to exist. Only runs if the device is
     * actually provisioned (there's a stored [ProvisioningPayload.configUrl] to fetch users.cfg
     * from); silently does nothing otherwise, matching this app's usual fail-soft handling of a
     * hand-off intent arriving in a state it doesn't apply to.
     */
    private fun maybeTriggerUserSelectionFromIntent() {
        if (!intent.getBooleanExtra(EXTRA_TRIGGER_USER_SELECTION, false)) return
        val payload = ProvisioningStore.load(this) ?: return
        promptForUserSelection(payload)
    }

    /**
     * Stage 11 hardening: prompts the system's "ignore battery optimizations" dialog if this
     * app isn't already exempt, so Doze/App Standby doesn't suspend the background calendar
     * queries and photo-sync work this launcher does while not in the foreground. Requesting
     * this shows a system dialog the user must accept — it cannot be silently auto-granted — so
     * this is only asked once per app install (a real "no" is respected, not re-prompted every
     * launch) via a local flag.
     */
    private fun requestBatteryOptimizationExemptionIfNeeded() {
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) return
        if (BatteryOptimizationPromptStore.hasPrompted(this)) return

        BatteryOptimizationPromptStore.markPrompted(this)
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: android.content.ActivityNotFoundException) {
            // A stripped/custom ROM might not ship this settings screen — this is a nice-to-have
            // reliability improvement, not a required feature, so it must not crash the HOME
            // launcher if it's unavailable (same "never crash" discipline used throughout).
            android.util.Log.w("MainActivity", "Battery optimization settings screen not available", e)
        }
    }

    /** Fills the bottom-of-screen version label from the installed package. Never throws: if the
     *  package lookup fails, the label just reads "unknown" instead of crashing the HOME launcher. */
    private fun showVersionLabel() {
        val label = findViewById<android.widget.TextView>(R.id.version_label)
        try {
            val info = packageManager.getPackageInfo(packageName, 0)
            val build = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info).toInt()
            label.text = getString(R.string.version_label, info.versionName ?: "unknown", build)
        } catch (e: Exception) {
            label.text = getString(R.string.version_label, "unknown", 0)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        photoObserver.unregister()
        smsObserver.unregister()
        callLogObserver.unregister()
        mediaWatcher.unregister()
        syncExecutor.shutdown()
        // Prevent WindowLeaked: a dialog tied to this Activity instance must not outlive it
        // (e.g. destroyed and recreated on rotation while the token-expired overlay is showing).
        choresDueTicker?.cancel()
        tokenExpiredDialog?.dismiss()
        // Fixed 2026-10-16, same WindowLeaked reasoning as tokenExpiredDialog above, for the 4
        // protection-permission rationale dialogs promptForMissingProtectionPermissionsIfNeeded()
        // can leave showing across an Activity recreation.
        dismissAllProtectionPermissionRationaleDialogs()
    }

    /**
     * Fire-and-forget background refresh of every parent-config sync (calendar, whitelist/
     * bundle, installed-apps report) — extracted 2026-07-26 from [onResume] so it can ALSO be
     * called from [periodicSyncRunnable] while the launcher just sits resumed on the home screen
     * (see that field's KDoc for the real bug this closes). Each call is independently
     * rate-limited internally, so calling this repeatedly is always safe/cheap — most calls will
     * simply no-op until their own cooldown has elapsed.
     */
    private fun runAllSyncs() {
        try {
            syncExecutor.execute { LockdownCalendarSync.syncIfStale(this) }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.w("MainActivity", "Dropped lockdown calendar sync: executor already shut down", e)
        }

        // Stage 35 (2026-07-23): backward-compatible branch. A device that has a per-user bundle
        // source — either a direct userConfigBundleUrl baked into the QR itself, or a profile
        // picked on-device via showUserSelectionDialog (see UserConfigBundleSync.resolveBundleUrl
        // for the precedence between the two) — gets its whitelist AND calendar from one combined
        // bundle fetch (UserConfigBundleSync), which supersedes the older separate
        // RemoteWhitelistSync/fixed calendar_ics_url mechanism for that device. A device
        // provisioned before this feature existed (older QR, no bundle URL, never completed the
        // on-device picker) has neither source — it keeps working exactly as before, via
        // RemoteWhitelistSync's own whitelistUrl-based fetch (a no-op if that field was never set
        // either, same as always). The two are mutually exclusive per device specifically so they
        // can't race and stomp on each other's WhitelistStore.save() calls.
        try {
            val provisioningPayload = ProvisioningStore.load(this)
            val hasBundleSource = provisioningPayload?.userConfigBundleUrl != null ||
                ProvisioningStore.getSelectedProfileName(this) != null
            android.util.Log.i(
                "MainActivity",
                // URLs are logged as present/absent only: the calendar feed URL is a private
                // secret address and must never be written to the device log.
                "DIAG runAllSyncs: provisioned=${provisioningPayload != null} " +
                    "bundleUrl=${provisioningPayload?.userConfigBundleUrl != null} " +
                    "selectedProfile=${ProvisioningStore.getSelectedProfileName(this)} " +
                    "whitelistUrl=${provisioningPayload?.whitelistUrl != null} " +
                    "calendarIcsUrl=${provisioningPayload?.calendarIcsUrl != null} " +
                    "hasBundleSource=$hasBundleSource"
            )
            if (hasBundleSource) {
                syncExecutor.execute { UserConfigBundleSync.syncIfStale(this) }
            } else {
                syncExecutor.execute { RemoteWhitelistSync.syncIfStale(this) }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.w("MainActivity", "Dropped whitelist/bundle sync: executor already shut down", e)
        }

        // Chore lock (2026-11-21): polls the chore backend for past-due chores; rate-limited
        // internally, a no-op until a server URL is configured.
        try {
            syncExecutor.execute { ChoreLockStore.syncIfStale(this) }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.w("MainActivity", "Dropped chore-lock sync: executor already shut down", e)
        }

        // Stage 24: reports this device's installed-app list up to the Gist so the desktop
        // Whitelist Editor can show a real picker instead of guessed package names. Rate-limited
        // to once/hour internally (see InstalledAppsSync's KDoc) — this list rarely changes.
        try {
            syncExecutor.execute { InstalledAppsSync.syncIfStale(this) }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.w("MainActivity", "Dropped installed-apps sync: executor already shut down", e)
        }

        // Added 2026-08-01: uploads DeviceLogBuffer's pending error snapshot "on reconnect" —
        // this tick already only succeeds when connectivity exists, so gating on
        // hasPendingUpload() here naturally retries until a successful PATCH, with no dedicated
        // network-listener needed. Only clears the pending flag/resets the buffer after a
        // CONFIRMED successful upload (patchDeviceLog() returning true), never speculatively.
        if (DeviceLogBuffer.hasPendingUpload(this)) {
            try {
                syncExecutor.execute {
                    if (GistSyncClient.patchDeviceLog(this, DeviceLogBuffer.toUploadPayload(this))) {
                        DeviceLogBuffer.clearPendingUploadAndReset(this)
                    }
                }
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                android.util.Log.w("MainActivity", "Dropped device-log upload: executor already shut down", e)
            }
        }
    }

    /**
     * Re-renders every piece of UI that depends on synced config (contextual grid slots, Tasks/
     * Navigation/Chores icons) from whatever is CURRENTLY cached — no network I/O itself. Split
     * out from [onResume] alongside [runAllSyncs] so [periodicSyncRunnable] can pick up a sync
     * that completed since the last tick even though the launcher never left the home screen.
     * Since the sync calls above are async (dispatched to [syncExecutor]), a fetch that completes
     * mid-tick is reflected starting the NEXT tick, not this one — acceptable, same "one cycle of
     * extra staleness" tradeoff [runAllSyncs] already documented for onResume().
     */
    private fun refreshUiFromCache() {
        updateGroundedBanner()
        updateContextualUi()
        refreshCoreSystemButtons()
        refreshWhitelistButtonIcons()
        // Added 2026-07-27: re-evaluate the ringer mode/interruption filter on the same cadence
        // as everything else UI-related. RingerModeController.apply() already wraps its own body
        // in try/catch (see its KDoc) so a ringer-mode side effect can never crash the rest of
        // this method or onResume()/periodicSyncRunnable's other work.
        RingerModeController.apply(this)
    }

    /**
     * Shows the orange "GROUNDED" strip while the Grounded rule is the winning one. Never throws.
     * Padding top follows the real status-bar inset so the strip sits below the status bar.
     */
    private fun updateGroundedBanner() {
        try {
            val banner = findViewById<android.widget.TextView>(R.id.text_grounded_banner)
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(banner) { v, insets ->
                val top = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars()).top
                v.setPadding(v.paddingLeft, top + (6 * resources.displayMetrics.density).toInt(), v.paddingRight, v.paddingBottom)
                insets
            }
            // Chore lock outranks Grounded: "CHORES DUE" whenever the chore server says locked.
            val choreLocked = ChoreLockStore.isLocked(this)
            val grounded = AllowedAppsResolver.activeRuleKeyword(this)?.equals("grounded", ignoreCase = true) == true
            if (choreLocked) startChoresDueTicker(banner) else stopChoresDueTicker(banner, getString(R.string.banner_grounded))
            val showBanner = choreLocked || grounded
            banner.visibility = if (showBanner) android.view.View.VISIBLE else android.view.View.GONE
            if (showBanner) androidx.core.view.ViewCompat.requestApplyInsets(banner)
        } catch (e: Throwable) {
            android.util.Log.w("MainActivity", "Could not update Grounded banner", e)
        }
    }

    private var choresDueTicker: android.animation.ValueAnimator? = null

    /**
     * "CHORES DUE" scrolls across the banner from left to right, forever (2026-11-21). The text is a
     * repeated unit; the view's scrollX runs from one unit-width down to 0, which shifts the
     * content rightwards by exactly one unit, so the loop is seamless. No-op if already running.
     */
    private fun startChoresDueTicker(banner: android.widget.TextView) {
        if (choresDueTicker?.isRunning == true) return
        val unit = getString(R.string.banner_chores_due) + "     •     "
        banner.text = unit.repeat(40)
        banner.isSingleLine = true
        banner.ellipsize = null
        banner.setHorizontallyScrolling(true)
        banner.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        val period = banner.paint.measureText(unit).toInt().coerceAtLeast(1)
        val pxPerSecond = 90 * resources.displayMetrics.density
        choresDueTicker = android.animation.ValueAnimator.ofInt(period, 0).apply {
            duration = (period / pxPerSecond * 1000).toLong().coerceAtLeast(1000L)
            interpolator = android.view.animation.LinearInterpolator()
            repeatCount = android.animation.ValueAnimator.INFINITE
            addUpdateListener { banner.scrollTo(it.animatedValue as Int, 0) }
            start()
        }
    }

    /** Stops the ticker (if running) and restores the plain centred banner text. */
    private fun stopChoresDueTicker(banner: android.widget.TextView, text: String) {
        choresDueTicker?.cancel()
        choresDueTicker = null
        banner.scrollTo(0, 0)
        banner.text = text
        banner.gravity = android.view.Gravity.CENTER
    }

    override fun onResume() {
        super.onResume()

        // See redirectingToFailsafe's KDoc: onResume() still fires on this instance even after
        // onCreate() called finish() to redirect to FailsafeActivity, and setContentView() was
        // never called on that path, so nothing below is safe to run.
        if (redirectingToFailsafe) return

        // Weekly rules-reading lock: show the reading popup while it is active. Wrapped so a
        // problem here can never stop the rest of onResume() or crash the HOME launcher.
        try {
            if (RulesReadingStore.isLockActive(this) && !RulesReadingSnooze.isSnoozed()) {
                startActivity(
                    Intent(this, RulesReadingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
            }
        } catch (e: Throwable) {
            android.util.Log.w("MainActivity", "Could not start rules reading", e)
        }

        runAllSyncs()
        refreshUiFromCache()
        checkTokenStatus()
        checkSyncHealthEscalation()
        promptForMissingProtectionPermissionsIfNeeded()

        // Stage 8: (re)start the 60-second stability timer every time this activity resumes.
        // Cancel any previous pending reset first so repeated onResume calls (e.g. returning
        // from a launched app) don't stack multiple timers — only the latest 60s-of-stability
        // window counts.
        crashResetHandler.removeCallbacks(crashResetRunnable)
        crashResetHandler.postDelayed(crashResetRunnable, CRASH_RESET_STABLE_MS)

        // Fixed 2026-07-26: starts the periodic re-sync loop (see periodicSyncRunnable's KDoc) —
        // cancel any previous pending tick first, same "repeated onResume must not stack timers"
        // reasoning as the crash-reset timer just above.
        periodicSyncHandler.removeCallbacks(periodicSyncRunnable)
        periodicSyncHandler.postDelayed(periodicSyncRunnable, millisToNextMinute())
    }

    /**
     * Stage 32, explicit user direction ("it should ask every time they don't exist"): unlike
     * ordinary runtime permissions, Device Admin/Accessibility/Notification Access never
     * auto-prompt on their own — a parent could easily miss that they still need to turn one on,
     * with nothing telling them so. This checks all 3 live states (see [ProtectionPermissions.kt]
     * for why each needs its own real check, not a simple permission query) every `onResume()`,
     * and shows the rationale dialog for the first one still missing — deliberately only ONE at
     * a time (not all 3 stacked at once), in a fixed priority order, so this repeats on
     * subsequent resumes until each is granted in turn rather than overwhelming the parent with
     * simultaneous dialogs. No PIN gate here (unlike the equivalent Settings-screen buttons) —
     * this is an auto-nag *encouraging* more protection, not a destructive action a child should
     * be blocked from accidentally triggering; the worst case is a dialog appears that the parent
     * (or child) taps Cancel on, which is harmless and not sensitive to reveal.
     */
    private fun promptForMissingProtectionPermissionsIfNeeded() {
        when {
            !isDeviceAdminActive(this) -> showDeviceAdminRationaleThenRequest(this)
            !isAccessibilityServiceEnabled(this) -> showAccessibilityRationaleThenRequest(this)
            !isNotificationAccessEnabled(this) -> showNotificationAccessRationaleThenRequest(this)
            // else: all 3 already granted, nothing to prompt.
        }
    }

    override fun onPause() {
        super.onPause()

        // Stability is measured as 60 continuous seconds without a crash while this is the
        // active launcher — pausing (e.g. the child opened a whitelisted app) doesn't itself
        // indicate instability, but it does mean this particular timer's window is no longer
        // meaningfully "the launcher running"; onResume restarts a fresh one when we come back.
        crashResetHandler.removeCallbacks(crashResetRunnable)

        // Fixed 2026-07-26: stop the periodic re-sync loop while backgrounded — no benefit to
        // polling for config changes while a whitelisted app has the foreground instead of the
        // home screen; onResume() restarts it when we come back.
        periodicSyncHandler.removeCallbacks(periodicSyncRunnable)
    }


    /**
     * Kicks off first-launch onboarding: requests camera permission if needed, then launches
     * the QR scanner. Safe to call again to retry after a failed/garbage scan.
     */
    private fun startProvisioningFlow() {
        val hasCameraPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (hasCameraPermission) {
            qrScanLauncher.launch()
        } else {
            Toast.makeText(
                this,
                "Camera permission is needed to scan the parent setup QR code.",
                Toast.LENGTH_LONG
            ).show()
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    /**
     * Handles the raw string returned by [QrScanLauncher]. Parses it as a provisioning
     * payload; on success, persists it via [ProvisioningStore]. On cancellation or a
     * malformed/non-provisioning QR code, prompts the user to try again rather than
     * silently leaving the device unprovisioned.
     */
    private fun onQrScanned(rawScannedText: String?) {
        if (rawScannedText == null) {
            Toast.makeText(this, "Scan cancelled. This device must be provisioned to continue.", Toast.LENGTH_LONG).show()
            return
        }

        val payload = parseProvisioningPayload(rawScannedText)
        if (payload == null) {
            Toast.makeText(this, "That QR code isn't a valid provisioning code. Please try again.", Toast.LENGTH_LONG).show()
            startProvisioningFlow()
            return
        }

        ProvisioningStore.save(this, payload)
        // Real bug, found 2026-08-01: TokenStatusStore's "expired" flag was previously only
        // ever cleared inside showTokenExpiredOverlay()'s own button handler -- a rescan
        // through ANY other entry point (Settings -> Set Up Device, App Tray) saved a brand
        // new, valid token here but left the stale "expired" flag in place, so the very next
        // checkTokenStatus() call re-showed the blocking overlay even though the fresh scan
        // was perfectly good. Clearing it here, unconditionally on every successful scan
        // regardless of entry point, is the actual fix.
        TokenStatusStore.clear(this)
        // A fresh token/repo relationship hasn't proven itself yet -- see SyncHealthStore's
        // hasEverSyncedSuccessfully KDoc for why this deliberately resets that gate too, not
        // just the failure-window timestamp.
        SyncHealthStore.clearAll(this)
        Toast.makeText(this, "Device provisioned successfully.", Toast.LENGTH_SHORT).show()

        promptBothPinsThenContinueOnboarding(payload)
    }

    /**
     * Added 2026-10-16, explicit user direction: "onboarding should have the parent set the
     * child's pin and the parent pin while requesting the permissions" — closes the long-
     * standing "no real PIN provisioning, set on first use" gap both [PinStore] and
     * [ChildPinStore] have flagged in their own KDoc since this app's crash-failsafe PIN was
     * first built. Rather than leaving each PIN to lazy-bootstrap whenever a parent happens to
     * first reach a gate that needs it, this prompts for both — Parent PIN, then Child PIN —
     * right here, immediately after a successful provisioning scan, before continuing into
     * whatever [onQrScanned] was already going to do next (the profile-selection fallback).
     *
     * Skips a PIN that's already set (e.g. a rescan on an already-provisioned device, or a
     * second device sharing the same parent's setup habits) rather than re-prompting — this is
     * additive onboarding polish, not a forced reset. Does not block onboarding if the parent
     * cancels/fails a PIN prompt here either — continues onward either way, since the existing
     * lazy-bootstrap path on first real use is still there as a fallback and this must not trap
     * a parent in a dialog loop during initial device setup.
     */
    private fun promptBothPinsThenContinueOnboarding(payload: ProvisioningPayload) {
        fun continueOnboarding() {
            // Stage 35 (2026-07-23): if the QR itself already carries userConfigBundleUrl, the
            // desktop app already knew which child profile this device was for at QR-generation
            // time (its own Provisioning-tab profile selector) — nothing to ask on-device. Only
            // fall back to the picker for QR codes generated without a profile pre-selected.
            if (payload.userConfigBundleUrl == null) {
                promptForUserSelection(payload)
            }
        }

        fun promptChildPinThenContinue() {
            if (ChildPinStore.hasPinSet(this)) {
                continueOnboarding()
                return
            }
            showPinGate(
                activity = this,
                titleSetRes = R.string.child_pin_dialog_title_set,
                messageSetRes = R.string.child_pin_dialog_message_set,
                titleVerifyRes = R.string.child_pin_dialog_title_verify,
                messageVerifyRes = R.string.child_pin_dialog_message_verify,
                onVerified = { continueOnboarding() },
                onCancelledOrFailed = { continueOnboarding() },
                store = ChildPinStore
            )
        }

        if (PinStore.hasPinSet(this)) {
            promptChildPinThenContinue()
            return
        }
        showPinGate(
            activity = this,
            titleSetRes = R.string.settings_pin_dialog_title_set,
            messageSetRes = R.string.settings_pin_dialog_message_set,
            titleVerifyRes = R.string.app_assignment_pin_dialog_title_verify,
            messageVerifyRes = R.string.app_assignment_pin_dialog_message_verify,
            onVerified = { promptChildPinThenContinue() },
            onCancelledOrFailed = { promptChildPinThenContinue() },
            store = PinStore
        )
    }

    /**
     * Stage 35 (2026-07-23) FALLBACK PATH — only reached when [ProvisioningPayload.userConfigBundleUrl]
     * is absent from the scanned QR (see [onQrScanned]). The QR payload never says WHICH user
     * this device is for in that case — it's the same payload for every device onboarded from
     * one parent repo (`config_url` points at `users.cfg`, a list of ALL the parent's child
     * profiles, not one specific one). So right after a successful scan, fetch that list and let
     * the parent pick — this is what lets [UserConfigBundleSync] derive the right
     * `<profile_name>.cfg` bundle URL itself (see [UserConfigBundleSync.resolveBundleUrl]).
     *
     * Fails soft, not hard: if the fetch fails (e.g. scanning before Wi-Fi/cellular is up), this
     * just Toasts and leaves the device provisioned but without a selected profile — it still
     * works via whatever [ProvisioningPayload.whitelistUrl]/local default whitelist it already
     * has (see [onResume]'s backward-compatible sync branching). The parent can retry by
     * rescanning the same QR code once connected; there's no separate retry entry point yet.
     */
    private fun promptForUserSelection(payload: ProvisioningPayload) {
        try {
            syncExecutor.execute {
                val names = UserConfigBundleSync.fetchAvailableUserNames(payload.configUrl, payload.githubToken)
                runOnUiThread {
                    if (names.isEmpty()) {
                        Toast.makeText(
                            this,
                            "Couldn't load the list of users from users.cfg. Rescan the QR code once connected to try again.",
                            Toast.LENGTH_LONG
                        ).show()
                        return@runOnUiThread
                    }
                    showUserSelectionDialog(names)
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.w("MainActivity", "Dropped user-list fetch: executor already shut down", e)
        }
    }

    /**
     * Simple non-cancelable pick-one-of-N list, matching this codebase's existing dialog
     * conventions (see [PinGate.kt][showPinGate]'s style). Not cancelable — this device needs a
     * profile picked to fetch its per-user bundle; a stray back-press shouldn't silently skip it
     * (the parent can still back out by force-closing/rescanning, same recovery path as any other
     * non-cancelable dialog in this app, e.g. [showTokenExpiredOverlay]).
     */
    private fun showUserSelectionDialog(names: List<String>) {
        AlertDialog.Builder(this)
            .setTitle("Which user is this device for?")
            .setCancelable(false)
            .setItems(names.toTypedArray()) { _, which ->
                val selected = names[which]
                ProvisioningStore.saveSelectedProfileName(this, selected)
                Toast.makeText(this, "Device set up for $selected.", Toast.LENGTH_SHORT).show()
                // Fetch+apply immediately rather than waiting for the next 15-minute-rate-limited
                // onResume cycle, so the whitelist/calendar actually reflect the pick right away.
                try {
                    syncExecutor.execute {
                        UserConfigBundleSync.syncNow(this)
                        // Ask the chore server about THIS child right away (multi-user: a switch
                        // from one child to another must not wait for the next poll).
                        ChoreLockStore.syncNow(this)
                    }
                } catch (e: java.util.concurrent.RejectedExecutionException) {
                    android.util.Log.w("MainActivity", "Dropped initial bundle sync: executor already shut down", e)
                }
            }
            .show()
    }

    // 2026-10-11: the Camera button opens the phone's own camera app (see CameraLauncher). The
    // camera app needs CAMERA permission, and Stage 28's check below still guards the button.
    /**
     * Stage 28: requests CAMERA permission if not already granted, then proceeds to capture on
     * grant. [permissionsToFrontLoad] already asks for this up front on first launch, but this
     * check is kept here too as a defensive fallback — e.g. a parent/child later revoking the
     * permission via system Settings — so this button can never again unconditionally call
     * the camera launch without CAMERA granted, which is exactly what crashed the launcher
     * before this fix.
     */
    private val cameraPermissionForCaptureLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                launchCameraCapture()
            } else {
                Toast.makeText(this, "Camera permission is required to take a photo.", Toast.LENGTH_LONG).show()
            }
        }

    private fun launchCameraCapture() {
        // 2026-10-11: opens the phone's own camera app (see CameraLauncher). No confirm screen.
        if (!CameraLauncher.openCameraApp(this)) {
            Toast.makeText(this, "No camera app found on this phone.", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Attaches a click listener to each grid button. Most buttons route through
     * [launchWhitelistedApp] — the default-deny engine's enforcement point — so no button
     * launches a hardcoded package directly. The one remaining exception is [R.id.btn_camera],
     * which launches the device's real default camera app (Stage 22, see
     * [SystemCamera.kt][createNewPhotoUri]'s KDoc) rather than going through the whitelist
     * package-lookup path. [R.id.btn_chores] used to be a second exception (opening the embedded
     * [ChorePwaActivity] WebView, Stage 7) — that WebView was removed entirely 2026-07-26 in
     * favor of the parent installing the Chore PWA as a real app via Chrome and assigning it to
     * this slot, so Chores now goes through the exact same path as Tasks/Navigation below, with
     * zero special-casing left.
     *
     * Stage 35: Tasks/Navigation/Chores (see [SLOT_FOR_BUTTON]) consult [SlotResolver] first — if
     * it resolves a package for the currently-active keyword (or that slot's Default), that
     * package is launched directly instead of the plain whitelist path. [SlotResolver] returning
     * null (no slot data configured, nothing synced yet, or a fully-locked keyword override with
     * no matching entry — see its KDoc) falls back to [launchWhitelistedApp]. Calendar never
     * consults [SlotResolver] at all, per the Stage 14 decision above.
     */
    private fun wireGridButtons() {
        for ((buttonId, displayName) in BUTTON_DISPLAY_NAMES) {
            findViewById<android.view.View>(buttonId).apply {
                setOnClickListener {
                    // Stage 35: Tasks/Navigation check SlotResolver first (a keyword-tagged or
                    // Default slot entry) before falling back to the plain whitelist lookup --
                    // see SlotResolver.kt's KDoc. Calendar has no entry in SLOT_FOR_BUTTON, so it
                    // always falls straight through to launchWhitelistedApp(), unchanged.
                    val slot = SLOT_FOR_BUTTON[buttonId]
                    val resolvedPackage = slot?.let { SlotResolver.resolveSlotPackage(this@MainActivity, it) }
                        ?: slot?.takeIf { !SlotResolver.isSlotFullyBlocked(this@MainActivity, it) }
                            ?.let { SLOT_BUILTIN_DEFAULT_PACKAGE[it] }
                    if (resolvedPackage != null) {
                        val launchIntent = packageManager.getLaunchIntentForPackage(resolvedPackage)
                        if (launchIntent != null) {
                            RecentAppsStore.record(this@MainActivity, resolvedPackage)
                            startActivity(launchIntent)
                        } else {
                            Toast.makeText(
                                this@MainActivity,
                                "$displayName is not installed on this device.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    } else {
                        launchWhitelistedApp(displayName)
                    }
                }
                // Stage 14 "assign what goes where": long-press opens a PIN-gated picker to
                // change which real installed app this button opens — see
                // AppAssignmentActivity's KDoc for why Calendar/Tasks/Maps specifically need
                // this (no "ask the OS for the default" API exists for them, unlike
                // Phone/Messages/Camera).
                setOnLongClickListener {
                    startActivity(
                        Intent(this@MainActivity, AppAssignmentActivity::class.java)
                            .putExtra(AppAssignmentActivity.EXTRA_SLOT_DISPLAY_NAME, displayName)
                    )
                    true
                }
            }
        }

        // Camera has no installed package of its own to pull a real icon from (it launches the
        // device's real camera app via an implicit intent, not a fixed package this app can grab
        // an icon for ahead of time — see currentDefaultCameraPackage()'s own reasoning), so it
        // keeps a static built-in system glyph instead of "no icon at all," just so the grid
        // doesn't look visually inconsistent once the icon-above-text style
        // (Widget.LockdownLauncher.GridButton) is applied everywhere. Chores now gets a REAL icon
        // like Tasks/Navigation via refreshWhitelistButtonIcons() (called from onResume()), since
        // it resolves to a real installed app now instead of an internal Activity.
        // Shared by the grid Camera button (phones) and the small round tablet one (see
        // applyTabletRecents), so the chore-lock and permission checks live in one place.
        val cameraClick = android.view.View.OnClickListener {
            if (ChoreLockStore.isLocked(this)) {
                Toast.makeText(this, R.string.chore_locked_camera, Toast.LENGTH_LONG).show()
                return@OnClickListener
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                launchCameraCapture()
            } else {
                Toast.makeText(this, "Camera permission is needed to take a photo.", Toast.LENGTH_LONG).show()
                cameraPermissionForCaptureLauncher.launch(Manifest.permission.CAMERA)
            }
        }
        findViewById<MaterialButton>(R.id.btn_camera).setOnClickListener(cameraClick)
        findViewById<android.view.View>(R.id.btn_camera_tablet).setOnClickListener(cameraClick)

        refreshCoreSystemButtons()
        refreshWhitelistButtonIcons()
        applyStaticIconStyle()
    }

    /** 2026-10-11: colors the two static glyphs (Camera button, Settings icon) white or black per
     *  [IconStyleStore]. Real app icons are never touched. Re-run on every onResume(), so a change
     *  made in Settings shows up as soon as the launcher is back in front. */
    private fun applyStaticIconStyle() {
        findViewById<MaterialButton>(R.id.btn_camera).icon =
            IconStyleStore.tintedGlyph(this, android.R.drawable.ic_menu_camera)
        findViewById<android.widget.ImageButton>(R.id.btn_settings)
            .setColorFilter(IconStyleStore.glyphColor(this))
    }

    /**
     * Re-resolves and re-wires the 2 dynamically-resolved buttons (Phone/Messages —
     * see [wireCoreSystemButton]). Called once from [wireGridButtons] ([onCreate]) and again
     * every [onResume], since the device's default app for a role can change while this
     * launcher is backgrounded (e.g. the user changes their default SMS app in Settings).
     *
     * Calendar is deliberately NOT included here (reverted 2026-07-22) — unlike Phone/SMS, the
     * family's real shared scheduling calendar is a specific app the parent chooses via the
     * desktop app, not whatever Android's on-device "default app" resolution happens to land on.
     * Real device testing found 5 competing calendar apps with no forced default at all, which
     * would make auto-detection meaningless here even before the parent-control requirement.
     * Calendar goes through the ordinary whitelist path ([BUTTON_DISPLAY_NAMES]/
     * [launchWhitelistedApp]) like Tasks/Maps instead.
     */
    private fun refreshCoreSystemButtons() {
        wireCoreSystemButton(
            R.id.btn_phone,
            resolvePackage = { DefaultAppResolver.getDefaultDialerPackage(this) },
            fallbackIntent = { Intent(Intent.ACTION_DIAL) }
        )
        wireCoreSystemButton(
            R.id.btn_texts,
            resolvePackage = { DefaultAppResolver.getDefaultSmsPackage(this) },
            fallbackIntent = { Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING) }
        )
        applyRulesReadingLockToButtons()
        applyGroundedCallButtons()
        applyTabletRecents()
    }

    /**
     * Tablet only: the big grid Camera button was covered by the round "all apps" button, so it is
     * hidden and a small round camera button sits on the same bottom row as the all-apps button
     * (which stays centered), horizontally midway between it and the settings icon. Positioned
     * after layout so the real button positions are known. Never throws.
     */
    private fun placeTabletCameraButton() {
        try {
            val gridCamera = findViewById<android.view.View>(R.id.btn_camera)
            val camera = findViewById<android.widget.ImageButton>(R.id.btn_camera_tablet)
            val apps = findViewById<android.view.View>(R.id.btn_apps)
            val settings = findViewById<android.view.View>(R.id.btn_settings)
            gridCamera.visibility = android.view.View.GONE
            camera.setImageDrawable(IconStyleStore.tintedGlyph(this, android.R.drawable.ic_menu_camera))
            camera.visibility = android.view.View.VISIBLE
            val root = camera.parent as android.view.View
            androidx.core.view.OneShotPreDrawListener.add(root) {
                val appsCenter = (apps.left + apps.right) / 2f
                val settingsCenter = (settings.left + settings.right) / 2f
                camera.x = (appsCenter + settingsCenter) / 2f - camera.width / 2f
            }
            root.requestLayout()
        } catch (e: Throwable) {
            android.util.Log.w("MainActivity", "Could not place tablet camera button", e)
        }
    }

    /**
     * Tablets (2026-11-21) have no Phone or Texts: hides both buttons and shows a row of the last
     * 4 apps opened through this launcher ([RecentAppsStore]) that are allowed right now, oldest
     * rotating out as new ones are opened. Runs last in [refreshCoreSystemButtons] so it wins over
     * the visibility the Phone/Texts wiring above just set. No-op on phones. Never throws.
     */
    private fun applyTabletRecents() {
        try {
            val row = findViewById<android.view.View>(R.id.recents_row)
            if (!isTabletDevice(this)) {
                row.visibility = android.view.View.GONE
                findViewById<android.view.View>(R.id.btn_camera_tablet).visibility = android.view.View.GONE
                return
            }
            findViewById<android.view.View>(R.id.btn_phone).visibility = android.view.View.GONE
            findViewById<android.view.View>(R.id.btn_texts).visibility = android.view.View.GONE
            placeTabletCameraButton()

            val packages = RecentAppsStore.recent(this, AllowedAppsResolver.currentlyAllowedPackageNames(this))
            val slotIds = listOf(R.id.btn_recent_1, R.id.btn_recent_2, R.id.btn_recent_3, R.id.btn_recent_4)
            slotIds.forEachIndexed { index, id ->
                val button = findViewById<MaterialButton>(id)
                val pkg = packages.getOrNull(index)
                if (pkg == null) {
                    button.visibility = android.view.View.INVISIBLE
                    button.setOnClickListener(null)
                    return@forEachIndexed
                }
                button.visibility = android.view.View.VISIBLE
                button.text = try {
                    packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
                } catch (e: Exception) {
                    pkg
                }
                button.icon = DefaultAppResolver.getRealAppIcon(this, pkg)
                button.setOnClickListener {
                    if (pkg !in AllowedAppsResolver.currentlyAllowedPackageNames(this)) {
                        Toast.makeText(this, R.string.core_app_blocked_now, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    val intent = packageManager.getLaunchIntentForPackage(pkg)
                    if (intent != null) {
                        RecentAppsStore.record(this, pkg)
                        startActivity(intent)
                    }
                }
            }
            row.visibility = if (packages.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        } catch (e: Throwable) {
            android.util.Log.w("MainActivity", "Could not apply tablet recents", e)
        }
    }

    /**
     * While the winning rule has "call parents" on (see [ruleCallsParents]; Grounded by default), the
     * Phone and Texts buttons become one-tap "Call <parent>" buttons for the parents configured in the rules-reading dialog (first entry on Phone, second
     * on Texts; labels come from that config, e.g. "Call Daddy"). Outside Grounded the normal
     * labels are restored (the click handlers and icons were already re-wired just before this
     * runs). No-op if there are no parent numbers configured. Calls are placed directly
     * (CALL_PHONE, front-loaded at first launch) and marked with [ParentCallGrace] so the
     * Accessibility service doesn't bounce the in-call screen. Never throws.
     * NOTE: unlike the rules-reading call-a-parent list, this has no 911 entry.
     */
    private fun applyGroundedCallButtons() {
        try {
            val phoneButton = findViewById<MaterialButton>(R.id.btn_phone)
            val textsButton = findViewById<MaterialButton>(R.id.btn_texts)
            val callParents = ruleCallsParents(AllowedAppsResolver.activeRule(this))
            val parents = RulesReadingStore.load(this)?.parentNumbers.orEmpty()

            if (!callParents || parents.isEmpty()) {
                phoneButton.setText(R.string.btn_phone_label)
                textsButton.setText(R.string.btn_texts_label)
                phoneButton.visibility = android.view.View.VISIBLE
                textsButton.visibility = android.view.View.VISIBLE
                return
            }

            fun wire(button: MaterialButton, parent: ParentNumber?) {
                if (parent == null) {
                    button.visibility = android.view.View.INVISIBLE
                    button.setOnClickListener(null)
                    return
                }
                button.visibility = android.view.View.VISIBLE
                button.text = getString(R.string.grounded_call_button, parent.label.ifBlank { parent.number })
                button.setIconResource(android.R.drawable.ic_menu_call)
                button.setOnClickListener {
                    try {
                        ParentCallGrace.markPlaced()
                        startActivity(
                            Intent(Intent.ACTION_CALL, android.net.Uri.parse("tel:" + android.net.Uri.encode(parent.number)))
                        )
                    } catch (e: Throwable) {
                        Toast.makeText(this, R.string.parent_call_failed, Toast.LENGTH_LONG).show()
                    }
                }
            }
            wire(phoneButton, parents.getOrNull(0))
            wire(textsButton, parents.getOrNull(1))
        } catch (e: Throwable) {
            android.util.Log.w("MainActivity", "Could not apply Grounded call buttons", e)
        }
    }

    /**
     * Weekly rules-reading lock (2026-10-24): while active, Texts only explains why it is locked
     * and Phone opens the call-a-parent list instead of the real dialer. Runs after the normal
     * wiring on every refresh, so once the lock lifts the next refresh restores the normal clicks.
     * Wrapped so a failure here can never break the grid.
     */
    private fun applyRulesReadingLockToButtons() {
        try {
            val choreLocked = ChoreLockStore.isLocked(this)
            if (!choreLocked && !RulesReadingStore.isLockActive(this)) return
            val numbers = RulesReadingStore.load(this)?.parentNumbers.orEmpty()
            findViewById<MaterialButton>(R.id.btn_texts).setOnClickListener {
                val msg = if (choreLocked) R.string.chore_locked_texts else R.string.rules_reading_locked_texts
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
            findViewById<MaterialButton>(R.id.btn_phone).setOnClickListener {
                showParentCallDialog(this, numbers)
            }
        } catch (e: Throwable) {
            android.util.Log.w("MainActivity", "Could not apply rules-reading lock to buttons", e)
        }
    }

    /**
     * Stage 13: wires a grid button to whatever Android currently considers the default app for
     * a given role (dialer/SMS — see [DefaultAppResolver]), rather than a whitelist
     * package match. Sets the button's icon to the real resolved app's actual icon (via
     * [DefaultAppResolver.getRealAppIcon]) so the grid shows the actual installed app, not a
     * generic placeholder — this is what "grab the default system app, then use that icon"
     * means in practice. Re-resolved every call (called from [wireGridButtons] at [onCreate]
     * and again from [refreshCoreSystemButtons] every [onResume]) since the device's default
     * app for a role can change later (e.g. the user changes their default SMS app in Settings).
     *
     * [fallbackIntent] handles the real, confirmed-common case (see [DefaultAppResolver]'s
     * calendar KDoc) where there's no single unambiguous default — rather than a dead-end
     * "not configured" message, the button still works: it fires the given implicit intent and
     * lets Android show its own disambiguation picker, exactly like [FailsafeActivity] already
     * does for its own Phone/Calendar buttons. No icon is shown in this case (no single app to
     * show an icon for), but the button remains fully functional.
     */
    private fun wireCoreSystemButton(buttonId: Int, resolvePackage: () -> String?, fallbackIntent: () -> Intent) {
        val button = findViewById<MaterialButton>(buttonId)
        val resolvedPackage = resolvePackage()

        if (resolvedPackage == null) {
            button.icon = null
            button.setOnClickListener {
                val intent = fallbackIntent()
                if (intent.resolveActivity(packageManager) != null) {
                    startActivity(intent)
                } else {
                    Toast.makeText(this, "No app available to handle this.", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }

        button.icon = DefaultAppResolver.getRealAppIcon(this, resolvedPackage)
        button.setOnClickListener {
            // 2026-11-02: Phone/Texts follow the active schedule rule like every other app
            // (LockdownAccessibilityService no longer exempts them), so don't open one the
            // service would immediately kick back out.
            if (resolvedPackage !in AllowedAppsResolver.currentlyAllowedPackageNames(this)) {
                Toast.makeText(this, R.string.core_app_blocked_now, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val launchIntent = packageManager.getLaunchIntentForPackage(resolvedPackage)
            if (launchIntent != null) {
                startActivity(launchIntent)
            } else {
                Toast.makeText(this, "This app is not installed on the device.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Looks up [displayName] in the current on-device [Whitelist] and launches it — the single
     * enforcement point for the whitelist/default-deny engine (Stage 4). Every path that fails
     * to reach a real launch is handled explicitly rather than crashing or silently doing
     * nothing, since a kiosk-mode HOME launcher with a dead button is a support nightmare:
     * - no whitelist entry for this slot -> "not configured" (whitelist doesn't cover this button yet)
     * - entry found but somehow not allowed -> "not allowed" (should be unreachable since the
     *   entry came from the whitelist itself, but this is the same defense-in-depth check that
     *   will matter once entries can come from other sources, e.g. a future After-Hours drawer)
     * - allowed but not actually installed on this device -> "not installed"
     *
     * Stage 35: for Tasks/Navigation/Chores, this is now only reached as the fallback path once
     * [SlotResolver] has already been consulted and returned null — see [wireGridButtons]'s
     * updated KDoc. Calendar always reaches this function directly, unaffected.
     */
    private fun launchWhitelistedApp(displayName: String) {
        val whitelist = WhitelistStore.load(this)
        val entry = whitelist.apps.firstOrNull { it.displayName == displayName }

        if (entry == null) {
            Toast.makeText(this, "$displayName is not configured for this device.", Toast.LENGTH_SHORT).show()
            return
        }

        // Fixed 2026-10-16, real user-reported bug: this used to call `isAllowed(whitelist,
        // packageName)` -- bare "is this package on the whitelist at ALL," with zero regard for
        // the current schedule. LockdownAccessibilityService's foreground-app watchdog checks
        // AllowedAppsResolver.currentlyAllowedPackageNames() -- the real, schedule-resolved set
        // -- so the two could disagree: this function would launch an app the watchdog
        // immediately bounced back a moment later, which looks exactly like a crash to the
        // child. Now checks the SAME set the watchdog enforces, so a denial happens cleanly
        // here instead of launch-then-bounce.
        if (entry.packageName !in AllowedAppsResolver.currentlyAllowedPackageNames(this)) {
            Toast.makeText(this, "$displayName is not allowed right now.", Toast.LENGTH_SHORT).show()
            return
        }

        val launchIntent = packageManager.getLaunchIntentForPackage(entry.packageName)
        if (launchIntent == null) {
            Toast.makeText(this, "$displayName is not installed on this device.", Toast.LENGTH_SHORT).show()
            return
        }

        RecentAppsStore.record(this, entry.packageName)
        startActivity(launchIntent)
    }

    /**
     * Stage 14: sets each [BUTTON_DISPLAY_NAMES] button's icon to its resolved whitelist
     * package's real installed icon (or clears it if unresolvable), the same "grab the real
     * app, then use that icon" treatment [wireCoreSystemButton] already gives Phone/Messages —
     * these buttons just resolve via the whitelist instead of an OS "default app" API. Called
     * from [wireGridButtons] ([onCreate]) and every [onResume], since the whitelist or the set
     * of installed apps can change while this launcher is backgrounded.
     *
     * Stage 35: for Tasks/Navigation/Chores (see [SLOT_FOR_BUTTON]), the icon reflects whatever
     * [SlotResolver] would actually launch right now (falling back to the plain whitelist lookup
     * below if [SlotResolver] returns null for that slot) — so the icon never disagrees with what
     * tapping the button actually opens. Calendar has no [SLOT_FOR_BUTTON] entry and is
     * unaffected, unchanged from Stage 14.
     *
     * 2026-07-26: the button's TEXT LABEL now follows the same resolution — explicit user
     * correction ("the preset name should move with the app... the scripture app does NOT share
     * chore, it uses the [whitelist entry's own] name"). Previously only the icon tracked
     * [SlotResolver]'s result; the label stayed hardcoded to the generic [BUTTON_DISPLAY_NAMES]
     * value (e.g. "Chores") forever, so a Church-keyword override resolving to a Scriptures app
     * showed the right icon under the wrong caption. Falls back to the generic
     * [BUTTON_DISPLAY_NAMES] label when nothing resolves for that slot (no keyword override
     * active and no Default assigned) — e.g. "Maps" keeps showing for Navigation until the parent
     * actually assigns a Default/override for that slot, matching the user's other explicit
     * point ("if an app isn't set the default ones show").
     */
    private fun refreshWhitelistButtonIcons() {
        val whitelist = WhitelistStore.load(this)
        for ((buttonId, displayName) in BUTTON_DISPLAY_NAMES) {
            val button = findViewById<MaterialButton>(buttonId)
            val slot = SLOT_FOR_BUTTON[buttonId]
            val resolvedEntry = slot?.let { SlotResolver.resolveSlotEntry(this, it) }
            val builtinDefaultPackage = slot
                ?.takeIf { !SlotResolver.isSlotFullyBlocked(this, it) }
                ?.let { SLOT_BUILTIN_DEFAULT_PACKAGE[it] }
            val resolvedPackage = resolvedEntry?.packageName
                ?: whitelist.apps.firstOrNull { it.displayName == displayName }?.packageName
                ?: builtinDefaultPackage
            button.icon = resolvedPackage?.let { DefaultAppResolver.getRealAppIcon(this, it) }
            button.text = resolvedEntry?.displayName ?: displayName
            // An app that isn't installed on this device (or has no app configured) is not shown.
            button.visibility = if (resolvedPackage != null && isAppInstalled(resolvedPackage)) {
                android.view.View.VISIBLE
            } else {
                android.view.View.GONE
            }
        }
    }

    /** True if [packageName] has a launchable activity on this device. Never throws. */
    private fun isAppInstalled(packageName: String): Boolean =
        try {
            packageManager.getLaunchIntentForPackage(packageName) != null
        } catch (e: Exception) {
            false
        }

    /**
     * Stage 6 context engine (calendar source replaced 2026-07-22, see [CalendarContext.kt]'s
     * KDoc): refreshes the two conditional grid slots (btn_context_extra, btn_youtube) based on
     * the current lockdown-calendar context and the local YouTube toggle. No runtime permission
     * needed anymore — [getActiveCalendarCategories] reads a locally-cached fetch of the parent's
     * shared ICS calendar, not the device's own `CalendarContract`, so there's nothing to
     * request/deny here.
     *
     * Slot assignment (see activity_main.xml's Row 4 comments for the same rationale):
     * - btn_context_extra: shows the whitelist's "church" category entry (e.g. Scriptures) if
     *   a Church/Seminary calendar event is currently active; otherwise, if "afterhours" is
     *   active, becomes a "More Apps" entry point into [AfterHoursDrawerActivity]; otherwise
     *   hidden. Church takes priority if both happen to be active simultaneously — there's
     *   only one slot for both, and Church is the more specific/intentional context of the two.
     * - btn_youtube: shown whenever [ContextSettingsStore.isYoutubeAllowed] is true (calendar-
     *   driven YouTube gating isn't implemented by the calendar engine yet — see CalendarContext.kt
     *   — so for now this slot only reflects the local toggle, not "or active calendar block"
     *   from the original spec language).
     */
    private fun updateContextualUi() {
        val activeCategories = getActiveCalendarCategories(this)
        val whitelist = WhitelistStore.load(this)

        updateContextExtraSlot(whitelist, activeCategories)
        updateYoutubeSlot()
    }

    private fun updateContextExtraSlot(whitelist: Whitelist, activeCategories: Set<String>) {
        val contextExtraButton = findViewById<MaterialButton>(R.id.btn_context_extra)

        val churchEntry = if ("church" in activeCategories) {
            whitelist.apps.firstOrNull { it.category == "church" }
        } else {
            null
        }

        if (churchEntry != null && isAppInstalled(churchEntry.packageName)) {
            contextExtraButton.text = churchEntry.displayName
            contextExtraButton.visibility = android.view.View.VISIBLE
            contextExtraButton.setOnClickListener { launchWhitelistedApp(churchEntry.displayName) }
            return
        }

        if ("afterhours" in activeCategories) {
            contextExtraButton.text = getString(R.string.btn_afterhours_more_label)
            contextExtraButton.visibility = android.view.View.VISIBLE
            contextExtraButton.setOnClickListener {
                startActivity(Intent(this, AfterHoursDrawerActivity::class.java))
            }
            return
        }

        contextExtraButton.visibility = android.view.View.GONE
        contextExtraButton.setOnClickListener(null)
    }

    private fun updateYoutubeSlot() {
        val youtubeButton = findViewById<MaterialButton>(R.id.btn_youtube)

        if (!ContextSettingsStore.isYoutubeAllowed(this)) {
            youtubeButton.visibility = android.view.View.GONE
            youtubeButton.setOnClickListener(null)
            return
        }

        val youtubePackage = WhitelistStore.load(this).apps.firstOrNull { it.displayName == "YouTube" }?.packageName
        if (youtubePackage == null || !isAppInstalled(youtubePackage)) {
            youtubeButton.visibility = android.view.View.GONE
            youtubeButton.setOnClickListener(null)
            return
        }
        youtubeButton.visibility = android.view.View.VISIBLE
        youtubeButton.setOnClickListener { launchWhitelistedApp("YouTube") }
    }

    /**
     * Stage 11 hardening, "Token expiration — two-layer approach" (see CLAUDE.md): checks
     * [TokenStatusStore] on every resume.
     * - If the token is confirmed expired ([TokenStatusStore.isExpired], set reactively by
     *   [GistSyncClient] on a hard 401), shows a blocking, non-cancelable "Token Expired: Scan
     *   New QR Code" overlay per the original spec — the parent must rescan to continue. This
     *   re-checks and re-shows every resume until cleared, unlike the one-time warning below,
     *   since this state genuinely blocks correct operation (background sync is failing).
     * - Otherwise, if [TokenStatusStore.isExpiringSoon] (the proactive header-based check), shows
     *   a single non-blocking heads-up so renewal can happen calmly, once per process.
     * Only relevant once provisioned — an unprovisioned device has no token to be expired.
     */
    private fun checkTokenStatus() {
        if (!ProvisioningStore.isProvisioned(this)) return

        if (TokenStatusStore.isExpired(this)) {
            showTokenExpiredOverlay()
        } else if (!hasShownExpiringSoonWarning && TokenStatusStore.isExpiringSoon(this)) {
            hasShownExpiringSoonWarning = true
            Toast.makeText(
                this,
                "Your GitHub token is expiring soon. Scan a new QR code when convenient.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // Mirrors hasShownExpiringSoonWarning's exact reasoning (one-time-per-process, not a repeated
    // interruption) for the 24h-72h sync-health warning toast — see checkSyncHealthEscalation().
    private var hasShownSyncHealthWarning = false

    /**
     * Added 2026-08-01 — see `docs/superpowers/specs/2026-08-01-token-health-and-device-logs-design.md`.
     * Replaces the old "a single 401 anywhere means the token is permanently dead" reaction
     * (still used in [checkTokenStatus] above, but now only for a device that has NEVER proven a
     * successful sync — see [SyncHealthStore.hasEverSyncedSuccessfully]'s KDoc) with a gradual,
     * connectivity-aware ladder for a device that HAS previously worked: assume outage first.
     *
     * Reads [SyncHealthStore.firstDualFailureAtMillis] (set only when BOTH the Gist and calendar
     * channels are failing while the device has real, validated internet — see
     * [SyncHealthStore]'s own KDoc) and branches on [syncHealthTierForElapsedMillis]:
     * - [SyncHealthTier.NONE]: no-op, zero visible change.
     * - [SyncHealthTier.WARNING]: one non-blocking toast, shown once per process.
     * - [SyncHealthTier.RESTRICTED]: checks [DeviceLogBuffer.hasTamperEntrySince] for any
     *   tamper-detection entry logged since the outage began. If tampering WAS found, this is no
     *   longer "just an outage" — force the same full reset [showTokenExpiredOverlay]'s button
     *   already does (wipe provisioning, require a fresh QR scan). If NOT, set
     *   [SyncHealthStore.isHardRestricted] (consumed by [AllowedAppsResolver]) — no explicit
     *   unlock step is needed, since a real sync success clears [SyncHealthStore]'s whole state
     *   automatically, lifting the restriction with zero parent action.
     *
     * Called on the same cadence as [checkTokenStatus] — [onResume] and [periodicSyncRunnable] —
     * so it keeps re-evaluating during a long resumed idle period, not just on activity resume.
     */
    private fun checkSyncHealthEscalation() {
        if (!ProvisioningStore.isProvisioned(this)) return
        val firstFailureAt = SyncHealthStore.firstDualFailureAtMillis(this) ?: return

        val elapsedMillis = System.currentTimeMillis() - firstFailureAt
        when (syncHealthTierForElapsedMillis(elapsedMillis)) {
            SyncHealthTier.NONE -> {
                // Silent, per design — nothing to do.
            }
            SyncHealthTier.WARNING -> {
                if (!hasShownSyncHealthWarning) {
                    hasShownSyncHealthWarning = true
                    Toast.makeText(
                        this,
                        "Unable to sync with the permissions server — retrying.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            SyncHealthTier.RESTRICTED -> {
                SyncHealthStore.setHardRestricted(this, true)
                if (DeviceLogBuffer.hasTamperEntrySince(this, firstFailureAt)) {
                    // Tampering evidenced during the outage window -- this is no longer "just an
                    // outage." Force the same full reset showTokenExpiredOverlay()'s button
                    // already does (clearAll() below immediately supersedes the restriction just
                    // set above, since a fresh QR scan needs to prove itself from scratch too --
                    // see SyncHealthStore.hasEverSyncedSuccessfully's KDoc).
                    ProvisioningStore.clear(this)
                    TokenStatusStore.clear(this)
                    SyncHealthStore.clearAll(this)
                    startProvisioningFlow()
                }
            }
        }
    }

    // Tracked so repeated onResume calls while expired (e.g. the user backgrounds and resumes
    // via recents without acting on the dialog) don't stack a new non-cancelable dialog on top
    // of the existing one every time, and so it's cleanly dismissed rather than orphaned
    // (WindowLeaked) if the Activity is destroyed/recreated (e.g. rotation) while it's showing.
    private var tokenExpiredDialog: AlertDialog? = null

    private fun showTokenExpiredOverlay() {
        if (tokenExpiredDialog?.isShowing == true) return

        tokenExpiredDialog = AlertDialog.Builder(this)
            .setTitle("Token Expired")
            .setMessage("The device's GitHub token has expired. Scan a new QR code from the parent desktop app to continue.")
            .setCancelable(false)
            .setPositiveButton("Scan New QR Code") { _, _ ->
                ProvisioningStore.clear(this)
                TokenStatusStore.clear(this)
                SyncHealthStore.clearAll(this)
                startProvisioningFlow()
            }
            .show()
    }

    companion object {
        /** Intent extra: tells this activity to call [launchSetWallpaperFlow] on this
         *  create/new-intent — set by [SettingsActivity]'s "Change Background" button, since
         *  the wallpaper flow is triggered from here (this Activity also owns the long-press
         *  gesture that triggers the same flow, so both entry points share one implementation). */
        const val EXTRA_TRIGGER_BACKGROUND_PICKER = "trigger_background_picker"

        /** Intent extra: tells this activity to (re)run [promptForUserSelection] on this
         *  create/new-intent — set by [SettingsActivity]'s "Select User Profile" button, added
         *  2026-07-26. Needed because once a device is provisioned, nothing else ever re-triggers
         *  the profile picker: since Stage 36 the QR itself no longer carries `userConfigBundleUrl`
         *  (or `whitelist_url`/`calendar_ics_url`), so a device that never had a profile picked —
         *  or whose parent wants to switch which child profile it's assigned to — had no path
         *  back to that picker short of wiping provisioning entirely and rescanning from scratch.
         *  This lets the parent re-pick a profile (and immediately re-sync) without losing the
         *  device's stored github_token/gist_id/repo_url. */
        const val EXTRA_TRIGGER_USER_SELECTION = "trigger_user_selection"
    }
}
