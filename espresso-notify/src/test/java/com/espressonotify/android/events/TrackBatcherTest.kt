@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.events

import com.espressonotify.android.device.InMemorySecureStore
import com.espressonotify.android.notifications.LifecycleRecorder
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.JsonAssertions.assertSameJson
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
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
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * NSDK-04 AC7 and AC9 (G-S4, G-29): `received` and `dismissed` events go in batches through
 * `POST /v1/notifications/track/batch` with a random spread of up to 30 seconds, a lone event goes to the single route, a
 * server without the batch route is served by single requests, and the device lifecycle events take the queue. The batch body
 * and the per-event answer are the contract fixtures `track_batch_request.json` and `track_batch_response.json` (AD-208).
 *
 *  TB-1  Three due delivery events are one request whose body is the fixture's first three events (no `event_id`).
 *  TB-2  45 events go as 20, 20 and 5; 21 events as 20 and one single request.
 *  TB-3  Events that are not batched (`converted`, `app_opened`, custom) each go to the single route.
 *  TB-4  The spread is a random 0 up to 30 s: `received` and `dismissed` wait it, `opened` and `clicked` do not.
 *  TB-5  A bare 404 on the batch route sends the events one by one and stops asking for the batch route; a 404
 *        `unknown_device` is a refusal, not a missing route.
 *  TB-6  The fixture's answer rejects the fifth event `invalid_event`: it is dropped, the other four are delivered.
 *  TB-7  A `rate_limited` rejection with `retry_after` keeps the event; a whole batch that fails keeps all of them.
 *  TB-8  A device lifecycle event is queued with an `event_id` and not posted; without a queue it is posted at once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TrackBatcherTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var queue: EventQueue
    private val now = 1_700_000_000_000L
    private val batchFixture = JSONObject(ContractFixtures.request("track_batch_request"))
    private val token = batchFixture.getString("push_token")
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()
    private val batchAnswers = ConcurrentLinkedQueue<MockResponse>()

    @Before
    fun setUp() {
        TrackBatcher.resetBatchRoute()
        server = MockWebServer().also {
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seen.add(request)
                    val queueForPath = if (request.path == EspressoApi.TRACK_BATCH) batchAnswers else answers
                    return queueForPath.poll() ?: MockResponse().setResponseCode(204)
                }
            }
            it.start()
        }
        queue = EventQueue(context)
        queue.clear()
    }

    @After
    fun tearDown() {
        TrackBatcher.resetBatchRoute()
        queue.clear()
        server.shutdown()
    }

    private fun transport() = HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_batch", OkHttpClient())
    private fun drain(at: Long = now) =
        EventQueueDrain(queue, transport(), currentToken = { token }, clock = { at }, random = { 0.5 })

    private fun entry(id: Long, event: String, notBefore: Long = 0L) =
        EventQueue.Entry(id, event, token, createdAt = now, notBefore = notBefore)

    private fun paths() = seen.map { it.path }
    private fun batchBodies() = seen.filter { it.path == EspressoApi.TRACK_BATCH }.map { JSONObject(it.body.clone().readUtf8()) }

    /** The notification ids that reached the server, whether in a batch or alone. */
    private fun sentIds(): Set<Long> = seen.flatMap { request ->
        val body = JSONObject(request.body.clone().readUtf8())
        if (request.path == EspressoApi.TRACK_BATCH) {
            (0 until body.getJSONArray("events").length()).map { body.getJSONArray("events").getJSONObject(it).getLong("notification_id") }
        } else {
            listOf(body.getLong("notification_id"))
        }
    }.toSet()

    @Test
    fun `TB-1 three due delivery events are one request with the fixture's events`() = runTest {
        val items = batchFixture.getJSONArray("events")
        for (i in 0 until 3) {
            val item = items.getJSONObject(i)
            queue.enqueue(entry(item.getLong("notification_id"), item.getString("event")))
        }

        val result = drain().run()

        assertEquals(listOf(EspressoApi.TRACK_BATCH), paths())
        val expected = JSONObject().put("push_token", token).put("events", JSONArray().apply {
            for (i in 0 until 3) put(JSONObject(items.getJSONObject(i).toString()).apply { remove("event_id") })
        })
        assertSameJson(expected.toString(), batchBodies().single().toString())
        assertEquals(3, result.delivered)
        assertEquals(0, result.kept)
    }

    @Test
    fun `TB-2 events go in runs of at most 20 and a lone one goes to the single route`() = runTest {
        for (id in 1L..45L) queue.enqueue(entry(id, "received"))
        drain().run()
        assertEquals("45 events", listOf(20, 20, 5), batchBodies().map { it.getJSONArray("events").length() })

        seen.clear(); queue.clear()
        for (id in 1L..21L) queue.enqueue(entry(id, "dismissed"))
        drain().run()
        assertEquals("21 events", listOf(EspressoApi.TRACK_BATCH, EspressoApi.TRACK), paths())
        assertEquals(20, batchBodies().single().getJSONArray("events").length())
    }

    @Test
    fun `TB-3 events that are not batched each go to the single route`() = runTest {
        queue.enqueue(entry(5, "converted"))
        queue.enqueue(entry(0, "app_opened"))
        queue.enqueue(EventQueue.Entry(0, "order.completed", token, eventId = "6f1d2c3b-7a41-4c0e-8b55-2f6a9d0c1e44", createdAt = now))
        queue.enqueue(entry(8, "received")); queue.enqueue(entry(9, "received"))

        drain().run()

        assertEquals(1, batchBodies().size)
        assertEquals(2, batchBodies().single().getJSONArray("events").length())
        assertEquals("the three others went alone", 3, paths().count { it == EspressoApi.TRACK })
    }

    @Test
    fun `TB-4 the spread is a random 0 to 30 s that received and dismissed wait and opened and clicked do not`() = runTest {
        assertEquals(0L, TrackBatcher.spreadDelayMs { 0.0 })
        assertEquals(15_000L, TrackBatcher.spreadDelayMs { 0.5 })
        assertEquals(29_999L, TrackBatcher.spreadDelayMs { 0.999999 })

        val scheduled = mutableListOf<Long>()
        val store = InMemorySecureStore().apply { put("push_token", token) }
        val tracker = EventTracker(
            transport(), store, TestScope(UnconfinedTestDispatcher()), context = context,
            clock = { now }, random = { 0.5 }, schedule = { _, delay -> scheduled.add(delay) },
        )

        tracker.trackReceived(11); tracker.trackDismissed(12); tracker.trackOpen(13); tracker.trackClick(14)

        val byId = queue.peek().associateBy { it.notificationId }
        assertEquals("received waits the spread", now + 15_000, byId.getValue(11).notBefore)
        assertEquals("dismissed waits the spread", now + 15_000, byId.getValue(12).notBefore)
        assertEquals("opened goes at once", 0L, byId.getValue(13).notBefore)
        assertEquals("clicked goes at once", 0L, byId.getValue(14).notBefore)
        assertEquals(listOf(15_000L, 15_000L, 0L, 0L), scheduled)

        // before the spread ends only the two that go at once are sent, together with nothing else
        drain(at = now + 14_999).run()
        assertEquals(setOf(13L, 14L), sentIds())
        seen.clear()
        drain(at = now + 15_000).run()
        assertEquals("the two delayed ones went in one batch", listOf(EspressoApi.TRACK_BATCH), paths())
    }

    @Test
    fun `TB-5 a bare 404 on the batch route sends events one by one and stops asking for the route`() = runTest {
        for (id in 1L..3L) queue.enqueue(entry(id, "received"))
        batchAnswers.add(MockResponse().setResponseCode(404).setBody("404 page not found"))

        val first = drain().run()

        assertEquals(listOf(EspressoApi.TRACK_BATCH, EspressoApi.TRACK, EspressoApi.TRACK, EspressoApi.TRACK), paths())
        assertEquals("no event is lost", 3, first.delivered)
        assertFalse(TrackBatcher.batchRouteAvailable())

        seen.clear()
        for (id in 4L..6L) queue.enqueue(entry(id, "received"))
        drain().run()
        assertEquals("the next pass does not ask for the batch route", listOf(EspressoApi.TRACK, EspressoApi.TRACK, EspressoApi.TRACK), paths())
    }

    @Test
    fun `TB-5b a 404 unknown_device on the batch route is a refusal and the route stays available`() = runTest {
        for (id in 1L..2L) queue.enqueue(entry(id, "received"))
        batchAnswers.add(ContractFixtures.response("error_404_unknown_device").toMockResponse())

        val result = drain().run()

        assertEquals(listOf(EspressoApi.TRACK_BATCH), paths())
        assertEquals(2, result.dropped)
        assertTrue(TrackBatcher.batchRouteAvailable())
    }

    @Test
    fun `TB-6 the event the fixture's answer rejects is dropped and the other four are delivered`() = runTest {
        for (id in 1L..5L) queue.enqueue(entry(id, "received"))
        batchAnswers.add(ContractFixtures.response("track_batch_response").toMockResponse())

        val result = drain().run()

        assertEquals(4, result.delivered)
        assertEquals(1, result.dropped)
        assertEquals(0, result.kept)
    }

    @Test
    fun `TB-7 a rate_limited rejection keeps the event and a failed batch keeps all of them`() = runTest {
        for (id in 1L..2L) queue.enqueue(entry(id, "received"))
        batchAnswers.add(
            MockResponse().setResponseCode(200).setBody(
                """{"recorded":1,"rejected":1,"results":[{"index":0,"status":"recorded"},{"index":1,"status":"rejected","code":"rate_limited","retry_after":20}]}""",
            ),
        )

        val limited = drain().run()

        val kept = queue.peek().single()
        assertEquals(2L, kept.notificationId)
        assertEquals(1, kept.attempts)
        assertEquals("Retry-After 20 s stretched by 12.5%", now + 22_500, kept.notBefore)
        assertEquals(1, limited.delivered)

        queue.clear(); seen.clear()
        for (id in 1L..3L) queue.enqueue(entry(id, "received"))
        batchAnswers.add(MockResponse().setResponseCode(503))
        drain().run()
        assertEquals(listOf(1, 1, 1), queue.peek().map { it.attempts })
    }

    @Test
    fun `TB-8 a lifecycle event is queued with an event_id and not posted, and posted at once without a queue`() = runTest {
        val store = InMemorySecureStore().apply { put("push_token", token) }
        val tracker = EventTracker(transport(), store, TestScope(UnconfinedTestDispatcher()), context = context, clock = { now }, schedule = { _, _ -> })
        val recorder = LifecycleRecorder(transport(), store, queued = tracker::trackLifecycle)

        recorder.recordLifecycle("permission", "DENIED", "GRANTED")

        assertEquals("nothing was posted", 0, server.requestCount)
        val entry = queue.peek().single()
        assertEquals(EspressoApi.LIFECYCLE, entry.path)
        assertEquals("permission", entry.kind)
        assertEquals("DENIED", entry.from)
        assertEquals("GRANTED", entry.to)
        assertTrue("an event_id of 8 to 64 URL-safe characters", Regex("^[A-Za-z0-9_-]{8,64}$").matches(entry.eventId!!))

        // The same recorder without a queue (the unit-test path) posts straight away.
        val direct = LifecycleRecorder(transport(), store)
        direct.recordLifecycle("permission", "GRANTED", "DENIED")
        assertEquals(1, server.requestCount)
        assertEquals(EspressoApi.LIFECYCLE, seen.single().path)
    }
}

// feature: tracking.batching
