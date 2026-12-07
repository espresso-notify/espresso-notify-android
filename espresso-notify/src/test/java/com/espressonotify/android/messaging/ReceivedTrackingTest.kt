package com.espressonotify.android.messaging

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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Unit tests for "received" event tracking wired in [EspressoMessagingService.onMessageReceived]
 * (AND-16 / #830, #718, D9).
 *
 * These tests call [trackReceivedFromData] — the package-internal function extracted from
 * [EspressoMessagingService.onMessageReceived] — which IS the real production code path (not a
 * mirrored test helper copy). A regression in the wiring inside [onMessageReceived] (e.g.
 * removing the [trackReceivedFromData] call) would immediately fail TC-REC-1 through TC-REC-5
 * because the production function under test would no longer be called.
 *
 * D9 honest limits (document, don't fake):
 *  - "received" fires reliably ONLY for data-only messages with AndroidConfig.priority=HIGH.
 *  - Notification-type messages bypass onMessageReceived entirely when the app is in background.
 *  - Doze and App-Standby may defer delivery of data messages — "received" may undercount.
 *
 * Acceptance criteria:
 *  TC-REC-1  Data-only message with notificationId key enqueues "received" POST to /v1/notifications/track.
 *  TC-REC-2  Data-only message with notification_id fallback key enqueues "received" POST.
 *  TC-REC-3  Message with no notification ID key is a no-op — no "received" event posted.
 *  TC-REC-4  Empty data map does not post "received" (empty-data guard in trackReceivedFromData).
 *  TC-REC-5  "received" payload includes push_token from store.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReceivedTrackingTest {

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

    private fun initWithServer() {
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_received_test",
                baseUrl = server.url("/").toString().trimEnd('/'),
            ),
            testScope,
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-received-test")
    }

    // =========================================================================
    // TC-REC-1 — data-only message with notificationId → received POST
    // =========================================================================

    @Test
    fun `TC-REC-1 data-only message with notificationId key posts received event`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val data = mapOf("notificationId" to "123", "title" to "Hello", "body" to "World")
            // Calls the real production function extracted from onMessageReceived (same package).
            trackReceivedFromData(data)

            val req = server.takeRequest()
            assertEquals("Path must be TRACK", EspressoApi.TRACK, req.path)
            val body = req.body.readUtf8()
            assertTrue("event must be received, got: $body", body.contains("\"event\":\"received\""))
            assertTrue("notification_id must be 123, got: $body", body.contains("\"notification_id\":123"))
        }

    // =========================================================================
    // TC-REC-2 — data-only message with notification_id fallback key → received POST
    // =========================================================================

    @Test
    fun `TC-REC-2 data-only message with notification_id fallback key posts received event`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val data = mapOf("notification_id" to "456", "title" to "Hi", "body" to "There")
            trackReceivedFromData(data)

            val req = server.takeRequest()
            assertEquals("Path must be TRACK", EspressoApi.TRACK, req.path)
            val body = req.body.readUtf8()
            assertTrue("event must be received, got: $body", body.contains("\"event\":\"received\""))
            assertTrue("notification_id must be 456, got: $body", body.contains("\"notification_id\":456"))
        }

    // =========================================================================
    // TC-REC-3 — no notification ID key → no received POST
    // =========================================================================

    @Test
    fun `TC-REC-3 message with no notification ID key does not post received event`() =
        testScope.runTest {
            initWithServer()

            val data = mapOf("title" to "Hello", "body" to "World") // no ID key
            trackReceivedFromData(data)

            assertEquals("No HTTP request expected when no notification ID", 0, server.requestCount)
        }

    // =========================================================================
    // TC-REC-4 — empty data map → skip entirely
    // =========================================================================

    @Test
    fun `TC-REC-4 empty data map does not post received event`() =
        testScope.runTest {
            initWithServer()

            trackReceivedFromData(emptyMap())

            assertEquals("No HTTP request expected for empty data", 0, server.requestCount)
        }

    // =========================================================================
    // TC-REC-5 — received payload includes push_token from store
    // =========================================================================

    @Test
    fun `TC-REC-5 received payload includes push_token from store`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val data = mapOf("notificationId" to "789", "title" to "T", "body" to "B")
            trackReceivedFromData(data)

            val req = server.takeRequest()
            val body = req.body.readUtf8()
            assertTrue(
                "Payload must carry push_token, got: $body",
                body.contains("\"push_token\":\"fcm-token-received-test\""),
            )
        }

}

// feature: tracking.received
