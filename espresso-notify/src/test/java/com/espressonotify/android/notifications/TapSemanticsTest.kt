package com.espressonotify.android.notifications

import android.content.Intent
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.JsonAssertions.assertSameJson
import com.espressonotify.android.testing.signedFor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * PAR-18 and PAR-19: a tap on the body of a notification is one `opened` and no `clicked`; a tap on an action button is one
 * `clicked` that carries the button's `action_id` and no `opened`. The expected `clicked` body is the contract fixture
 * `track_clicked_action.json`, which the backend generates from its own request struct.
 *
 * feature: tracking.tap-semantics
 *
 *  TS-1  A body tap sends exactly one request: `opened`, with no `action_id`.
 *  TS-2  A button on the broadcast path (the receiver) sends exactly one request: the fixture's `clicked` with `action_id`.
 *  TS-3  A button that opens the app (the launcher intent carries the action id) sends exactly one request, the same `clicked`.
 *  TS-4  An action id the server would refuse (empty, over 64 characters, a control character) sends the `clicked` without
 *        `action_id`, so the click still counts; 64 characters are sent whole.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TapSemanticsTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())
    private val fixtureText = ContractFixtures.request("track_clicked_action")
    private val fixture = JSONObject(fixtureText)
    private val notificationId = fixture.getLong("notification_id")
    private val buttonId = fixture.getString("action_id")

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EspressoNotify.reset()
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_tap_semantics", baseUrl = server.url("/").toString().trimEnd('/')),
            scope,
        )
        SharedPreferencesSecureStore(context).put("push_token", fixture.getString("push_token"))
        ChannelManager.ensure(context)
        repeat(6) { server.enqueue(MockResponse().setResponseCode(204)) }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        server.shutdown()
    }

    /** The track bodies that reached the server, in order. */
    private fun sent(): List<JSONObject> {
        val bodies = mutableListOf<JSONObject>()
        while (true) {
            val request = server.takeRequest(200, TimeUnit.MILLISECONDS) ?: break
            assertEquals("/v1/notifications/track", request.path)
            bodies += JSONObject(request.body.readUtf8())
        }
        return bodies
    }

    private fun buttonBroadcast(actionId: String): Intent =
        Intent(context, EspressoActionReceiver::class.java).apply {
            putExtra("notification_id", notificationId)
            putExtra("action_id", actionId)
            signedFor(context, notificationId, actionId = actionId)
        }

    @Test
    fun `TS-1 a body tap is one opened and no clicked`() {
        NotificationTapHandler.handle(Intent().putExtra("notificationId", notificationId).signedFor(context, notificationId))

        val bodies = sent()
        assertEquals(1, bodies.size)
        assertEquals("opened", bodies.single().getString("event"))
        assertEquals(notificationId, bodies.single().getLong("notification_id"))
        assertFalse("a body tap has no action id", bodies.single().has("action_id"))
    }

    @Test
    fun `TS-2 a button on the receiver is one clicked with the action id and no opened`() {
        EspressoActionReceiver().onReceive(context, buttonBroadcast(buttonId))

        val bodies = sent()
        assertEquals(1, bodies.size)
        assertSameJson(fixtureText, bodies.single().toString(), ignoring = setOf("event_id"))
    }

    @Test
    fun `TS-3 a button that opens the app is one clicked with the action id and no opened`() {
        val intent = Intent().putExtra("notificationId", notificationId).putExtra("action_id", buttonId)
            .signedFor(context, notificationId, actionId = buttonId)

        val result = NotificationTapHandler.handle(intent)

        assertEquals(buttonId, result!!.actionId)
        val bodies = sent()
        assertEquals(1, bodies.size)
        assertSameJson(fixtureText, bodies.single().toString(), ignoring = setOf("event_id"))
    }

    @Test
    fun `TS-4a an action id of 64 characters is sent whole`() {
        val sixtyFour = "a".repeat(64)
        EspressoActionReceiver().onReceive(context, buttonBroadcast(sixtyFour))

        assertEquals(sixtyFour, sent().single().getString("action_id"))
    }

    @Test
    fun `TS-4b an action id the server would refuse is left out and the click still counts`() {
        val refused = listOf("", "a".repeat(65), "buy\nnow", "buy\u0000", "buy‮now")
        for (actionId in refused) {
            EspressoActionReceiver().onReceive(context, buttonBroadcast(actionId))
        }

        // An empty action id is no button for the receiver (it needs a non-null id, and the empty string is one).
        val bodies = sent()
        assertTrue("one request per refused id: ${bodies.size}", bodies.size == refused.size)
        bodies.forEach {
            assertEquals("clicked", it.getString("event"))
            assertEquals(notificationId, it.getLong("notification_id"))
            assertFalse("no action_id: $it", it.has("action_id"))
        }
    }
}
