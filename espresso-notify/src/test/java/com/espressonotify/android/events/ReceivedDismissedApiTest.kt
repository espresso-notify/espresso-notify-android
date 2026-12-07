@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.events

import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.JsonAssertions.assertSameJson
import com.espressonotify.android.transport.EspressoApi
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
 * The public calls `EspressoNotify.trackReceived` and `EspressoNotify.trackDismissed`, for an app that handles a push on its
 * own (the SDK reports both itself for every push it draws). The bodies are read against the `track_request` contract fixture.
 *
 * feature: tracking.received
 * feature: tracking.dismissed
 *
 *  RD-1  trackReceived sends `received` with the notification id as the fixture's body.
 *  RD-2  trackDismissed sends `dismissed` with the notification id as the fixture's body.
 *  RD-3  Before initialize both calls do nothing and never throw.
 *  RD-4  Consent and disableSDK gate both calls, and what waited for consent leaves once it is given.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReceivedDismissedApiTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val testScope = TestScope(UnconfinedTestDispatcher())
    private val fixture = JSONObject(ContractFixtures.request("track_request"))
    private val token = fixture.getString("push_token")
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()

    @Before
    fun setUp() {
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
                projectId = "pk_live_received", baseUrl = server.url("/").toString().trimEnd('/'), autoTrack = false,
                requireConsent = requireConsent,
            ),
            testScope,
        )
    }

    private fun bodies() = seen.map { JSONObject(it.body.clone().readUtf8()) }

    private fun awaitSeen(count: Int) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (seen.size < count && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals("requests that reached the server", count, seen.size)
    }

    private fun settle() = Thread.sleep(400)

    @Test
    fun `RD-1 trackReceived sends received with the notification id`() {
        initialize()

        EspressoNotify.trackReceived(8123)

        awaitSeen(1)
        val expected = JSONObject(fixture.toString()).apply { remove("event_id"); put("event", "received"); put("notification_id", 8123) }
        assertSameJson(expected.toString(), bodies().single().toString())
        assertEquals(EspressoApi.TRACK, seen.single().path)
    }

    @Test
    fun `RD-2 trackDismissed sends dismissed with the notification id`() {
        initialize()

        EspressoNotify.trackDismissed(8123)

        awaitSeen(1)
        val expected = JSONObject(fixture.toString()).apply { remove("event_id"); put("event", "dismissed"); put("notification_id", 8123) }
        assertSameJson(expected.toString(), bodies().single().toString())
        assertEquals(EspressoApi.TRACK, seen.single().path)
    }

    @Test
    fun `RD-3 before initialize both calls do nothing and never throw`() {
        EspressoNotify.trackReceived(1)
        EspressoNotify.trackDismissed(1)

        settle()
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `RD-4 consent and disableSDK gate both calls`() {
        initialize(requireConsent = true)

        EspressoNotify.trackReceived(5)
        EspressoNotify.trackDismissed(5)
        settle()
        assertEquals("no consent: nothing leaves", 0, seen.size)

        EspressoNotify.setConsentGiven(true)
        awaitSeen(2)
        assertEquals(setOf("received", "dismissed"), bodies().map { it.getString("event") }.toSet())

        seen.clear()
        EspressoNotify.disableSDK()
        EspressoNotify.trackReceived(6)
        EspressoNotify.trackDismissed(6)
        settle()
        assertEquals(0, seen.size)
    }
}
