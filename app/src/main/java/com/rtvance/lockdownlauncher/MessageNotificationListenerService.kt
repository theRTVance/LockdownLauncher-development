package com.rtvance.lockdownlauncher

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stage 31 (2026-07-23): captures text message content by reading the notifications the
 * device's default messaging app posts — the same technique Tasker/AutoNotification-style apps
 * use — instead of only the legacy SMS/MMS content providers ([SmsObserver]).
 *
 * ## Why this exists alongside SmsObserver, not instead of it
 * Confirmed on real hardware 2026-07-23 (a direct `content query --uri content://sms` returned
 * zero rows immediately after receiving a real RCS message): modern carrier/Google Messages RCS
 * conversations are NOT written to `content://sms`/`content://mms` at all — they live entirely
 * inside Google Messages' own private database. [SmsObserver]'s `READ_SMS`-based approach
 * therefore only ever sees legacy SMS/MMS fallback texts, not RCS, which is the majority of real
 * texting on modern devices/carriers. Notifications, by contrast, get posted by whatever app
 * handles the message regardless of the underlying protocol (SMS, MMS, or RCS) — reading them
 * closes the RCS gap without becoming the default SMS app (which would cost Google Messages its
 * spam-filtering/RCS features as the actual texting UI, an explicit constraint set earlier this
 * session). Both mechanisms are kept: SmsObserver for classic SMS/MMS (which still works via the
 * provider), this service for anything that generates a notification (effectively everything,
 * including RCS). Some overlap/duplication between the two for a plain SMS is expected and
 * acceptable, same as other places in this codebase where two independent signals cover
 * overlapping cases.
 *
 * ## Only sees the current default messaging app
 * Filtered dynamically via [DefaultAppResolver.getDefaultSmsPackage] (the same "ask the system,
 * don't guess a package name" pattern used throughout this codebase for Phone/SMS/Camera) rather
 * than hardcoding `com.google.android.apps.messaging` — so this keeps working if the parent ever
 * changes the default messaging app.
 *
 * ## Requires the parent to grant Notification Access
 * Like [LockdownAccessibilityService], this is NOT auto-enabled — the parent must manually
 * toggle it on via `Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS` (see the Settings-screen
 * wiring in `SettingsActivity.kt`), a separate permission tier from ordinary runtime permissions.
 *
 * ## Known limitation, documented not hidden
 * Only catches messages that actually generate a notification — a muted conversation or a
 * notification-disabled contact would not be captured this way. This is the same limitation
 * every real Tasker-style notification-reading solution has; there is no OS-level API to read
 * RCS content directly without being the default SMS/RCS handler, and even then Google's RCS
 * backend keeps content in its own private database, not guaranteed readable even as default
 * handler. Accepted tradeoff, not an oversight.
 *
 * ## Fail-safe behavior
 * Never throws out of [onNotificationPosted] — matches every other background-processing class
 * in this codebase ([PhotoObserver], [SmsObserver], [LockdownAccessibilityService]). A crash
 * here would silently disable the system from delivering any further notifications to this
 * listener until the service is manually re-bound.
 */
class MessageNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        instance = this
        Log.i(TAG, "Listener connected")
        sweepMessagesNotifications()
    }

    /**
     * Re-checks every Messages notification that is ALREADY showing, with the same rules as a
     * newly posted one (2026-11-21). A chat bubble lives and dies with its notification, so this
     * is what closes a bubble that was open (or sitting in the bubble stack) when a rule such as
     * School started or a chore lock began: no new notification arrives at that moment, so
     * [onNotificationPosted] alone never sees it. Group summaries go last so
     * [parentNotificationStillShowing] already knows about any kept parent text. Never throws.
     */
    fun sweepMessagesNotifications() {
        try {
            val defaultSmsPackage = DefaultAppResolver.getDefaultSmsPackage(applicationContext) ?: return
            val mine = (activeNotifications ?: return).filter { it.packageName == defaultSmsPackage }
            val (summaries, others) = mine.partition {
                (it.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) != 0
            }
            (others + summaries).forEach { eatIfMessagingNotAllowed(it, defaultSmsPackage) }
        } catch (e: Throwable) {
            Log.w(TAG, "Messages notification sweep failed", e)
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        connected = false
        Log.w(TAG, "Listener disconnected -- requesting rebind")
        try {
            requestRebind(android.content.ComponentName(this, MessageNotificationListenerService::class.java))
        } catch (e: Throwable) {
            Log.w(TAG, "requestRebind failed", e)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        try {
            handleNotification(sbn)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring notification that could not be processed", e)
        }
    }

    private fun handleNotification(sbn: StatusBarNotification?) {
        if (sbn == null) return

        val defaultSmsPackage = DefaultAppResolver.getDefaultSmsPackage(applicationContext)
        if (defaultSmsPackage == null || sbn.packageName != defaultSmsPackage) {
            if (sbn.packageName.contains("messaging")) {
                Log.i(TAG, "Ignored a ${sbn.packageName} notification: default SMS package is $defaultSmsPackage")
            }
            return
        }

        // Capture first (parent monitoring is unchanged), THEN remove the notification if Messages
        // isn't allowed right now -- in a finally so none of captureMessages()'s early returns can
        // skip it.
        try {
            captureMessages(sbn)
        } finally {
            eatIfMessagingNotAllowed(sbn, defaultSmsPackage)
        }
    }

    /**
     * Explicit parent requirement (2026-11-02): "if the messages aren't allowed, notifications
     * should be eaten." Cancels the notification when the messaging app is not allowed under the
     * active rule ([AllowedAppsResolver]) or the weekly rules-reading lock is on. Fails OPEN -- any
     * error leaves the notification alone. See [shouldEatMessageNotification] for the guards.
     */
    private fun eatIfMessagingNotAllowed(sbn: StatusBarNotification, defaultSmsPackage: String) {
        try {
            val provisioned = ProvisioningStore.isProvisioned(applicationContext)
            val allowed = if (provisioned) AllowedAppsResolver.currentlyAllowedPackageNames(applicationContext) else emptySet()
            val lockActive = RulesReadingStore.isLockActive(applicationContext)
            // Parents' texts are never removed (explicit parent request). 1:1 chats only -- see
            // senderIdentity -- and matched against the call-a-parent list from the rules-reading
            // config (no contacts permission is used or needed).
            var senderNumberCount = -1
            var senderIsGroup = false
            val fromParent = try {
                val parents = RulesReadingStore.load(applicationContext)?.parentNumbers.orEmpty()
                val (candidates, isGroup) = senderIdentity(sbn)
                senderNumberCount = candidates.size
                senderIsGroup = isGroup
                !isGroup && isParentSender(candidates, parents)
            } catch (e: Throwable) {
                false
            }
            if (fromParent) keptParentKeys.add(sbn.key)
            val isSummary = (sbn.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) != 0
            val protectedSummary = isSummary && parentNotificationStillShowing()
            val eat = shouldEatMessageNotification(sbn.packageName, defaultSmsPackage, allowed, provisioned, lockActive, fromParent, protectedSummary)
            // Diagnostic (2026-11-02): one line per Messages notification so a "why wasn't it
            // removed" question can be answered from the log. Contains no message content.
            Log.i(TAG, "Messages notification: provisioned=$provisioned messagingAllowed=${sbn.packageName in allowed} " +
                "rulesReadingLock=$lockActive fromParent=$fromParent senderNumbers=$senderNumberCount group=$senderIsGroup key=${sbn.key.substringAfter("|").substringAfter("|")} summary=$isSummary protectedSummary=$protectedSummary clearable=${sbn.isClearable} -> eat=$eat")
            if (eat) {
                cancelNotification(sbn.key)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Could not evaluate/remove Messages notification", e)
        }
    }

    /**
     * The phone number(s) of whoever sent the NEWEST message in [sbn], plus whether it is a group
     * conversation. A notification never carries the number itself: for an unsaved sender its
     * person link is `tel:+1...`, and for a saved contact it is a contacts link, which is resolved
     * here to that ONE contact's numbers (READ_CONTACTS, sender only, nothing is stored or
     * uploaded). Names are deliberately not used. Never throws; without the Contacts permission a
     * saved contact simply yields no numbers.
     */
    private fun senderIdentity(sbn: StatusBarNotification): Pair<List<String>, Boolean> {
        val numbers = mutableListOf<String>()
        var isGroup = false
        try {
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(sbn.notification)
            if (style != null) {
                isGroup = style.isGroupConversation
                val uri = style.messages.lastOrNull()?.person?.uri
                if (!uri.isNullOrBlank()) {
                    if (uri.startsWith("tel:")) numbers.add(uri)
                    contactLookupKey(uri)?.let { numbers.addAll(numbersForContact(it)) }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Could not read sender identity", e)
        }
        return numbers to isGroup
    }

    /** Phone numbers saved for the one contact with [lookupKey]. Empty without READ_CONTACTS. */
    private fun numbersForContact(lookupKey: String): List<String> {
        return try {
            if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return emptyList()
            }
            val result = mutableListOf<String>()
            contentResolver.query(
                android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER),
                android.provider.ContactsContract.Data.LOOKUP_KEY + " = ?",
                arrayOf(lookupKey),
                null
            )?.use { c -> while (c.moveToNext()) c.getString(0)?.let { result.add(it) } }
            result
        } catch (e: Throwable) {
            Log.w(TAG, "Could not look up the sender's contact numbers", e)
            emptyList()
        }
    }

    /**
     * True if a notification we deliberately KEPT (a parent's text) is still in the tray. Prunes
     * keys that are no longer active, so a dismissed parent notification stops protecting summaries.
     * Fails safe toward protecting (true) on error, since removing a parent's text is the worse mistake.
     */
    private fun parentNotificationStillShowing(): Boolean {
        return try {
            val active = activeNotifications.map { it.key }.toSet()
            keptParentKeys.retainAll(active)
            keptParentKeys.isNotEmpty()
        } catch (e: Throwable) {
            keptParentKeys.isNotEmpty()
        }
    }

    private fun captureMessages(sbn: StatusBarNotification) {
        val messages = extractMessages(sbn)
        if (messages.isEmpty()) return

        val newMessages = JSONArray()
        val dedupeKeysThisBatch = mutableListOf<String>()

        for (message in messages) {
            val dedupeKey = message.dedupeKey()
            if (MarkerStore.hasSeen(applicationContext, dedupeKey)) continue

            val json = JSONObject().apply {
                put("kind", "notification")
                put("sender", message.sender)
                put("body", message.text)
                put("timestamp", message.timestampMs)
                message.imageBase64?.let { put("imageBase64", it) }
                // Real-device bug found and fixed 2026-07-24: a group conversation (e.g. a
                // family group chat) was being split into one desktop-side thread PER PERSON who
                // spoke in it, since `sender` here is whichever individual sent this specific
                // message, and the desktop dashboard groups messages into threads by that field.
                // conversationTitle is the group's own name/title (only meaningfully distinct
                // from the sender's own name for an actual group conversation) -- included so the
                // desktop side can group by it instead when present. See ExtractedMessage's KDoc.
                message.conversationTitle?.let { put("conversationTitle", it) }
            }
            newMessages.put(json)
            dedupeKeysThisBatch.add(dedupeKey)
        }

        if (dedupeKeysThisBatch.isEmpty()) return // nothing new — every message here was already processed

        val jsonBytes = newMessages.toString().toByteArray(Charsets.UTF_8)
        // Fixed 2026-10-16: markSeen() now only runs on confirmed sync success -- see
        // onNewMessagesJson's own KDoc for the real data-loss bug this closes. A `false` result
        // (or onResult never being called at all) correctly leaves these keys unmarked, so the
        // same messages are naturally re-included in the next onNotificationPosted callback.
        onNewMessagesJson(applicationContext, jsonBytes) { success ->
            if (success) {
                dedupeKeysThisBatch.forEach { MarkerStore.markSeen(applicationContext, it) }
            }
        }
    }

    /**
     * Parses a `MessagingStyle` notification's conversation history via AndroidX's
     * [NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification] — a stable,
     * public API specifically meant for notification listeners to parse another app's
     * MessagingStyle notification without hand-reading the raw [Notification.EXTRA_MESSAGES]
     * bundle keys, which are otherwise an internal serialization detail. (Not
     * `android.app.Notification.MessagingStyle`, the plain framework class — that one has no
     * such extractor; two earlier attempts at this function guessed wrong platform APIs before
     * landing on the real one, see git history / CLAUDE.md Stage 31 for the correction trail.)
     * Falls back to the notification's plain [Notification.EXTRA_TITLE]/[Notification.EXTRA_TEXT]
     * if no `MessagingStyle` is present (a simpler, non-MessagingStyle notification shape some
     * messaging apps/states use).
     */
    private fun extractMessages(sbn: StatusBarNotification): List<ExtractedMessage> {
        val result = mutableListOf<ExtractedMessage>()
        val notification = sbn.notification ?: return result
        val extras = notification.extras ?: Bundle()

        val style = try {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        } catch (e: Exception) {
            null
        }

        if (style != null) {
            // Real-device bug found and fixed 2026-07-24: a group conversation (e.g. a family
            // group chat) has its own conversationTitle (the group's name), distinct from
            // whichever individual member happens to have sent a given message. Only meaningful
            // for actual group conversations -- isGroupConversation() is false for a normal 1:1
            // thread, where conversationTitle would otherwise just duplicate the other person's
            // own name for no benefit.
            val conversationTitle = if (style.isGroupConversation) {
                style.conversationTitle?.toString()?.takeIf { it.isNotBlank() }
            } else {
                null
            }

            for (styleMessage in style.messages) {
                try {
                    val text = styleMessage.text?.toString()
                    if (text.isNullOrBlank()) continue

                    // Diagnostic logging added 2026-07-26 (real user report: messages that
                    // clearly carried an image/video show up desktop-side as literal placeholder
                    // text — "Image"/"Video" — with no actual picture). Without a connected test
                    // device this session, the real cause can't be confirmed directly (three
                    // candidates: dataUri is null because this messaging app's MessagingStyle
                    // never populates it for media messages; dataMimeType isn't prefixed
                    // "image/" the way expected, e.g. it's "video/..." and gets skipped entirely
                    // by the `startsWith("image/")` check below, which would also explain why
                    // VIDEO messages never had a chance in the first place; or the URI grant
                    // this app was given can't actually be opened via contentResolver). This
                    // logging pinpoints which one on the next real capture.
                    val dataUri = styleMessage.dataUri
                    val mimeType = styleMessage.dataMimeType
                    Log.d(TAG, "Message dataUri=$dataUri mimeType=$mimeType")

                    // Real bug fixed 2026-07-26, found while adding the logging above: this
                    // check only ever accepted "image/" mime types, so a video attachment's
                    // dataUri/dataMimeType (e.g. "video/mp4") was ALWAYS skipped outright — video
                    // messages never had any chance of an attachment being captured, independent
                    // of whatever real device-specific cause explains the missing images. Now
                    // accepts "video/" too, reusing the same `imageBase64` JSON field/desktop
                    // pipeline (no schema change needed): the desktop's `_decode_image_bytes()`
                    // already fails gracefully — returns None, shows a text-only row — for bytes
                    // Pillow can't decode as a still image, so a captured video still lets the
                    // parent use "Save Image..." to download and play the real video file, even
                    // without an inline thumbnail. Better than the previous "not captured at all."
                    val isCapturableAttachment = mimeType?.startsWith("image/") == true ||
                        mimeType?.startsWith("video/") == true

                    val imageBase64 = try {
                        if (dataUri != null && isCapturableAttachment) {
                            contentResolver.openInputStream(dataUri)?.use { stream ->
                                val bytes = readBoundedBytes(stream, MAX_ATTACHMENT_BYTES)
                                if (bytes == null) {
                                    Log.w(TAG, "Skipping attachment over $MAX_ATTACHMENT_BYTES bytes (dataUri=$dataUri, mimeType=$mimeType)")
                                    null
                                } else {
                                    Base64.encodeToString(bytes, Base64.NO_WRAP)
                                }
                            }
                        } else {
                            if (dataUri != null) {
                                Log.d(TAG, "Skipping dataUri with unrecognized mimeType=$mimeType")
                            }
                            null
                        }
                    } catch (e: Throwable) {
                        // Widened from `catch (e: Exception)` 2026-10-16 -- same OOM-escapes-
                        // uncaught class of bug just fixed in SmsObserver's MMS image path
                        // (OutOfMemoryError is an Error, not caught by `Exception`). Kept as
                        // defense in depth even after the real fix below -- [readBoundedBytes]
                        // itself can still throw (IO error, etc.), and this must never crash the
                        // launcher regardless of cause.
                        Log.w(TAG, "dataUri present but unreadable (permission/URI-grant issue?)", e)
                        null // attachment not readable — still capture the text, just skip it
                    }

                    result.add(
                        ExtractedMessage(
                            sender = styleMessage.person?.name?.toString()
                                ?: styleMessage.sender?.toString().orEmpty(),
                            text = text,
                            timestampMs = styleMessage.timestamp,
                            imageBase64 = imageBase64,
                            conversationTitle = conversationTitle
                        )
                    )
                } catch (e: Throwable) {
                    Log.w(TAG, "Skipping unreadable message", e)
                }
            }
        }

        if (result.isEmpty()) {
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            if (!text.isNullOrBlank()) {
                result.add(
                    ExtractedMessage(
                        sender = title.orEmpty(),
                        text = text,
                        timestampMs = System.currentTimeMillis(),
                        imageBase64 = null,
                        conversationTitle = null
                    )
                )
            }
        }

        return result
    }

    /**
     * Added 2026-10-16, real crash fix (confirmed via live logcat): `extractMessages()` used to
     * read an attachment's full bytes via `stream.readBytes()` with NO size bound at all, by
     * deliberate original design ("full-file download/playback is the point" for video) — but a
     * single large attachment (or, as happened live tonight, a burst of many messages arriving in
     * quick succession each triggering this path) could balloon the batch's base64 payload large
     * enough that `JSONArray.toString()` in [handleNotification] failed trying to allocate one
     * giant string, crashing with `OutOfMemoryError` repeatedly until the 5-crash failsafe
     * tripped. Reads in bounded chunks and aborts (returns null) the moment [maxBytes] is
     * exceeded, rather than reading everything first and checking size after — so an oversized
     * attachment never gets fully materialized in memory in the first place. A skipped attachment
     * still lets the text message through (see the caller) — same "capture what's safe, don't
     * crash over what isn't" tradeoff this function already used for unreadable URIs.
     */
    private fun readBoundedBytes(stream: InputStream, maxBytes: Int): ByteArray? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(16 * 1024)
        var totalRead = 0
        while (true) {
            val read = stream.read(chunk)
            if (read == -1) break
            totalRead += read
            if (totalRead > maxBytes) return null
            buffer.write(chunk, 0, read)
        }
        return buffer.toByteArray()
    }

    private data class ExtractedMessage(
        val sender: String,
        val text: String,
        val timestampMs: Long,
        val imageBase64: String?,
        /** The group conversation's own title, if this message came from an actual group
         *  conversation (see [extractMessages]) — null for 1:1 messages. */
        val conversationTitle: String?
    ) {
        /** A stable key identifying this exact message, for dedup across repeated/updated
         *  postings of the same notification (Android reposts a conversation's notification as
         *  new messages arrive, each repost includes the full recent history again). */
        fun dedupeKey(): String = "$sender|$timestampMs|${text.hashCode()}"
    }

    /**
     * Persists which messages have already been processed (by [ExtractedMessage.dedupeKey], not
     * a natural incrementing ID like [SmsObserver] has available) so a notification repost
     * doesn't re-sync the same message history repeatedly. Unbounded growth is avoided by only
     * keeping the most recent [MAX_TRACKED_KEYS] keys — old keys are evicted, matching the
     * "acceptable to occasionally re-send after enough time/volume has passed" tradeoff already
     * accepted elsewhere in this codebase's fail-safe-toward-more-not-less-data philosophy.
     */
    private object MarkerStore {
        private const val PREFS_NAME = "message_notification_listener_prefs"
        private const val KEY_SEEN = "seen_dedupe_keys"
        private const val MAX_TRACKED_KEYS = 500

        fun hasSeen(context: Context, key: String): Boolean =
            prefs(context).getStringSet(KEY_SEEN, emptySet())?.contains(key) == true

        fun markSeen(context: Context, key: String) {
            val current = prefs(context).getStringSet(KEY_SEEN, emptySet())?.toMutableSet() ?: mutableSetOf()
            current.add(key)
            val trimmed = if (current.size > MAX_TRACKED_KEYS) {
                current.toList().takeLast(MAX_TRACKED_KEYS).toMutableSet()
            } else {
                current
            }
            prefs(context).edit().putStringSet(KEY_SEEN, trimmed).apply()
        }

        private fun prefs(context: Context) =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    companion object {
        private const val TAG = "MsgNotificationListener"

        /** Keys of parent notifications we kept; see [parentNotificationStillShowing]. */
        private val keptParentKeys: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** True while the system has this listener bound. Resets to false on process restart (e.g.
         *  after an app update), which is exactly when [rebindIfNeeded] must act. */
        @Volatile
        var connected: Boolean = false
            private set

        @Volatile
        private var instance: MessageNotificationListenerService? = null

        /**
         * Runs [sweepMessagesNotifications] on the bound listener, if any. Called from the
         * launcher's periodic tick so a rule change (School starts, chore lock) also removes
         * notifications and chat bubbles that were already showing. No-op when not connected.
         */
        fun sweepIfNeeded() {
            instance?.sweepMessagesNotifications()
        }

        /**
         * After an app update the system can be slow (or fail) to reconnect an enabled notification
         * listener, and until it does, no notification is captured or removed. Call from the
         * launcher's onResume: if Notification Access is granted but this listener isn't
         * connected, ask the system to rebind it. Harmless if already connected. Never throws.
         */
        fun rebindIfNeeded(context: Context) {
            try {
                if (connected) return
                val granted = androidx.core.app.NotificationManagerCompat
                    .getEnabledListenerPackages(context).contains(context.packageName)
                if (!granted) return
                Log.i(TAG, "Listener not connected -- requesting rebind")
                requestRebind(android.content.ComponentName(context, MessageNotificationListenerService::class.java))
            } catch (e: Throwable) {
                Log.w(TAG, "rebindIfNeeded failed", e)
            }
        }

        /** Added 2026-10-16 alongside [readBoundedBytes] — see that function's KDoc for the real
         *  OOM crash this caps. 4 MB raw (~5.4 MB after base64) keeps even a burst of several
         *  attachment-bearing messages arriving in one tight window comfortably clear of another
         *  single-allocation OOM in [handleNotification]'s `JSONArray.toString()`. */
        private const val MAX_ATTACHMENT_BYTES = 4 * 1024 * 1024

        /**
         * Set by whoever wires this service up (mirrors [PhotoObserver]/[SmsObserver]'s
         * callback-based decoupling from networking) — invoked with newly-captured message JSON
         * bytes. `NotificationListenerService` instances are created/managed by the system, not
         * by application code, so this can't be a constructor parameter like the other
         * observers; it's a static hook instead, set once from `MainActivity`.
         *
         * **Changed 2026-10-16, real data-loss bug found in an Opus-assisted review**: this used
         * to be `(Context, ByteArray) -> Unit` with no success/failure feedback at all, which is
         * why [handleNotification] used to call [MarkerStore.markSeen] BEFORE this was even
         * invoked — the exact inverse of [SmsObserver]/[CallLogObserver]/[MediaWatcher]'s shared
         * "marker only advances on confirmed `onResult(true)`" contract. A transient sync
         * failure (network blip, expired token) used to permanently and silently drop that
         * message, since it was already marked seen regardless of outcome. Now matches the
         * other 3 observers' signature exactly.
         */
        var onNewMessagesJson: (Context, ByteArray, onResult: (Boolean) -> Unit) -> Unit = { _, _, _ -> }
    }
}

/**
 * True when a notification from [notificationPackage] should be removed: it is the default
 * messaging app's, the device is provisioned (an unprovisioned device has an empty allow-list, which
 * would otherwise swallow her texts before setup), and either that app isn't in [allowedPackages]
 * or the weekly rules-reading lock is active. Pure for unit testing.
 */
fun shouldEatMessageNotification(
    notificationPackage: String,
    defaultSmsPackage: String?,
    allowedPackages: Set<String>,
    provisioned: Boolean,
    rulesReadingLockActive: Boolean,
    fromParent: Boolean,
    protectedSummary: Boolean = false
): Boolean {
    if (!provisioned) return false
    if (defaultSmsPackage == null || notificationPackage != defaultSmsPackage) return false
    if (fromParent) return false // a parent's text is never removed
    // A group SUMMARY must not be cancelled while a kept parent notification is still showing:
    // cancelling a summary also removes its child notifications, which would take the parent's text.
    if (protectedSummary) return false
    return rulesReadingLockActive || notificationPackage !in allowedPackages
}

/**
 * True when any of [candidates] (phone numbers or `tel:` links for the sender) is one of [parents]'
 * numbers, comparing the last 10 digits so formatting and country code don't matter. Numbers with
 * fewer than 10 digits never match, so "911" or a short code can't collide. NAMES NEVER MATCH
 * (explicit parent requirement: "match the number, not the name"). Pure for unit testing.
 */
fun isParentSender(candidates: List<String>, parents: List<ParentNumber>): Boolean {
    fun lastTenDigits(s: String): String? = s.filter { it.isDigit() }.takeIf { it.length >= 10 }?.takeLast(10)
    val parentDigits = parents.mapNotNull { lastTenDigits(it.number) }.toSet()
    if (parentDigits.isEmpty()) return false
    return candidates.any { c -> lastTenDigits(c)?.let { it in parentDigits } == true }
}

/**
 * The contact lookup key from a contacts link such as
 * `content://com.android.contacts/contacts/lookup/<key>/<id>`, or null for anything else (e.g. a
 * `tel:` link). Pure string parsing so it is unit-testable off-device.
 */
fun contactLookupKey(uri: String): String? {
    val parts = uri.split('/')
    val i = parts.indexOf("lookup")
    return parts.getOrNull(i + 1)?.takeIf { i >= 0 && it.isNotBlank() }
}
