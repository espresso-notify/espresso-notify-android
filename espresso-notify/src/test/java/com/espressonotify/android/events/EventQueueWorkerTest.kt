package com.espressonotify.android.events

import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.RequestSigner
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
 * NSDK-04 AC6 and G-B4 for the WorkManager worker: it sends through the transport of the initialized SDK, the one the
 * foreground requests use, so the signer of a project that requires signing signs the queued requests too (a worker with its
 * own unsigned transport was answered 401 forever). It schedules its own next run for the time the server asked for, and sends
 * nothing while the SDK is disabled or not initialized.
 *
 *  QW-1  The worker's request carries the signature headers of the SDK's signer and the SDK's push token.
 *  QW-2  After a 429 with `Retry-After: 30` the event stays and a delayed run is scheduled no sooner than 30 s ahead.
 *  QW-3  While the SDK is disabled the worker sends nothing and the queue is untouched.
 *  QW-4  Before `initialize` the worker sends nothing and the queue is untouched.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EventQueueWorkerTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()
    private val token = JSONObject(ContractFixtures.request("track_request")).getString("push_token")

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

    private fun initialize() {
        EspressoNotify.testRequestSigner = RequestSigner { _, path, _, _, builder ->
            builder.header("X-KM-Device-Id", "device-under-test")
            builder.header("X-KM-Signature", "signed:$path")
        }
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_worker", baseUrl = server.url("/").toString().trimEnd('/'), autoTrack = false),
            TestScope(UnconfinedTestDispatcher()),
        )
    }

    private fun queueOne() = EventQueue(context).enqueue(EventQueue.Entry(8123L, "opened", "token-queued-before", createdAt = System.currentTimeMillis()))

    private fun run(): androidx.work.ListenableWorker.Result =
        runBlocking { TestListenableWorkerBuilder<EventQueueWorker>(context).build().doWork() }

    @Test
    fun `QW-1 the worker sends through the SDK's signing transport with the SDK's token`() {
        initialize()
        queueOne()

        val result = run()

        assertEquals(androidx.work.ListenableWorker.Result.success(), result)
        val request = seen.single()
        assertEquals(EspressoApi.TRACK, request.path)
        assertEquals("device-under-test", request.getHeader("X-KM-Device-Id"))
        assertEquals("signed:${EspressoApi.TRACK}", request.getHeader("X-KM-Signature"))
        assertEquals("Bearer pk_live_worker", request.getHeader("Authorization"))
        assertEquals(token, JSONObject(request.body.readUtf8()).getString("push_token"))
        assertEquals(0, EventQueue(context).size())
    }

    @Test
    fun `QW-2 a 429 with Retry-After keeps the event and schedules a run no sooner than the wait`() {
        initialize()
        queueOne()
        answers.add(ContractFixtures.response("error_429_retry_after").toMockResponse())
        val before = System.currentTimeMillis()

        val result = run()

        assertEquals(androidx.work.ListenableWorker.Result.success(), result)
        assertEquals(1, EventQueue(context).size())
        val info = WorkManager.getInstance(context).getWorkInfosByTag(EventQueueWorker.TAG).get().single { it.state == WorkInfo.State.ENQUEUED }
        assertTrue("next run at ${info.nextScheduleTimeMillis - before} ms from now", info.nextScheduleTimeMillis - before >= 30_000)
    }

    @Test
    fun `QW-3 while the SDK is disabled the worker sends nothing and the queue is untouched`() {
        initialize()
        queueOne()
        EspressoNotify.disableSDK()

        run()

        assertEquals(0, seen.size)
        assertEquals(1, EventQueue(context).size())
    }

    @Test
    fun `QW-4 before initialize the worker sends nothing and the queue is untouched`() {
        queueOne()

        run()

        assertEquals(0, seen.size)
        assertEquals(1, EventQueue(context).size())
    }
}
