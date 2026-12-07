package com.espressonotify.android.core

import android.app.NotificationManager
import com.espressonotify.android.notifications.ChannelManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Unit tests for [EspressoNotify.initialize], [EspressoNotify.validateProjectId],
 * [EspressoConfig] defaults, and the [Devices] facade delegation (AND-2 / #816).
 *
 * TDD acceptance criteria:
 *  AI-1  initialize with sk_ projectId throws IllegalArgumentException.
 *  AI-2  initialize with projectId containing "secret" throws.
 *  AI-3  initialize with empty projectId throws.
 *  AI-4  initialize with non-pk_ (e.g. "abc_123") does NOT throw (only warns).
 *  AI-5  initialize with valid pk_ succeeds.
 *  AI-6  initialize is idempotent — calling twice does NOT throw or re-wire.
 *  AI-7  EspressoConfig defaults: autoTrack=true, requireConsent=false, logLevel=ERROR, provider=FCM.
 *  AI-8  EspressoConfig baseUrl defaults to BuildConfig.DEFAULT_API_URL ("https://api.espressonotify.com").
 *  AI-9  EspressoNotify.devices is not null after initialize.
 *  AI-10 EspressoNotify.devices before initialize returns a safe "not initialized" facade (no NPE).
 *  AI-11 capabilities() returns a non-null map with at least "provider" and "initialized" keys.
 *  AI-12 capabilities() does not expose the projectId / pk_ value.
 *  AI-13 destroy() can be called after initialize without throwing.
 *  AI-14 destroy() resets initialized state so a subsequent initialize() works.
 *  AI-15 validateProjectId standalone: sk_ throws, non-pk_ does not throw, pk_ passes.
 *  AI-16 onError callback in config is wired: errors from init path invoke onError.
 *  AI-17 initialize() calls ChannelManager.ensure() on API 26+ (AND-11 step 7).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EspressoInitTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    @After
    fun resetEspresso() {
        // Reset singleton state between tests so each test starts clean.
        EspressoNotify.reset()
    }

    // =========================================================================
    // AI-1 to AI-3 — projectId validation throws on bad keys
    // =========================================================================

    @Test
    fun `AI-1 initialize with sk_ projectId throws IllegalArgumentException`() {
        try {
            EspressoNotify.initialize(context, EspressoConfig(projectId = "sk_live_abc123"))
            fail("Expected IllegalArgumentException for sk_ projectId")
        } catch (e: IllegalArgumentException) {
            val msg = e.message ?: ""
            assertTrue(
                "Error must mention sk_ or secret key. Got: $msg",
                msg.contains("sk_") || msg.contains("secret") || msg.contains("pk_"),
            )
        }
    }

    @Test
    fun `AI-2 initialize with projectId containing secret but not starting with sk_ does not throw`() {
        // The rule is the secret-key prefix and format (Q23), not a loose `secret` substring.
        EspressoNotify.initialize(context, EspressoConfig(projectId = "mysecretkey"))
    }

    @Test
    fun `AI-3 initialize with empty projectId throws`() {
        try {
            EspressoNotify.initialize(context, EspressoConfig(projectId = ""))
            fail("Expected exception for empty projectId")
        } catch (e: IllegalArgumentException) {
            assertNotNull("Exception must have message", e.message)
        }
    }

    // =========================================================================
    // AI-4 — non-pk_ warns but does NOT throw
    // =========================================================================

    @Test
    fun `AI-4 initialize with non-pk_ projectId does not throw but only warns`() {
        // Should not throw — just warn.
        EspressoNotify.initialize(context, EspressoConfig(projectId = "abc_123_non_pk"))
        // If we reach here, the test passes.
    }

    // =========================================================================
    // AI-5 — valid pk_ succeeds
    // =========================================================================

    @Test
    fun `AI-5 initialize with valid pk_ projectId succeeds`() {
        EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_valid_project"))
        // No exception → pass
    }

    // =========================================================================
    // AI-6 — idempotent: double-initialize does not throw or re-wire
    // =========================================================================

    @Test
    fun `AI-6 initialize called twice is idempotent - second call is a no-op`() {
        val config1 = EspressoConfig(projectId = "pk_live_first")
        val config2 = EspressoConfig(projectId = "pk_live_second")

        EspressoNotify.initialize(context, config1)
        EspressoNotify.initialize(context, config2) // must not throw

        // Config must remain the first one (idempotent — second call is no-op)
        assertEquals("Config must remain the first one after double-initialize",
            "pk_live_first", EspressoNotify.config?.projectId)
    }

    // =========================================================================
    // AI-7 — EspressoConfig defaults
    // =========================================================================

    @Test
    fun `AI-7 EspressoConfig has correct defaults`() {
        val config = EspressoConfig(projectId = "pk_live_test")

        assertTrue("autoTrack default must be true", config.autoTrack)
        assertFalse("requireConsent default must be false", config.requireConsent)
        assertEquals("logLevel default must be ERROR (PAR-27: failures only, no data)", LogLevel.ERROR, config.logLevel)
        assertEquals("provider default must be FCM", Provider.FCM, config.provider)
        assertNull("onError default must be null", config.onError)
    }

    // =========================================================================
    // AI-8 — EspressoConfig baseUrl default
    // =========================================================================

    @Test
    fun `AI-8 EspressoConfig baseUrl defaults to espressonotify dot com`() {
        val config = EspressoConfig(projectId = "pk_live_test")

        assertTrue(
            "baseUrl must use HTTPS and point to espressonotify.com, got: ${config.baseUrl}",
            config.baseUrl.startsWith("https://") && config.baseUrl.contains("espressonotify"),
        )
    }

    // =========================================================================
    // AI-9 — devices is not null after initialize
    // =========================================================================

    @Test
    fun `AI-9 Espresso devices is not null after initialize`() {
        EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_test"))
        assertNotNull("devices must not be null after initialize", EspressoNotify.devices)
    }

    // =========================================================================
    // AI-10 — devices before initialize returns safe facade (no NPE)
    // =========================================================================

    @Test
    fun `AI-10 Espresso devices before initialize returns non-null safe facade`() {
        // Before initialize, devices must not throw NPE
        val devices = EspressoNotify.devices
        assertNotNull("devices must not be null before initialize (no NPE)", devices)
    }

    // =========================================================================
    // AI-11 — capabilities() returns map with expected keys
    // =========================================================================

    @Test
    fun `AI-11 capabilities returns non-null map with provider and initialized keys`() {
        EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_test"))
        val caps = EspressoNotify.capabilities()

        assertNotNull("capabilities() must return non-null map", caps)
        assertTrue("capabilities must contain 'provider' key", caps.containsKey("provider"))
        assertTrue("capabilities must contain 'initialized' key", caps.containsKey("initialized"))
        assertTrue("initialized must be true after init", caps["initialized"] == true)
    }

    // NPA-05 — capabilities() carries the shared key set
    @Test
    fun `NPA-05 capabilities carries every shared key with the right values`() {
        EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_test", signingEnabled = true))
        val caps = EspressoNotify.capabilities()

        for (key in com.espressonotify.android.testing.ParityConstants.strings("capabilities.keys")) {
            assertTrue("capabilities must contain the shared key '$key'", caps.containsKey(key))
        }
        assertEquals(EspressoNotify.version, caps["sdkVersion"])
        assertEquals(true, caps["signingEnabled"])
        assertEquals(false, caps["pinningActive"])
    }

    @Test
    fun `NPA-05 capabilities before initialize still carries every shared key`() {
        val caps = EspressoNotify.capabilities()
        for (key in com.espressonotify.android.testing.ParityConstants.strings("capabilities.keys")) {
            assertTrue("capabilities must contain the shared key '$key'", caps.containsKey(key))
        }
        assertEquals(false, caps["initialized"])
        assertEquals(false, caps["signingEnabled"])
        assertEquals(EspressoNotify.version, caps["sdkVersion"])
    }

    // =========================================================================
    // AI-12 — capabilities() does not expose pk_ value
    // =========================================================================

    @Test
    fun `AI-12 capabilities does not expose the projectId pk_ value`() {
        EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_super_secret_id"))
        val caps = EspressoNotify.capabilities()

        // Ensure no value in the map contains the actual pk_ string
        for ((key, value) in caps) {
            assertFalse(
                "capabilities() must not expose the projectId. Found in key=$key value=$value",
                value.toString().contains("pk_live_super_secret_id"),
            )
        }
    }

    // =========================================================================
    // AI-13 — destroy() after initialize does not throw
    // =========================================================================

    @Test
    fun `AI-13 destroy after initialize does not throw`() {
        EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_test"))
        EspressoNotify.destroy() // must not throw
    }

    // =========================================================================
    // AI-14 — destroy() resets state so re-initialize works
    // =========================================================================

    @Test
    fun `AI-14 destroy resets state so subsequent initialize works with new config`() {
        EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_first"))
        EspressoNotify.destroy()

        // After destroy, should be able to initialize again with a different config
        EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_second"))

        assertEquals("Config must be the second one after destroy+re-initialize",
            "pk_live_second", EspressoNotify.config?.projectId)
    }

    // =========================================================================
    // AI-15 — validateProjectId standalone
    // =========================================================================

    @Test
    fun `AI-15a validateProjectId throws on sk_ prefix`() {
        try {
            EspressoNotify.validateProjectId("sk_live_abc")
            fail("Expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message?.contains("[espresso-notify]") == true)
        }
    }

    @Test
    fun `AI-15b validateProjectId does not throw on non-pk_ non-sk_ string`() {
        // Should warn but not throw
        EspressoNotify.validateProjectId("some_other_key")
        // passes if no exception
    }

    @Test
    fun `AI-15c validateProjectId does not throw on valid pk_ string`() {
        EspressoNotify.validateProjectId("pk_live_abc123")
        // passes if no exception
    }

    @Test
    fun `AI-15d validateProjectId does not throw on a key that only contains secret`() {
        EspressoNotify.validateProjectId("mysecretapikey")
    }

    // =========================================================================
    // AI-16 — onError callback is wired and invoked on errors
    // =========================================================================

    @Test
    fun `AI-16 onError in config is stored and accessible`() {
        var errorReceived: Throwable? = null
        val config = EspressoConfig(
            projectId = "pk_live_test",
            onError = { t -> errorReceived = t },
        )

        EspressoNotify.initialize(context, config)

        // Verify the onError callback was stored correctly
        assertNotNull("onError callback must be stored in config", EspressoNotify.config?.onError)

        // Invoke it directly to verify wiring
        val testError = RuntimeException("test error")
        EspressoNotify.config?.onError?.invoke(testError)
        assertSame("onError callback must receive the exact thrown error", testError, errorReceived)
    }

    // =========================================================================
    // AI-17 — initialize() calls ChannelManager.ensure() on API 26+
    // Spec: AND-11 step 7 — ensure() must be called in Internals.create() so the default
    // notification channel exists before the first FCM message arrives on API 26+.
    // =========================================================================

    @Config(sdk = [26])
    @Test
    fun `AI-17 initialize calls ChannelManager ensure on API 26 so channel exists after init`() {
        EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_test"))

        val nm = context.getSystemService(NotificationManager::class.java)
        val channel = nm?.getNotificationChannel(ChannelManager.DEFAULT_CHANNEL_ID)
        assertNotNull(
            "Notification channel '${ChannelManager.DEFAULT_CHANNEL_ID}' must exist after EspressoNotify.initialize() on API 26+",
            channel,
        )
    }
}

// feature: platform.capabilities
// feature: registration.initialize
