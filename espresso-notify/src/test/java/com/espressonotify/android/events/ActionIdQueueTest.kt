package com.espressonotify.android.events

import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.JsonAssertions.assertSameJson
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * PAR-16 and PAR-19 on the offline queue: the `action_id` of a button click survives the durable queue and goes out on both
 * routes, the single one (`track_clicked_action.json`) and the batch one.
 *
 * feature: tracking.tap-semantics
 *
 *  AQ-1  A queued click with an action id is written to the queue file and read back with it.
 *  AQ-2  The body of a single click entry is the `track_clicked_action.json` fixture; an `opened` entry has no `action_id`.
 *  AQ-3  A batch holding an `opened` and a `clicked` with an action id puts `action_id` on the click only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ActionIdQueueTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val fixtureText = ContractFixtures.request("track_clicked_action")
    private val fixture = JSONObject(fixtureText)
    private val token = fixture.getString("push_token")
    private val notificationId = fixture.getLong("notification_id")
    private val buttonId = fixture.getString("action_id")

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EventQueue(context).clear()
    }

    @After
    fun tearDown() {
        EventQueue(context).clear()
        server.shutdown()
    }

    @Test
    fun `AQ-1 the action id is kept by the queue file`() {
        val queue = EventQueue(context)
        queue.enqueue(EventQueue.Entry(notificationId, "clicked", token, actionId = buttonId, createdAt = 1L))

        val read = EventQueue(context).peek().single()

        assertEquals(buttonId, read.actionId)
        assertEquals("clicked", read.event)
    }

    @Test
    fun `AQ-2 the body of a click entry is the fixture and an opened entry has no action id`() {
        val click = EventQueue.Entry(notificationId, "clicked", token, actionId = buttonId, createdAt = 1L)
        assertSameJson(fixtureText, click.requestBody(token), ignoring = setOf("event_id"))

        val opened = EventQueue.Entry(notificationId, "opened", token, createdAt = 1L)
        assertFalse(JSONObject(opened.requestBody(token)).has("action_id"))
    }

    @Test
    fun `AQ-3 a batch puts the action id on the click only`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"results":[]}"""))
        val transport = HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_action_batch", OkHttpClient())
        val chunk = listOf(
            EventQueue.Entry(notificationId, "opened", token, createdAt = 1L),
            EventQueue.Entry(notificationId, "clicked", token, actionId = buttonId, createdAt = 1L),
        )

        TrackBatcher(transport).send(token, chunk) { error("the batch route answered, no single request is expected") }

        val request = server.takeRequest()
        assertEquals(EspressoApi.TRACK_BATCH, request.path)
        val events = JSONObject(request.body.readUtf8()).getJSONArray("events")
        assertEquals("opened", events.getJSONObject(0).getString("event"))
        assertFalse(events.getJSONObject(0).has("action_id"))
        assertEquals("clicked", events.getJSONObject(1).getString("event"))
        assertEquals(buttonId, events.getJSONObject(1).getString("action_id"))
    }
}
