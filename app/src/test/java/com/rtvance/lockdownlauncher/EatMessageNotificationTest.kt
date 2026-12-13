package com.rtvance.lockdownlauncher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Text-message notifications are removed when the messaging app isn't allowed under the active rule. */
class EatMessageNotificationTest {

    private val sms = "com.google.android.apps.messaging"

    @Test
    fun messagingNotAllowed_isEaten() {
        assertTrue(shouldEatMessageNotification(sms, sms, setOf("com.google.android.calendar"), provisioned = true, rulesReadingLockActive = false, fromParent = false))
    }

    @Test
    fun messagingAllowedByRule_isKept() {
        assertFalse(shouldEatMessageNotification(sms, sms, setOf(sms), provisioned = true, rulesReadingLockActive = false, fromParent = false))
    }

    @Test
    fun rulesReadingLock_eatsEvenIfRuleAllowsMessaging() {
        assertTrue(shouldEatMessageNotification(sms, sms, setOf(sms), provisioned = true, rulesReadingLockActive = true, fromParent = false))
    }

    @Test
    fun unprovisionedDevice_neverEats() {
        assertFalse(shouldEatMessageNotification(sms, sms, emptySet(), provisioned = false, rulesReadingLockActive = false, fromParent = false))
    }

    @Test
    fun otherAppsNotifications_areNeverEaten() {
        assertFalse(shouldEatMessageNotification("com.google.android.calendar", sms, emptySet(), provisioned = true, rulesReadingLockActive = false, fromParent = false))
    }

    @Test
    fun noDefaultSmsApp_neverEats() {
        assertFalse(shouldEatMessageNotification(sms, null, emptySet(), provisioned = true, rulesReadingLockActive = false, fromParent = false))
    }

    @Test
    fun parentSender_isNeverEaten_evenWhenMessagingIsNotAllowed() {
        assertFalse(shouldEatMessageNotification(sms, sms, emptySet(), provisioned = true, rulesReadingLockActive = false, fromParent = true))
        assertFalse(shouldEatMessageNotification(sms, sms, emptySet(), provisioned = true, rulesReadingLockActive = true, fromParent = true))
    }

    @Test
    fun groupSummary_isKept_whileAParentsNotificationIsStillShowing() {
        // Cancelling a summary also removes its children, which would take the parent's text with it.
        assertFalse(shouldEatMessageNotification(sms, sms, emptySet(), provisioned = true, rulesReadingLockActive = false, fromParent = false, protectedSummary = true))
    }

    @Test
    fun groupSummary_isStillEaten_whenNoParentNotificationIsShowing() {
        assertTrue(shouldEatMessageNotification(sms, sms, emptySet(), provisioned = true, rulesReadingLockActive = false, fromParent = false, protectedSummary = false))
    }
}
