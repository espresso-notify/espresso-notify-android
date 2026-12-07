package com.espressonotify.android.notifications

import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.service.notification.StatusBarNotification
import com.espressonotify.android.testing.ContractFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * feature: delivery.payload-rendering
 *
 * NPA-07: one test per field of the payload-rendering table that Android draws, all from the generated
 * `fcm_android_native_subtitle` fixture (a push with every field set; AD-208). Each test names the behavior it fails on:
 * before this task the subtitle was dropped, so PF-1 fails on a missing sub text.
 *
 *  PF-1  subtitle -> the sub text of the notification; an empty or missing one leaves no sub text.
 *  PF-2  image -> a big picture with the bitmap; without a bitmap (download failed) the text-only notification is posted.
 *  PF-3  sound -> `default` asks for the default sound on API 24; on API 26 the channel owns the sound and the notification
 *        is posted on that channel.
 *  PF-4  badge -> the number of the notification.
 *  PF-5  collapse_key -> the tag; a second push with the same key replaces the first.
 *  PF-6  thread_id -> the group of the thread and its summary, not the general group.
 *  PF-7  channel_id -> the channel when the device has it, the default channel (and the push still posts) when not.
 *  PF-8  priority -> a high FCM priority is high priority on API 24; a normal one is default.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PayloadFieldRenderingTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val data = ContractFixtures.fcmData("fcm_android_native_subtitle")

    @Before
    fun setUp() {
        ChannelManager.ensure(context)
        manager.cancelAll()
        NotificationStyle.resetChannelWarnings()
    }

    private fun posted(): StatusBarNotification = manager.activeNotifications.single { it.tag != NotificationFactory.SUMMARY_TAG }

    @Test
    fun `PF-1 the subtitle is the sub text of the notification`() {
        NotificationFactory.post(context, data, null)

        assertEquals(data.getValue("subtitle"), posted().notification.extras.getString(Notification.EXTRA_SUB_TEXT))
    }

    @Test
    fun `PF-1 an empty or missing subtitle leaves no sub text`() {
        NotificationFactory.post(context, data + ("subtitle" to ""), null)
        assertNull(posted().notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))

        manager.cancelAll()
        NotificationFactory.post(context, data - "subtitle", null)
        assertNull(posted().notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
    }

    @Test
    fun `PF-2 an image becomes a big picture and a failed download falls back to the text`() {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        NotificationFactory.post(context, data, bitmap)
        val rich = posted().notification
        assertEquals("android.app.Notification\$BigPictureStyle", rich.extras.getString(Notification.EXTRA_TEMPLATE))
        assertNotNull(rich.extras.get(Notification.EXTRA_PICTURE))

        manager.cancelAll()
        NotificationFactory.post(context, data, null)
        val plain = posted().notification
        assertEquals("android.app.Notification\$BigTextStyle", plain.extras.getString(Notification.EXTRA_TEMPLATE))
        assertEquals(data.getValue("title"), plain.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(data.getValue("body"), plain.extras.getString(Notification.EXTRA_TEXT))
    }

    @Test
    @Config(sdk = [24])
    fun `PF-3 on API 24 the default sound is asked on the notification`() {
        NotificationFactory.post(context, data, null)

        assertNotEquals(0, posted().notification.defaults and Notification.DEFAULT_SOUND)
    }

    @Test
    @Config(sdk = [26])
    fun `PF-3 on API 26 the sound belongs to the channel the notification is posted on`() {
        manager.createNotificationChannel(android.app.NotificationChannel(data.getValue("channel_id"), "Promos", NotificationManager.IMPORTANCE_DEFAULT))

        NotificationFactory.post(context, data, null)

        val channel = manager.getNotificationChannel(posted().notification.channelId)
        assertNotNull("the notification names a channel that exists, which decides the sound", channel)
        assertEquals(data.getValue("channel_id"), channel!!.id)
    }

    @Test
    fun `PF-4 the badge is the number of the notification`() {
        NotificationFactory.post(context, data, null)

        assertEquals(data.getValue("badge").toInt(), posted().notification.number)
    }

    @Test
    fun `PF-5 the collapse key is the tag and a second push with it replaces the first`() {
        NotificationFactory.post(context, data, null)
        assertEquals(data.getValue("collapse_key"), posted().tag)

        NotificationFactory.post(context, data + ("title" to "Last call"), null)

        assertEquals("replaced, not stacked", 1, manager.activeNotifications.count { it.tag != NotificationFactory.SUMMARY_TAG })
        assertEquals("Last call", posted().notification.extras.getString(Notification.EXTRA_TITLE))
    }

    @Test
    fun `PF-6 the thread id puts the notification in the group of its thread with a summary`() {
        NotificationFactory.post(context, data, null)

        val group = NotificationFactory.threadGroupKey(data.getValue("thread_id"))
        assertEquals(group, posted().notification.group)
        val summary = manager.activeNotifications.single { it.tag == NotificationFactory.SUMMARY_TAG }
        assertEquals(group, summary.notification.group)
        assertEquals(NotificationFactory.threadSummaryId(data.getValue("thread_id")), summary.id)
    }

    @Test
    fun `PF-7 the channel is used when the device has it and the default when it does not`() {
        manager.createNotificationChannel(android.app.NotificationChannel(data.getValue("channel_id"), "Promos", NotificationManager.IMPORTANCE_DEFAULT))
        NotificationFactory.post(context, data, null)
        assertEquals(data.getValue("channel_id"), posted().notification.channelId)

        manager.cancelAll()
        manager.deleteNotificationChannel(data.getValue("channel_id"))
        NotificationFactory.post(context, data, null)
        assertEquals(ChannelManager.DEFAULT_CHANNEL_ID, posted().notification.channelId)
    }

    @Test
    fun `PF-8 a high FCM priority is high priority and a normal one is default`() {
        NotificationFactory.post(context, NotificationFactory.displayData(ContractFixtures.remoteMessage("fcm_android_native_subtitle")), null)
        assertEquals(Notification.PRIORITY_HIGH, posted().notification.priority)

        manager.cancelAll()
        NotificationFactory.post(context, data + (NotificationStyle.PRIORITY_KEY to "normal"), null)
        assertEquals(Notification.PRIORITY_DEFAULT, posted().notification.priority)
    }
}
