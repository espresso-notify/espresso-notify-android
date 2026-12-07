// feature: tracking.sessions
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.events

import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.transport.EspressoApi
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
 * Unit tests for [EventTracker.trackAppOpened] — AND-17 / #831 (influenced_open).
 *
 * ### Contract (SH-4 / SDK_NATIVE_CONTRACT.md §app_opened sentinel)
 * ```
 * POST /v1/notifications/track
 * { "notification_id": 0, "event": "app_opened", "push_token": "<token>" }
 * → 204 (triggers influenced-open correlation; not stored as event row)
 * ```
 * Backend branches on `event == "app_opened"` BEFORE validating notification_id
 * (`notification_controller.go`). `notification_id: 0` is the sentinel convention.
 *
 * ### Acceptance criteria
 *  TC-AO-1  trackAppOpened() POSTs to /v1/notifications/track.
 *  TC-AO-2  Payload event field is exactly "app_opened".
 *  TC-AO-3  Payload notification_id is 0 (sentinel convention).
 *  TC-AO-4  Payload includes push_token from the store.
 *  TC-AO-5  trackAppOpened() is a no-op (no HTTP call) when push_token is absent.
 *  TC-AO-6  trackAppOpened() never throws — SILENT best-effort (SH-5).
 *  TC-AO-7  Payload does NOT include "action" or "value" fields.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AppOpenedTrackerTest {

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
                projectId = "pk_live_ao_test",
                baseUrl = server.url("/").toString().trimEnd('/'),
                onError = onError,
            ),
            testScope,
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-ao-test")
    }

    // =========================================================================
    // TC-AO-1  trackAppOpened() POSTs to /v1/notifications/track
    // =========================================================================

    @Test
    fun `TC-AO-1 trackAppOpened posts to track endpoint`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.devices.trackAppOpened()

            val req = server.takeRequest()
            assertEquals("Path must be TRACK", EspressoApi.TRACK, req.path)
        }

    // =========================================================================
    // TC-AO-2  event field is "app_opened"
    // =========================================================================

    @Test
    fun `TC-AO-2 trackAppOpened payload event is app_opened`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.devices.trackAppOpened()

            val body = server.takeRequest().body.readUtf8()
            assertTrue("Payload must contain event=app_opened", body.contains("\"event\":\"app_opened\""))
        }

    // =========================================================================
    // TC-AO-3  notification_id is 0 (sentinel)
    // =========================================================================

    @Test
    fun `TC-AO-3 trackAppOpened payload notification_id is sentinel 0`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.devices.trackAppOpened()

            val body = server.takeRequest().body.readUtf8()
            assertTrue("Payload must contain notification_id=0", body.contains("\"notification_id\":0"))
        }

    // =========================================================================
    // TC-AO-4  push_token included from store
    // =========================================================================

    @Test
    fun `TC-AO-4 trackAppOpened payload includes push_token from store`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.devices.trackAppOpened()

            val body = server.takeRequest().body.readUtf8()
            assertTrue(
                "Payload must contain push_token",
                body.contains("\"push_token\":\"fcm-token-ao-test\""),
            )
        }

    // =========================================================================
    // TC-AO-5  no-op when push_token absent from store
    // =========================================================================

    @Test
    fun `TC-AO-5 trackAppOpened is a no-op when push_token absent from store`() =
        testScope.runTest {
            initWithServer()
            SharedPreferencesSecureStore(context).remove("push_token")

            EspressoNotify.devices.trackAppOpened()

            assertEquals("No HTTP request expected when push_token absent", 0, server.requestCount)
        }

    // =========================================================================
    // TC-AO-6  SILENT best-effort — never throws
    // =========================================================================

    @Test
    fun `TC-AO-6 trackAppOpened never throws even on 5xx response`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(500))

            val result = runCatching { EspressoNotify.devices.trackAppOpened() }
            assertTrue("trackAppOpened must not throw", result.isSuccess)
            server.takeRequest()
        }

    // =========================================================================
    // TC-AO-7  payload does NOT contain action or value fields
    // =========================================================================

    @Test
    fun `TC-AO-7 trackAppOpened payload does not include action or value fields`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.devices.trackAppOpened()

            val body = server.takeRequest().body.readUtf8()
            assertTrue("Payload must NOT contain action field", !body.contains("\"action\""))
            assertTrue("Payload must NOT contain value field", !body.contains("\"value\""))
        }
}

// feature: tracking.app-opened
