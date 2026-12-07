package com.espressonotify.android.transport

import com.espressonotify.android.device.DeviceIdentityManager
import com.espressonotify.android.device.DeviceRegistrar
import com.espressonotify.android.device.InMemorySecureStore
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Spec edge case, T102: IF the device clock is more than 5 minutes off THEN a signed request fails with the backend's skew
 * error and the SDK surfaces it as a typed error. The backend generates no fixture for it, so the answer is the one
 * `signature_middleware.go` sends: 401 with `{"error":"signature_expired"}`.
 *
 *  CS-1  A transport call that throws on error raises an [EspressoHttpException] with status 401 and the code `signature_expired`.
 *  CS-2  The same answer to a call of the public surface (identify) reaches the app as that typed error, and the user is not linked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ClockSkewErrorTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun skew() = MockResponse().setResponseCode(401).setBody("""{"error":"signature_expired"}""")

    private fun transport() = HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_skew", OkHttpClient())

    @Test
    fun `CS-1 a skew answer is a typed error with the status and the code`() = runTest {
        server.enqueue(skew())

        try {
            transport().post(EspressoApi.IDENTIFY, "{}", op = "identify", throwOnError = true)
            fail("a 401 signature_expired was not raised")
        } catch (e: EspressoHttpException) {
            assertEquals(401, e.status)
            assertEquals("signature_expired", e.code)
            assertEquals(EspressoApi.IDENTIFY, e.path)
            assertTrue("the body is not in the message", !e.message!!.contains("signature_expired"))
        }
    }

    @Test
    fun `CS-2 identify surfaces the skew error and does not link the user`() = runTest {
        val store = InMemorySecureStore().also { it.put(DeviceRegistrar.KEY_PUSH_TOKEN, "fcm-token-skew") }
        server.enqueue(skew())

        try {
            DeviceIdentityManager(transport = transport(), store = store).identify("user-1001")
            fail("identify went through with a skewed clock")
        } catch (e: EspressoHttpException) {
            assertEquals(401, e.status)
            assertEquals("signature_expired", e.code)
        }
        assertEquals(null, store.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
    }
}
