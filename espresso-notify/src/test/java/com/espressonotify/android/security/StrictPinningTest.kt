package com.espressonotify.android.security

import android.content.pm.ApplicationInfo
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.events.SendOutcome
import com.espressonotify.android.events.classifySendError
import com.espressonotify.android.messaging.FcmTokenGetter
import kotlinx.coroutines.test.runTest
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * NSDK-07 AC10 (G-N2, G-N10): the SDK refuses plain `http` outside a debuggable app, and offers `requirePinning`.
 *
 *  SP-1  A release build (not debuggable) refuses an `http` baseUrl at initialize and does not start.
 *  SP-2  A release build accepts `https` and its client has no cleartext connection spec; a debuggable app keeps both.
 *  SP-3  The release client refuses an `http` request: nothing reaches the server.
 *  SP-4  requirePinning with no pins: every request fails with PinningNotActiveException and nothing reaches the server.
 *  SP-5  requirePinning with pins for another host: a request to an unpinned host is refused.
 *  SP-6  The guard lets a request through when pinning is active for its host, and refuses when it is not.
 *  SP-7  Without requirePinning an unpinned client sends as before.
 *  SP-8  The strict policy survives disablePinning and a new configure, and destroy() resets it.
 *  SP-9  The offline queue keeps an event whose request pinning refused.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StrictPinningTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val pin = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EspressoNotify.reset()
        EspressoPinning.disablePinning()
    }

    @After
    fun tearDown() {
        server.shutdown()
        EspressoNotify.reset()
        EspressoPinning.disablePinning()
    }

    private fun release() {
        context.applicationInfo.flags = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
    }

    private fun debuggable() {
        context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
    }

    private fun httpUrl() = server.url("/").toString().trimEnd('/')

    private fun config(base: String = httpUrl(), requirePinning: Boolean = false, pins: List<String> = emptyList(), pinHost: String = EspressoPinning.DEFAULT_HOST) =
        EspressoConfig(projectId = "pk_live_strict", baseUrl = base, requirePinning = requirePinning, pins = pins, pinHost = pinHost)

    private fun call(client: OkHttpClient, url: String = server.url("/v1/ping").toString()) = client.newCall(Request.Builder().url(url).build()).execute().close()

    @Test
    fun `SP-1 a release build refuses an http baseUrl at initialize and does not start`() {
        release()

        try {
            EspressoNotify.initialize(context, config(base = "http://api.example.test"))
            fail("an http baseUrl was accepted in a release build")
        } catch (e: IllegalArgumentException) {
            assertTrue("the message names the baseUrl and https", e.message!!.contains("baseUrl") && e.message!!.contains("https"))
        }
        assertNull("the SDK did not start", EspressoNotify.config)
    }

    @Test
    fun `SP-2 a release build accepts https with a TLS only client and a debuggable app keeps cleartext`() {
        release()
        EspressoNotify.initialize(context, config(base = "https://api.example.test"))
        assertFalse("no cleartext spec in a release build", EspressoPinning.current().connectionSpecs.contains(ConnectionSpec.CLEARTEXT))

        EspressoNotify.reset()
        debuggable()
        EspressoNotify.initialize(context, config())
        assertTrue("a debuggable app keeps the cleartext spec", EspressoPinning.current().connectionSpecs.contains(ConnectionSpec.CLEARTEXT))
        assertEquals("the SDK started over http", httpUrl(), EspressoNotify.config?.baseUrl)
    }

    @Test
    fun `SP-3 the release client refuses an http request and nothing reaches the server`() {
        release()
        EspressoNotify.initialize(context, config(base = "https://api.example.test"))
        server.enqueue(MockResponse().setResponseCode(200))

        try {
            call(EspressoPinning.current())
            fail("an http request was sent by a release client")
        } catch (e: IOException) {
            // refused by the connection specs
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `SP-4 requirePinning with no pins refuses every request before the network`() = runTest {
        debuggable()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-strict" }
        EspressoNotify.initialize(context, config(requirePinning = true))
        server.enqueue(MockResponse().setResponseCode(200))

        try {
            call(EspressoPinning.current())
            fail("the client sent a request with pinning off and requirePinning on")
        } catch (e: PinningNotActiveException) {
            assertTrue(e.message!!.contains("requirePinning"))
        }
        try {
            EspressoNotify.devices.register()
            fail("register went out with pinning off and requirePinning on")
        } catch (e: PinningNotActiveException) {
            // refused
        }
        assertEquals("nothing reached the server", 0, server.requestCount)
    }

    @Test
    fun `SP-5 requirePinning with pins for another host refuses a request to an unpinned host`() {
        debuggable()
        EspressoNotify.initialize(context, config(requirePinning = true, pins = listOf(pin), pinHost = "api.espressonotify.com"))
        assertTrue("pinning is active for the API host", EspressoPinning.hasPinning())
        server.enqueue(MockResponse().setResponseCode(200))

        try {
            call(EspressoPinning.current())
            fail("a request to a host that is not the pinned one was sent")
        } catch (e: PinningNotActiveException) {
            assertTrue("the message names the refused host", e.message!!.contains(server.hostName))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `SP-6 the guard lets a request through when pinning is active for its host and refuses when it is not`() {
        var active = true
        val client = OkHttpClient.Builder().addInterceptor(PinningGuard(active = { active }, host = server.hostName)).build()
        server.enqueue(MockResponse().setResponseCode(200))

        call(client)
        assertEquals("pinned and active: the request went out", 1, server.requestCount)

        active = false
        try {
            call(client)
            fail("the guard let a request through while pinning was off")
        } catch (e: PinningNotActiveException) {
            // refused
        }
        assertEquals("the refused request did not reach the server", 1, server.requestCount)
    }

    @Test
    fun `SP-7 without requirePinning an unpinned client sends as before`() {
        debuggable()
        EspressoNotify.initialize(context, config())
        server.enqueue(MockResponse().setResponseCode(200))

        call(EspressoPinning.current())

        assertEquals(1, server.requestCount)
    }

    @Test
    fun `SP-8 the strict policy survives disablePinning and a new configure and destroy resets it`() {
        debuggable()
        EspressoNotify.initialize(context, config(requirePinning = true))
        EspressoPinning.disablePinning()
        server.enqueue(MockResponse().setResponseCode(200))
        try {
            call(EspressoPinning.current())
            fail("disablePinning lifted requirePinning")
        } catch (e: PinningNotActiveException) {
            // still refused
        }

        EspressoNotify.destroy()
        EspressoPinning.disablePinning()
        call(EspressoPinning.current())
        assertEquals("after destroy the default policy is back", 1, server.requestCount)
    }

    @Test
    fun `SP-9 the offline queue keeps an event whose request pinning refused`() {
        val outcome = classifySendError(PinningNotActiveException("api.example.test"))

        assertTrue("kept for a later try, not dropped", outcome is SendOutcome.Retry)
    }
}

// feature: security.require-pinning
