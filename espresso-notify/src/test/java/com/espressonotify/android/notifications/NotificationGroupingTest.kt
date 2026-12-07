package com.espressonotify.android.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Unit tests for AND-32 / #892 — Android notification grouping & badge (D16).
 *
 * Acceptance criteria:
 *  NG-1  Every individual notification is built with setGroup(GROUP_KEY).
 *  NG-2  The summary notification has setGroupSummary(true) and uses InboxStyle.
 *  NG-3  FCM data["collapse_key"] is used as the notification tag for replacement.
 *  NG-4  When collapse_key is absent, String(notificationId) is used as the tag.
 *  NG-5  DismissReceiver cancels the group summary when no active individual notifications remain.
 *
 * ### Launcher badge
 * Android has no standard API for setting a launcher badge count. OEM-specific integrations
 * (Samsung via ShortcutBadger, MIUI, Huawei, etc.) are OUT OF SCOPE for this SDK. Badge count
 * is visible to users via the notification drawer summary (the InboxStyle group summary posted
 * here). Comment retained here as a permanent reference for future contributors.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class NotificationGroupingTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        ChannelManager.ensure(context)
    }

    private fun getNotificationManager(): NotificationManager =
        context.getSystemService(NotificationManager::class.java)

    // =========================================================================
    // NG-1 — individual notification has setGroup(GROUP_KEY)
    // =========================================================================

    @Test
    fun `NG-1 notification is built with setGroup GROUP_KEY`() {
        val data = mapOf("notificationId" to "101", "title" to "Hello", "body" to "World")
        NotificationFactory.post(context, data, null)

        val nm = getNotificationManager()
        val notifications = nm.activeNotifications
        // Individual notifications (not the summary) should carry the group key.
        val individual = notifications.filter { it.tag != NotificationFactory.SUMMARY_TAG }
        assertTrue("At least one individual notification must have been posted", individual.isNotEmpty())

        val sbn = individual.first()
        assertEquals(
            "Individual notification must have GROUP_KEY as group",
            NotificationFactory.GROUP_KEY,
            sbn.notification.group,
        )
    }

    // =========================================================================
    // NG-2 — summary notification has setGroupSummary(true) and InboxStyle
    // =========================================================================

    @Test
    fun `NG-2 summary notification has setGroupSummary true and InboxStyle`() {
        val data = mapOf("notificationId" to "102", "title" to "Hello", "body" to "World")
        NotificationFactory.post(context, data, null)

        val nm = getNotificationManager()
        val summaries = nm.activeNotifications.filter { it.tag == NotificationFactory.SUMMARY_TAG }
        assertTrue("A summary notification must have been posted", summaries.isNotEmpty())

        val summary = summaries.first()

        // FLAG_GROUP_SUMMARY is set by setGroupSummary(true)
        val flags = summary.notification.flags
        assertTrue(
            "Summary must have FLAG_GROUP_SUMMARY set",
            flags and Notification.FLAG_GROUP_SUMMARY != 0,
        )

        // InboxStyle sets EXTRA_TEMPLATE to Notification.InboxStyle (or its canonical class name)
        val template = summary.notification.extras.getString(Notification.EXTRA_TEMPLATE)
        assertNotNull("EXTRA_TEMPLATE must be set (InboxStyle)", template)
        assertTrue(
            "EXTRA_TEMPLATE must indicate InboxStyle, got: $template",
            template?.contains("InboxStyle") == true,
        )
    }

    // =========================================================================
    // NG-3 — collapse_key from payload → used as notification tag
    // =========================================================================

    @Test
    fun `NG-3 collapse_key from data map is used as notification tag`() {
        val collapseKey = "promo_flash_sale"
        val data = mapOf(
            "notificationId" to "103",
            "collapse_key" to collapseKey,
            "title" to "Sale",
            "body" to "50% off today!",
        )
        NotificationFactory.post(context, data, null)

        val nm = getNotificationManager()
        val individual = nm.activeNotifications.filter { it.tag != NotificationFactory.SUMMARY_TAG }
        assertTrue("At least one individual notification must have been posted", individual.isNotEmpty())

        val matching = individual.filter { it.tag == collapseKey }
        assertTrue(
            "Notification must be tagged with collapse_key '$collapseKey', " +
                "found tags: ${individual.map { it.tag }}",
            matching.isNotEmpty(),
        )
    }

    // =========================================================================
    // NG-4 — when collapse_key absent, notificationId used as tag
    // =========================================================================

    @Test
    fun `NG-4 when no collapse_key present notificationId is used as tag`() {
        val nid = "104"
        val data = mapOf("notificationId" to nid, "title" to "Hello", "body" to "No collapse key")
        // No "collapse_key" in data — must fall back to notificationId string
        NotificationFactory.post(context, data, null)

        val nm = getNotificationManager()
        val individual = nm.activeNotifications.filter { it.tag != NotificationFactory.SUMMARY_TAG }
        assertTrue("At least one individual notification must have been posted", individual.isNotEmpty())

        val matching = individual.filter { it.tag == nid }
        assertTrue(
            "Notification must be tagged with notificationId '$nid' when no collapse_key, " +
                "found tags: ${individual.map { it.tag }}",
            matching.isNotEmpty(),
        )
    }

    // =========================================================================
    // NG-5 — DismissReceiver cancels group summary when no active individual
    //         notifications remain in the shade (AND-32 / #892 phantom-summary fix)
    // =========================================================================

    /**
     * Posts a summary notification directly (simulating a state where only the summary remains
     * after all individual notifications have been removed by the OS), then fires
     * [EspressoDismissReceiver] with a valid notification_id. The receiver must call
     * [NotificationFactory.cancelSummaryIfGroupEmpty], find no individual notifications, and
     * cancel the summary.
     *
     * Robolectric's [NotificationManager] is used: active notifications are verified via
     * [NotificationManager.getActiveNotifications] without needing ShadowNotificationManager
     * directly — the shadow is the backing implementation.
     */
    @Test
    fun `NG-5 DismissReceiver cancels group summary when no active notifications remain`() {
        val nm = getNotificationManager()

        // Post a summary notification to represent the phantom-summary state:
        // all individual notifications are gone but the summary lingers.
        val summaryNotification = androidx.core.app.NotificationCompat.Builder(
            context,
            ChannelManager.DEFAULT_CHANNEL_ID,
        )
            .setSmallIcon(android.R.drawable.ic_notification_overlay)
            .setContentTitle("Espresso")
            .setGroup(NotificationFactory.GROUP_KEY)
            .setGroupSummary(true)
            .build()
        @Suppress("MissingPermission")
        androidx.core.app.NotificationManagerCompat.from(context)
            .notify(NotificationFactory.SUMMARY_TAG, NotificationFactory.SUMMARY_ID, summaryNotification)

        // Confirm the summary is present before the receiver fires.
        val summaryBefore = nm.activeNotifications.firstOrNull { it.tag == NotificationFactory.SUMMARY_TAG }
        assertTrue("Summary must be present before DismissReceiver fires", summaryBefore != null)

        // No individual Espresso notifications are active — Robolectric's shade is empty
        // for individual notifications (only the summary exists, which the filter excludes).
        val intent = Intent().apply {
            putExtra("notification_id", 42L)
        }
        EspressoDismissReceiver().onReceive(context, intent)

        // The receiver should detect no individual notifications and cancel the summary.
        val summaryAfter = nm.activeNotifications.firstOrNull { it.tag == NotificationFactory.SUMMARY_TAG }
        assertNull(
            "Summary must be cancelled when no active individual notifications remain",
            summaryAfter,
        )
    }
}
