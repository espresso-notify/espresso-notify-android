package com.espressonotify.android.core

import com.espressonotify.android.storage.SharedPreferencesSecureStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Integration tests for the [EspressoNotify.devices] facade — verifies that [Devices] methods
 * really delegate to the wired [DeviceIdentityManager] / [com.espressonotify.android.events.EventTracker] /
 * [com.espressonotify.android.notifications.CategoryManager] / [com.espressonotify.android.notifications.LifecycleRecorder]
 * collaborators end-to-end against a real HTTP server (AND-2 / #816).
 *
 * Uses [MockWebServer] as the backend so requests/responses exercise the real
 * [com.espressonotify.android.transport.HttpTransport] wired by [EspressoNotify.initialize] — this is
 * what "make the SDK actually usable end-to-end" means for AND-2.
 *
 * [register]() is intentionally NOT exercised here: it requires a live FCM token via
 * [com.espressonotify.android.messaging.FcmProvider], which depends on Firebase being initialized
 * (not available under Robolectric without `google-services.json`). [register]()'s payload
 * construction is already covered in isolation by `DeviceRegistrarTest`; this suite covers
 * everything reachable through the facade without a live FCM token.
 *
 * Acceptance criteria:
 *  DF-1  identify() through EspressoNotify.devices reaches the mock backend (POST /v1/devices/identify).
 *  DF-2  identify() throws when the backend returns non-2xx (THROW contract, SH-5).
 *  DF-3  unregister() through EspressoNotify.devices reaches POST /v1/devices/unregister.
 *  DF-4  updateMetadata() through EspressoNotify.devices reaches PUT /v1/devices/metadata.
 *  DF-5  trackOpen() is silent — never throws — even when the backend 500s.
 *  DF-6  trackClick()/trackConversion() are silent and do not block the caller (non-suspend).
 *  DF-7  recordLifecycle() reaches POST /v1/devices/lifecycle with kind/from/to.
 *  DF-8  registerCategories() reaches GET /v1/notifications/categories and never throws on 500.
 *  DF-9  NotInitializedDevices: trackOpen/trackClick/trackConversion/recordLifecycle/
 *        registerCategories are no-ops (never throw) before initialize().
 *  DF-10 NotInitializedDevices: register/identify/unregister/updateMetadata throw
 *        IllegalStateException (not NPE) before initialize().
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DevicesFacadeTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer

    /**
     * A [TestScope] backed by [UnconfinedTestDispatcher] shared across this test class.
     *
     * Injected via the test-only [EspressoNotify.initialize] overload so that fire-and-forget
     * `scope.launch {}` calls inside [EventTracker] and [LifecycleRecorder] run eagerly on
     * the calling coroutine without relying on MockWebServer's real-thread timeout.
     * This eliminates the timing race flagged in DF-5/DF-6/DF-7.
     */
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
                projectId = "pk_live_facade_test",
                baseUrl = server.url("/").toString().trimEnd('/'),
                onError = onError,
            ),
            testScope,
        )
    }

    /** Pre-seeds the push token that identify/unregister/updateMetadata/track* read from store. */
    private fun seedPushToken(token: String = "fcm-token-facade-test") {
        SharedPreferencesSecureStore(context).put("push_token", token)
    }

    // =========================================================================
    // DF-1/DF-2 — identify()
    // =========================================================================

    @Test
    fun `DF-1 identify through facade reaches backend identify endpoint`() = runTest {
        seedPushToken()
        initWithServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))

        EspressoNotify.devices.identify(externalId = "user-42", name = "Ada")

        val recorded = server.takeRequest()
        assertEquals("/v1/devices/identify", recorded.path)
        val body = recorded.body.readUtf8()
        // Assert that external_id is nested inside a "user" object (CONTRACT.md SH-4 §2).
        // A flat (non-nested) external_id would produce a silent 400 from the backend.
        assertTrue("body must contain a 'user' wrapper object, got: $body", body.contains("\"user\":{"))
        assertTrue("body must contain external_id inside user object, got: $body", body.contains("\"external_id\":\"user-42\""))
    }

    @Test
    fun `DF-2 identify through facade throws on non-2xx (SH-5 THROW contract)`() = runTest {
        seedPushToken()
        initWithServer()
        server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))

        try {
            EspressoNotify.devices.identify(externalId = "user-42")
            fail("Expected IllegalStateException on non-2xx identify response")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("[espresso-notify]") == true)
        }
    }

    // =========================================================================
    // DF-3 — unregister()
    // =========================================================================

    @Test
    fun `DF-3 unregister through facade reaches backend unregister endpoint`() = runTest {
        seedPushToken()
        initWithServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))

        EspressoNotify.devices.unregister()

        val recorded = server.takeRequest()
        assertEquals("/v1/devices/unregister", recorded.path)
    }

    // =========================================================================
    // DF-4 — updateMetadata()
    // =========================================================================

    @Test
    fun `DF-4 updateMetadata through facade reaches backend metadata endpoint`() = runTest {
        seedPushToken()
        initWithServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))

        EspressoNotify.devices.updateMetadata(mapOf("plan" to "pro"))

        val recorded = server.takeRequest()
        assertEquals("PUT", recorded.method)
        assertEquals("/v1/devices/metadata", recorded.path)
        assertTrue(recorded.body.readUtf8().contains("\"push_token\""))
    }

    // =========================================================================
    // DF-5/DF-6 — trackOpen/trackClick/trackConversion are silent
    // =========================================================================

    @Test
    fun `DF-5 trackOpen never throws even when backend returns 500`() = testScope.runTest {
        seedPushToken()
        var errorReported: Throwable? = null
        initWithServer(onError = { errorReported = it })
        server.enqueue(MockResponse().setResponseCode(500))

        // Must not throw — fire-and-forget, non-suspend.
        // UnconfinedTestDispatcher runs the launched coroutine eagerly before takeRequest().
        EspressoNotify.devices.trackOpen(123L)

        val recorded = server.takeRequest()
        assertEquals("/v1/notifications/track", recorded.path)
        // throwOnError=false for track — no exception should have propagated to onError either,
        // since HttpTransport.post only throws when throwOnError=true.
        assertEquals(null, errorReported)
    }

    @Test
    fun `DF-6 trackClick and trackConversion post expected event payloads`() = testScope.runTest {
        seedPushToken()
        initWithServer()
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(204))

        // UnconfinedTestDispatcher drives the launched coroutines to completion before takeRequest().
        EspressoNotify.devices.trackClick(notificationId = 7L)
        val clickReq = server.takeRequest()
        assertTrue(clickReq.body.readUtf8().let { it.contains("\"event\":\"clicked\"") && it.contains("\"notification_id\":7") && !it.contains("\"action\"") })

        EspressoNotify.trackConversion("8")
        val convReq = server.takeRequest()
        assertTrue(convReq.body.readUtf8().let { it.contains("\"event\":\"converted\"") && it.contains("\"notification_id\":8") && !it.contains("\"value\"") })
    }

    // =========================================================================
    // DF-7 — recordLifecycle()
    // =========================================================================

    @Test
    fun `DF-7 recordLifecycle through facade posts kind from and to`() = testScope.runTest {
        seedPushToken()
        initWithServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))

        // UnconfinedTestDispatcher drives the launched coroutine to completion before takeRequest().
        EspressoNotify.devices.recordLifecycle(type = "permission", from = "undetermined", to = "granted")

        val recorded = server.takeRequest()
        assertEquals("/v1/devices/lifecycle", recorded.path)
        val body = recorded.body.readUtf8()
        // Public param is `type` but MUST serialize as `kind` per backend contract.
        assertTrue("body must contain kind=permission, got: $body", body.contains("\"kind\":\"permission\""))
        // Tighten the assertion with colon to avoid matching field names like "event_type".
        assertFalse("body must NOT contain a 'type' key (with colon), got: $body", body.contains("\"type\":"))
    }

    // =========================================================================
    // DF-8 — registerCategories()
    // =========================================================================

    @Test
    fun `DF-8 registerCategories through facade reaches GET categories and never throws on 500`() = runTest {
        initWithServer()
        server.enqueue(MockResponse().setResponseCode(500))

        // Must not throw — silent best-effort.
        EspressoNotify.devices.registerCategories()

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/v1/notifications/categories", recorded.path)
    }

    // =========================================================================
    // DF-9/DF-10 — NotInitializedDevices safe facade
    // =========================================================================

    @Test
    fun `DF-9 silent operations on NotInitializedDevices are no-ops before initialize`() = runTest {
        // EspressoNotify.reset() already called in setUp() — devices is NotInitializedDevices here.
        EspressoNotify.devices.trackOpen(1L)
        EspressoNotify.devices.trackClick(1L)
        EspressoNotify.trackConversion("1")
        EspressoNotify.devices.recordLifecycle("permission", null, "granted")
        EspressoNotify.devices.registerCategories()
        // Passes if none of the above throw.
    }

    @Test
    fun `DF-10 throwing operations on NotInitializedDevices throw IllegalStateException not NPE`() = runTest {
        try {
            EspressoNotify.devices.register()
            fail("Expected IllegalStateException before initialize()")
        } catch (e: IllegalStateException) {
            assertNotNull(e.message)
        }

        try {
            EspressoNotify.devices.identify("user-1")
            fail("Expected IllegalStateException before initialize()")
        } catch (e: IllegalStateException) {
            assertNotNull(e.message)
        }

        try {
            EspressoNotify.devices.unregister()
            fail("Expected IllegalStateException before initialize()")
        } catch (e: IllegalStateException) {
            assertNotNull(e.message)
        }

        try {
            EspressoNotify.devices.updateMetadata(emptyMap())
            fail("Expected IllegalStateException before initialize()")
        } catch (e: IllegalStateException) {
            assertNotNull(e.message)
        }
    }
}
