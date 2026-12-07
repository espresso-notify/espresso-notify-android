package com.espressonotify.android.events

import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.transport.EspressoApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Unit tests for [EventTracker] (AND-15 / #829).
 *
 * Design note — coroutine synchronisation:
 * Tests wire [EventTracker] via [EspressoNotify.initialize] with an injected [testScope]
 * (`TestScope(UnconfinedTestDispatcher())`). Inside `testScope.runTest { }` the
 * `UnconfinedTestDispatcher` starts child coroutines eagerly, and [MockWebServer] lets
 * the test assert on the real HTTP payload after `server.takeRequest()`.
 *
 * This mirrors the pattern used in [EspressoActionReceiverTest] (AND-13/#827) and
 * [NotificationTapHandlerTest] (AND-14/#828).
 *
 * Acceptance criteria:
 *  TC-ET-1  trackOpen(nid) POSTs to /v1/notifications/track with event="opened" and notification_id.
 *  TC-ET-2  trackClick(nid) POSTs to /v1/notifications/track with event="clicked" and notification_id.
 *  TC-ET-3  trackClick(nid) sends no action field in the payload.
 *  TC-ET-4  trackConversion(id) POSTs to /v1/notifications/track with event="converted".
 *  TC-ET-5  trackConversion(id) sends no value field in the payload.
 *  TC-ET-6  All track* calls include push_token from the store.
 *  TC-ET-7  track* is a no-op (no HTTP call) when push_token is absent from store.
 *  TC-ET-8  track* swallows transport errors — never throws (SH-5 / D18 silent best-effort).
 *  TC-ET-9  onError callback is invoked when transport returns non-2xx (error path via throwOnError=false
 *           means status is checked in caller — but track* uses throwOnError=false so errors are silent;
 *           this test verifies the onError plumbing via a throwing transport fake).
 *  TC-ET-10 Sending the same (notification_id, event, push_token) twice results in two HTTP calls
 *           (dedup is server-side ON CONFLICT — client does not suppress duplicates for retry safety).
 *  TC-ET-11 trackClick without an action does not include "action" field in payload.
 *  TC-ET-12 trackConversion without a value does not include "value" field in payload.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EventTrackerTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        EspressoNotify.reset()
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        server.shutdown()
    }

    private fun initWithServer(onError: ((Throwable) -> Unit)? = null) {
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_tracker_test",
                baseUrl = server.url("/").toString().trimEnd('/'),
                onError = onError,
            ),
            testScope,
        )
        // Pre-seed push token so EventTracker can build the track payload.
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-track-test")
    }

    // =========================================================================
    // TC-ET-1 — trackOpen posts event="opened" + notification_id
    // =========================================================================

    @Test
    fun `TC-ET-1 trackOpen posts opened event with correct notification_id`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.devices.trackOpen(42L)

            val req = server.takeRequest()
            assertEquals("Path must be TRACK", EspressoApi.TRACK, req.path)
            val body = req.body.readUtf8()
            assertTrue("Payload must contain event=opened", body.contains("\"event\":\"opened\""))
            assertTrue("Payload must contain notification_id=42", body.contains("\"notification_id\":42"))
        }

    // =========================================================================
    // TC-ET-2 — trackClick posts event="clicked" + notification_id
    // =========================================================================

    @Test
    fun `TC-ET-2 trackClick posts clicked event with correct notification_id`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.devices.trackClick(99L)

            val req = server.takeRequest()
            assertEquals("Path must be TRACK", EspressoApi.TRACK, req.path)
            val body = req.body.readUtf8()
            assertTrue("Payload must contain event=clicked", body.contains("\"event\":\"clicked\""))
            assertTrue("Payload must contain notification_id=99", body.contains("\"notification_id\":99"))
        }

    // =========================================================================
    // TC-ET-3 — trackClick sends no action field (the server ignores it; T40, NSDK-10 AC4)
    // =========================================================================

    @Test
    fun `TC-ET-3 trackClick sends no action field in the payload`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.devices.trackClick(7L)

            val req = server.takeRequest()
            val body = req.body.readUtf8()
            assertTrue("Payload must contain event=clicked", body.contains("\"event\":\"clicked\""))
            assertTrue("Payload must contain notification_id=7", body.contains("\"notification_id\":7"))
            assertTrue("Payload must NOT contain an action field", !body.contains("\"action\""))
        }

    // =========================================================================
    // TC-ET-4 — trackConversion posts event="converted"
    // =========================================================================

    @Test
    fun `TC-ET-4 trackConversion posts converted event with correct notification_id`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.trackConversion("55")

            val req = server.takeRequest()
            assertEquals("Path must be TRACK", EspressoApi.TRACK, req.path)
            val body = req.body.readUtf8()
            assertTrue("Payload must contain event=converted", body.contains("\"event\":\"converted\""))
            assertTrue("Payload must contain notification_id=55", body.contains("\"notification_id\":55"))
        }

    // =========================================================================
    // TC-ET-5 — trackConversion sends no value field (the server ignores it; T40, NSDK-10 AC4)
    // =========================================================================

    @Test
    fun `TC-ET-5 trackConversion sends no value field in the payload`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.trackConversion("3")

            val req = server.takeRequest()
            val body = req.body.readUtf8()
            assertTrue("Payload must contain event=converted", body.contains("\"event\":\"converted\""))
            assertTrue("Payload must contain notification_id=3", body.contains("\"notification_id\":3"))
            assertTrue("Payload must NOT contain a value field", !body.contains("\"value\""))
        }

    // =========================================================================
    // TC-ET-6 — All track* calls include push_token from store
    // =========================================================================

    @Test
    fun `TC-ET-6 track events include push_token from store`() =
        testScope.runTest {
            initWithServer()
            // Enqueue 3 responses for 3 track calls
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.devices.trackOpen(1L)
            EspressoNotify.devices.trackClick(2L)
            EspressoNotify.trackConversion("3")

            // All three must carry the push_token
            for (i in 1..3) {
                val req = server.takeRequest()
                val body = req.body.readUtf8()
                assertTrue(
                    "Request $i must carry push_token",
                    body.contains("\"push_token\":\"fcm-token-track-test\""),
                )
            }
        }

    // =========================================================================
    // TC-ET-7 — no-op when push_token absent from store
    // =========================================================================

    @Test
    fun `TC-ET-7 track is a no-op when push_token is absent from store`() =
        testScope.runTest {
            initWithServer()
            // Remove the pre-seeded token
            SharedPreferencesSecureStore(context).remove("push_token")

            EspressoNotify.devices.trackOpen(1L)
            EspressoNotify.devices.trackClick(2L)
            EspressoNotify.trackConversion("3")

            // No request must arrive (all 3 fire-and-forget coroutines return early).
            assertEquals("No HTTP request expected when push_token absent", 0, server.requestCount)
        }

    // =========================================================================
    // TC-ET-8 — swallows transport errors — never throws (SH-5 / D18)
    // =========================================================================

    @Test
    fun `TC-ET-8 track swallows 5xx errors and never throws`() =
        testScope.runTest {
            initWithServer()
            // Server returns 500 — should be swallowed silently (throwOnError=false in EventTracker).
            server.enqueue(MockResponse().setResponseCode(500))

            val result = runCatching { EspressoNotify.devices.trackOpen(1L) }

            assertTrue("trackOpen must not throw even on 5xx (SH-5)", result.isSuccess)
            // Consume the request so MockWebServer doesn't complain on shutdown.
            server.takeRequest()
        }

    // =========================================================================
    // TC-ET-9 — onError is invoked when the transport throws (network failure)
    // =========================================================================

    @Test
    fun `TC-ET-9 onError callback receives transport IOException on network failure`() =
        testScope.runTest {
            val latch = CountDownLatch(1)
            var errorCaptured: Throwable? = null
            initWithServer(onError = { t ->
                errorCaptured = t
                latch.countDown()
            })
            // Disconnect immediately so OkHttp throws an IOException during the request.
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

            EspressoNotify.devices.trackOpen(1L)

            // OkHttp IO threads are real, not controlled by the test dispatcher. Block until
            // the IOException propagates to onError (or 2 s elapses on heavily loaded CI).
            val received = latch.await(2L, TimeUnit.SECONDS)
            assertTrue("onError must be invoked within 2 s when transport throws IOException", received)
            assertNotNull("onError must be invoked when transport throws IOException", errorCaptured)
        }

    // =========================================================================
    // TC-ET-10 — duplicate calls result in two HTTP posts (server-side dedup)
    // =========================================================================

    @Test
    fun `TC-ET-10 duplicate trackOpen calls each result in a separate HTTP POST`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.devices.trackOpen(42L)
            EspressoNotify.devices.trackOpen(42L)

            val req1 = server.takeRequest()
            val req2 = server.takeRequest()

            assertEquals("Both must POST to TRACK", EspressoApi.TRACK, req1.path)
            assertEquals("Both must POST to TRACK", EspressoApi.TRACK, req2.path)
            assertTrue("First body must have notification_id=42", req1.body.readUtf8().contains("\"notification_id\":42"))
            assertTrue("Second body must have notification_id=42", req2.body.readUtf8().contains("\"notification_id\":42"))
        }

    // =========================================================================
    // TC-ET-11 — trackClick without action omits "action" field
    // =========================================================================

    @Test
    fun `TC-ET-11 trackClick without action does not include action field in payload`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.devices.trackClick(10L) // no action argument

            val req = server.takeRequest()
            val body = req.body.readUtf8()
            assertTrue("body must not contain action key", !body.contains("\"action\""))
        }

    // =========================================================================
    // TC-ET-12 — trackConversion without value omits "value" field
    // =========================================================================

    @Test
    fun `TC-ET-12 trackConversion without value does not include value field in payload`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.trackConversion("10") // no value argument

            val req = server.takeRequest()
            val body = req.body.readUtf8()
            assertTrue("body must not contain value key", !body.contains("\"value\""))
        }
}

// feature: tracking.conversion
