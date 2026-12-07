package com.espressonotify.android.notifications

import android.content.Intent
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.signedFor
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Unit tests for [NotificationTapHandler] (AND-14 / #828).
 *
 * Covers cold-start and warm-tap (onNewIntent) paths: extracting the notification ID from
 * Activity Intent extras deposited by [IntentFactory.content] and calling trackOpen via
 * [EspressoNotify.devices], plus exposing the deep-link URL to the host app.
 *
 * Acceptance criteria:
 *  TC-NTH-1  handle() returns non-null [NotificationTapResult] when "notificationId" extra present.
 *  TC-NTH-2  handle() returns non-null [NotificationTapResult] when "notification_id" extra present.
 *  TC-NTH-3  handle() prefers "notificationId" over "notification_id" when both are present.
 *  TC-NTH-4  handle() returns null (no-op) when neither ID extra is present.
 *  TC-NTH-5  handle() dispatches trackOpen and the "opened" event reaches the backend.
 *  TC-NTH-6  handle() result exposes the deep_link URL from the intent extra.
 *  TC-NTH-7  handle() result has null deepLink when "deep_link" extra is absent.
 *  TC-NTH-8  handle() is silent/no-op (does not throw) when Espresso is not initialized.
 *  TC-NTH-9  handle() is silent (does not throw) when backend returns non-2xx.
 *  TC-NTH-10 handle() returns null for an Intent with no extras at all (cold-start without SDK payload).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NotificationTapHandlerTest {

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
                projectId = "pk_live_tap_handler_test",
                baseUrl = server.url("/").toString().trimEnd('/'),
                onError = onError,
            ),
            testScope,
        )
        // Pre-seed a push token so EventTracker can build the track payload.
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-tap-test")
    }

    // =========================================================================
    // TC-NTH-1 — handle() returns result when "notificationId" (camelCase) extra present
    // =========================================================================

    @Test
    fun `TC-NTH-1 handle returns result when notificationId camelCase extra is present`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val intent = Intent().apply { putExtra("notificationId", 42L) }.signedFor(context, 42L)
            val result = NotificationTapHandler.handle(intent)

            assertNotNull("Result must not be null when notificationId extra is present", result)
            assertEquals("notificationId must be 42", 42L, result!!.notificationId)
        }

    // =========================================================================
    // TC-NTH-2 — handle() returns result when "notification_id" (snake_case) extra present
    // =========================================================================

    @Test
    fun `TC-NTH-2 handle returns result when notification_id snake_case extra is present`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val intent = Intent().apply { putExtra("notification_id", 77L) }.signedFor(context, 77L)
            val result = NotificationTapHandler.handle(intent)

            assertNotNull("Result must not be null when notification_id extra is present", result)
            assertEquals("notificationId must be 77", 77L, result!!.notificationId)
        }

    // =========================================================================
    // TC-NTH-3 — handle() prefers "notificationId" when both keys are present
    // =========================================================================

    @Test
    fun `TC-NTH-3 handle prefers notificationId camelCase over snake_case when both present`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val intent = Intent().apply {
                putExtra("notificationId", 10L)
                putExtra("notification_id", 99L)
            }.signedFor(context, 10L)
            val result = NotificationTapHandler.handle(intent)

            assertNotNull(result)
            assertEquals("Should use camelCase key value (10)", 10L, result!!.notificationId)
        }

    // =========================================================================
    // TC-NTH-4 — handle() returns null when neither ID key is present
    // =========================================================================

    @Test
    fun `TC-NTH-4 handle returns null when no notification ID extra is present`() {
        val intent = Intent().apply { putExtra("some_other_key", "value") }
        val result = NotificationTapHandler.handle(intent)
        assertNull("Result must be null when no notification ID extra is present", result)
    }

    // =========================================================================
    // TC-NTH-5 — handle() dispatches trackOpen and "opened" event reaches backend
    // =========================================================================

    @Test
    fun `TC-NTH-5 handle dispatches trackOpen and opened event reaches backend`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val intent = Intent().apply { putExtra("notificationId", 55L) }.signedFor(context, 55L)
            NotificationTapHandler.handle(intent)

            val req = server.takeRequest()
            assertEquals("/v1/notifications/track", req.path)
            val body = req.body.readUtf8()
            assertTrue(
                "Payload must contain event=opened, got: $body",
                body.contains("\"event\":\"opened\""),
            )
            assertTrue(
                "Payload must contain notification_id=55, got: $body",
                body.contains("\"notification_id\":55"),
            )
        }

    // =========================================================================
    // TC-NTH-6 — handle() result exposes deep_link URL
    // =========================================================================

    @Test
    fun `TC-NTH-6 handle result exposes deep_link from intent extra`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val deepLink = "espresso://product/123"
            val intent = Intent().apply {
                putExtra("notificationId", 1L)
                putExtra("deep_link", deepLink)
            }.signedFor(context, 1L, deepLink)
            val result = NotificationTapHandler.handle(intent)

            assertNotNull(result)
            assertEquals("deepLink must match the extra value", deepLink, result!!.deepLink)
        }

    // =========================================================================
    // TC-NTH-7 — handle() result has null deepLink when extra absent
    // =========================================================================

    @Test
    fun `TC-NTH-7 handle result has null deepLink when deep_link extra is absent`() =
        testScope.runTest {
            initWithServer()
            server.enqueue(MockResponse().setResponseCode(204))

            val intent = Intent().apply { putExtra("notificationId", 2L) }.signedFor(context, 2L)
            val result = NotificationTapHandler.handle(intent)

            assertNotNull(result)
            assertNull("deepLink must be null when extra is absent", result!!.deepLink)
        }

    // =========================================================================
    // TC-NTH-8 — handle() is silent when Espresso is not initialized (D18)
    // =========================================================================

    @Test
    fun `TC-NTH-8 handle is silent and does not throw when Espresso is not initialized`() {
        // EspressoNotify.reset() was already called in setUp()
        val intent = Intent().apply { putExtra("notificationId", 3L) }
        val result = runCatching { NotificationTapHandler.handle(intent) }
        assertTrue(
            "handle() must not throw even before EspressoNotify.initialize() (D18)",
            result.isSuccess,
        )
        // Result may still return a non-null value; trackOpen is a no-op via NotInitializedDevices
    }

    // =========================================================================
    // TC-NTH-9 — handle() is silent when backend returns non-2xx (SH-5)
    // =========================================================================

    @Test
    fun `TC-NTH-9 handle is silent when backend returns non-2xx`() =
        testScope.runTest {
            var errorCaptured: Throwable? = null
            initWithServer(onError = { errorCaptured = it })
            server.enqueue(MockResponse().setResponseCode(500))

            val intent = Intent().apply { putExtra("notificationId", 4L) }.signedFor(context, 4L)
            val result = runCatching { NotificationTapHandler.handle(intent) }

            assertTrue("handle() must not throw even on backend 500 (SH-5)", result.isSuccess)
        }

    // =========================================================================
    // TC-NTH-10 — handle() returns null for an Intent with no extras
    // =========================================================================

    @Test
    fun `TC-NTH-10 handle returns null for intent with no extras`() {
        val intent = Intent()
        val result = NotificationTapHandler.handle(intent)
        assertNull("Result must be null for intent with no extras", result)
    }
}

// feature: tracking.deep-links
