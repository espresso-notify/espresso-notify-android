package com.espressonotify.android.security

import android.content.pm.ApplicationInfo
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.messaging.FcmTokenGetter
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * NV-38 (security-audit-fixes-2026-11 T21): pinning turned on after `initialize`.
 *
 * `EspressoPinning.enableEspressoPinning` and `configure` build a new client, but the transport kept the one it got at
 * initialize, so the app was told that pinning was active while every SDK request still went through the unpinned
 * client, and the `requirePinning` guard of that old client then let the request through because it only asked whether
 * pinning was active somewhere.
 *
 *  AP-1  The transport sends through the client that is current when the request is made, not the one it started with.
 *  AP-2  The guard of a client that is no longer the current one refuses its requests: requirePinning never lets a
 *        request through an unpinned client.
 *  AP-3  The client that is current still sends when pinning is active for its host (the guard is not over strict).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EspressoPinningAfterInitializeTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val pin = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EspressoNotify.reset()
        EspressoPinning.disablePinning()
        context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
    }

    @After
    fun tearDown() {
        server.shutdown()
        EspressoNotify.reset()
        EspressoPinning.disablePinning()
    }

    private fun httpUrl() = server.url("/").toString().trimEnd('/')

    private fun config(requirePinning: Boolean = false) =
        EspressoConfig(projectId = "pk_live_late_pin", baseUrl = httpUrl(), requirePinning = requirePinning, pinHost = server.hostName)

    private fun call(client: OkHttpClient) =
        client.newCall(Request.Builder().url(server.url("/v1/ping").toString()).build()).execute().close()

    @Test
    fun `AP-1 the transport sends through the client that is current when the request is made`() = runTest {
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-late-pin" }
        EspressoNotify.initialize(context, config())
        val unpinned = EspressoPinning.current()

        EspressoPinning.enableEspressoPinning(listOf(pin), server.hostName)
        assertNotSame("pinning built a new client", unpinned, EspressoPinning.current())
        server.enqueue(MockResponse().setResponseCode(200))

        // The pinned client has no cleartext spec, so a request that goes through it never reaches this http server;
        // one that goes through the old unpinned client does.
        try {
            EspressoNotify.devices.register()
        } catch (_: Exception) {
            // refused by the connection specs of the pinned client
        }

        assertEquals("the request went through the pinned client, not through the one of initialize", 0, server.requestCount)
    }

    @Test
    fun `AP-2 requirePinning refuses a request sent through a client that is no longer the current one`() {
        EspressoNotify.initialize(context, config(requirePinning = true))
        val old = EspressoPinning.current()

        EspressoPinning.enableEspressoPinning(listOf(pin), server.hostName)
        assertTrue("pinning is active now", EspressoPinning.hasPinning())
        server.enqueue(MockResponse().setResponseCode(200))

        try {
            call(old)
            fail("the old client sent a request although it does not pin")
        } catch (e: PinningNotActiveException) {
            assertTrue(e.message!!.contains("requirePinning"))
        }
        assertEquals("nothing reached the server", 0, server.requestCount)
    }

    @Test
    fun `AP-3 the guard of the current client lets a request through while pinning is active for its host`() {
        var active = true
        var current = true
        val guard = PinningGuard(active = { active }, host = server.hostName, isCurrent = { current })
        val client = OkHttpClient.Builder().addInterceptor(guard).build()
        server.enqueue(MockResponse().setResponseCode(200))

        call(client)
        assertEquals(1, server.requestCount)

        current = false
        try {
            call(client)
            fail("the guard let a request through a client that is not the current one")
        } catch (e: PinningNotActiveException) {
            // refused
        }
        assertEquals(1, server.requestCount)
        active = false
    }
}

// feature: security.pinning
// feature: security.require-pinning
