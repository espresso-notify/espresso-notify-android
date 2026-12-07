package com.espressonotify.android.notifications

import android.app.NotificationManager
import android.content.Intent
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Unit tests for [EspressoDismissReceiver] dismissed tracking (AND-16 / #830, #740).
 *
 * Acceptance criteria:
 *  TC-DR-1  onReceive posts event="dismissed" to /v1/notifications/track with correct notification_id.
 *  TC-DR-2  onReceive is a no-op (no HTTP call) when notification_id extra is absent (< 0).
 *  TC-DR-3  onReceive never throws even when Espresso is not initialized (D18 crash-safety).
 *  TC-DR-4  onReceive never propagates exceptions from inside the try block (D18 crash-safety).
 *  TC-DR-4b The catch branch in onReceive IS exercised: when the try block throws (e.g. NPE from
 *           a null intent), the exception is forwarded to EspressoConfig.onError and not re-thrown.
 *  TC-DR-5  Dismiss payload includes push_token from store.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EspressoDismissReceiverTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        EspressoNotify.reset()
        ChannelManager.ensure(context)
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
                projectId = "pk_live_dismiss_test",
                baseUrl = server.url("/").toString().trimEnd('/'),
                onError = onError,
            ),
            testScope,
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-dismiss-test")
    }

    private fun buildDismissIntent(nid: Long?): Intent =
        Intent(context, EspressoDismissReceiver::class.java).apply {
            nid?.let { putExtra("notification_id", it) }
        }

    // =========================================================================
    // TC-DR-1 — dismissed event is posted to /v1/notifications/track
    // =========================================================================

    @Test
    fun `TC-DR-1 onReceive posts dismissed event with correct notification_id`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val receiver = EspressoDismissReceiver()
            receiver.onReceive(context, buildDismissIntent(nid = 77L))

            val req = server.takeRequest()
            assertEquals("Path must be TRACK", EspressoApi.TRACK, req.path)
            val body = req.body.readUtf8()
            assertTrue(
                "Payload must contain event=dismissed, got: $body",
                body.contains("\"event\":\"dismissed\""),
            )
            assertTrue(
                "Payload must contain notification_id=77, got: $body",
                body.contains("\"notification_id\":77"),
            )
        }

    // =========================================================================
    // TC-DR-2 — no-op when notification_id extra is absent
    // =========================================================================

    @Test
    fun `TC-DR-2 onReceive is a no-op when notification_id extra is absent`() =
        testScope.runTest {
            initWithServer()

            val receiver = EspressoDismissReceiver()
            val intent = Intent(context, EspressoDismissReceiver::class.java)
            // deliberately omit notification_id
            val result = runCatching { receiver.onReceive(context, intent) }
            assertTrue("onReceive must not throw when notification_id is absent", result.isSuccess)
            assertEquals("No HTTP request expected for missing nid", 0, server.requestCount)
        }

    // =========================================================================
    // TC-DR-3 — D18: never throws when Espresso is not initialized
    // =========================================================================

    @Test
    fun `TC-DR-3 onReceive never throws when Espresso is not initialized`() {
        // EspressoNotify.reset() in setUp — devices is NotInitializedDevices
        val receiver = EspressoDismissReceiver()
        val intent = buildDismissIntent(nid = 1L)
        val result = runCatching { receiver.onReceive(context, intent) }
        assertTrue(
            "onReceive must never throw even before EspressoNotify.initialize() (D18)",
            result.isSuccess,
        )
    }

    // =========================================================================
    // TC-DR-4 — D18: never propagates exceptions from inside the try block
    // =========================================================================

    @Test
    fun `TC-DR-4 onReceive is crash-safe and never propagates exceptions from inside the try block`() =
        testScope.runTest {
            var errorCaptured: Throwable? = null
            initWithServer(onError = { errorCaptured = it })
            server.enqueue(MockResponse().setResponseCode(500))

            val receiver = EspressoDismissReceiver()
            val result = runCatching { receiver.onReceive(context, buildDismissIntent(nid = 99L)) }
            assertTrue(
                "onReceive must never propagate any exception (D18 crash-safety)",
                result.isSuccess,
            )
        }

    // =========================================================================
    // TC-DR-4b — receiverSafeBlock catch branch is actually exercised → onError
    // =========================================================================

    /**
     * TC-DR-4 (server 500) does not reach the catch branch because [EventTracker] uses
     * `throwOnError=false` — 500 is silently consumed inside the coroutine. This companion
     * test directly calls [receiverSafeBlock] — the package-internal function that powers
     * [EspressoDismissReceiver.onReceive]'s crash-safety — with a block that throws, and
     * verifies:
     *  1. The exception is forwarded to [com.espressonotify.android.core.EspressoConfig.onError].
     *  2. The exception is never re-thrown (D18 crash-safety).
     *
     * This mirrors the pattern used by TC-10 in [EspressoMessagingServiceTest], which tests
     * [com.espressonotify.android.messaging.safeBlock] directly for the same reason.
     */
    @Test
    fun `TC-DR-4b receiverSafeBlock catch branch routes exception to onError and never rethrows (D18 real catch path)`() {
        var errorCaptured: Throwable? = null
        initWithServer(onError = { errorCaptured = it })

        val bomb = RuntimeException("D18 dismiss receiver catch-branch test")

        // Calls the real package-internal receiverSafeBlock that EspressoDismissReceiver uses.
        val result = runCatching {
            receiverSafeBlock { throw bomb }
        }

        assertTrue(
            "receiverSafeBlock must not propagate the exception (D18)",
            result.isSuccess,
        )
        assertEquals(
            "onError must receive the original exception via EspressoNotify.config",
            bomb,
            errorCaptured,
        )
    }

    // =========================================================================
    // TC-DR-5 — Dismiss payload includes push_token from store
    // =========================================================================

    @Test
    fun `TC-DR-5 dismissed payload includes push_token from store`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val receiver = EspressoDismissReceiver()
            receiver.onReceive(context, buildDismissIntent(nid = 33L))

            val req = server.takeRequest()
            val body = req.body.readUtf8()
            assertTrue(
                "Payload must carry push_token, got: $body",
                body.contains("\"push_token\":\"fcm-token-dismiss-test\""),
            )
        }

    // =========================================================================
    // TC-DR-6 — group summary is cancelled when the last individual notification
    //           in the group is dismissed (AND-32 / #892 phantom-summary fix)
    // =========================================================================

    /**
     * Posts two notifications so the group summary exists, then simulates dismissal of both
     * individual notifications one by one. After dismissing the last one the group summary must
     * be absent from the shade.
     *
     * Rationale: Android fires deleteIntent AFTER removing the notification from the shade.
     * [EspressoDismissReceiver] must therefore query the NotificationManager for remaining
     * individual notifications (tag != SUMMARY_TAG, group == GROUP_KEY) and cancel the summary
     * when none are left.
     */
    @Test
    fun `TC-DR-6 group summary is cancelled when the last individual notification is dismissed`() {
        val nm = context.getSystemService(NotificationManager::class.java)

        // Post two individual notifications (each call also posts/updates the summary).
        val data1 = mapOf("notificationId" to "201", "title" to "A", "body" to "1")
        val data2 = mapOf("notificationId" to "202", "title" to "B", "body" to "2")
        NotificationFactory.post(context, data1, null)
        NotificationFactory.post(context, data2, null)

        // Verify summary exists before any dismissal.
        val summaryBefore = nm.activeNotifications.firstOrNull { it.tag == NotificationFactory.SUMMARY_TAG }
        assertTrue("Summary must exist after posting two notifications", summaryBefore != null)

        val receiver = EspressoDismissReceiver()

        // Simulate the system removing notification 201 from the shade, then firing deleteIntent.
        nm.cancel("201", 201)
        receiver.onReceive(context, buildDismissIntent(nid = 201L))

        // One individual notification (202) remains — summary must still be present.
        val summaryAfterFirst = nm.activeNotifications.firstOrNull { it.tag == NotificationFactory.SUMMARY_TAG }
        assertTrue(
            "Summary must still be present after first dismissal (202 still active)",
            summaryAfterFirst != null,
        )

        // Simulate the system removing notification 202 from the shade, then firing deleteIntent.
        nm.cancel("202", 202)
        receiver.onReceive(context, buildDismissIntent(nid = 202L))

        // No individual notifications remain — summary must be cancelled.
        val summaryAfterLast = nm.activeNotifications.firstOrNull { it.tag == NotificationFactory.SUMMARY_TAG }
        assertNull(
            "Summary must be cancelled when the last individual notification is dismissed",
            summaryAfterLast,
        )
    }

    // =========================================================================
    // TC-DR-7 — group summary is NOT cancelled when other individual notifications
    //           still remain in the shade (no premature summary removal)
    // =========================================================================

    @Test
    fun `TC-DR-7 group summary is NOT cancelled when other individual notifications remain`() {
        val nm = context.getSystemService(NotificationManager::class.java)

        // Post three individual notifications.
        NotificationFactory.post(context, mapOf("notificationId" to "301", "title" to "A", "body" to "x"), null)
        NotificationFactory.post(context, mapOf("notificationId" to "302", "title" to "B", "body" to "y"), null)
        NotificationFactory.post(context, mapOf("notificationId" to "303", "title" to "C", "body" to "z"), null)

        val receiver = EspressoDismissReceiver()

        // Dismiss only the first notification — two remain.
        nm.cancel("301", 301)
        receiver.onReceive(context, buildDismissIntent(nid = 301L))

        val summaryStillPresent = nm.activeNotifications.firstOrNull { it.tag == NotificationFactory.SUMMARY_TAG }
        assertTrue(
            "Summary must NOT be cancelled when other individual notifications remain (302, 303)",
            summaryStillPresent != null,
        )
    }
}

// feature: tracking.dismissed
