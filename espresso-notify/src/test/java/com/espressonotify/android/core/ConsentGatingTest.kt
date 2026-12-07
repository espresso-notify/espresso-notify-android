@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.core

import android.content.Intent
import com.espressonotify.android.messaging.trackReceivedFromData
import com.espressonotify.android.notifications.EspressoDismissReceiver
import com.espressonotify.android.storage.SharedPreferencesSecureStore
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
 * AND-29 (#886) — Consent-gating (D13 / GDPR / LGPD).
 *
 * All tests inject `this` (the runTest scope) into EspressoNotify.initialize, matching the AT-4
 * pattern from AutoTrackTest, so that `advanceUntilIdle()` fully drains the SDK's coroutines.
 *
 * Acceptance criteria:
 *  CG-1  requireConsent=false → no buffering, normal flow (track* goes to server immediately).
 *  CG-2  requireConsent=true, no consent → track* calls do NOT POST to server.
 *  CG-3  requireConsent=true, setConsentGiven(true) → buffered calls are drained and POSTed.
 *  CG-4  setConsentGiven(true) persisted across destroy()+reinitialize.
 *  CG-5  consent given before init → initialize respects persisted consent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConsentGatingTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        EspressoNotify.reset()
        // Clear consent-related store keys so each test starts from a clean state.
        // EspressoNotify.reset() only clears in-memory SDK state, not the SecureStore — without
        // this, CG-4's persisted "consent_given=true" bleeds into subsequent tests.
        SharedPreferencesSecureStore(context).remove("consent_given")
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        server.shutdown()
    }

    private fun baseUrl() = server.url("/").toString().trimEnd('/')

    private fun seedPushToken(token: String = "fcm-token-consent-test") {
        SharedPreferencesSecureStore(context).put("push_token", token)
    }

    /**
     * Initialize with consent config, injecting the given scope (use `this` inside runTest to
     * ensure advanceUntilIdle() drives the SDK's coroutines — matches AT-4 pattern).
     */
    private fun initWithConsent(
        requireConsent: Boolean,
        scope: kotlinx.coroutines.CoroutineScope,
    ) {
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_consent_test",
                baseUrl = baseUrl(),
                autoTrack = false, // disable foreground observer to isolate consent tests
                requireConsent = requireConsent,
            ),
            scope,
        )
    }

    // =========================================================================
    // CG-1 — requireConsent=false: no buffering, track* flows normally
    // =========================================================================

    @Test
    fun `CG-1 requireConsent false allows track calls through immediately`() =
        testScope.runTest {
            seedPushToken()
            var capturedError: Throwable? = null
            EspressoNotify.initialize(
                context,
                EspressoConfig(
                    projectId = "pk_live_consent_test",
                    baseUrl = baseUrl(),
                    autoTrack = false,
                    requireConsent = false,
                    onError = { t -> capturedError = t },
                ),
                this,
            )
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.devices.trackOpen(notificationId = 1L)
            advanceUntilIdle()

            val request = server.takeRequest(2_000L, TimeUnit.MILLISECONDS)
            assertNotNull(
                "trackOpen must POST to server immediately when requireConsent=false " +
                "(capturedError=$capturedError, " +
                "store_push_token=${EspressoNotify.internalStore?.get("push_token")})",
                request,
            )
            assertTrue(
                "Payload must contain event=opened",
                request!!.body.readUtf8().contains("\"event\":\"opened\""),
            )
        }

    // =========================================================================
    // CG-2 — requireConsent=true, no consent → track* NOT sent to server
    // =========================================================================

    @Test
    fun `CG-2 requireConsent true without consent buffers track calls - no POST to server`() =
        testScope.runTest {
            seedPushToken()
            initWithConsent(requireConsent = true, scope = this)

            // These should be buffered — NOT sent to server
            EspressoNotify.devices.trackOpen(notificationId = 2L)
            EspressoNotify.devices.trackClick(notificationId = 3L)
            EspressoNotify.trackConversion("4")
            EspressoNotify.devices.trackAppOpened()
            advanceUntilIdle()

            // No request must have been made
            val request = server.takeRequest(200L, TimeUnit.MILLISECONDS)
            assertNull(
                "No HTTP request must be sent when requireConsent=true and consent not given",
                request,
            )
            assertEquals(
                "Server must have received 0 requests",
                0,
                server.requestCount,
            )
        }

    // =========================================================================
    // CG-3 — setConsentGiven(true) drains buffer (both events reach the server)
    // =========================================================================

    @Test
    fun `CG-3 setConsentGiven true drains buffered track calls`() =
        testScope.runTest {
            seedPushToken()
            initWithConsent(requireConsent = true, scope = this)

            // Enqueue two 204 responses for the two events we expect to drain
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))

            // Buffer two events (neither reaches the server)
            EspressoNotify.devices.trackOpen(notificationId = 10L)
            EspressoNotify.devices.trackClick(notificationId = 11L)
            advanceUntilIdle()

            // No events sent yet
            assertEquals("No requests before consent", 0, server.requestCount)

            // Give consent — should drain buffer
            EspressoNotify.setConsentGiven(true)
            advanceUntilIdle()

            // Both buffered events must now be sent (order not guaranteed at wire level
            // because EventTracker.track uses withContext(Dispatchers.IO) — both coroutines
            // race on the IO thread pool).
            val bodies = mutableSetOf<String>()
            val req1 = server.takeRequest(2_000L, TimeUnit.MILLISECONDS)
            assertNotNull("First buffered event must be sent after consent", req1)
            bodies += req1!!.body.readUtf8()

            val req2 = server.takeRequest(2_000L, TimeUnit.MILLISECONDS)
            assertNotNull("Second buffered event must be sent after consent", req2)
            bodies += req2!!.body.readUtf8()

            assertTrue(
                "Drained events must include trackOpen (event=opened); got: $bodies",
                bodies.any { it.contains("\"event\":\"opened\"") },
            )
            assertTrue(
                "Drained events must include trackClick (event=clicked); got: $bodies",
                bodies.any { it.contains("\"event\":\"clicked\"") },
            )

            // After drain, subsequent calls go through directly
            server.enqueue(MockResponse().setResponseCode(204))
            EspressoNotify.trackConversion("12")
            advanceUntilIdle()

            val req3 = server.takeRequest(2_000L, TimeUnit.MILLISECONDS)
            assertNotNull("Post-consent calls must flow directly to server", req3)
            assertTrue(
                "Post-consent event must be trackConversion (event=converted)",
                req3!!.body.readUtf8().contains("\"event\":\"converted\""),
            )
        }

    // =========================================================================
    // CG-4 — setConsentGiven(true) persisted across destroy+reinitialize
    // =========================================================================

    @Test
    fun `CG-4 setConsentGiven true is persisted across destroy and reinitialize`() =
        testScope.runTest {
            seedPushToken()
            initWithConsent(requireConsent = true, scope = this)

            // Give consent and persist it
            EspressoNotify.setConsentGiven(true)
            advanceUntilIdle()

            // Destroy and reinitialize (simulating process restart equivalent)
            EspressoNotify.destroy()
            EspressoNotify.initialize(
                context,
                EspressoConfig(
                    projectId = "pk_live_consent_test",
                    baseUrl = baseUrl(),
                    autoTrack = false,
                    requireConsent = true,
                ),
                this, // inject the runTest scope so advanceUntilIdle() works
            )

            // After reinitialize with persisted consent=true, track calls must flow through
            server.enqueue(MockResponse().setResponseCode(204))
            EspressoNotify.devices.trackOpen(notificationId = 20L)
            advanceUntilIdle()

            val request = server.takeRequest(2_000L, TimeUnit.MILLISECONDS)
            assertNotNull(
                "trackOpen must POST after reinitialize when consent was previously persisted",
                request,
            )
            assertTrue(
                "Request must be the trackOpen event",
                request!!.body.readUtf8().contains("\"event\":\"opened\""),
            )
        }

    // =========================================================================
    // CG-5 — consent persisted before init → initialize respects it
    // =========================================================================

    @Test
    fun `CG-5 consent persisted before initialize is respected on startup`() =
        testScope.runTest {
            seedPushToken()

            // Persist consent BEFORE calling initialize (e.g. set by a prior session)
            SharedPreferencesSecureStore(context).putCommit("consent_given", "true")

            // Initialize with requireConsent=true
            initWithConsent(requireConsent = true, scope = this)

            // Track calls must flow through immediately — consent was already given
            server.enqueue(MockResponse().setResponseCode(204))
            EspressoNotify.devices.trackOpen(notificationId = 30L)
            advanceUntilIdle()

            val request = server.takeRequest(2_000L, TimeUnit.MILLISECONDS)
            assertNotNull(
                "trackOpen must POST when consent was persisted before initialize",
                request,
            )
            assertTrue(
                "Request must be the trackOpen event",
                request!!.body.readUtf8().contains("\"event\":\"opened\""),
            )
        }

    // =========================================================================
    // CG-6 — capabilities() map includes requireConsent and consentGiven keys
    // =========================================================================

    @Test
    fun `CG-6 capabilities includes requireConsent and consentGiven`() {
        initWithConsent(requireConsent = true, scope = testScope)

        val caps = EspressoNotify.capabilities()
        assertTrue("capabilities must include 'requireConsent' key", caps.containsKey("requireConsent"))
        assertTrue("capabilities must include 'consentGiven' key", caps.containsKey("consentGiven"))
        assertTrue("requireConsent must be true", caps["requireConsent"] == true)
        assertFalse("consentGiven must be false before setConsentGiven", caps["consentGiven"] == true)
    }

    // =========================================================================
    // CG-7 — ForegroundObserver.onStart() is blocked when consent not given
    // =========================================================================

    @Test
    fun `CG-7 foreground observer does not fire trackAppOpened without consent`() =
        testScope.runTest {
            seedPushToken()

            // Use autoTrack=true to register the foreground observer
            EspressoNotify.initialize(
                context,
                EspressoConfig(
                    projectId = "pk_live_consent_test",
                    baseUrl = baseUrl(),
                    autoTrack = true,
                    requireConsent = true,
                ),
                this, // inject runTest scope
            )

            val observer = EspressoNotify.internalForegroundObserver
            assertNotNull("ForegroundObserver must be set when autoTrack=true", observer)

            // Drive onStart — should be gated by consent
            observer!!.onStart()
            advanceUntilIdle()

            val request = server.takeRequest(200L, TimeUnit.MILLISECONDS)
            assertNull(
                "ForegroundObserver.onStart() must NOT fire trackAppOpened when consent not given",
                request,
            )
        }

    // =========================================================================
    // CG-8 — buffer is bounded to max 100 entries
    // =========================================================================

    @Test
    fun `CG-8 consent buffer is bounded - excess calls beyond 100 are dropped`() =
        testScope.runTest {
            seedPushToken()
            initWithConsent(requireConsent = true, scope = this)

            // Buffer more than 100 trackOpen calls — only first 100 should be kept
            repeat(150) { i ->
                EspressoNotify.devices.trackOpen(notificationId = i.toLong())
            }
            advanceUntilIdle()

            // No requests yet (no consent)
            assertEquals(0, server.requestCount)

            // Now give consent — enqueue 101 responses (100 cap + 1 sentinel so we can
            // distinguish "exactly 100 drained" from "still draining").
            repeat(101) { server.enqueue(MockResponse().setResponseCode(204)) }
            EspressoNotify.setConsentGiven(true)
            advanceUntilIdle()

            // Count how many requests actually arrived within a generous timeout.
            // Use takeRequest() polling loop rather than server.requestCount because
            // EventTracker dispatches HTTP on Dispatchers.IO — those threads race
            // independently of advanceUntilIdle() and may still be in-flight.
            var drained = 0
            while (true) {
                val r = server.takeRequest(1_000L, TimeUnit.MILLISECONDS) ?: break
                drained++
                if (drained >= 101) break // safety: never exceed cap+1 iterations
            }

            assertTrue(
                "Buffer must be capped: expected ≤100 requests drained, got $drained",
                drained <= 100,
            )
            assertTrue(
                "At least some buffered events must be drained, got $drained",
                drained > 0,
            )
        }

    // =========================================================================
    // CG-9 — trackReceived (via EspressoMessagingService path) is gated by consent
    // =========================================================================

    /**
     * CG-2/CG-3 coverage for trackReceived:
     * When requireConsent=true and consent is absent, trackReceivedFromData must NOT POST.
     * After setConsentGiven(true) the buffered call must be drained and POSTed.
     */
    @Test
    fun `CG-9 trackReceived is buffered when requireConsent true and drained after consent given`() =
        testScope.runTest {
            seedPushToken()
            initWithConsent(requireConsent = true, scope = this)

            // Invoke the real production function from EspressoMessagingService.onMessageReceived.
            // With consent absent, this must be buffered — no POST to server.
            trackReceivedFromData(mapOf("notificationId" to "55", "title" to "T", "body" to "B"))
            advanceUntilIdle()

            assertEquals(
                "trackReceived must NOT POST to server when requireConsent=true and no consent",
                0,
                server.requestCount,
            )

            // Give consent — buffered call must be drained and POSTed.
            server.enqueue(MockResponse().setResponseCode(204))
            EspressoNotify.setConsentGiven(true)
            advanceUntilIdle()

            val req = server.takeRequest(2_000L, TimeUnit.MILLISECONDS)
            assertNotNull("trackReceived must be drained after setConsentGiven(true)", req)
            val body = req!!.body.readUtf8()
            assertTrue(
                "Drained event must be event=received, got: $body",
                body.contains("\"event\":\"received\""),
            )
            assertTrue(
                "Drained event must carry notification_id=55, got: $body",
                body.contains("\"notification_id\":55"),
            )
        }

    // =========================================================================
    // CG-10 — trackDismissed (via EspressoDismissReceiver path) is gated by consent
    // =========================================================================

    /**
     * CG-2/CG-3 coverage for trackDismissed:
     * When requireConsent=true and consent is absent, EspressoDismissReceiver.onReceive
     * must NOT POST. After setConsentGiven(true) the buffered call must be drained and POSTed.
     */
    @Test
    fun `CG-10 trackDismissed is buffered when requireConsent true and drained after consent given`() =
        testScope.runTest {
            seedPushToken()
            initWithConsent(requireConsent = true, scope = this)

            // Fire the real EspressoDismissReceiver — consent absent, must buffer.
            val receiver = EspressoDismissReceiver()
            val dismissIntent = Intent(context, EspressoDismissReceiver::class.java).apply {
                putExtra("notification_id", 66L)
            }
            receiver.onReceive(context, dismissIntent)
            advanceUntilIdle()

            assertEquals(
                "trackDismissed must NOT POST to server when requireConsent=true and no consent",
                0,
                server.requestCount,
            )

            // Give consent — buffered call must be drained and POSTed.
            server.enqueue(MockResponse().setResponseCode(204))
            EspressoNotify.setConsentGiven(true)
            advanceUntilIdle()

            val req = server.takeRequest(2_000L, TimeUnit.MILLISECONDS)
            assertNotNull("trackDismissed must be drained after setConsentGiven(true)", req)
            val body = req!!.body.readUtf8()
            assertTrue(
                "Drained event must be event=dismissed, got: $body",
                body.contains("\"event\":\"dismissed\""),
            )
            assertTrue(
                "Drained event must carry notification_id=66, got: $body",
                body.contains("\"notification_id\":66"),
            )
        }

    // =========================================================================
    // CG-11 — register() throws when requireConsent=true and consent not given
    // =========================================================================

    @Test
    fun `CG-11 register throws IllegalStateException when requireConsent true and no consent`() =
        testScope.runTest {
            seedPushToken()
            initWithConsent(requireConsent = true, scope = this)

            var threw = false
            try {
                EspressoNotify.devices.register()
            } catch (e: IllegalStateException) {
                threw = true
                assertTrue(
                    "Exception message must mention consent, got: ${e.message}",
                    e.message?.contains("Consent required") == true,
                )
            }
            assertTrue("register() must throw IllegalStateException when consent not given", threw)
        }

    // =========================================================================
    // CG-12 — identify() throws when requireConsent=true and consent not given
    // =========================================================================

    @Test
    fun `CG-12 identify throws IllegalStateException when requireConsent true and no consent`() =
        testScope.runTest {
            initWithConsent(requireConsent = true, scope = this)

            var threw = false
            try {
                EspressoNotify.devices.identify("user-ext-123")
            } catch (e: IllegalStateException) {
                threw = true
                assertTrue(
                    "Exception message must mention consent, got: ${e.message}",
                    e.message?.contains("Consent required") == true,
                )
            }
            assertTrue("identify() must throw IllegalStateException when consent not given", threw)
        }

    // =========================================================================
    // CG-13 — unregister() throws when requireConsent=true and consent not given
    // =========================================================================

    @Test
    fun `CG-13 unregister throws IllegalStateException when requireConsent true and no consent`() =
        testScope.runTest {
            initWithConsent(requireConsent = true, scope = this)

            var threw = false
            try {
                EspressoNotify.devices.unregister()
            } catch (e: IllegalStateException) {
                threw = true
                assertTrue(
                    "Exception message must mention consent, got: ${e.message}",
                    e.message?.contains("Consent required") == true,
                )
            }
            assertTrue("unregister() must throw IllegalStateException when consent not given", threw)
        }

    // =========================================================================
    // CG-14 — updateMetadata() throws when requireConsent=true and consent not given
    // =========================================================================

    @Test
    fun `CG-14 updateMetadata throws IllegalStateException when requireConsent true and no consent`() =
        testScope.runTest {
            initWithConsent(requireConsent = true, scope = this)

            var threw = false
            try {
                EspressoNotify.devices.updateMetadata(mapOf("plan" to "free"))
            } catch (e: IllegalStateException) {
                threw = true
                assertTrue(
                    "Exception message must mention consent, got: ${e.message}",
                    e.message?.contains("Consent required") == true,
                )
            }
            assertTrue("updateMetadata() must throw IllegalStateException when consent not given", threw)
        }

    // =========================================================================
    // CG-15 — all four suspend mutations throw when SDK is disabled
    // =========================================================================

    /**
     * Verifies that disableSDK() causes register/identify/unregister/updateMetadata to throw
     * rather than silently no-op. This is the suspend-mutation counterpart of OO-3 (which
     * verifies silent fire-and-forget methods are blocked).
     */
    @Test
    fun `CG-15 all suspend mutations throw when SDK is disabled`() =
        testScope.runTest {
            seedPushToken()
            initWithConsent(requireConsent = false, scope = this)
            EspressoNotify.disableSDK()

            var caughtCount = 0

            var threw = false
            try {
                EspressoNotify.devices.register()
            } catch (e: IllegalStateException) {
                threw = true
                assertTrue(
                    "register() exception must mention SDK is disabled, got: ${e.message}",
                    e.message?.contains("SDK is disabled") == true,
                )
            }
            if (threw) caughtCount++

            threw = false
            try {
                EspressoNotify.devices.identify("user-ext-456")
            } catch (e: IllegalStateException) {
                threw = true
                assertTrue(
                    "identify() exception must mention SDK is disabled, got: ${e.message}",
                    e.message?.contains("SDK is disabled") == true,
                )
            }
            if (threw) caughtCount++

            threw = false
            try {
                EspressoNotify.devices.unregister()
            } catch (e: IllegalStateException) {
                threw = true
                assertTrue(
                    "unregister() exception must mention SDK is disabled, got: ${e.message}",
                    e.message?.contains("SDK is disabled") == true,
                )
            }
            if (threw) caughtCount++

            threw = false
            try {
                EspressoNotify.devices.updateMetadata(mapOf("k" to "v"))
            } catch (e: IllegalStateException) {
                threw = true
                assertTrue(
                    "updateMetadata() exception must mention SDK is disabled, got: ${e.message}",
                    e.message?.contains("SDK is disabled") == true,
                )
            }
            if (threw) caughtCount++

            assertEquals(
                "All 4 suspend mutations must throw IllegalStateException when SDK is disabled",
                4,
                caughtCount,
            )
        }
}

// feature: privacy.consent
