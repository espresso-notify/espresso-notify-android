@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.events

import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.device.InMemorySecureStore
import com.espressonotify.android.storage.SharedPreferencesSecureStore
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
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * NSDK-04 AC8 and AC9 (G-S3, G-28, G-29) and NSDK-10 for `trackEvent`, `trackConversion`, `flush` and `queueStats`, with the
 * validation of the React Native SDK (`trackEvent`: 1 to 64 letters, digits, `_`, `.`, `:`, `-`, starting with a letter or a
 * digit, and not one of the six delivery names; `trackConversion`: a positive integer in digits). The bodies are read against
 * the `track_request` contract fixture (AD-208).
 *
 *  CE-1  Valid names are sent as the fixture's body without a notification id, with an `event_id`.
 *  CE-2  Invalid names send nothing and reach onError.
 *  CE-3  The six delivery names are refused.
 *  CE-4  Every call gets its own `event_id` of the shape the server accepts, and a retry keeps it.
 *  CE-5  The same custom event twice is two queue entries, not one.
 *  CE-6  trackConversion sends `converted` with the notification id and no amount; anything else is refused.
 *  CE-7  Consent and disableSDK gate the calls.
 *  CE-8  flush sends what waits, whatever its wait, and sends nothing while the SDK is disabled.
 *  CE-9  queueStats counts what waits and what was dropped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CustomEventsTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val testScope = TestScope(UnconfinedTestDispatcher())
    private val fixture = JSONObject(ContractFixtures.request("track_request"))
    private val token = fixture.getString("push_token")
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()
    private val errors = mutableListOf<Throwable>()
    private val eventIdShape = Regex("^[A-Za-z0-9_-]{8,64}$")

    @Before
    fun setUp() {
        server = MockWebServer().also {
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seen.add(request)
                    return answers.poll() ?: MockResponse().setResponseCode(204)
                }
            }
            it.start()
        }
        EspressoNotify.reset()
        EventQueue(context).clear()
        SharedPreferencesSecureStore(context).apply { wipe(); putCommit("push_token", token) }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EventQueue(context).clear()
        server.shutdown()
    }

    private fun initialize(requireConsent: Boolean = false) {
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_events", baseUrl = server.url("/").toString().trimEnd('/'), autoTrack = false,
                requireConsent = requireConsent, onError = { synchronized(errors) { errors.add(it) } },
            ),
            testScope,
        )
    }

    private fun bodies() = seen.map { JSONObject(it.body.clone().readUtf8()) }

    /** The track calls are fire-and-forget on an IO thread: waits (up to 5 s) until the server has seen [count] requests. */
    private fun awaitSeen(count: Int) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (seen.size < count && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals("requests that reached the server", count, seen.size)
    }

    /** Gives a request that would be sent time to arrive, so that "nothing was sent" proves something. */
    private fun settle() = Thread.sleep(400)

    @Test
    fun `CE-1 valid names are sent as the fixture's body without a notification id and with an event_id`() {
        initialize()
        val valid = listOf("signed_up", "order.completed", "a", "A", "9lives", "a".repeat(64), "step:1-done_ok.v2", "Opened", "converted2")

        valid.forEach { EspressoNotify.trackEvent(it) }

        awaitSeen(valid.size)
        // the requests may arrive in another order than they were made
        val byName = bodies().associateBy { it.getString("event") }
        valid.map { it to byName.getValue(it) }.forEach { (name, body) ->
            // The fixture names an event_id of its own; the SDK makes a new one for every call.
            val expected = JSONObject(fixture.toString()).apply { remove("notification_id"); remove("event_id"); put("event", name) }
            val actual = JSONObject(body.toString()).apply { remove("event_id") }
            assertSameJson(expected.toString(), actual.toString(), message = name)
            assertTrue("event_id of \"$name\"", eventIdShape.matches(body.getString("event_id")))
        }
        assertTrue(seen.all { it.path == EspressoApi.TRACK })
    }

    @Test
    fun `CE-2 invalid names send nothing and reach onError`() {
        initialize()
        val invalid = listOf("", " ", "a".repeat(65), "_lead", "-lead", ".lead", ":lead", "has space", "tab\there", "acaoção", "emoji😀", "a/b", "a,b", "a\nb")

        invalid.forEach { EspressoNotify.trackEvent(it) }

        settle()
        assertEquals("nothing was sent", 0, seen.size)
        assertEquals("every refusal reached onError", invalid.size, errors.size)
        assertTrue(errors.all { it is IllegalArgumentException })
    }

    @Test
    fun `CE-3 the six names of the delivery lifecycle are refused`() {
        initialize()
        val reserved = listOf("opened", "clicked", "received", "dismissed", "converted", "app_opened")

        reserved.forEach { EspressoNotify.trackEvent(it) }

        settle()
        assertEquals(0, seen.size)
        assertEquals(reserved.size, errors.size)
    }

    @Test
    fun `CE-4 every call gets its own event_id and a retry keeps it`() = runTest {
        val tracker = EventTracker(
            HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_events", OkHttpClient()),
            InMemorySecureStore().apply { put("push_token", token) }, TestScope(UnconfinedTestDispatcher()), context = context,
            schedule = { _, _ -> },
        )
        tracker.trackEvent("order.completed"); tracker.trackEvent("order.completed")
        val ids = EventQueue(context).peek().map { it.eventId!! }
        assertEquals(2, ids.toSet().size)
        assertTrue(ids.all { eventIdShape.matches(it) })

        // The first send fails with a 503; the second pass sends the same event_id again.
        answers.add(MockResponse().setResponseCode(503)); answers.add(MockResponse().setResponseCode(503))
        val drain = EventQueueDrain(EventQueue(context), HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_events", OkHttpClient()), { token })
        drain.run()
        seen.clear()
        drain.run(force = true)
        assertEquals(ids.toSet(), bodies().map { it.getString("event_id") }.toSet())
    }

    @Test
    fun `CE-5 the same custom event twice is two queue entries`() = runTest {
        val tracker = EventTracker(
            HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_events", OkHttpClient()),
            InMemorySecureStore().apply { put("push_token", token) }, TestScope(UnconfinedTestDispatcher()), context = context,
            schedule = { _, _ -> },
        )

        tracker.trackEvent("order.completed"); tracker.trackEvent("order.completed"); tracker.trackEvent("order.completed")

        assertEquals(3, EventQueue(context).size())
    }

    @Test
    fun `CE-6 trackConversion sends converted with the notification id and no amount`() {
        initialize()

        EspressoNotify.trackConversion("8123")

        awaitSeen(1)
        val expected = JSONObject(fixture.toString()).apply { remove("event_id"); put("event", "converted") }
        assertSameJson(expected.toString(), bodies().single().toString())
        assertTrue("no amount and no event_id", !bodies().single().has("value") && !bodies().single().has("event_id"))

        seen.clear(); errors.clear()
        val refused = listOf("", "abc", "0", "-5", " 12", "12 ", "1e3", "0x1F", "12.5", "+7", "99999999999999999999", "٤٢")
        refused.forEach { EspressoNotify.trackConversion(it) }
        settle()
        assertEquals("nothing sent for a value that is no notification id", 0, seen.size)
        assertEquals(refused.size, errors.size)

        EspressoNotify.trackConversion("007")
        awaitSeen(1)
        assertEquals(7L, bodies().single().getLong("notification_id"))
    }

    @Test
    fun `CE-7 consent and disableSDK gate trackEvent and trackConversion`() {
        initialize(requireConsent = true)

        EspressoNotify.trackEvent("signed_up")
        EspressoNotify.trackConversion("55")
        settle()
        assertEquals("no consent: nothing leaves", 0, seen.size)

        EspressoNotify.setConsentGiven(true)
        awaitSeen(2)
        assertEquals(setOf("signed_up", "converted"), bodies().map { it.getString("event") }.toSet())

        seen.clear()
        EspressoNotify.disableSDK()
        EspressoNotify.trackEvent("after_disable")
        EspressoNotify.trackConversion("56")
        settle()
        assertEquals(0, seen.size)
    }

    @Test
    fun `CE-8 flush sends what waits whatever its wait and nothing while the SDK is disabled`() = testScope.runTest {
        initialize()
        val queue = EventQueue(context)
        val future = System.currentTimeMillis() + 3_600_000
        queue.enqueue(EventQueue.Entry(11, "converted", token, createdAt = System.currentTimeMillis(), attempts = 3, notBefore = future))
        queue.enqueue(EventQueue.Entry(0, "order.completed", token, eventId = "6f1d2c3b-7a41-4c0e-8b55-2f6a9d0c1e44", createdAt = System.currentTimeMillis(), notBefore = future))

        EspressoNotify.disableSDK()
        EspressoNotify.flush()
        assertEquals("disabled: nothing is sent", 0, seen.size)
        assertEquals(2, queue.size())

        EspressoNotify.enableSDK()
        EspressoNotify.flush()

        assertEquals(2, seen.size)
        assertEquals(0, queue.size())
    }

    @Test
    fun `CE-9 queueStats counts what waits and what was dropped`() = testScope.runTest {
        initialize()
        val queue = EventQueue(context)
        val now = System.currentTimeMillis()
        queue.enqueue(EventQueue.Entry(21, "converted", token, createdAt = now, notBefore = now + 3_600_000))
        queue.enqueue(EventQueue.Entry(22, "converted", token, createdAt = now, notBefore = now + 3_600_000))
        val before = EspressoNotify.queueStats()
        assertEquals(2, before.pending)

        answers.add(ContractFixtures.response("error_403_device_mismatch").toMockResponse())
        EspressoNotify.flush()

        val after = EspressoNotify.queueStats()
        assertEquals("one event was refused for good and dropped; the other was delivered", 0, after.pending)
        assertEquals(before.dropped + 1, after.dropped)
        assertNotEquals(before.dropped, after.dropped)
    }
}

// feature: tracking.custom-event
