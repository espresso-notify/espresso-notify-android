package com.espressonotify.android.notifications

import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import androidx.core.app.RemoteInput
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * NSDK-05 AC1, AC2, AC3 on the Android taps: the app's listener hears the tap on the notification and the action buttons with
 * the id, the payload, the `url`, the `actionId` and the reply, and the SDK opens the `url` only when asked and allowed. The
 * pushes are the generated `fcm_*` fixtures (AD-208): the SDK posts the notification and the test taps the Intents the
 * notification carries, the way the system does.
 *
 *  NO-1  Tap on a notification the SDK posted: id, payload, url; `actionId` and reply are null.
 *  NO-2  Tap on a notification the system drew from a legacy push (String extras): the same event; FCM's own keys are not in
 *        the payload.
 *  NO-3  Tap on an action button of the backend's category: `actionId` is its identifier, `clicked` is tracked, the link
 *        is not opened.
 *  NO-4  A text-input action hands the typed text to the listener.
 *  NO-5  With handleDeepLinks on and the link allowed, the link opens after the listeners ran.
 *  NO-6  A link that is not in the list, or whose scheme is never opened, does not open; the listener still gets the url.
 *  NO-7  With handleDeepLinks off (the default) nothing opens.
 *  NO-8  A tap that happened with no listener goes once to the first listener registered, not to the next.
 *  NO-9  A listener that throws stops neither the other listeners nor the `opened` event.
 *  NO-10 `close()` stops the delivery.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NotificationOpenDispatcherTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var server: MockWebServer
    private val data = ContractFixtures.fcmData("fcm_android_native_no_image")
    private val events = mutableListOf<NotificationOpenedEvent>()

    @Before
    fun setUp() {
        server = MockWebServer().also {
            // The backend's own answer for the categories, a bare 204 for every track call.
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path == "/v1/notifications/categories") ContractFixtures.response("categories_response").toMockResponse()
                    else MockResponse().setResponseCode(204)
            }
            it.start()
        }
        ChannelManager.ensure(context)
        manager.cancelAll()
        start()
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        server.shutdown()
    }

    private fun start(handleDeepLinks: Boolean = false, allowList: List<String> = emptyList()) {
        EspressoNotify.reset()
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_open_dispatcher",
                baseUrl = server.url("/").toString().trimEnd('/'),
                handleDeepLinks = handleDeepLinks,
                deepLinkAllowList = allowList,
            ),
            TestScope(UnconfinedTestDispatcher()),
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-open-dispatcher")
    }

    private fun listen(): AutoCloseable = EspressoNotify.onNotificationOpened { events += it }

    /** The Intent the notification the SDK posted opens when tapped. */
    private fun postedTapIntent(): Intent {
        NotificationFactory.post(context, data, null)
        val posted = manager.activeNotifications.single { it.tag != NotificationFactory.SUMMARY_TAG }
        return shadowOf(posted.notification.contentIntent).savedIntent
    }

    /** The Intent of a notification the system drew from the legacy push `fixture`: the keys of `data` as String extras next to FCM's. */
    private fun systemDrawnTapIntent(fixture: String): Intent = Intent().apply {
        ContractFixtures.fcmData(fixture).forEach { (k, v) -> putExtra(k, v) }
        putExtra("google.message_id", "0:1700000000000000%contract")
        putExtra("google.sent_time", 1_700_000_000_000L)
        putExtra("from", "1234567890")
        putExtra("gcm.n.e", "1")
    }

    private fun trackedEvents(): List<JSONObject> {
        val found = mutableListOf<JSONObject>()
        while (true) {
            val request = server.takeRequest(200, TimeUnit.MILLISECONDS) ?: break
            if (request.path == "/v1/notifications/track") found += JSONObject(request.body.readUtf8())
        }
        return found
    }

    private val appData get() = data - "collapse_key" // FCM keeps collapse_key out of the data the app sees

    @Test
    fun `NO-1 a tap on a notification of the SDK reaches the listener with id, payload and url`() {
        listen()

        NotificationTapHandler.handle(postedTapIntent())

        val event = events.single()
        assertEquals(data.getValue("notificationId").toLong(), event.notificationId)
        assertEquals(data.getValue("url"), event.url)
        assertNull("a tap on the body has no action", event.actionId)
        assertNull(event.replyText)
        assertEquals(appData, event.payload)
    }

    @Test
    fun `NO-2 a tap on a notification the system drew reaches the listener unverified with the keys of data only`() {
        listen()

        NotificationTapHandler.handle(systemDrawnTapIntent("fcm_legacy_full"))

        val event = events.single()
        assertEquals("the system's Intent carries no proof that the SDK made it", false, event.verified)
        assertEquals("and nothing is tracked for it", 0, trackedEvents().count { it.optString("event") == "opened" })
        val legacy = ContractFixtures.fcmData("fcm_legacy_full")
        assertEquals(legacy.getValue("notificationId").toLong(), event.notificationId)
        assertEquals(legacy.getValue("url"), event.url)
        assertEquals("no google.*, gcm.* or from in the payload", legacy, event.payload)
    }

    @Test
    fun `NO-3 a tap on an action button reaches the listener with its identifier and is tracked as clicked`() = runTest {
        start(handleDeepLinks = true, allowList = listOf("myapp://")) // the link is allowed, and still must not open for an action
        SharedPreferencesSecureStore(context).remove("categories")
        EspressoNotify.devices.registerCategories()
        listen()
        NotificationFactory.post(context, data, null)
        val action = manager.activeNotifications.single { it.tag != NotificationFactory.SUMMARY_TAG }.notification.actions.first()
        val expectedAction = JSONObject(ContractFixtures.response("categories_response").body.let { "{\"c\":$it}" })
            .getJSONArray("c").getJSONObject(0).getJSONArray("actions").getJSONObject(0).getString("identifier")

        EspressoActionReceiver().onReceive(context, shadowOf(action.actionIntent).savedIntent)

        val event = events.single()
        assertEquals(expectedAction, event.actionId)
        assertEquals(data.getValue("notificationId").toLong(), event.notificationId)
        assertEquals(data.getValue("url"), event.url)
        assertEquals(appData, event.payload)
        assertNull(event.replyText)
        assertNull("an action button opens no link", shadowOf(context).nextStartedActivity)
        val clicked = trackedEvents().single { it.optString("event") == "clicked" }
        assertFalse("no action field on the wire", clicked.has("action"))
    }

    @Test
    fun `NO-4 a text-input action hands the typed text to the listener`() {
        listen()
        val intent = shadowOf(IntentFactory.action(context, data.getValue("notificationId").toLong(), "reply", hasInput = true, payload = data)).savedIntent
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(CategoryManager.KEY_REPLY).build()),
            intent,
            Bundle().apply { putCharSequence(CategoryManager.KEY_REPLY, "On my way") },
        )

        EspressoActionReceiver().onReceive(context, intent)

        val event = events.single()
        assertEquals("reply", event.actionId)
        assertEquals("On my way", event.replyText)
    }

    @Test
    fun `NO-5 an allowed link opens after the listeners ran`() {
        start(handleDeepLinks = true, allowList = listOf("myapp://"))
        var openedBeforeListener: Boolean? = null
        EspressoNotify.onNotificationOpened { openedBeforeListener = shadowOf(context).peekNextStartedActivity() != null }

        NotificationTapHandler.handle(postedTapIntent())

        assertEquals("the listener ran before the link opened", false, openedBeforeListener)
        val started = shadowOf(context).nextStartedActivity
        assertNotNull("the link opened", started)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(data.getValue("url"), started.dataString)
    }

    @Test
    fun `NO-6 a link outside the list or with a refused scheme does not open but reaches the listener`() {
        start(handleDeepLinks = true, allowList = listOf("https://shop.example.com", "javascript:"))
        listen()

        NotificationTapHandler.handle(postedTapIntent()) // myapp://offers/spring: scheme not in the list
        NotificationTapHandler.handle(systemDrawnTapIntent("fcm_legacy_full").putExtra("url", "javascript:alert(1)"))

        assertEquals(2, events.size)
        assertEquals("javascript:alert(1)", events.last().url)
        assertNull(shadowOf(context).nextStartedActivity)
    }

    @Test
    fun `NO-7 with handleDeepLinks off nothing opens even for an allowed link`() {
        start(handleDeepLinks = false, allowList = listOf("myapp://"))
        listen()

        NotificationTapHandler.handle(postedTapIntent())

        assertEquals(data.getValue("url"), events.single().url)
        assertNull(shadowOf(context).nextStartedActivity)
    }

    @Test
    fun `NO-8 a tap with no listener goes once to the first listener registered`() {
        NotificationTapHandler.handle(postedTapIntent())
        assertEquals(0, events.size)

        listen()
        assertEquals("the waiting tap is delivered", 1, events.size)

        val second = mutableListOf<NotificationOpenedEvent>()
        EspressoNotify.onNotificationOpened { second += it }
        assertEquals("and not again to the next listener", 0, second.size)
    }

    @Test
    fun `NO-9 a listener that throws stops neither the others nor the opened event`() {
        EspressoNotify.onNotificationOpened { throw IllegalStateException("the app's bug") }
        listen()

        NotificationTapHandler.handle(postedTapIntent())

        assertEquals("the next listener still hears it", 1, events.size)
        assertEquals("and opened is tracked", 1, trackedEvents().count { it.optString("event") == "opened" })
    }

    @Test
    fun `NO-10 close stops the delivery`() {
        val subscription = listen()
        NotificationTapHandler.handle(postedTapIntent())
        assertEquals(1, events.size)

        subscription.close()
        NotificationTapHandler.handle(postedTapIntent())

        assertEquals(1, events.size)
    }
}

// feature: tracking.pending-taps
// feature: tracking.on-opened-callback
