package com.espressonotify.android.messaging

import android.app.Notification
import android.app.NotificationManager
import android.os.Bundle
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.notifications.ChannelManager
import com.espressonotify.android.notifications.NotificationFactory
import com.espressonotify.android.notifications.SilentPushDispatcher
import com.espressonotify.android.notifications.SilentPushEvent
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * NSDK-03 AC11 (G-S10): an app with its own `FirebaseMessagingService` hands both FCM callbacks to the SDK. The host service
 * below is exactly what the documentation tells the app to write; the pushes are the generated `fcm_*` fixtures (AD-208)
 * delivered as the `RemoteMessage` the FCM client builds.
 *
 *  MD-1  A delegated data-only push is posted with its title and body, `received` is reported once, and the call says it was
 *        an Espresso push.
 *  MD-2  A delegated silent push posts nothing and reports nothing, and is still an Espresso push.
 *  MD-3  A message that is not an Espresso push (no notification id) posts and reports nothing and says so, so the app can
 *        handle it.
 *  MD-4  A delegated legacy push (notification block) is shown with the text of the block.
 *  MD-5  A delegated token reaches the backend as a register of that token and is kept as the push token.
 *  MD-7  A silent push (fixture `fcm_android_native_silent`) reaches the listener once through the built-in service and once
 *        through `EspressoNotify.onMessageReceived`, with no track call and no notification (NPA-01).
 *  MD-8  A silent push handled before any listener exists reaches the listener registered 5 s later (fake clock).
 *  MD-6  Before initialize, both calls do nothing and do not throw.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class EspressoMessagingDelegateTest {

    /** The service of an app that already has one: it passes every message and token to the SDK. */
    class HostMessagingService : FirebaseMessagingService() {
        var espressoPush: Boolean? = null
        override fun onMessageReceived(message: RemoteMessage) {
            espressoPush = EspressoNotify.onMessageReceived(message)
        }
        override fun onNewToken(token: String) {
            EspressoNotify.onNewToken(token)
        }
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().also {
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path == "/v1/devices/register") ContractFixtures.response("register_response").toMockResponse()
                    else MockResponse().setResponseCode(204)
            }
            it.start()
        }
        ChannelManager.ensure(context)
        manager.cancelAll()
        EspressoNotify.reset()
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        server.shutdown()
    }

    private fun initialize() {
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_delegate", baseUrl = server.url("/").toString().trimEnd('/')),
            TestScope(UnconfinedTestDispatcher()),
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-delegate")
    }

    private fun host() = Robolectric.setupService(HostMessagingService::class.java)

    private fun requests(): List<Pair<String, JSONObject>> {
        val found = mutableListOf<Pair<String, JSONObject>>()
        while (true) {
            val request = server.takeRequest(200, TimeUnit.MILLISECONDS) ?: break
            found += request.path!! to JSONObject(request.body.readUtf8().ifEmpty { "{}" })
        }
        return found
    }

    private fun posted() = manager.activeNotifications.filter { it.tag != NotificationFactory.SUMMARY_TAG }

    @Test
    fun `MD-1 a delegated data-only push is posted and reported as received once`() {
        initialize()
        val data = ContractFixtures.fcmData("fcm_android_native_no_image")
        val service = host()

        service.onMessageReceived(ContractFixtures.remoteMessage("fcm_android_native_no_image"))

        assertEquals(true, service.espressoPush)
        val notification = posted().single().notification
        assertEquals(data.getValue("title"), notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(data.getValue("body"), notification.extras.getString(Notification.EXTRA_TEXT))
        val received = requests().filter { it.first == "/v1/notifications/track" && it.second.optString("event") == "received" }
        assertEquals(1, received.size)
        assertEquals(data.getValue("notificationId").toLong(), received.single().second.getLong("notification_id"))
    }

    @Test
    fun `MD-2 a delegated silent push posts and reports nothing and is still an Espresso push`() {
        initialize()
        val service = host()

        service.onMessageReceived(ContractFixtures.remoteMessage("fcm_android_native_silent"))

        assertEquals(true, service.espressoPush)
        assertEquals(0, posted().size)
        assertEquals(0, requests().count { it.first == "/v1/notifications/track" })
    }

    @Test
    fun `MD-3 a message that is not an Espresso push is left to the app`() {
        initialize()
        val service = host()
        val foreign = RemoteMessage(Bundle().apply { putString("from", "1234567890"); putString("title", "Not ours"); putString("body", "Own push") })

        service.onMessageReceived(foreign)

        assertEquals(false, service.espressoPush)
        assertEquals(0, posted().size)
        assertEquals(0, requests().count { it.first == "/v1/notifications/track" })
    }

    @Test
    fun `MD-4 a delegated legacy push is shown with the text of its notification block`() {
        initialize()
        val block = JSONObject(ContractFixtures.request("fcm_legacy_plain")).getJSONObject("message").getJSONObject("notification")
        val service = host()

        service.onMessageReceived(ContractFixtures.remoteMessage("fcm_legacy_plain"))

        assertEquals(true, service.espressoPush)
        val notification = posted().single().notification
        assertEquals(block.getString("title"), notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(block.getString("body"), notification.extras.getString(Notification.EXTRA_TEXT))
    }

    @Test
    fun `MD-5 a delegated token is registered with the backend and kept`() {
        initialize()
        val fixtureToken = JSONObject(ContractFixtures.request("register_request")).getString("pushToken")
        val service = host()

        service.onNewToken(fixtureToken)

        val register = requests().single { it.first == "/v1/devices/register" }.second
        assertEquals(fixtureToken, register.getString("pushToken"))
        assertEquals("fcm", register.getString("provider"))
        assertEquals(fixtureToken, SharedPreferencesSecureStore(context).get("push_token"))
    }

    @Test
    fun `MD-6 before initialize both calls do nothing and do not throw`() {
        val service = host()

        service.onMessageReceived(ContractFixtures.remoteMessage("fcm_android_native_no_image"))
        service.onNewToken("a-token")

        assertEquals(false, service.espressoPush)
        assertEquals(0, posted().size)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `MD-7 a silent push reaches the listener once on both entry points with no track and no post`() {
        initialize()
        SilentPushDispatcher.clear()
        val seen = mutableListOf<SilentPushEvent>()
        EspressoNotify.onSilentPush { seen += it }
        val data = ContractFixtures.fcmData("fcm_android_native_silent")

        host().onMessageReceived(ContractFixtures.remoteMessageFromData(data + ("notificationId" to "8123")))
        assertEquals(1, seen.size)
        assertEquals("8123", seen[0].notificationId)
        assertEquals(data.getValue("screen"), seen[0].data["screen"])
        assertEquals(false, seen[0].data.containsKey("from"))

        val builtIn = Robolectric.setupService(EspressoMessagingService::class.java)
        builtIn.onMessageReceived(ContractFixtures.remoteMessageFromData(data + ("notificationId" to "8124")))
        assertEquals(2, seen.size)
        assertEquals("8124", seen[1].notificationId)

        assertEquals(0, posted().size)
        assertEquals(0, requests().count { it.first == "/v1/notifications/track" })
    }

    @Test
    fun `MD-8 a silent push handled before any listener reaches the one registered 5 s later`() {
        initialize()
        SilentPushDispatcher.clear()
        var now = 2_000_000L
        SilentPushDispatcher.clock = { now }
        try {
            host().onMessageReceived(ContractFixtures.remoteMessage("fcm_android_native_silent"))
            now += 5_000L
            val seen = mutableListOf<SilentPushEvent>()
            EspressoNotify.onSilentPush { seen += it }
            assertEquals(1, seen.size)
            assertEquals("8123", seen[0].notificationId)
            assertEquals(0, posted().size)
            assertEquals(0, requests().count { it.first == "/v1/notifications/track" })
        } finally {
            SilentPushDispatcher.clock = System::currentTimeMillis
        }
    }
}

// feature: integration.coexistence
// feature: delivery.silent-push
