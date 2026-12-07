@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.notifications

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/**
 * NSDK-02 and NSDK-05 for the buttons of a notification (T92, found by the review of batch 4): an action the backend marks
 * `opensAppToForeground` opens the app through an Activity PendingIntent (Android 12+ does not let a receiver start an
 * Activity) carrying the tap tag, reports `clicked` once and removes the notification; an action that does not stays a
 * broadcast; and the action receiver removes the notification under the tag it was posted with (the collapse key of the push).
 * The push is the generated `fcm_android_native_no_image` fixture (category `offer_actions`, collapse key `offer-spring`) and the
 * actions are those of the generated `categories_response`: `view` opens the app, `dismiss` does not.
 *
 *  FA-1  On API 31 the `view` button is an Activity PendingIntent, immutable, whose Intent carries the id, the action id and a
 *        tag that verifies for exactly that action.
 *  FA-2  Handing that Intent to the tap handler (what the launcher Activity does) reports `clicked` once, with the action, and
 *        not `opened`; a second hand-over reports nothing; the notification is removed; the app's listener gets the action.
 *  FA-3  The `dismiss` button stays a broadcast to the action receiver, immutable.
 *  FA-4  An inline-reply action stays a broadcast even when the backend says it opens the app.
 *  FA-5  An Intent that names an action with a tag that does not cover it is unverified: nothing is tracked or removed.
 *  FA-6  The tag of a tap on the notification does not pass for an action: adding `action_id` to it makes it unverified.
 *  FA-7  The action receiver removes a notification posted under the collapse key of its push.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class ForegroundActionTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val data = ContractFixtures.fcmData("fcm_android_native_no_image")
    private val nid = data.getValue("notificationId").toLong()
    private val collapseKey = data.getValue("collapse_key")
    private lateinit var server: MockWebServer
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()
    private val opened = ConcurrentLinkedQueue<NotificationOpenedEvent>()
    private var listener: AutoCloseable? = null

    @Before
    fun setUp() {
        server = MockWebServer().also {
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seen.add(request)
                    return if (request.path == "/v1/notifications/categories") ContractFixtures.response("categories_response").toMockResponse()
                    else MockResponse().setResponseCode(204)
                }
            }
            it.start()
        }
        EspressoNotify.reset()
        NotificationOpenDispatcher.clear()
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_actions", baseUrl = server.url("/").toString().trimEnd('/'), autoTrack = false),
            TestScope(UnconfinedTestDispatcher()),
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-actions")
        listener = EspressoNotify.onNotificationOpened { opened.add(it) }
        ChannelManager.ensure(context)
        manager.cancelAll()
    }

    @After
    fun tearDown() {
        listener?.close()
        EspressoNotify.reset()
        NotificationOpenDispatcher.clear()
        server.shutdown()
    }

    /** Caches the backend's categories and posts the fixture push, then returns the actions of the notification. */
    private fun postWithActions(): List<android.app.Notification.Action> {
        runTest { EspressoNotify.devices.registerCategories() }
        seen.clear()
        NotificationFactory.post(context, data, null)
        return posted().actions.toList()
    }

    private fun posted() = manager.activeNotifications.single { it.tag != NotificationFactory.SUMMARY_TAG }.notification

    private fun trackBodies(): List<JSONObject> =
        seen.filter { it.path == "/v1/notifications/track" }.map { JSONObject(it.body.clone().readUtf8()) }

    private fun awaitTrack(count: Int) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (trackBodies().size < count && System.nanoTime() < deadline) Thread.sleep(10)
    }

    private fun intentOf(pi: PendingIntent): Intent = shadowOf(pi).savedIntent

    @Test
    fun `FA-1 the view button is an immutable Activity PendingIntent with the id, the action and a tag for that action`() {
        val view = postWithActions().first { it.title.toString() == "View offer" }
        val shadow = shadowOf(view.actionIntent!!)

        assertTrue("an Activity, not a broadcast", shadow.isActivity)
        assertFalse(shadow.isBroadcast)
        assertTrue("immutable", shadow.isImmutable)
        val intent = intentOf(view.actionIntent!!)
        assertEquals("view", intent.getStringExtra("action_id"))
        assertEquals(nid, intent.getLongExtra("notification_id", -1))
        assertEquals(data.getValue("url"), intent.getStringExtra("url"))
        val payload = PayloadExtras.read(intent, nid)
        assertEquals(data.getValue("screen"), payload["screen"])
        assertTrue("the tag verifies for the action", TapSigner.verify(context, nid, data.getValue("url"), "view", payload, intent.getStringExtra(TapSigner.EXTRA_TAG)))
        assertFalse("and for nothing else", TapSigner.verify(context, nid, data.getValue("url"), null, payload, intent.getStringExtra(TapSigner.EXTRA_TAG)))
    }

    @Test
    fun `FA-2 the Activity hands the Intent to the tap handler and clicked is reported once, the notification removed`() {
        val view = postWithActions().first { it.title.toString() == "View offer" }
        val intent = intentOf(view.actionIntent!!)
        assertNotNull("posted under the collapse key", manager.activeNotifications.firstOrNull { it.tag == collapseKey })

        val result = NotificationTapHandler.handle(intent)

        assertNotNull(result)
        assertTrue(result!!.verified)
        assertEquals("view", result.actionId)
        awaitTrack(1)
        val bodies = trackBodies()
        assertEquals("one request", 1, bodies.size)
        assertEquals("clicked", bodies.single().getString("event"))
        assertEquals(nid, bodies.single().getLong("notification_id"))
        assertFalse("no action field on the wire", bodies.single().has("action"))

        assertNull("a second hand-over of the same Intent reports nothing", NotificationTapHandler.handle(intent))
        Thread.sleep(300)
        assertEquals("still one request", 1, trackBodies().size)

        assertNull("the notification is removed", manager.activeNotifications.firstOrNull { it.tag == collapseKey })
        assertEquals("and its summary with it", 0, manager.activeNotifications.size)

        val event = opened.single()
        assertEquals("view", event.actionId)
        assertTrue(event.verified)
        assertEquals(data.getValue("screen"), event.payload["screen"])
    }

    @Test
    fun `FA-3 the dismiss button stays a broadcast to the action receiver`() {
        val dismiss = postWithActions().first { it.title.toString() == "Not now" }
        val shadow = shadowOf(dismiss.actionIntent!!)

        assertTrue("a broadcast", shadow.isBroadcast)
        assertFalse(shadow.isActivity)
        assertTrue(shadow.isImmutable)
        assertEquals(EspressoActionReceiver::class.java.name, intentOf(dismiss.actionIntent!!).component?.className)
    }

    @Test
    fun `FA-4 an inline-reply action stays a broadcast even when it says it opens the app`() {
        val pi = IntentFactory.action(context, nid, "reply", hasInput = true, payload = data, opensApp = true)

        assertTrue(shadowOf(pi).isBroadcast)
        assertFalse(shadowOf(pi).isImmutable)
    }

    @Test
    fun `FA-5 an Intent that names an action with a tag that does not cover it is unverified`() {
        postWithActions()
        val forged = Intent().putExtra("notification_id", nid).putExtra("notificationId", nid).putExtra("action_id", "view")
            .putExtra(TapSigner.EXTRA_TAG, "00".repeat(32))

        val result = NotificationTapHandler.handle(forged)

        assertFalse(result!!.verified)
        Thread.sleep(300)
        assertEquals("nothing tracked", 0, trackBodies().size)
        assertNotNull("nothing removed", manager.activeNotifications.firstOrNull { it.tag == collapseKey })
        assertFalse(opened.single().verified)
    }

    @Test
    fun `FA-6 the tag of a tap on the notification does not pass for an action`() {
        postWithActions()
        val body = shadowOf(posted().contentIntent!!).savedIntent
        assertTrue("the plain tap verifies", NotificationTapHandler.handle(Intent(body))!!.verified)
        awaitTrack(1)
        assertEquals("opened", trackBodies().single().getString("event"))
        seen.clear(); opened.clear()

        val graft = Intent(body).putExtra("action_id", "view")
        val result = NotificationTapHandler.handle(graft)

        assertFalse("an action id added to a body tap breaks the tag", result!!.verified)
        Thread.sleep(300)
        assertEquals(0, trackBodies().size)
    }

    @Test
    fun `FA-7 the action receiver removes a notification posted under the collapse key of its push`() {
        val dismiss = postWithActions().first { it.title.toString() == "Not now" }
        assertNotNull("posted under the collapse key, not the id", manager.activeNotifications.firstOrNull { it.tag == collapseKey })
        assertNull("not under the id", manager.activeNotifications.firstOrNull { it.tag == nid.toString() })

        EspressoActionReceiver().onReceive(context, intentOf(dismiss.actionIntent!!))

        assertNull(manager.activeNotifications.firstOrNull { it.tag == collapseKey })
        awaitTrack(1)
        assertEquals("clicked", trackBodies().single().getString("event"))
    }
}
