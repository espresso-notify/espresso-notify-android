@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.core

import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.transport.EspressoApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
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
import java.util.concurrent.TimeUnit

/**
 * AND-18 / #832 — Auto-tracking on init.
 *
 * Spec:
 *  - autoTrack=true (default): ForegroundObserver is registered on init →
 *    app_opened fires on each foreground session; permission changes emit lifecycle events.
 *  - autoTrack=false: ForegroundObserver is NOT registered → no app_opened on foreground,
 *    no auto-lifecycle calls; manual track* still work.
 *  - initialize() idempotent: 2 calls → 1 observer registered.
 *  - destroy() removes the observer (subsequent foreground → no auto-track).
 *  - destroy() cancels coroutine scope (in-flight work is cancelled).
 *
 * Acceptance criteria:
 *  AT-1  autoTrack=true: app_opened event fires when EspressoForegroundObserver.onStart() runs.
 *  AT-2  autoTrack=false: NO app_opened event when EspressoForegroundObserver.onStart() runs.
 *  AT-3  autoTrack=true: initialize() called twice → observer wired exactly once (idempotent).
 *  AT-4  autoTrack=false: manual trackOpen/trackClick still work (not silenced by autoTrack flag).
 *  AT-5  destroy() after autoTrack=true → observer removed; onStart fires no events after destroy.
 *  AT-6  destroy() cancels the SDK scope; a subsequent initialize() re-wires a fresh scope.
 *  AT-7  autoTrack=true default: EspressoConfig.autoTrack is true out-of-the-box.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AutoTrackTest {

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

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /** Seed push token so EventTracker can build a payload. */
    private fun seedPushToken(token: String = "fcm-auto-track-token") {
        SharedPreferencesSecureStore(context).put("push_token", token)
    }

    private fun baseUrl(): String = server.url("/").toString().trimEnd('/')

    private fun initWithAutoTrack(autoTrack: Boolean, scope: TestScope = testScope) {
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_at_test",
                baseUrl = baseUrl(),
                autoTrack = autoTrack,
            ),
            scope,
        )
    }

    // =========================================================================
    // AT-1 — autoTrack=true: app_opened fires when ForegroundObserver.onStart() runs
    //
    // We drive [EspressoForegroundObserver] through the internal accessor obtained
    // after initialize() so we don't need to actually exercise ProcessLifecycleOwner
    // in a unit test. We call the public-to-tests onStart() method directly.
    // =========================================================================

    @Test
    fun `AT-1 autoTrack true registers observer and app_opened fires on foreground`() =
        testScope.runTest {
            seedPushToken()
            initWithAutoTrack(autoTrack = true, scope = this)

            // Pre-enqueue a 204 for the app_opened POST /v1/notifications/track
            server.enqueue(MockResponse().setResponseCode(204))

            // Drive the registered foreground observer directly
            val observer = EspressoNotify.internalForegroundObserver
            assertTrue(
                "ForegroundObserver must be non-null when autoTrack=true",
                observer != null,
            )
            observer!!.onStart()
            advanceUntilIdle()

            // Must have received exactly 1 request to the TRACK endpoint
            val request = server.takeRequest()
            assertEquals(
                "app_opened must POST to TRACK endpoint",
                EspressoApi.TRACK,
                request.path,
            )
            assertTrue(
                "Payload must be app_opened",
                request.body.readUtf8().contains("\"event\":\"app_opened\""),
            )
        }

    // =========================================================================
    // AT-2 — autoTrack=false: NO app_opened on foreground
    // =========================================================================

    @Test
    fun `AT-2 autoTrack false does NOT register observer and fires no app_opened`() =
        testScope.runTest {
            seedPushToken()
            initWithAutoTrack(autoTrack = false, scope = this)

            // ForegroundObserver must NOT be registered when autoTrack=false
            val observer = EspressoNotify.internalForegroundObserver
            assertNull(
                "ForegroundObserver must be null when autoTrack=false",
                observer,
            )

            // No HTTP requests should have been made
            assertEquals(
                "No auto-track HTTP requests when autoTrack=false",
                0,
                server.requestCount,
            )
        }

    // =========================================================================
    // AT-3 — autoTrack=true: double-initialize is idempotent (1 observer, not 2)
    // =========================================================================

    @Test
    fun `AT-3 double initialize with autoTrack true wires observer exactly once`() =
        testScope.runTest {
            seedPushToken()
            // First initialize
            EspressoNotify.initialize(
                context,
                EspressoConfig(projectId = "pk_live_first", baseUrl = baseUrl(), autoTrack = true),
                this,
            )
            val observer1 = EspressoNotify.internalForegroundObserver

            // Second initialize — must be a no-op (first config wins)
            EspressoNotify.initialize(
                context,
                EspressoConfig(projectId = "pk_live_second", baseUrl = baseUrl(), autoTrack = true),
                this,
            )
            val observer2 = EspressoNotify.internalForegroundObserver

            // Idempotent: same observer instance, config remains the first
            assertEquals(
                "Config must remain the first on double-init",
                "pk_live_first",
                EspressoNotify.config?.projectId,
            )
            assertTrue(
                "ForegroundObserver must be the same instance (idempotent)",
                observer1 === observer2,
            )
        }

    // =========================================================================
    // AT-4 — autoTrack=false: manual track* still works
    // =========================================================================

    @Test
    fun `AT-4 autoTrack false does not prevent manual trackOpen from posting`() =
        testScope.runTest {
            seedPushToken()
            initWithAutoTrack(autoTrack = false, scope = this)

            server.enqueue(MockResponse().setResponseCode(204))

            // Manual track call must still work regardless of autoTrack flag
            EspressoNotify.devices.trackOpen(notificationId = 42L)
            advanceUntilIdle()

            val request = server.takeRequest()
            assertEquals(
                "Manual trackOpen must POST to TRACK endpoint",
                EspressoApi.TRACK,
                request.path,
            )
            val body = request.body.readUtf8()
            assertTrue("Payload must contain event=opened", body.contains("\"event\":\"opened\""))
            assertTrue("Payload must contain notification_id=42", body.contains("42"))
        }

    // =========================================================================
    // AT-5 — destroy() removes the observer; internalForegroundObserver is null after destroy
    // =========================================================================

    @Test
    fun `AT-5 destroy removes the foreground observer and onStart fires no events after destroy`() =
        testScope.runTest {
            seedPushToken()
            // Use an SDK-owned scope (no testScope injection) so destroy() actually cancels it.
            // This exercises the ownedScope=true branch of Internals.destroy().
            EspressoNotify.initialize(
                context,
                EspressoConfig(
                    projectId = "pk_live_at5",
                    baseUrl = baseUrl(),
                    autoTrack = true,
                ),
                // no testScope → ownedScope=true → destroy() cancels the scope
            )

            val observer = EspressoNotify.internalForegroundObserver
            assertTrue("Observer must be non-null when autoTrack=true (before destroy)", observer != null)

            // Destroy tears down the SDK — unregisters the observer from ProcessLifecycleOwner
            // and cancels the SDK-owned CoroutineScope.
            EspressoNotify.destroy()

            // After destroy, internalForegroundObserver must be null (Internals cleared)
            assertNull(
                "ForegroundObserver must be null after destroy() — Internals were cleared",
                EspressoNotify.internalForegroundObserver,
            )

            // Also confirm the SDK is fully torn down — config must be null
            assertNull(
                "EspressoNotify.config must be null after destroy()",
                EspressoNotify.config,
            )

            // AT-5 core criterion: calling onStart() on the captured observer reference after
            // destroy() must NOT fire any events. The observer holds a reference to the (now
            // cancelled) SDK-owned scope — scope.launch {} inside EventTracker.trackAppOpened()
            // is silently ignored on a cancelled scope, so no HTTP request arrives.
            val requestsBefore = server.requestCount
            observer!!.onStart()
            // Give the (cancelled) scope a chance to schedule — it must not.
            Thread.sleep(100)
            assertEquals(
                "onStart() on captured observer reference after destroy() must fire NO events",
                requestsBefore,
                server.requestCount,
            )
        }

    // =========================================================================
    // AT-6a — destroy() cancels the SDK-owned scope (ownedScope=true path)
    // AT-6b — destroy() + re-initialize wires a fresh scope that works again
    // =========================================================================

    @Test
    fun `AT-6a destroy cancels the SDK-owned coroutine scope`() {
        // Use the production (no testScope) initialize path so ownedScope=true and
        // destroy() actually calls scope.cancel(). This exercises the branch that had
        // zero coverage (IMPORTANT issue AT-6).
        seedPushToken()
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_scope_cancel",
                baseUrl = baseUrl(),
                autoTrack = false, // skip observer registration to isolate scope test
            ),
            // no testScope → ownedScope=true
        )

        val scope = EspressoNotify.internalScope
        assertNotNull("SDK-owned scope must be non-null after initialize", scope)
        assertTrue("SDK-owned scope must be active before destroy", scope!!.coroutineContext[Job]!!.isActive)

        EspressoNotify.destroy()

        // After destroy(), the SDK-owned scope must be cancelled.
        assertFalse(
            "SDK-owned scope must be cancelled after destroy() (ownedScope=true branch)",
            scope.coroutineContext[Job]!!.isActive,
        )
    }

    @Test
    fun `AT-6b destroy and re-initialize wires a fresh working scope`() =
        testScope.runTest {
            seedPushToken()
            initWithAutoTrack(autoTrack = true, scope = this)

            EspressoNotify.destroy()

            // Re-initialize with a new scope
            EspressoNotify.initialize(
                context,
                EspressoConfig(projectId = "pk_live_second", baseUrl = baseUrl(), autoTrack = true),
                this,
            )

            // After re-init, the SDK is live again
            assertTrue(
                "EspressoNotify.config must be non-null after re-initialize",
                EspressoNotify.config != null,
            )
            assertEquals("pk_live_second", EspressoNotify.config?.projectId)

            val newObserver = EspressoNotify.internalForegroundObserver
            assertNotNull("ForegroundObserver must be re-registered after re-init", newObserver)

            server.enqueue(MockResponse().setResponseCode(204))
            newObserver!!.onStart()
            advanceUntilIdle()

            // takeRequest() blocks up to 1s for the real IO-dispatched OkHttp call to arrive.
            val req = server.takeRequest(1_000L, TimeUnit.MILLISECONDS)
            assertNotNull("app_opened must fire after re-init (request must arrive within 1s)", req)
        }

    // =========================================================================
    // AT-7 — EspressoConfig.autoTrack defaults to true
    // =========================================================================

    @Test
    fun `AT-7 EspressoConfig autoTrack default is true`() {
        val config = EspressoConfig(projectId = "pk_live_test")
        assertTrue("autoTrack must default to true", config.autoTrack)
    }
}

// feature: platform.destroy

// feature: tracking.auto-track
