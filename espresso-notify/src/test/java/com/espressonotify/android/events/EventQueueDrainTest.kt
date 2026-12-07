package com.espressonotify.android.events

import com.espressonotify.android.storage.AesGcmCipher
import com.espressonotify.android.testing.ContractFixtures
import javax.crypto.spec.SecretKeySpec
import com.espressonotify.android.testing.JsonAssertions.assertSameJson
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.HttpTransport
import com.espressonotify.android.transport.RequestSigner
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * NSDK-04 AC4 to AC6 and AC9 (G-B4, D-18): one pass over the offline queue drops what the server refuses for good, keeps and
 * backs off what can pass, honors `Retry-After`, expires an event after three days, keeps a lifecycle 404 for three tries (the
 * race with the register of its token), gives the events a unique `event_id`, and sends through the transport it is given (the
 * signing transport of the foreground). Answers and the body of an event come from the contract fixtures (AD-208).
 *
 *  QD-1   A 4xx other than 408 and 429 drops the event, and the events behind it are still sent.
 *  QD-2   408, 429, 500, 502 and 503 keep the event with one more attempt and a backoff.
 *  QD-3   A 429 with `Retry-After: 30` holds every queued event until then and ends the pass.
 *  QD-4   A network failure keeps the event and ends the pass.
 *  QD-5   A pass ends after three failures in a row.
 *  QD-6   An event older than three days is dropped unsent; one a minute short of three days is sent.
 *  QD-7   A lifecycle event answered 404 `unknown_device` is kept for three tries, then dropped; a track event is dropped at once.
 *  QD-8   A custom event goes with its `event_id` and no notification id; a lifecycle event with kind, from, to and `event_id`.
 *  QD-9   A delivery event is the body of the `track_request` fixture.
 *  QD-10  An event is sent with the push token the device has now, not the one it was queued with.
 *  QD-11  The requests go through the signer of the transport.
 *  QD-12 An event whose backoff has not ended waits, unless the pass is forced.
 *  QD-13 An entry of an earlier build (no creation time) is stamped, not expired.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EventQueueDrainTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var queue: EventQueue
    private val now = 1_700_000_000_000L
    private val token = JSONObject(ContractFixtures.request("track_request")).getString("push_token")
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()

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
        queue = EventQueue(context)
        queue.clear()
    }

    @After
    fun tearDown() {
        queue.clear()
        server.shutdown()
    }

    private fun transport(signer: RequestSigner? = null) =
        HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_drain", OkHttpClient(), signer)

    private fun drain(signer: RequestSigner? = null, currentToken: String? = token) =
        EventQueueDrain(queue, transport(signer), currentToken = { currentToken }, clock = { now }, random = { 0.5 })

    private fun entry(id: Long, event: String = "opened", createdAt: Long = now, attempts: Int = 0, notBefore: Long = 0L) =
        EventQueue.Entry(notificationId = id, event = event, pushToken = token, createdAt = createdAt, attempts = attempts, notBefore = notBefore)

    private fun lifecycle(id: String = "0a1b2c3d-0000-4000-8000-0000000000aa") = EventQueue.Entry(
        notificationId = 0L, event = "lifecycle:permission", pushToken = token, eventId = id,
        path = EspressoApi.LIFECYCLE, kind = "permission", from = "DENIED", to = "GRANTED", createdAt = now,
    )

    private fun answer(vararg r: MockResponse) { answers.addAll(r) }
    private fun fixture(name: String) = ContractFixtures.response(name).toMockResponse()
    private fun bodies(): List<JSONObject> = seen.map { JSONObject(it.body.readUtf8()) }
    private fun queued(): List<EventQueue.Entry> = queue.peek()

    @Test
    fun `QD-1 a 4xx other than 408 and 429 drops the event and the ones behind it are still sent`() = runTest {
        queue.enqueue(entry(1, "converted")); queue.enqueue(entry(2, "converted")); queue.enqueue(entry(3, "converted"))
        answer(fixture("error_403_device_mismatch"), fixture("error_400_invalid_sdk"))
        val before = EventQueue.dropped()

        val result = drain().run()

        assertEquals("the third event was sent after the two refusals", 3, seen.size)
        assertEquals(1, result.delivered)
        assertEquals(2, result.dropped)
        assertEquals(0, result.kept)
        assertTrue(queued().isEmpty())
        assertEquals("the drops are counted", before + 2, EventQueue.dropped())
    }

    @Test
    fun `QD-2 408, 429, 500, 502 and 503 keep the event with one more attempt and a backoff`() = runTest {
        for (status in listOf(408, 429, 500, 502, 503)) {
            queue.clear(); seen.clear(); answers.clear()
            queue.enqueue(entry(7))
            // OkHttp itself repeats a request that was answered 408 once, so the server says it twice.
            answer(MockResponse().setResponseCode(status), MockResponse().setResponseCode(status))

            val result = drain().run()

            val kept = queued().single()
            assertEquals("HTTP $status keeps the event", 1, result.kept)
            assertEquals(1, kept.attempts)
            // attempt 1 waits 5 s, jittered to between half and all of it; the die is 0.5, so 3.75 s
            assertEquals(now + 3_750, kept.notBefore)
        }
    }

    @Test
    fun `QD-3 a 429 with Retry-After holds every queued event until then and ends the pass`() = runTest {
        queue.enqueue(entry(1)); queue.enqueue(entry(2)); queue.enqueue(entry(3))
        answer(fixture("error_429_retry_after"))

        val result = drain().run()

        assertEquals("the pass ended at the 429", 1, seen.size)
        // Retry-After 30 s, stretched by 0..25% (the die is 0.5: 12.5%): 33.75 s
        val until = now + 33_750
        assertEquals(listOf(until, until, until), queued().map { it.notBefore })
        assertEquals(3, result.kept)
        assertEquals(until, result.nextDueAt)
    }

    @Test
    fun `QD-4 a network failure keeps the event and ends the pass`() = runTest {
        queue.enqueue(entry(1, "converted")); queue.enqueue(entry(2, "converted"))
        server.shutdown() // nothing listens any more: the connection is refused

        val result = drain().run()

        assertEquals(2, result.kept)
        assertEquals("the first event failed", 1, queued().first { it.notificationId == 1L }.attempts)
        assertEquals("the second was not tried", 0, queued().first { it.notificationId == 2L }.attempts)
    }

    @Test
    fun `QD-5 a pass ends after three failures in a row`() = runTest {
        for (id in 1L..5L) queue.enqueue(entry(id, "converted"))
        answer(*Array(5) { MockResponse().setResponseCode(500) })

        drain().run()

        assertEquals(3, seen.size)
        assertEquals(listOf(1, 1, 1, 0, 0), queued().sortedBy { it.notificationId }.map { it.attempts })
    }

    @Test
    fun `QD-6 an event older than three days is dropped unsent and one a minute short of three days is sent`() = runTest {
        val threeDays = 3L * 24 * 60 * 60 * 1000
        queue.enqueue(entry(1, createdAt = now - threeDays - 1_000))
        queue.enqueue(entry(2, createdAt = now - threeDays + 60_000))
        val before = EventQueue.dropped()

        val result = drain().run()

        assertEquals(1, seen.size)
        assertEquals(2, bodies().single().getLong("notification_id"))
        assertEquals(1, result.dropped)
        assertEquals(before + 1, EventQueue.dropped())
        assertTrue(queued().isEmpty())
    }

    @Test
    fun `QD-7 a lifecycle 404 unknown_device is kept for three tries and then dropped, a track one at once`() = runTest {
        queue.enqueue(lifecycle())
        repeat(3) { answer(fixture("error_404_unknown_device")) }

        drain().run(force = true)
        assertEquals("first try: kept", 1, queued().single().attempts)
        drain().run(force = true)
        assertEquals("second try: kept", 2, queued().single().attempts)
        val third = drain().run(force = true)
        assertTrue("third try: dropped", queued().isEmpty())
        assertEquals(1, third.dropped)
        assertEquals(3, seen.size)

        seen.clear()
        queue.enqueue(entry(9))
        answer(fixture("error_404_unknown_device"))
        drain().run(force = true)
        assertTrue("a track event answered 404 is dropped at the first try", queued().isEmpty())
    }

    @Test
    fun `QD-8 a custom event and a lifecycle event carry their event_id`() = runTest {
        val customId = "6f1d2c3b-7a41-4c0e-8b55-2f6a9d0c1e44"
        queue.enqueue(EventQueue.Entry(0L, "order.completed", token, eventId = customId, createdAt = now))
        queue.enqueue(lifecycle("0a1b2c3d-0000-4000-8000-0000000000bb"))

        drain().run()

        val (custom, life) = bodies()
        assertSameJson("""{"event":"order.completed","event_id":"$customId","push_token":"$token"}""", custom.toString())
        assertEquals("/v1/devices/lifecycle", seen.last().path)
        assertSameJson(
            """{"push_token":"$token","kind":"permission","from":"DENIED","to":"GRANTED","event_id":"0a1b2c3d-0000-4000-8000-0000000000bb"}""",
            life.toString(),
        )
    }

    @Test
    fun `QD-9 a delivery event is the body of the track fixture`() = runTest {
        queue.enqueue(entry(8123, "opened"))

        drain().run()

        val expected = JSONObject(ContractFixtures.request("track_request")).apply { remove("event_id") }
        assertSameJson(expected.toString(), bodies().single().toString())
        assertEquals(EspressoApi.TRACK, seen.single().path)
    }

    @Test
    fun `QD-10 an event is sent with the token the device has now`() = runTest {
        queue.enqueue(entry(1).copy(pushToken = "token-before-the-rotation"))

        drain(currentToken = token).run()

        assertEquals(token, bodies().single().getString("push_token"))
    }

    @Test
    fun `QD-11 the requests carry the signature of the transport's signer`() = runTest {
        queue.enqueue(entry(1)); queue.enqueue(lifecycle())
        val signer = RequestSigner { method, path, _, body, builder ->
            builder.header("X-KM-Signature", "sig:$method:$path:${body.length}")
            builder.header("X-KM-Device-Id", "device-under-test")
        }

        drain(signer).run()

        assertEquals(2, seen.size)
        for (request in seen) {
            assertEquals("device-under-test", request.getHeader("X-KM-Device-Id"))
            assertTrue(request.getHeader("X-KM-Signature")!!.startsWith("sig:POST:${request.path}:"))
        }
    }

    @Test
    fun `QD-12 an event whose backoff has not ended waits unless the pass is forced`() = runTest {
        queue.enqueue(entry(1, attempts = 2, notBefore = now + 60_000))

        drain().run()
        assertEquals("not due: nothing sent", 0, seen.size)
        assertEquals(1, queued().size)

        drain().run(force = true)
        assertEquals("forced: sent", 1, seen.size)
        assertTrue(queued().isEmpty())
    }

    @Test
    fun `QD-13 an entry of an earlier build is stamped with the time of the pass and not expired`() = runTest {
        // The legacy shape an earlier build wrote: a plain file with no creation time. The queue opens it through a cipher that
        // seals files (a unit test has no Android Keystore) and migrates it.
        queue = EventQueue(context, AesGcmCipher { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") })
        java.io.File(context.filesDir, "espresso_event_queue.json").writeText(
            """[{"notification_id":5,"event":"opened","push_token":"$token"}]""",
        )
        assertEquals(0L, queued().single().createdAt)
        answer(MockResponse().setResponseCode(500))

        drain().run()

        val kept = queued().single()
        assertEquals("stamped at the pass", now, kept.createdAt)
        assertEquals(1, kept.attempts)
    }
}
