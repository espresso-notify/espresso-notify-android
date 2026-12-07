package com.espressonotify.android.notifications

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Unit tests for [IntentFactory] and [EspressoDismissReceiver] (AND-12 / #826).
 *
 * Acceptance criteria:
 *  TC-IF-1  content() returns a PendingIntent created via getActivity (not getBroadcast/getService).
 *  TC-IF-2  content() PendingIntent has FLAG_IMMUTABLE set on API 31+.
 *  TC-IF-3  content() intent extras contain both "notification_id" and "notificationId" with the same nid.
 *  TC-IF-4  content() intent extras contain "deep_link" when deepLink is non-null.
 *  TC-IF-5  content() intent does NOT contain "deep_link" extra when deepLink is null.
 *  TC-IF-6  delete() returns a PendingIntent created via getBroadcast (not getActivity).
 *  TC-IF-7  delete() PendingIntent has FLAG_IMMUTABLE set.
 *  TC-IF-8  delete() intent targets EspressoDismissReceiver class.
 *  TC-IF-9  delete() intent extras contain "notification_id" with the correct nid value.
 *  TC-IF-10 Different notificationIds produce different request codes (not the same PendingIntent key).
 *  TC-IF-11 EspressoDismissReceiver.onReceive does NOT throw (D18).
 *  TC-IF-12 NotificationFactory.post attaches a content intent (contentIntent != null).
 *  TC-IF-13 NotificationFactory.post attaches a delete intent (deleteIntent != null).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class IntentFactoryTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        ChannelManager.ensure(context)
    }

    // =========================================================================
    // TC-IF-1 — content() returns a getActivity PendingIntent (not getBroadcast/getService)
    // =========================================================================

    @Test
    fun `TC-IF-1 content returns getActivity PendingIntent`() {
        val pi = IntentFactory.content(context, 42L, null)
        assertNotNull("PendingIntent must not be null", pi)
        val shadow = Shadows.shadowOf(pi)
        assertTrue("PendingIntent must be of type getActivity", shadow.isActivity)
    }

    // =========================================================================
    // TC-IF-2 — content() PendingIntent has FLAG_IMMUTABLE on API 31+
    // =========================================================================

    @Test
    fun `TC-IF-2 content PendingIntent has FLAG_IMMUTABLE`() {
        val pi = IntentFactory.content(context, 42L, null)
        assertNotNull(pi)
        val shadow = Shadows.shadowOf(pi)
        assertTrue(
            "content PendingIntent must be immutable (FLAG_IMMUTABLE)",
            shadow.isImmutable,
        )
    }

    // =========================================================================
    // TC-IF-3 — content() extras contain both "notification_id" and "notificationId"
    // =========================================================================

    @Test
    fun `TC-IF-3 content extras contain both notification_id and notificationId`() {
        val nid = 123L
        val pi = IntentFactory.content(context, nid, null)
        assertNotNull(pi)
        val intent = Shadows.shadowOf(pi).savedIntent
        assertNotNull("Saved intent must not be null", intent)
        assertEquals(
            "notification_id extra must match nid",
            nid,
            intent.getLongExtra("notification_id", -1L),
        )
        assertEquals(
            "notificationId extra must match nid",
            nid,
            intent.getLongExtra("notificationId", -1L),
        )
    }

    // =========================================================================
    // TC-IF-4 — content() extras contain "deep_link" when provided
    // =========================================================================

    @Test
    fun `TC-IF-4 content extras contain deep_link when non-null`() {
        val deepLink = "espresso://product/42"
        val pi = IntentFactory.content(context, 1L, deepLink)
        assertNotNull(pi)
        val intent = Shadows.shadowOf(pi).savedIntent
        assertNotNull(intent)
        assertEquals(
            "deep_link extra must match provided value",
            deepLink,
            intent.getStringExtra("deep_link"),
        )
    }

    // =========================================================================
    // TC-IF-5 — content() does NOT include "deep_link" extra when null
    // =========================================================================

    @Test
    fun `TC-IF-5 content extras do not contain deep_link when null`() {
        val pi = IntentFactory.content(context, 1L, null)
        assertNotNull(pi)
        val intent = Shadows.shadowOf(pi).savedIntent
        assertNotNull(intent)
        assertTrue(
            "deep_link extra must not be present when deepLink is null",
            !intent.hasExtra("deep_link"),
        )
    }

    // =========================================================================
    // TC-IF-6 — delete() returns a getBroadcast PendingIntent
    // =========================================================================

    @Test
    fun `TC-IF-6 delete returns getBroadcast PendingIntent`() {
        val pi = IntentFactory.delete(context, 42L)
        assertNotNull("delete PendingIntent must not be null", pi)
        val shadow = Shadows.shadowOf(pi)
        assertTrue("delete PendingIntent must be getBroadcast (not getActivity)", shadow.isBroadcast)
    }

    // =========================================================================
    // TC-IF-7 — delete() PendingIntent has FLAG_IMMUTABLE
    // =========================================================================

    @Test
    fun `TC-IF-7 delete PendingIntent has FLAG_IMMUTABLE`() {
        val pi = IntentFactory.delete(context, 42L)
        assertNotNull(pi)
        val shadow = Shadows.shadowOf(pi)
        assertTrue(
            "delete PendingIntent must be immutable (FLAG_IMMUTABLE)",
            shadow.isImmutable,
        )
    }

    // =========================================================================
    // TC-IF-8 — delete() intent targets EspressoDismissReceiver
    // =========================================================================

    @Test
    fun `TC-IF-8 delete intent targets EspressoDismissReceiver`() {
        val pi = IntentFactory.delete(context, 42L)
        assertNotNull(pi)
        val intent = Shadows.shadowOf(pi).savedIntent
        assertNotNull(intent)
        assertEquals(
            "delete intent component class must be EspressoDismissReceiver",
            EspressoDismissReceiver::class.java.name,
            intent.component?.className,
        )
    }

    // =========================================================================
    // TC-IF-9 — delete() extras contain "notification_id"
    // =========================================================================

    @Test
    fun `TC-IF-9 delete extras contain notification_id`() {
        val nid = 99L
        val pi = IntentFactory.delete(context, nid)
        assertNotNull(pi)
        val intent = Shadows.shadowOf(pi).savedIntent
        assertNotNull(intent)
        assertEquals(
            "notification_id extra in delete intent must match nid",
            nid,
            intent.getLongExtra("notification_id", -1L),
        )
    }

    // =========================================================================
    // TC-IF-10 — different nids produce different request codes
    // =========================================================================

    @Test
    fun `TC-IF-10 different notificationIds produce different request codes`() {
        val pi1 = IntentFactory.content(context, 1L, null)
        val pi2 = IntentFactory.content(context, 2L, null)
        assertNotNull(pi1)
        assertNotNull(pi2)
        val rc1 = Shadows.shadowOf(pi1).requestCode
        val rc2 = Shadows.shadowOf(pi2).requestCode
        assertTrue("Different nids must produce different request codes", rc1 != rc2)
    }

    // =========================================================================
    // TC-IF-11 — EspressoDismissReceiver.onReceive does NOT throw (D18)
    // =========================================================================

    @Test
    fun `TC-IF-11 EspressoDismissReceiver onReceive does not throw`() {
        val receiver = EspressoDismissReceiver()
        val intent = Intent(context, EspressoDismissReceiver::class.java).apply {
            putExtra("notification_id", 55L)
        }
        val result = runCatching { receiver.onReceive(context, intent) }
        assertTrue("EspressoDismissReceiver.onReceive must not throw", result.isSuccess)
    }

    // =========================================================================
    // TC-IF-12 — NotificationFactory.post attaches a content intent
    // =========================================================================

    @Test
    fun `TC-IF-12 NotificationFactory post attaches contentIntent`() {
        val data = mapOf("notificationId" to "42", "title" to "T", "body" to "B")
        NotificationFactory.post(context, data, null)

        val nm = context.getSystemService(NotificationManager::class.java)
        val sbn = nm.activeNotifications.firstOrNull { it.tag == "42" }
        assertNotNull("Notification with tag 42 must be posted", sbn)
        assertNotNull(
            "Notification must have a contentIntent attached (AND-12)",
            sbn!!.notification.contentIntent,
        )
    }

    // =========================================================================
    // TC-IF-13 — NotificationFactory.post attaches a delete intent
    // =========================================================================

    @Test
    fun `TC-IF-13 NotificationFactory post attaches deleteIntent`() {
        val data = mapOf("notificationId" to "43", "title" to "T", "body" to "B")
        NotificationFactory.post(context, data, null)

        val nm = context.getSystemService(NotificationManager::class.java)
        val sbn = nm.activeNotifications.firstOrNull { it.tag == "43" }
        assertNotNull("Notification with tag 43 must be posted", sbn)
        assertNotNull(
            "Notification must have a deleteIntent attached (AND-12)",
            sbn!!.notification.deleteIntent,
        )
    }
}
