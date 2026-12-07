package com.espressonotify.android.security

import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.transport.HttpTransport
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Integration test: verifies that [EspressoNotify.initialize] wires [EspressoPinning.current()] into
 * [HttpTransport] (AND-20 / #834 Critical fix).
 *
 * Acceptance criteria:
 *  PW-1  After initialize with non-empty pins, EspressoPinning.hasPinning() == true.
 *  PW-2  After initialize with non-empty pins, EspressoPinning.current() is NOT the default
 *         (plain) OkHttpClient — it has a CertificatePinner installed.
 *  PW-3  After initialize with empty pins (default), EspressoPinning.hasPinning() == false.
 *  PW-4  EspressoConfig.pins flows through to EspressoPinning.configure().
 *  PW-5  destroy() + re-initialize with different pins updates the shared client.
 *  PW-6  initialize with EspressoConfig that has no pins does NOT throw.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PinningWiringTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    @After
    fun reset() {
        EspressoNotify.reset()
        EspressoPinning.disablePinning()
    }

    // PW-1: initialize with pins → hasPinning true
    @Test
    fun `PW-1 initialize with pins sets hasPinning true`() {
        val config = EspressoConfig(
            projectId = "pk_live_test",
            pins = listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
        )
        EspressoNotify.initialize(context, config)
        assertFalse(
            "EspressoPinning.hasPinning() must be true after initialize with pins, but was false",
            !EspressoPinning.hasPinning(),
        )
    }

    // PW-2: after initialize with pins, current() has a non-default CertificatePinner
    @Test
    fun `PW-2 initialize with pins installs non-default CertificatePinner on shared client`() {
        val config = EspressoConfig(
            projectId = "pk_live_test",
            pins = listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
        )
        EspressoNotify.initialize(context, config)

        val pinnedClient = EspressoPinning.current()
        val defaultPinnerStr = OkHttpClient().certificatePinner.toString()
        val actualPinnerStr = pinnedClient.certificatePinner.toString()

        assertFalse(
            "After initialize with pins, EspressoPinning.current() must have a non-default " +
                "CertificatePinner but got the default (empty) pinner: $actualPinnerStr",
            actualPinnerStr == defaultPinnerStr,
        )
    }

    // PW-3: initialize with no pins → hasPinning false
    @Test
    fun `PW-3 initialize with empty pins leaves hasPinning false`() {
        EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_test"))
        assertFalse(
            "hasPinning must be false when no pins supplied in EspressoConfig",
            EspressoPinning.hasPinning(),
        )
    }

    // PW-4: EspressoConfig.pins correctly flows to EspressoPinning
    @Test
    fun `PW-4 EspressoConfig pins field is wired to EspressoPinning`() {
        val pin = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val config = EspressoConfig(
            projectId = "pk_live_test",
            pins = listOf(pin),
            pinHost = "api.espressonotify.com",
        )
        EspressoNotify.initialize(context, config)

        // Both the config field and the pinning state must be consistent.
        assertNotNull("EspressoConfig.pins must be stored", EspressoNotify.config?.pins)
        assertFalse("pins must be non-empty in config", EspressoNotify.config?.pins?.isEmpty() == true)
        assertFalse("EspressoPinning.hasPinning() must be true", !EspressoPinning.hasPinning())
    }

    // PW-5: destroy + re-init with new pins updates the shared client
    @Test
    fun `PW-5 destroy and re-initialize with different pins updates shared client`() {
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_test",
                pins = listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
            ),
        )
        val firstClient = EspressoPinning.current()
        assertTrue("first init must have pinning", EspressoPinning.hasPinning())

        EspressoNotify.destroy()
        EspressoPinning.disablePinning()

        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_test2",
                pins = listOf("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="),
            ),
        )
        val secondClient = EspressoPinning.current()

        assertNotSame(
            "Re-initialize with different pins must produce a new OkHttpClient",
            firstClient,
            secondClient,
        )
        assertTrue("hasPinning must be true after second initialize", EspressoPinning.hasPinning())
    }

    // PW-6: initialize without pins must not throw
    @Test
    fun `PW-6 initialize without pins does not throw`() {
        try {
            EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_test"))
        } catch (t: Throwable) {
            throw AssertionError("initialize without pins must not throw — got ${t::class.simpleName}: ${t.message}", t)
        }
    }
}

// Convenience assertion helpers (avoids importing Assert.assertTrue into this file).
private fun assertTrue(message: String, value: Boolean) {
    if (!value) throw AssertionError(message)
}
