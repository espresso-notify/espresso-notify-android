package com.espressonotify.android.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.LogLevel
import org.robolectric.shadows.ShadowLog
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * feature: delivery.channels
 *
 * NSDK-02 AC9 and T28: the small icon and accent color the app declares in its manifest, and the channel, sound, priority
 * and action buttons the push asks for. The push data is the generated `fcm_android_native_*` fixtures (AD-208) and the
 * categories are the generated `categories_response` (the shape the backend sends, which the first parser did not read).
 *
 *  NS-1  The icon of `com.espressonotify.android.default_notification_icon` is the small icon of the notification, of its
 *        group summary and of its action buttons; without it the overlay icon of the system stays.
 *  NS-2  The color of `...default_notification_color` is the accent color of the notification and of its summary; without
 *        it the notification has none.
 *  NS-3  The `channel_id` of the push is the channel when the device has it, and the default channel when it does not.
 *        A missing channel id is named in one `channel_missing` warning per id and process; the push still posts.
 *  NS-4  `sound` default asks for the default sound on API 24 (no channels); a push without `sound` does not.
 *  NS-5  A `high` FCM priority makes the notification high priority; a `normal` one, or none, leaves the default.
 *  NS-6  The two action buttons of the backend's category (`identifier`, `buttonTitle`) are shown with their titles.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NotificationStyleTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val data = ContractFixtures.fcmData("fcm_android_native_no_image")

    @Before
    fun setUp() {
        ChannelManager.ensure(context)
        manager.cancelAll()
        declare()
    }

    @After
    fun tearDown() {
        declare()
        EspressoNotify.reset()
    }

    /** The meta-data the app declares in its manifest (replaces what was declared). */
    private fun declare(vararg entries: Pair<String, Int>) {
        shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName)!!.applicationInfo!!.metaData =
            Bundle().apply { entries.forEach { putInt(it.first, it.second) } }
    }

    private fun posted(): StatusBarNotification = manager.activeNotifications.single { it.tag != NotificationFactory.SUMMARY_TAG }

    private fun summary(): StatusBarNotification = manager.activeNotifications.single { it.tag == NotificationFactory.SUMMARY_TAG }

    @Test
    fun `NS-1 the small icon is the one the app declares, on the notification, the summary and the actions`() = runTest {
        declare(NotificationStyle.META_ICON to android.R.drawable.ic_dialog_info)
        cacheBackendCategories()

        NotificationFactory.post(context, data, null)

        assertEquals(android.R.drawable.ic_dialog_info, posted().notification.smallIcon.resId)
        assertEquals(android.R.drawable.ic_dialog_info, summary().notification.smallIcon.resId)
        assertTrue("the notification has action buttons", posted().notification.actions.isNotEmpty())
        posted().notification.actions.forEach { assertEquals(android.R.drawable.ic_dialog_info, it.getIcon().resId) }
    }

    @Test
    fun `NS-1 without a declared icon the overlay icon of the system stays`() {
        NotificationFactory.post(context, data, null)

        assertEquals(android.R.drawable.ic_notification_overlay, posted().notification.smallIcon.resId)
    }

    @Test
    fun `NS-2 the accent color is the one the app declares, on the notification and the summary`() {
        declare(NotificationStyle.META_COLOR to android.R.color.holo_red_dark)
        val red = ContextCompat.getColor(context, android.R.color.holo_red_dark)

        NotificationFactory.post(context, data, null)

        assertEquals(red, posted().notification.color)
        assertEquals(red, summary().notification.color)
    }

    @Test
    fun `NS-2 without a declared color the notification has none`() {
        NotificationFactory.post(context, data, null)

        assertEquals(Notification.COLOR_DEFAULT, posted().notification.color)
    }

    @Test
    fun `NS-3 the channel of the push is used when the device has it`() {
        manager.createNotificationChannel(NotificationChannel(data.getValue("channel_id"), "Promos", NotificationManager.IMPORTANCE_DEFAULT))

        NotificationFactory.post(context, data, null)

        assertEquals(data.getValue("channel_id"), posted().notification.channelId)
    }

    @Test
    fun `NS-3 a channel the device does not have falls back to the default channel`() {
        assertEquals(null, manager.getNotificationChannel(data.getValue("channel_id")))

        NotificationFactory.post(context, data, null)

        assertEquals(ChannelManager.DEFAULT_CHANNEL_ID, posted().notification.channelId)
    }

    @Test
    fun `NS-3 two pushes naming the same missing channel post on the default channel and warn once`() {
        EspressoNotify.reset()
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_notification_style", baseUrl = "http://localhost:1", logLevel = LogLevel.WARN),
            TestScope(UnconfinedTestDispatcher()),
        )
        NotificationStyle.resetChannelWarnings()
        val missing = data.getValue("channel_id")
        assertEquals(null, manager.getNotificationChannel(missing))
        ShadowLog.clear()

        NotificationFactory.post(context, data, null)
        NotificationFactory.post(context, data + ("notification_id" to "second"), null)
        NotificationFactory.post(context, data + ("channel_id" to "other_missing"), null)

        assertTrue(manager.activeNotifications.all { it.notification.channelId == ChannelManager.DEFAULT_CHANNEL_ID })
        val warnings = ShadowLog.getLogs().filter { it.msg.contains("channel_missing") }
        assertEquals("one warning per missing id", 2, warnings.size)
        assertEquals(1, warnings.count { it.msg.contains(missing) })
    }

    @Test
    @Config(sdk = [24])
    fun `NS-4 sound default asks for the default sound and a push without sound does not`() {
        NotificationFactory.post(context, data, null)
        assertNotEquals("sound ${data.getValue("sound")} asks for the default sound", 0, posted().notification.defaults and Notification.DEFAULT_SOUND)

        manager.cancelAll()
        NotificationFactory.post(context, data - "sound", null)
        assertEquals(0, posted().notification.defaults and Notification.DEFAULT_SOUND)
    }

    @Test
    fun `NS-5 a high FCM priority makes the notification high priority and a normal or missing one does not`() {
        NotificationFactory.post(context, NotificationFactory.displayData(ContractFixtures.remoteMessage("fcm_android_native_no_image")), null)
        assertEquals(Notification.PRIORITY_HIGH, posted().notification.priority)

        manager.cancelAll()
        NotificationFactory.post(context, NotificationFactory.displayData(ContractFixtures.remoteMessage("fcm_legacy_plain")), null)
        assertEquals(Notification.PRIORITY_DEFAULT, posted().notification.priority)
    }

    @Test
    fun `NS-6 the action buttons come from the category in the shape the backend sends`() = runTest {
        cacheBackendCategories()
        val category = org.json.JSONObject(ContractFixtures.response("categories_response").body.let { "{\"c\":$it}" })
            .getJSONArray("c").getJSONObject(0)
        assertEquals("the pushed category is the first of the fixture", data.getValue("category"), category.getString("identifier"))

        NotificationFactory.post(context, data, null)

        val titles = posted().notification.actions.map { it.title.toString() }
        val expected = (0 until category.getJSONArray("actions").length()).map { category.getJSONArray("actions").getJSONObject(it).getString("buttonTitle") }
        assertEquals(expected, titles)
    }

    /** Starts the SDK against a server that answers the categories request with the backend's own response. */
    private suspend fun cacheBackendCategories() {
        val server = MockWebServer().also { it.start() }
        try {
            EspressoNotify.reset()
            EspressoNotify.initialize(
                context,
                EspressoConfig(projectId = "pk_live_notification_style", baseUrl = server.url("/").toString().trimEnd('/')),
                TestScope(UnconfinedTestDispatcher()),
            )
            SharedPreferencesSecureStore(context).remove("categories")
            server.enqueue(ContractFixtures.response("categories_response").toMockResponse())
            EspressoNotify.devices.registerCategories()
        } finally {
            server.shutdown()
        }
    }
}
