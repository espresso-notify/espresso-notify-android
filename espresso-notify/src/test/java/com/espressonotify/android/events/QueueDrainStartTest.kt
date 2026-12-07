@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.events

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.testing.ContractFixtures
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * NSDK-04 AC3 and AC12 (T93): the persisted queue is replayed when the SDK starts and each time the app comes to the foreground,
 * and an `app_opened` event not sent within 30 minutes is dropped.
 *
 *  QS-1  `initialize` with a queued event schedules an immediate drain.
 *  QS-2  `initialize` with an empty queue schedules nothing.
 *  QS-3  Coming to the foreground (through the real process lifecycle) schedules an immediate drain, also with autoTrack off.
 *  QS-4  A disabled SDK, or one waiting for consent, schedules nothing at start or at the foreground.
 *  QS-5  Each foreground asks for one drain with no delay; requests of the same moment are one; an empty queue asks for none.
 *  QS-6  An `app_opened` older than 30 minutes is dropped unsent, one a minute short of 30 is sent.
 *  QS-7  Every other event keeps the 3-day limit: a 2-hour-old `opened` and custom event are sent, a 4-day-old one is dropped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class QueueDrainStartTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val token = JSONObject(ContractFixtures.request("track_request")).getString("push_token")
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()
    private val now = 1_700_000_000_000L

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build(),
        )
        server = MockWebServer().also {
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seen.add(request)
                    return MockResponse().setResponseCode(204)
                }
            }
            it.start()
        }
        EspressoNotify.reset()
        EventQueue(context).clear()
        // The app is not in the foreground when it starts: a test that brought it there must not leak into the next.
        (ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry).currentState = Lifecycle.State.CREATED
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EventQueue(context).clear()
        server.shutdown()
    }

    private fun queueOne(event: String = "opened", createdAt: Long = System.currentTimeMillis()) =
        EventQueue(context).enqueue(EventQueue.Entry(8123L, event, token, createdAt = createdAt))

    private fun initialize(requireConsent: Boolean = false, autoTrack: Boolean = false) = EspressoNotify.initialize(
        context,
        EspressoConfig(
            projectId = "pk_live_drain_start", baseUrl = server.url("/").toString().trimEnd('/'),
            requireConsent = requireConsent, autoTrack = autoTrack,
        ),
        TestScope(UnconfinedTestDispatcher()),
    )

    private fun drains(): List<WorkInfo> = WorkManager.getInstance(context).getWorkInfosByTag(EventQueueWorker.TAG).get()

    /** The app comes to the foreground: the process lifecycle starts, as the system does when the first Activity does. */
    private fun foreground() {
        val registry = ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry
        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
    }

    @Test
    fun `QS-1 initialize with a queued event schedules an immediate drain`() {
        queueOne()

        initialize()

        val work = drains().single()
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertEquals("no delay", 0L, work.initialDelayMillis)
    }

    @Test
    fun `QS-2 initialize with an empty queue schedules nothing`() {
        initialize()

        assertTrue(drains().isEmpty())
    }

    @Test
    fun `QS-3 the foreground schedules an immediate drain through the process lifecycle`() {
        initialize(autoTrack = false)
        assertTrue("nothing at start: the queue is empty", drains().isEmpty())
        queueOne()

        foreground()

        val work = drains().single()
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertEquals(0L, work.initialDelayMillis)
    }

    @Test
    fun `QS-4 a disabled SDK or one waiting for consent schedules nothing at start or at the foreground`() {
        queueOne()
        initialize(requireConsent = true)
        foreground()
        assertTrue("no consent: nothing at start or at the foreground", drains().isEmpty())

        EspressoNotify.setConsentGiven(true)
        EspressoNotify.disableSDK()
        val registry = ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry
        registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        assertTrue("disabled: nothing at the foreground", drains().isEmpty())
    }

    @Test
    fun `QS-5 each foreground asks for one drain with no delay`() = runTest {
        val asked = mutableListOf<Long>()
        var queued = true
        var time = 1_000L
        val trigger = QueueDrainTrigger(
            context = context,
            scope = TestScope(UnconfinedTestDispatcher()),
            mayCommunicate = { true },
            hasQueued = { queued },
            schedule = { _: Context, delay: Long -> asked += delay },
            clock = { time },
        )
        val owner = object : LifecycleOwner { override val lifecycle: Lifecycle = LifecycleRegistry(this) }

        trigger.onStart(owner)
        time += 500
        trigger.onStart(owner)   // the same moment: coalesced
        time += QueueDrainTrigger.COALESCE_MS
        trigger.onStart(owner)   // a later foreground
        queued = false
        time += QueueDrainTrigger.COALESCE_MS
        trigger.onStart(owner)   // an empty queue

        assertEquals("one request per moment, none for an empty queue, no delay", listOf(0L, 0L), asked)
    }

    private fun drain(queue: EventQueue) = EventQueueDrain(
        queue, HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_drain_start", OkHttpClient()),
        currentToken = { token }, clock = { now }, random = { 0.5 },
    )

    @Test
    fun `QS-6 an app_opened older than 30 minutes is dropped unsent and one a minute short of 30 is sent`() = runTest {
        val queue = EventQueue(context)
        val thirtyMinutes = 30L * 60 * 1000
        queue.enqueue(EventQueue.Entry(0L, "app_opened", token, createdAt = now - thirtyMinutes - 1_000))
        queue.enqueue(EventQueue.Entry(0L, "app_opened", token + "-2", createdAt = now - thirtyMinutes + 60_000))
        val before = EventQueue.dropped()

        val result = drain(queue).run()

        assertEquals("only the young one was sent", 1, seen.size)
        assertEquals("app_opened", JSONObject(seen.single().body.readUtf8()).getString("event"))
        assertEquals(1, result.dropped)
        assertEquals(before + 1, EventQueue.dropped())
        assertTrue(queue.peek().isEmpty())
    }

    @Test
    fun `QS-7 every other event keeps the 3-day limit`() = runTest {
        val queue = EventQueue(context)
        val twoHours = 2L * 60 * 60 * 1000
        val fourDays = 4L * 24 * 60 * 60 * 1000
        queue.enqueue(EventQueue.Entry(11L, "opened", token, createdAt = now - twoHours))
        queue.enqueue(EventQueue.Entry(0L, "order.completed", token, eventId = "6f1d2c3b-7a41-4c0e-8b55-2f6a9d0c1e44", createdAt = now - twoHours))
        queue.enqueue(EventQueue.Entry(12L, "opened", token, createdAt = now - fourDays))

        val result = drain(queue).run()

        val events = seen.map { JSONObject(it.body.readUtf8()).getString("event") }.sorted()
        assertEquals("the two young events went out, the 4-day-old one did not", listOf("opened", "order.completed"), events)
        assertEquals(1, result.dropped)
        assertEquals(2, result.delivered)
    }
}
