package com.espressonotify.android.transport

import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * NSDK-03 AC12 (G-S5, G-14): a non-2xx answer raises a typed error that carries the HTTP status, the `code` of the body, the
 * `Retry-After` seconds and the request path. The answers are the backend's own, from the contract fixtures.
 */
class EspressoHttpExceptionTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun transport() = HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_test123", OkHttpClient())

    private suspend fun failure(block: suspend () -> Unit): EspressoHttpException {
        try {
            block()
        } catch (e: EspressoHttpException) {
            return e
        }
        fail("expected an EspressoHttpException")
        throw AssertionError()
    }

    @Test
    fun `every error fixture of the backend becomes the typed error with its status code and Retry-After`() = runTest {
        val names = ContractFixtures.names("error_")
        assertTrue("the contract has the error fixtures: $names", names.size >= 9)
        for (name in names) {
            val fixture = ContractFixtures.response(name)
            val expectedCode = fixture.code
            val expectedRetry = fixture.headers["Retry-After"]?.toLong()

            server.enqueue(fixture.toMockResponse())
            val viaPost = failure { transport().post("/v1/devices/identify", "{}", op = "identify", throwOnError = true) }
            server.enqueue(fixture.toMockResponse())
            val viaPostForBody = failure { transport().postForBody("/v1/devices/identify", "{}", op = "identify", throwOnError = true) }

            for (e in listOf(viaPost, viaPostForBody)) {
                assertEquals("$name status", fixture.status, e.status)
                assertEquals("$name code", expectedCode, e.code)
                assertEquals("$name retryAfterSeconds", expectedRetry, e.retryAfterSeconds)
                assertEquals("$name path", "/v1/devices/identify", e.path)
                assertTrue("$name message keeps the canonical format: ${e.message}",
                    e.message!!.startsWith("[espresso-notify] identify failed: HTTP ${fixture.status}"))
            }
        }
    }

    @Test
    fun `the code is the code of the body, else its error field`() = runTest {
        server.enqueue(ContractFixtures.response("error_403_identity").toMockResponse())
        assertEquals("identity_verification_failed", failure { transport().post("/v1/devices/identify", "{}", "identify", true) }.code)

        // A body with only {"error": "attestation_required"}: the answer of a server that sends no `code`.
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"attestation_required"}"""))
        assertEquals("attestation_required", failure { transport().post("/v1/devices/identify", "{}", "identify", true) }.code)
    }

    @Test
    fun `429 with Retry-After carries the seconds and a missing header carries none`() = runTest {
        server.enqueue(ContractFixtures.response("error_429_retry_after").toMockResponse())
        val limited = failure { transport().post("/v1/devices/register", "{}", "register", true) }
        assertEquals(429, limited.status)
        assertEquals("rate_limited", limited.code)
        assertEquals(30L, limited.retryAfterSeconds)

        server.enqueue(ContractFixtures.response("error_404_unknown_device").toMockResponse())
        assertNull(failure { transport().post("/v1/devices/lifecycle", "{}", "lifecycle", true) }.retryAfterSeconds)
    }

    @Test
    fun `a body that is not JSON gives no code and a Retry-After of a bad shape gives no seconds`() = runTest {
        server.enqueue(MockResponse().setResponseCode(502).setBody("<html>Bad Gateway</html>").addHeader("Retry-After", "soon"))
        val e = failure { transport().post("/v1/devices/register", "{}", "register", true) }
        assertEquals(502, e.status)
        assertNull(e.code)
        assertNull(e.retryAfterSeconds)
        assertEquals("/v1/devices/register", e.path)
    }

    @Test
    fun `the path is the request path without the query string and the body never reaches the message`() = runTest {
        server.enqueue(ContractFixtures.response("error_403_device_mismatch").toMockResponse())
        val e = failure { transport().post("/v1/notifications/track?token=secret-value", "{}", "track", true) }
        assertEquals("/v1/notifications/track", e.path)
        assertTrue(e.message!!, !e.message!!.contains("secret-value") && !e.message!!.contains("device_mismatch"))
    }

    @Test
    fun `it is still an IllegalStateException so callers that catch that keep working`() = runTest {
        server.enqueue(ContractFixtures.response("error_503_attestation_provider_unavailable").toMockResponse())
        val e: IllegalStateException = failure { transport().post("/v1/attest/verify", "{}", "attest", true) }
        assertEquals(503, (e as EspressoHttpException).status)
    }

    @Test
    fun `throwOnError false still returns the status without raising`() = runTest {
        server.enqueue(ContractFixtures.response("error_429_retry_after").toMockResponse())
        assertEquals(429, transport().post("/v1/devices/register", "{}", "register", false))
    }
}

// feature: queue.typed-http-error
