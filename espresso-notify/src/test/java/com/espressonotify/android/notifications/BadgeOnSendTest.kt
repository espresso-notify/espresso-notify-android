// feature: delivery.badge-on-send
package com.espressonotify.android.notifications

import android.app.NotificationManager
import android.content.Context
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Badge set or increment on send (NPA-43, Q2 decided 2026-12-02), with the push of `fcm_android_native_badge_increment.json`
 * (`badge_increment` of 2 in the data map):
 *  - increments add up across pushes, and the sum is the number of the notification;
 *  - a push with `badge` overwrites the kept count, and the next increment continues from it;
 *  - the clear on open resets the count, and the next increment starts over;
 *  - the count survives a new process, an invalid increment is ignored, and the sum is capped.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BadgeOnSendTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val testScope = TestScope(UnconfinedTestDispatcher())

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EspressoNotify.reset()
        BadgeController.reset()
        ChannelManager.ensure(context)
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_badge_send_test", baseUrl = server.url("/").toString().trimEnd('/')),
            testScope,
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-badge-send-test")
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        server.shutdown()
    }

    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)

    /** One push of the fixture, with [id] as its own notification, and [change] applied to its data. */
    private fun receive(id: Int, change: MutableMap<String, String?>.() -> Unit = {}) {
        val data = ContractFixtures.fcmData("fcm_android_native_badge_increment").toMutableMap<String, String?>()
        data["notificationId"] = id.toString()
        data["collapse_key"] = "push-$id"
        data.change()
        NotificationFactory.post(context, data, null)
    }

    private fun numberOf(id: Int) = manager.activeNotifications.first { it.tag == "push-$id" }.notification.number

    @Test
    fun `increments add up and the sum is the number`() {
        receive(1)
        assertEquals(2, numberOf(1))
        receive(2)
        assertEquals(4, numberOf(2))
        assertEquals(4, BadgeController.currentCount())
    }

    @Test
    fun `a set overwrites the count and the next increment continues from it`() {
        receive(1)
        receive(2) { remove("badge_increment"); put("badge", "5") }
        assertEquals(5, numberOf(2))
        receive(3) { put("badge_increment", "1") }
        assertEquals(6, numberOf(3))
    }

    @Test
    fun `clear on open resets the count and the next increment starts over`() {
        receive(1)
        receive(2)
        assertEquals(4, BadgeController.currentCount())

        BadgeController.onOpen(context)
        assertEquals(0, BadgeController.currentCount())

        receive(3) { put("badge_increment", "1") }
        assertEquals(1, numberOf(3))
    }

    @Test
    fun `a manual setBadgeCount is the base of the next increment`() {
        EspressoNotify.setBadgeCount(10)
        receive(1)
        assertEquals(12, numberOf(1))
    }

    @Test
    fun `the count survives a new process`() {
        receive(1)
        BadgeController.reset()
        // reset forgets the memory and the kept count, so rebuild the state a killed process leaves behind
        context.getSharedPreferences("espresso_notify_badge", Context.MODE_PRIVATE).edit().putInt("count", 7).commit()
        receive(2)
        assertEquals(9, numberOf(2))
    }

    @Test
    fun `an invalid increment is ignored and leaves the count`() {
        receive(1)
        for (bad in listOf("0", "100", "-1", "abc", "1.5", "")) {
            assertNull("[$bad]", BadgeController.onPush(context, mapOf("badge_increment" to bad)))
        }
        assertNull(BadgeController.onPush(context, emptyMap()))
        assertEquals(2, BadgeController.currentCount())
    }

    @Test
    fun `a push with neither badge nor increment keeps the count and sets no number`() {
        receive(1)
        receive(2) { remove("badge_increment") }
        assertEquals(0, numberOf(2))
        assertEquals(2, BadgeController.currentCount())
    }

    @Test
    fun `the sum is capped`() {
        BadgeController.setCount(context, 999_999_999)
        assertEquals(999_999_999, BadgeController.onPush(context, mapOf("badge_increment" to "5")))
    }
}
