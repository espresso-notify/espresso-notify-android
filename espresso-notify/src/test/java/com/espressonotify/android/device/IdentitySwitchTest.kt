package com.espressonotify.android.device

import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.events.EventQueue
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.transport.EspressoApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * NPA-17 (Q12): a user switch is one `identify` call, and what is pending for the previous user is sent before it, through the
 * public facade of a running SDK. What a failed switch does, and what is deleted, is the amendment of AD-299 and AD-300
 * ([FailClosedSwitchTest] covers it in full).
 *
 * feature: identity.identify
 *
 *  SW-1  switch with events in the offline queue (one still waiting for its spread): they are sent first, then one identify,
 *        no unregister, then the lifecycle event from the old to the new user.
 *  SW-2  an event tracked right before the switch, not yet written or sent, goes before the identify.
 *  SW-3  a queued event the server cannot take now does not block the switch and is deleted.
 *  SW-4  a switch the server refuses leaves the device anonymous, after one unregister.
 *  SW-5  an anonymous device and the same user again force nothing out of the queue.
 *  SW-6  a logout before the switch still works and the next identify is one call.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IdentitySwitchTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()
    private val failing = ConcurrentHashMap<String, Int>()
    private val token = "fcm-token-switch-0001"
    private val userA = "user-1001"
    private val userB = "user-2002"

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
                    return MockResponse().setResponseCode(failing[request.path] ?: 204)
                }
            }
            it.start()
        }
        EspressoNotify.reset()
        EventQueue(context).clear()
        SharedPreferencesSecureStore(context).wipe()
        SharedPreferencesSecureStore(context).put(DeviceRegistrar.KEY_PUSH_TOKEN, token)
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EventQueue(context).clear()
        SharedPreferencesSecureStore(context).wipe()
        server.shutdown()
    }

    private fun initialize(scope: CoroutineScope) = EspressoNotify.initialize(
        context,
        EspressoConfig(projectId = "pk_live_switch", baseUrl = server.url("/").toString().trimEnd('/'), autoTrack = false),
        scope,
    )

    private fun queueEventsOfTheCurrentUser() {
        val now = System.currentTimeMillis()
        EventQueue(context).enqueue(
            EventQueue.Entry(0, "order.completed", token, eventId = "6f1d2c3b-7a41-4c0e-8b55-2f6a9d0c1e44", createdAt = now),
        )
        // A `received` report still waiting for its random spread.
        EventQueue(context).enqueue(EventQueue.Entry(8123, "received", token, createdAt = now, notBefore = now + 30_000))
    }

    private fun paths() = seen.map { it.path }

    private fun body(request: RecordedRequest) = JSONObject(request.body.clone().readUtf8())

    private fun externalIdOf(request: RecordedRequest) = body(request).getJSONObject("user").getString("external_id")

    private val unconfined = TestScope(UnconfinedTestDispatcher())

    @Test
    fun `SW-1 a switch sends the pending events first and then one identify`() = unconfined.runTest {
        initialize(unconfined)
        EspressoNotify.devices.identify(userA)
        seen.clear()
        queueEventsOfTheCurrentUser()

        EspressoNotify.devices.identify(userB)

        val requests = seen.toList()
        val identifyAt = requests.indexOfFirst { it.path == EspressoApi.IDENTIFY }
        val sentBefore = requests.take(identifyAt)
        assertEquals("the queued events go before the identify: ${paths()}", true, sentBefore.isNotEmpty())
        val events = sentBefore.flatMap { r ->
            val json = body(r)
            json.optJSONArray("events")?.let { list -> (0 until list.length()).map { list.getJSONObject(it).getString("event") } }
                ?: listOf(json.getString("event"))
        }
        assertEquals(setOf("order.completed", "received"), events.toSet())
        assertEquals(listOf(EspressoApi.IDENTIFY, EspressoApi.LIFECYCLE), requests.drop(identifyAt).map { it.path })
        assertEquals(false, paths().contains(EspressoApi.UNREGISTER))
        assertEquals(userB, externalIdOf(requests[identifyAt]))
        val lifecycle = body(requests[identifyAt + 1])
        assertEquals("identity", lifecycle.getString("kind"))
        assertEquals(userA, lifecycle.getString("from"))
        assertEquals(userB, lifecycle.getString("to"))
        assertEquals(0, EventQueue(context).size())
    }

    @Test
    fun `SW-2 an event tracked right before the switch is sent before the identify`() {
        val scope = TestScope(StandardTestDispatcher())
        scope.runTest {
            initialize(scope)
            EspressoNotify.devices.identify(userA)
            testScheduler.advanceUntilIdle()
            seen.clear()

            EspressoNotify.trackEvent("checkout.started") // launched, not run yet
            EspressoNotify.devices.identify(userB)

            assertEquals(listOf(EspressoApi.TRACK, EspressoApi.IDENTIFY), paths().take(2))
        }
    }

    @Test
    fun `SW-3 an event the server cannot take now is deleted and the switch goes on`() = unconfined.runTest {
        initialize(unconfined)
        EspressoNotify.devices.identify(userA)
        seen.clear()
        EventQueue(context).enqueue(
            EventQueue.Entry(0, "order.completed", token, eventId = "6f1d2c3b-7a41-4c0e-8b55-2f6a9d0c1e44", createdAt = System.currentTimeMillis()),
        )
        failing[EspressoApi.TRACK] = 500

        EspressoNotify.devices.identify(userB)

        assertEquals(listOf(EspressoApi.TRACK, EspressoApi.IDENTIFY, EspressoApi.LIFECYCLE), paths())
        assertEquals(0, EventQueue(context).size())
    }

    @Test
    fun `SW-4 a refused switch signs the previous user out after one unregister`() = unconfined.runTest {
        initialize(unconfined)
        EspressoNotify.devices.identify(userA)
        seen.clear()
        failing[EspressoApi.IDENTIFY] = 403

        try {
            EspressoNotify.devices.identify(userB)
            fail("a refused identify must throw")
        } catch (_: IllegalStateException) {
        }

        assertEquals(listOf(EspressoApi.IDENTIFY, EspressoApi.UNREGISTER, EspressoApi.LIFECYCLE), paths())
        assertEquals(token, body(seen.toList()[1]).getString("pushToken"))
        assertNull(SharedPreferencesSecureStore(context).get(DeviceIdentityManager.KEY_EXTERNAL_ID))
    }

    @Test
    fun `SW-5 an anonymous device and the same user force nothing out of the queue`() = unconfined.runTest {
        initialize(unconfined)
        queueEventsOfTheCurrentUser()

        EspressoNotify.devices.identify(userA)
        EspressoNotify.devices.identify(userA, metadata = mapOf("plan" to "pro"))

        assertEquals(listOf(EspressoApi.IDENTIFY, EspressoApi.LIFECYCLE, EspressoApi.IDENTIFY), paths())
        assertEquals(2, EventQueue(context).size())
    }

    @Test
    fun `SW-6 a logout before the switch still works`() = unconfined.runTest {
        initialize(unconfined)
        EspressoNotify.devices.identify(userA)
        seen.clear()

        EspressoNotify.devices.unregister()
        EspressoNotify.devices.identify(userB)

        assertEquals(listOf(EspressoApi.UNREGISTER, EspressoApi.LIFECYCLE, EspressoApi.IDENTIFY, EspressoApi.LIFECYCLE), paths())
    }
}

// feature: identity.identify
