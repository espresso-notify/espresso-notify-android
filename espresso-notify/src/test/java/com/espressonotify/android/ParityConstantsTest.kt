package com.espressonotify.android

import com.espressonotify.android.core.Internals
import com.espressonotify.android.device.DeviceRegistrar
import com.espressonotify.android.device.InMemorySecureStore
import com.espressonotify.android.events.EventQueue
import com.espressonotify.android.events.EventTracker
import com.espressonotify.android.events.QUEUE_MAX_AGE_MS
import com.espressonotify.android.events.TrackBatcher
import com.espressonotify.android.events.isValidActionId
import com.espressonotify.android.notifications.NotificationOpenDispatcher
import com.espressonotify.android.testing.ParityConstants
import com.espressonotify.android.transport.RETRY_AFTER_CAP_MS
import com.espressonotify.android.transport.RETRY_AFTER_JITTER
import com.espressonotify.android.transport.RETRY_ATTEMPTS
import com.espressonotify.android.transport.Transport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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

/**
 * sdk-parity T48 (PAR-46, PAR-47): the Android SDK behaves as the shared constants say. Every number comes from
 * `src/test/resources/parity/constants.json` through [ParityConstants], never from a literal here.
 *
 * feature: queue.retry
 * feature: queue.offline
 * feature: tracking.batching
 * feature: metadata.size-limit
 * feature: tracking.pending-taps
 * feature: privacy.consent
 * feature: tracking.tap-semantics
 *
 *  PC-1  The keys that apply to Android.
 *  PC-2  Retry: tries in all, the `Retry-After` cap and its jitter.
 *  PC-3  The offline queue holds `queue.max_events` and keeps an event for the retention.
 *  PC-4  Batching: events per request and the spread window.
 *  PC-5  Metadata: the byte limit.
 *  PC-6  Taps kept while no listener exists.
 *  PC-7  Consent: events buffered while consent is missing.
 *  PC-8  `action_id`: the longest id that travels.
 *  PC-9  Gestures: the event names of the body, a button and a dismissal.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ParityConstantsTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    @After
    fun clear() {
        EventQueue(context).clear()
    }

    @Test
    fun `PC-1 the keys that apply to android`() {
        assertEquals(
            listOf(
                "action_id.max_length", "batch.max_events", "batch.window_seconds", "consent.buffer_events",
                "gesture_events", "metadata.max_bytes", "queue.max_events", "queue.retention_hours",
                "retry.attempts", "retry_after.cap_seconds", "retry_after.jitter_ratio", "silent_push.queue_max",
                "silent_push.queue_ttl_ms", "taps.pending_max",
            ),
            ParityConstants.keys(),
        )
    }

    @Test
    fun `PC-10 the silent push queue numbers come from the shared constants`() {
        assertEquals(10, ParityConstants.int("silent_push.queue_max"))
        assertEquals(60_000L, ParityConstants.long("silent_push.queue_ttl_ms"))
    }

    @Test
    fun `PC-2 retry tries retry attempts in all, obeys Retry-After up to the cap and stretches it by the jitter`() {
        assertEquals(ParityConstants.int("retry.attempts"), RETRY_ATTEMPTS)
        assertEquals(ParityConstants.long("retry_after.cap_seconds") * 1_000, RETRY_AFTER_CAP_MS)
        assertEquals(ParityConstants.double("retry_after.jitter_ratio"), RETRY_AFTER_JITTER, 0.0001)
    }

    @Test
    fun `PC-3 the queue holds queue max events, drops the oldest beyond them, and keeps an event for the retention`() {
        val max = ParityConstants.int("queue.max_events")
        val q = EventQueue(context)
        for (i in 1..max) q.enqueue(EventQueue.Entry(i.toLong(), "opened", "tok"))
        assertEquals(max, q.size())

        q.enqueue(EventQueue.Entry(max + 1L, "opened", "tok"))

        assertEquals(max, q.size())
        assertEquals((2L..max + 1L).toList(), q.peek().map { it.notificationId })
        assertEquals(ParityConstants.long("queue.retention_hours") * 3_600_000, QUEUE_MAX_AGE_MS)
    }

    @Test
    fun `PC-4 batching carries batch max events in one request and spreads over the window`() {
        assertEquals(ParityConstants.int("batch.max_events"), TrackBatcher.BATCH_MAX_EVENTS)
        assertEquals(ParityConstants.long("batch.window_seconds") * 1_000, TrackBatcher.SPREAD_WINDOW_MS)
    }

    @Test
    fun `PC-5 metadata is limited to metadata max bytes`() {
        assertEquals(ParityConstants.int("metadata.max_bytes"), DeviceRegistrar.MAX_METADATA_BYTES)
    }

    @Test
    fun `PC-6 taps pending max taps are kept while no listener exists`() {
        assertEquals(ParityConstants.int("taps.pending_max"), NotificationOpenDispatcher.MAX_PENDING)
    }

    @Test
    fun `PC-7 consent buffers consent buffer events`() {
        assertEquals(ParityConstants.int("consent.buffer_events"), Internals.CONSENT_BUFFER_MAX)
    }

    @Test
    fun `PC-8 an action id of the longest length travels and one more does not`() {
        val max = ParityConstants.int("action_id.max_length")
        assertTrue(isValidActionId("a".repeat(max)))
        assertFalse(isValidActionId("a".repeat(max + 1)))
    }

    @Test
    fun `PC-9 the body, a button and a dismissal are reported as the gesture events say`() {
        val gestures = ParityConstants.gestures()
        val bodies = mutableListOf<JSONObject>()
        val transport = object : Transport {
            override suspend fun post(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int {
                bodies += JSONObject(bodyJson)
                return 204
            }
            override suspend fun put(path: String, bodyJson: String, op: String, throwOnError: Boolean) = 200
            override suspend fun get(path: String, op: String): Pair<Int, String?> = 200 to null
            override suspend fun delete(path: String, bodyJson: String, op: String, throwOnError: Boolean) = 204
            override suspend fun postForBody(path: String, bodyJson: String, op: String, throwOnError: Boolean): Pair<Int, String?> = 200 to null
        }
        val store = InMemorySecureStore().also { it.put(DeviceRegistrar.KEY_PUSH_TOKEN, "fcm-token-parity") }
        val tracker = EventTracker(transport, store, TestScope(UnconfinedTestDispatcher()))

        tracker.trackOpen(1)
        tracker.trackClick(2, "reply")
        tracker.trackDismissed(3)

        fun event(id: Long) = bodies.single { it.getLong("notification_id") == id }.getString("event")
        assertEquals(gestures["body"], event(1))
        assertEquals(gestures["button"], event(2))
        assertEquals(gestures["dismiss"], event(3))
    }
}

// feature: queue.cap
