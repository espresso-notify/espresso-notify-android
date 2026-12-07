package com.espressonotify.android.notifications

import android.app.NotificationManager
import android.content.Intent
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.signedFor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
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
import java.util.concurrent.TimeUnit

/**
 * NSDK-02 AC5 and NSDK-04 AC1 for the Android tap (G-B2, G-N7). A notification the system drew from the push (a legacy push,
 * app in background) opens the launcher with the keys of `data` as String extras, where the first version read a Long and
 * dropped the `opened` event. The ids and the values come from the generated fixtures (AD-208).
 *
 *  TI-1  A String id extra (what a system-drawn tap puts, here with the SDK's proof) tracks `opened` once, with the id of the fixture.
 *  TI-2  A Long id extra (what the SDK puts) and an Int one track `opened` once.
 *  TI-3  The snake_case key is read as a String too, and the camelCase key wins when both are there.
 *  TI-4  An id that is no number, or a negative one, is not a notification of the SDK: no result, no event.
 *  TI-5  The same Intent handed twice (the Activity is recreated) reports `opened` once.
 *  SH-1  Two ids that differ only above 32 bits with the same tag are two notifications (the id was cut with `toInt()`).
 *  SH-2  The id of a notification above Int.MAX is the stable hash `NotificationFactory.systemId`, and the action receiver
 *        cancels that notification.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NotificationTapIdTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())
    private val data = ContractFixtures.fcmData("fcm_android_native_full")
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EspressoNotify.reset()
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_tap_ids", baseUrl = server.url("/").toString().trimEnd('/')),
            scope,
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-tap-ids")
        ChannelManager.ensure(context)
        manager.cancelAll()
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        server.shutdown()
    }

    private fun answer(times: Int = 5) = repeat(times) { server.enqueue(MockResponse().setResponseCode(204)) }

    /** The `opened` events that reached the server so far. */
    private fun opened(): List<JSONObject> {
        val events = mutableListOf<JSONObject>()
        while (true) {
            val request = server.takeRequest(200, TimeUnit.MILLISECONDS) ?: break
            val body = JSONObject(request.body.readUtf8())
            if (request.path == "/v1/notifications/track" && body.optString("event") == "opened") events += body
        }
        return events
    }

    private val id = data.getValue("notificationId")

    @Test
    fun `TI-1 a String id extra tracks opened once`() {
        answer()

        val result = NotificationTapHandler.handle(Intent().putExtra("notificationId", id).signedFor(context, id.toLong()))

        assertEquals(id.toLong(), result!!.notificationId)
        val events = opened()
        assertEquals(1, events.size)
        assertEquals(id.toLong(), events.single().getLong("notification_id"))
    }

    @Test
    fun `TI-2 Long and Int id extras track opened once each`() {
        answer()
        NotificationTapHandler.handle(Intent().putExtra("notificationId", id.toLong()).signedFor(context, id.toLong()))
        assertEquals(1, opened().size)

        NotificationTapHandler.handle(Intent().putExtra("notificationId", id.toInt()).signedFor(context, id.toLong()))
        val events = opened()
        assertEquals(1, events.size)
        assertEquals(id.toLong(), events.single().getLong("notification_id"))
    }

    @Test
    fun `TI-3 the snake_case key is read as a String and the camelCase key wins`() {
        answer()
        assertEquals(id.toLong(), NotificationTapHandler.handle(Intent().putExtra("notification_id", id).signedFor(context, id.toLong()))!!.notificationId)

        val both = Intent().putExtra("notificationId", "10").putExtra("notification_id", "99").signedFor(context, 10L)
        assertEquals(10L, NotificationTapHandler.handle(both)!!.notificationId)
    }

    @Test
    fun `TI-4 an id that is no number or is negative is not a notification of the SDK`() {
        answer()

        assertNull(NotificationTapHandler.handle(Intent().putExtra("notificationId", "not-a-number")))
        assertNull(NotificationTapHandler.handle(Intent().putExtra("notificationId", "-5")))
        assertNull(NotificationTapHandler.handle(Intent().putExtra("notificationId", -5L)))

        assertEquals(0, opened().size)
    }

    @Test
    fun `TI-5 the same Intent handed twice reports opened once`() {
        answer()
        val intent = Intent().putExtra("notificationId", id).signedFor(context, id.toLong())

        assertNotNull(NotificationTapHandler.handle(intent))
        assertNull("already handled", NotificationTapHandler.handle(intent))

        assertEquals(1, opened().size)
    }

    @Test
    fun `SH-1 two ids that differ only above 32 bits with the same tag are two notifications`() {
        val first = data.getValue("notificationId").toLong()
        val second = first + (1L shl 32)

        NotificationFactory.post(context, data, null)
        NotificationFactory.post(context, data + ("notificationId" to second.toString()), null)

        assertNotEquals(NotificationFactory.systemId(first), NotificationFactory.systemId(second))
        val individual = manager.activeNotifications.filter { it.tag != NotificationFactory.SUMMARY_TAG }
        assertEquals("one notification per id, though the tag is the collapse key", 2, individual.size)
    }

    @Test
    fun `SH-2 the id of a large notification id is the stable hash and the action receiver cancels it`() {
        val large = 5_000_000_000L // above 2^32, where the hash and the low 32 bits are different numbers
        NotificationFactory.post(context, data - "collapse_key" + ("notificationId" to large.toString()), null)

        val posted = manager.activeNotifications.single { it.tag != NotificationFactory.SUMMARY_TAG }
        assertEquals(NotificationFactory.systemId(large), posted.id)
        assertEquals(large.hashCode(), NotificationFactory.systemId(large))
        assertEquals(large.toString(), posted.tag)

        answer()
        EspressoActionReceiver().onReceive(
            context,
            Intent().putExtra("notification_id", large).putExtra("action_id", "view").signedFor(context, large, actionId = "view"),
        )

        assertEquals("the notification is gone", 0, manager.activeNotifications.count { it.tag != NotificationFactory.SUMMARY_TAG })
    }
}
