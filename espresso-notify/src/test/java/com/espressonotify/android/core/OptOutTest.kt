@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.core

import com.espressonotify.android.events.EventQueue
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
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
 * AND-30 (#887) — Android Opt-out & Erasure (D13).
 *
 * Acceptance criteria:
 *  OO-1  wipeLocalData clears all SecureStore keys.
 *  OO-2  wipeLocalData clears the EventQueue durable file.
 *  OO-3  disableSDK blocks subsequent track* calls (no POSTs to server).
 *  OO-4  forgetDevice POSTs to DELETE /v1/devices erasure endpoint then wipes local data.
 *  OO-5  forgetDevice with the identity token and the external id sends them in the DELETE body (the one erase call, PAR-25).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OptOutTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer

    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        EspressoNotify.reset()
        // Clear all store keys for a clean slate.
        SharedPreferencesSecureStore(context).wipe()
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        server.shutdown()
    }

    private fun baseUrl() = server.url("/").toString().trimEnd('/')

    private fun initSdk(scope: kotlinx.coroutines.CoroutineScope = testScope) {
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_optout_test",
                baseUrl = baseUrl(),
                autoTrack = false,
            ),
            scope,
        )
    }

    private fun seedStoreKeys() {
        val store = SharedPreferencesSecureStore(context)
        store.put("device_id", "test-device-uuid")
        store.putCommit("push_token", "fcm-token-test")
        store.putCommit("signing_secret", "aabbccddeeff")
        store.put("perm_status", "granted")
        store.put("categories", "[{}]")
        store.put("consent_given", "true")
    }

    // =========================================================================
    // OO-1 — wipeLocalData clears all SecureStore keys
    // =========================================================================

    @Test
    fun `OO-1 wipeLocalData clears all SecureStore keys`() {
        seedStoreKeys()

        // Verify keys are seeded via a fresh store instance
        val storeBefore = SharedPreferencesSecureStore(context)
        assertEquals("test-device-uuid", storeBefore.get("device_id"))
        assertEquals("fcm-token-test", storeBefore.get("push_token"))
        assertEquals("aabbccddeeff", storeBefore.get("signing_secret"))

        EspressoNotify.wipeLocalData(context)

        // Check with a fresh store instance (new object, no cached prefs reference)
        // to avoid Robolectric in-memory shadow cache returning stale values.
        val storeAfter = SharedPreferencesSecureStore(context)
        assertNull("device_id must be null after wipe", storeAfter.get("device_id"))
        assertNull("push_token must be null after wipe", storeAfter.get("push_token"))
        assertNull("signing_secret must be null after wipe", storeAfter.get("signing_secret"))
        assertNull("perm_status must be null after wipe", storeAfter.get("perm_status"))
        assertNull("categories must be null after wipe", storeAfter.get("categories"))
        assertNull("consent_given must be null after wipe", storeAfter.get("consent_given"))
    }

    // =========================================================================
    // OO-2 — wipeLocalData clears the EventQueue durable file
    // =========================================================================

    @Test
    fun `OO-2 wipeLocalData clears EventQueue`() = testScope.runTest {
        // Seed the EventQueue with an entry
        val queue = EventQueue(context)
        queue.enqueue(
            EventQueue.Entry(
                notificationId = 42L,
                event = "opened",
                pushToken = "fcm-token-test",
            )
        )
        assertEquals("Queue must have 1 entry before wipe", 1, queue.size())

        EspressoNotify.wipeLocalData(context)

        assertEquals("Queue must be empty after wipeLocalData", 0, queue.size())
    }

    // =========================================================================
    // OO-3 — disableSDK blocks subsequent track* calls (no POSTs)
    // =========================================================================

    @Test
    fun `OO-3 disableSDK blocks subsequent track calls`() = testScope.runTest {
        // Seed push token so trackOpen has something to send
        SharedPreferencesSecureStore(context).putCommit("push_token", "fcm-token-test")
        initSdk(this)

        // Disable SDK before tracking
        EspressoNotify.disableSDK()

        // Enqueue a response — it should never be consumed
        server.enqueue(MockResponse().setResponseCode(204))

        EspressoNotify.devices.trackOpen(notificationId = 1L)
        advanceUntilIdle()

        // No request should reach the server
        val request = server.takeRequest(300L, TimeUnit.MILLISECONDS)
        assertNull("trackOpen must NOT POST after disableSDK()", request)
    }

    // =========================================================================
    // OO-4 — forgetDevice POSTs to DELETE /v1/devices then wipes local data
    // =========================================================================

    @Test
    fun `OO-4 forgetDevice sends DELETE to erasure endpoint then wipes local data`() =
        testScope.runTest {
            seedStoreKeys()
            initSdk(this)

            // Backend returns 204 for DELETE /v1/devices
            server.enqueue(MockResponse().setResponseCode(204))

            EspressoNotify.forgetDevice(context)
            advanceUntilIdle()

            // Verify the HTTP request was made to the correct endpoint
            val request = server.takeRequest(2_000L, TimeUnit.MILLISECONDS)
            assertTrue("forgetDevice must make a network request", request != null)
            assertEquals("Must use DELETE method", "DELETE", request!!.method)
            assertTrue(
                "Path must be /v1/devices (erasure endpoint)",
                request.path?.startsWith("/v1/devices") == true &&
                    !request.path!!.contains("register") &&
                    !request.path!!.contains("unregister"),
            )

            // Verify local data is wiped after the network call
            val store = SharedPreferencesSecureStore(context)
            assertNull("push_token must be cleared after forgetDevice", store.get("push_token"))
            assertNull("device_id must be cleared after forgetDevice", store.get("device_id"))
            assertNull("signing_secret must be cleared after forgetDevice", store.get("signing_secret"))
        }

    // =========================================================================
    // OO-5 — forgetDevice(identityToken, externalId): the one erase call carries both
    // =========================================================================

    @Test
    fun `OO-5 forgetDevice with an identity token and an external id sends the token in the DELETE body`() = testScope.runTest {
        seedStoreKeys()
        initSdk(this)

        // Backend returns 204 for DELETE /v1/devices
        server.enqueue(MockResponse().setResponseCode(204))

        EspressoNotify.forgetDevice(context, identityToken = "token-for-erasure", externalId = "user-1001")
        advanceUntilIdle()

        val request = server.takeRequest(2_000L, TimeUnit.MILLISECONDS)
        assertTrue("forgetDevice must make a network request", request != null)
        assertEquals("Must use DELETE method", "DELETE", request!!.method)
        assertTrue(
            "Path must be /v1/devices (erasure endpoint)",
            request.path?.startsWith("/v1/devices") == true &&
                !request.path!!.contains("register") &&
                !request.path!!.contains("unregister"),
        )
        assertEquals("token-for-erasure", org.json.JSONObject(request.body.readUtf8()).getString("identity_token"))

        // Verify local data is wiped
        val store = SharedPreferencesSecureStore(context)
        assertNull("push_token must be cleared after forgetDevice", store.get("push_token"))
    }

    // =========================================================================
    // OO-6 — suspend mutations throw (not silently no-op) after disableSDK()
    // =========================================================================

    /**
     * Verifies that after [EspressoNotify.disableSDK], the four suspend mutations
     * (register/identify/unregister/updateMetadata) throw [IllegalStateException] with a
     * diagnostic message rather than silently returning. Silent fire-and-forget methods
     * (trackOpen, etc.) remain no-ops per D13 — only the THROW-contract methods are tested here.
     */
    @Test
    fun `OO-6 suspend mutations throw IllegalStateException after disableSDK`() =
        testScope.runTest {
            SharedPreferencesSecureStore(context).putCommit("push_token", "fcm-token-test")
            initSdk(this)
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
                EspressoNotify.devices.identify("oo6-user")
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
                EspressoNotify.devices.updateMetadata(mapOf("plan" to "free"))
            } catch (e: IllegalStateException) {
                threw = true
                assertTrue(
                    "updateMetadata() exception must mention SDK is disabled, got: ${e.message}",
                    e.message?.contains("SDK is disabled") == true,
                )
            }
            if (threw) caughtCount++

            assertEquals(
                "All 4 suspend mutations must throw IllegalStateException after disableSDK()",
                4,
                caughtCount,
            )
        }
}

// feature: privacy.disable-sdk
// feature: privacy.wipe-local-data
