package com.espressonotify.android.notifications

import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.device.InMemorySecureStore
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.HttpTransport
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.signedFor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * A reply from the categories fixture (NPA-09, NPA-46; owner decision Q6): the reply action comes from the generated fixture
 * `categories_response.json`, the typed text reaches the app's listener and goes nowhere else, the notification is cancelled
 * (that stops the system spinner of the reply), and the only thing recorded is one `clicked` event with `action_id` `reply`
 * equal to the generated fixture `track_action_reply.json`.
 *
 * feature: delivery.reply-text
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReplyFromFixtureTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())
    private val typed = "Thanks, see you at the secret door 4711"

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        ShadowLog.clear()
        EspressoNotify.reset()
        NotificationOpenDispatcher.clear()
        ChannelManager.ensure(context)
    }

    @After
    fun tearDown() {
        NotificationOpenDispatcher.clear()
        EspressoNotify.reset()
        server.shutdown()
    }

    private fun initialize(token: String) {
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_reply_fixture", baseUrl = server.url("/").toString().trimEnd('/'), logLevel = LogLevel.VERBOSE),
            scope,
        )
        SharedPreferencesSecureStore(context).put("push_token", token)
    }

    @Test
    fun `the fixture reply action carries a RemoteInput labelled with the definition placeholder`() = runTest {
        server.enqueue(ContractFixtures.response("categories_response").toMockResponse())
        val manager = categoryManager()
        manager.registerCategories()
        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
        manager.applyActions(builder, context, nid = 8123L, categoryIdentifier = "offer_actions")

        val action = replyOf(builder)
        val inputs = action.remoteInputs!!
        assertEquals(1, inputs.size)
        assertEquals(CategoryManager.KEY_REPLY, inputs[0].resultKey)
        assertEquals("Write a reply", inputs[0].label.toString())
    }

    @Test
    fun `a reply is delivered to the listener, cancels the notification and records one event equal to the fixture`() = runTest {
        val fixture = JSONObject(ContractFixtures.request("track_action_reply"))
        initialize(fixture.getString("push_token"))
        val nid = fixture.getLong("notification_id")

        // The notification is in the shade, with the reply action built from the fixture.
        server.enqueue(ContractFixtures.response("categories_response").toMockResponse())
        server.enqueue(MockResponse().setResponseCode(204))
        val manager = categoryManager()
        manager.registerCategories()
        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID).setSmallIcon(android.R.drawable.ic_dialog_info)
        manager.applyActions(builder, context, nid = nid, categoryIdentifier = "offer_actions")
        val replyAction = replyOf(builder)
        val nm = context.getSystemService(NotificationManager::class.java)
        NotificationFactory.post(context, mapOf("notificationId" to nid.toString(), "title" to "T", "body" to "B"), null)
        assertTrue("posted before the reply", nm.activeNotifications.any { it.tag == nid.toString() })

        val received = mutableListOf<NotificationOpenedEvent>()
        EspressoNotify.onNotificationOpened { received.add(it) }

        // The system delivers what the user typed inside the intent of the reply action.
        val intent = Intent(context, EspressoActionReceiver::class.java).apply {
            putExtra("notification_id", nid)
            putExtra("action_id", fixture.getString("action_id"))
            signedFor(context, nid, actionId = fixture.getString("action_id"))
        }
        RemoteInput.addResultsToIntent(replyAction.remoteInputs!!, intent, Bundle().apply { putCharSequence(CategoryManager.KEY_REPLY, typed) })
        EspressoActionReceiver().onReceive(context, intent)

        // The app's listener has the text and the action.
        assertEquals(listOf(typed), received.map { it.replyText })
        assertEquals(listOf("reply"), received.map { it.actionId })
        // The notification is cancelled, so the reply spinner stops.
        assertNull(nm.activeNotifications.firstOrNull { it.tag == nid.toString() })

        // One event, shaped like the fixture, and no text in any request.
        assertEquals(EspressoApi.CATEGORIES, server.takeRequest().path)
        val track = server.takeRequest()
        assertEquals("/v1/notifications/track", track.path)
        val body = JSONObject(track.body.readUtf8())
        assertEquals(fixture.getString("event"), body.getString("event"))
        assertEquals("reply", body.getString("action_id"))
        assertEquals(nid, body.getLong("notification_id"))
        assertEquals(fixture.getString("push_token"), body.getString("push_token"))
        assertTrue("no key the fixture does not have: ${body.keys().asSequence().toList()}", body.keys().asSequence().all { fixture.has(it) })
        val raw = body.toString()
        assertFalse(raw.contains(typed))
        assertFalse(raw.contains("reply_text") || raw.contains("replyText"))
        // Nothing else was sent while the reply was handled: the categories request and the one event.
        assertEquals(2, server.requestCount)

        // No log line carries the text.
        assertTrue("no log line carries the typed text", ShadowLog.getLogs().none { it.msg.contains(typed) || (it.throwable?.message ?: "").contains(typed) })
    }

    private fun replyOf(builder: NotificationCompat.Builder): NotificationCompat.Action {
        val notification = builder.build()
        return (0 until NotificationCompat.getActionCount(notification)).map { NotificationCompat.getAction(notification, it)!! }
            .first { it.title == "Reply" }
    }

    private fun categoryManager(): CategoryManager {
        val store = InMemorySecureStore()
        val transport = HttpTransport(
            baseUrl = server.url("/").toString().trimEnd('/'),
            projectId = "pk_live_reply_fixture",
            client = OkHttpClient.Builder().build(),
        )
        return CategoryManager(transport, store)
    }
}
