package com.espressonotify.android.notifications

import android.app.NotificationManager
import android.content.Intent
import com.espressonotify.android.testing.signedFor
import androidx.core.app.NotificationManagerCompat
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.storage.SharedPreferencesSecureStore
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
 * Unit tests for [EspressoActionReceiver] (AND-13 / #827).
 *
 * Acceptance criteria:
 *  TC-AR-1  onReceive dispatches trackClick(nid, actionId) to EspressoNotify.devices — the SDK
 *           posts a "clicked" event to /v1/notifications/track.
 *  TC-AR-2  onReceive cancels the notification by (tag, id) so the shade entry is dismissed.
 *  TC-AR-3  onReceive is a no-op (does not throw) when notification_id is missing (<0) — guard.
 *  TC-AR-4  onReceive is a no-op (does not throw) when action_id extra is absent (null) — guard.
 *  TC-AR-5  onReceive never throws even when Espresso is not initialized (D18 crash-safety).
 *  TC-AR-6  onReceive never propagates an exception thrown inside the try block (D18 crash-safety).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EspressoActionReceiverTest {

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
                projectId = "pk_live_action_receiver_test",
                baseUrl = server.url("/").toString().trimEnd('/'),
                onError = onError,
            ),
            testScope,
        )
        // Pre-seed a push token so EventTracker can build the track payload.
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-action-test")
    }

    private fun buildActionIntent(nid: Long?, actionId: String?): Intent =
        Intent(context, EspressoActionReceiver::class.java).apply {
            nid?.let { putExtra("notification_id", it) }
            actionId?.let { putExtra("action_id", it) }
            if (nid != null && actionId != null) signedFor(context, nid, actionId = actionId)
        }

    // =========================================================================
    // TC-AR-1 — trackClick is dispatched: "clicked" event reaches the backend
    // =========================================================================

    @Test
    fun `TC-AR-1 onReceive dispatches trackClick and posts clicked event to backend`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val receiver = EspressoActionReceiver()
            val intent = buildActionIntent(nid = 42L, actionId = "buy")
            receiver.onReceive(context, intent)

            // UnconfinedTestDispatcher drives the fire-and-forget launch eagerly.
            val req = server.takeRequest()
            assertEquals("/v1/notifications/track", req.path)
            val body = req.body.readUtf8()
            assertTrue(
                "Payload must contain event=clicked, got: $body",
                body.contains("\"event\":\"clicked\""),
            )
            assertTrue(
                "Payload must NOT contain an action field, got: $body",
                !body.contains("\"action\""),
            )
        }

    // =========================================================================
    // TC-AR-2 — notification is cancelled from the shade (cancel by tag + id)
    // =========================================================================

    @Test
    fun `TC-AR-2 onReceive cancels the notification from the shade by tag and id`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val nid = 55L
            // Post a notification so we can verify it gets cancelled.
            val data = mapOf("notificationId" to nid.toString(), "title" to "T", "body" to "B")
            NotificationFactory.post(context, data, null)

            val nm = context.getSystemService(NotificationManager::class.java)
            val beforeCancel = nm.activeNotifications.firstOrNull { it.tag == nid.toString() }
            assertTrue("Notification must be active before onReceive", beforeCancel != null)

            val receiver = EspressoActionReceiver()
            val intent = buildActionIntent(nid = nid, actionId = "ack")
            receiver.onReceive(context, intent)

            val afterCancel = nm.activeNotifications.firstOrNull { it.tag == nid.toString() }
            assertNull("Notification must be cancelled after onReceive", afterCancel)
        }

    // =========================================================================
    // TC-AR-3 — guard: no-op when notification_id is missing (< 0)
    // =========================================================================

    @Test
    fun `TC-AR-3 onReceive is a no-op when notification_id extra is absent`() =
        testScope.runTest {
            initWithServer()

            val receiver = EspressoActionReceiver()
            // Intent without notification_id — getLongExtra defaults to -1L.
            val intent = Intent(context, EspressoActionReceiver::class.java).apply {
                putExtra("action_id", "buy")
                // deliberately omit notification_id
            }
            val result = runCatching { receiver.onReceive(context, intent) }
            assertTrue("onReceive must not throw when notification_id is absent", result.isSuccess)

            // No request should have been made to the backend.
            assertEquals("No HTTP request expected for missing nid", 0, server.requestCount)
        }

    // =========================================================================
    // TC-AR-4 — guard: no-op when action_id extra is absent (null)
    // =========================================================================

    @Test
    fun `TC-AR-4 onReceive is a no-op when action_id extra is absent`() =
        testScope.runTest {
            initWithServer()

            val receiver = EspressoActionReceiver()
            // Intent without action_id.
            val intent = Intent(context, EspressoActionReceiver::class.java).apply {
                putExtra("notification_id", 10L)
                // deliberately omit action_id
            }
            val result = runCatching { receiver.onReceive(context, intent) }
            assertTrue("onReceive must not throw when action_id is absent", result.isSuccess)

            assertEquals("No HTTP request expected for missing actionId", 0, server.requestCount)
        }

    // =========================================================================
    // TC-AR-5 — D18: never throws when Espresso is not initialized
    // =========================================================================

    @Test
    fun `TC-AR-5 onReceive never throws when Espresso is not initialized`() {
        // EspressoNotify.reset() already called in setUp() — devices is NotInitializedDevices here.
        val receiver = EspressoActionReceiver()
        val intent = buildActionIntent(nid = 1L, actionId = "reply")
        val result = runCatching { receiver.onReceive(context, intent) }
        assertTrue(
            "onReceive must never throw even before EspressoNotify.initialize() (D18)",
            result.isSuccess,
        )
    }

    // =========================================================================
    // TC-AR-6 — D18: never propagates exceptions thrown inside the try block
    // =========================================================================

    @Test
    fun `TC-AR-6 onReceive is crash-safe and never propagates exceptions from inside the try block`() =
        testScope.runTest {
            var errorCaptured: Throwable? = null
            initWithServer(onError = { errorCaptured = it })
            // Enqueue a server error so the transport throws internally — this exercises the
            // path where trackClick silently swallows the error via onError callback.
            server.enqueue(MockResponse().setResponseCode(500))

            val receiver = EspressoActionReceiver()
            val intent = buildActionIntent(nid = 99L, actionId = "close")
            // Must not throw regardless of what happens inside.
            val result = runCatching { receiver.onReceive(context, intent) }
            assertTrue(
                "onReceive must never propagate any exception (D18 crash-safety)",
                result.isSuccess,
            )
        }

    // =========================================================================
    // TC-AR-7 — group summary is cancelled when the last individual notification
    //           in the group is actioned (AND-32 / #892 phantom-summary fix)
    // =========================================================================

    /**
     * Posts two notifications so the group summary exists, then simulates action-tap on both
     * individual notifications one by one. [EspressoActionReceiver] already cancels the tapped
     * notification from the shade via [NotificationManagerCompat.cancel]. After the last
     * individual notification is actioned the group summary must also be cancelled.
     */
    @Test
    fun `TC-AR-7 group summary is cancelled when the last individual notification is actioned`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))

            val nm = context.getSystemService(NotificationManager::class.java)

            // Post two individual notifications (each call also posts/updates the summary).
            NotificationFactory.post(context, mapOf("notificationId" to "401", "title" to "A", "body" to "1"), null)
            NotificationFactory.post(context, mapOf("notificationId" to "402", "title" to "B", "body" to "2"), null)

            val summaryBefore = nm.activeNotifications.firstOrNull { it.tag == NotificationFactory.SUMMARY_TAG }
            assertTrue("Summary must exist after posting two notifications", summaryBefore != null)

            val receiver = EspressoActionReceiver()

            // Action-tap on notification 401 — receiver cancels it from the shade.
            receiver.onReceive(context, buildActionIntent(nid = 401L, actionId = "ack"))

            // 402 remains — summary must still be present.
            val summaryAfterFirst = nm.activeNotifications.firstOrNull { it.tag == NotificationFactory.SUMMARY_TAG }
            assertTrue(
                "Summary must still be present after first action (402 still active)",
                summaryAfterFirst != null,
            )

            // Action-tap on notification 402 — no individual notifications left.
            receiver.onReceive(context, buildActionIntent(nid = 402L, actionId = "ack"))

            val summaryAfterLast = nm.activeNotifications.firstOrNull { it.tag == NotificationFactory.SUMMARY_TAG }
            assertNull(
                "Summary must be cancelled when the last individual notification is actioned",
                summaryAfterLast,
            )
        }

    // =========================================================================
    // TC-AR-8 — group summary is NOT cancelled when other individual notifications
    //           still remain after an action tap
    // =========================================================================

    @Test
    fun `TC-AR-8 group summary is NOT cancelled when other individual notifications remain after action`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val nm = context.getSystemService(NotificationManager::class.java)

            // Post three individual notifications.
            NotificationFactory.post(context, mapOf("notificationId" to "501", "title" to "A", "body" to "x"), null)
            NotificationFactory.post(context, mapOf("notificationId" to "502", "title" to "B", "body" to "y"), null)
            NotificationFactory.post(context, mapOf("notificationId" to "503", "title" to "C", "body" to "z"), null)

            val receiver = EspressoActionReceiver()

            // Action-tap only on 501 — 502 and 503 remain.
            receiver.onReceive(context, buildActionIntent(nid = 501L, actionId = "buy"))

            val summaryStillPresent = nm.activeNotifications.firstOrNull { it.tag == NotificationFactory.SUMMARY_TAG }
            assertTrue(
                "Summary must NOT be cancelled when other individual notifications remain (502, 503)",
                summaryStillPresent != null,
            )
        }
}
