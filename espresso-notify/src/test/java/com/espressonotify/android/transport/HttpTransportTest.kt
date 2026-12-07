package com.espressonotify.android.transport

import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [HttpTransport] (#818 / AND-4) using [MockWebServer].
 *
 * Acceptance criteria verified:
 *  1. Authorization: Bearer <projectId> on every request (POST and GET)
 *  2. Content-Type: application/json; charset=utf-8 on POST
 *  3. 4xx / 5xx with throwOnError=true → throws "[espresso-notify] <op> failed: HTTP <code>"
 *  4. 200 / 204 → no throw; returns the status code
 *  5. throwOnError=false → never throws regardless of status
 *  6. GET returns (code, body?) pair; GET is also sent with Bearer header
 *  7. RequestSigner seam is called for both POST and GET when a signer is present
 *  8. User-Agent header is set on all requests
 *  9. PUT requests behave like POST (throw/silent semantics)
 */
class HttpTransportTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private val projectId = "pk_live_test123"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder().build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // --- Helper ---
    private fun transport(signer: RequestSigner? = null): HttpTransport =
        HttpTransport(
            baseUrl = server.url("/").toString().trimEnd('/'),
            projectId = projectId,
            client = client,
            signer = signer,
        )

    // ========== 1. Authorization header ==========

    @Test
    fun `post sends Authorization Bearer projectId`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))

        transport().post("/v1/devices/register", "{}", op = "register", throwOnError = false)

        val req: RecordedRequest = server.takeRequest()
        assertEquals("Bearer $projectId", req.getHeader("Authorization"))
    }

    @Test
    fun `get sends Authorization Bearer projectId`() = runTest {
        server.enqueue(ContractFixtures.response("preferences_query_response").toMockResponse())

        transport().get("/v1/notifications/categories", op = "registerCategories")

        val req: RecordedRequest = server.takeRequest()
        assertEquals("Bearer $projectId", req.getHeader("Authorization"))
    }

    // ========== NSDK-01 AC6: X-Espresso-SDK on every request ==========

    @Test
    fun `every verb sends X-Espresso-SDK android slash the version`() = runTest {
        val expected = "android/" + EspressoNotify.version
        val t = transport()
        repeat(5) { server.enqueue(MockResponse().setResponseCode(200)) }

        t.post("/v1/a", "{}", op = "post", throwOnError = false)
        t.put("/v1/b", "{}", op = "put", throwOnError = false)
        t.delete("/v1/c", "{}", op = "delete", throwOnError = false)
        t.get("/v1/d", op = "get")
        t.postForBody("/v1/e", "{}", op = "postForBody", throwOnError = false)

        val sent = (1..5).map { server.takeRequest() }
        assertEquals(listOf("POST", "PUT", "DELETE", "GET", "POST"), sent.map { it.method })
        sent.forEach { assertEquals("${it.method} ${it.path}", expected, it.getHeader("X-Espresso-SDK")) }
        assertEquals("android/0.1.0", expected)
    }

    // ========== 2. Content-Type on POST ==========

    @Test
    fun `post sends correct content type`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))

        transport().post("/v1/devices/register", """{"pushToken":"tok"}""", op = "register", throwOnError = false)

        val req = server.takeRequest()
        val ct = req.getHeader("Content-Type") ?: ""
        assertTrue("Expected application/json in Content-Type but got: $ct", ct.contains("application/json"))
    }

    // ========== 3. throw on 4xx/5xx when throwOnError=true ==========

    @Test
    fun `post throwOnError true throws on 400`() = runTest {
        server.enqueue(ContractFixtures.response("error_400_invalid_sdk").toMockResponse())

        try {
            transport().post("/v1/devices/register", "{}", op = "register", throwOnError = true)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(
                "Error message must contain [espresso-notify] register failed: HTTP 400 but was: ${e.message}",
                e.message?.contains("[espresso-notify] register failed: HTTP 400") == true,
            )
        }
    }

    @Test
    fun `post throwOnError true throws on 401`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))

        try {
            transport().post("/v1/devices/identify", "{}", op = "identify", throwOnError = true)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("[espresso-notify] identify failed: HTTP 401") == true)
        }
    }

    @Test
    fun `post throwOnError true throws on 500`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))

        try {
            transport().post("/v1/devices/unregister", "{}", op = "unregister", throwOnError = true)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("[espresso-notify] unregister failed: HTTP 500") == true)
        }
    }

    @Test
    fun `post throwOnError true throws on 404`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))

        try {
            transport().post("/v1/devices/identify", "{}", op = "identify", throwOnError = true)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("[espresso-notify] identify failed: HTTP 404") == true)
        }
    }

    // ========== 4. 200 / 204 → no throw; returns status code ==========

    @Test
    fun `post returns 200 without throwing`() = runTest {
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())

        val code = transport().post("/v1/devices/register", "{}", op = "register", throwOnError = true)

        assertEquals(200, code)
    }

    @Test
    fun `post returns 204 without throwing`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))

        val code = transport().post("/v1/notifications/track", "{}", op = "track", throwOnError = false)

        assertEquals(204, code)
    }

    // ========== 5. throwOnError=false never throws ==========

    @Test
    fun `post throwOnError false does not throw on 400`() = runTest {
        server.enqueue(MockResponse().setResponseCode(400))

        val code = transport().post("/v1/notifications/track", "{}", op = "track", throwOnError = false)

        assertEquals(400, code)
    }

    @Test
    fun `post throwOnError false does not throw on 500`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))

        val code = transport().post("/v1/devices/lifecycle", "{}", op = "recordLifecycle", throwOnError = false)

        assertEquals(500, code)
    }

    // ========== 6. GET returns (code, body?) pair ==========

    @Test
    fun `get returns code and body`() = runTest {
        val fixture = ContractFixtures.response("categories_response")
        val responseBody = fixture.body
        server.enqueue(fixture.toMockResponse())

        val (code, body) = transport().get("/v1/notifications/categories", op = "registerCategories")

        assertEquals(200, code)
        assertEquals(responseBody, body)
    }

    @Test
    fun `get returns null body on 204`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))

        val (code, body) = transport().get("/v1/notifications/categories", op = "registerCategories")

        assertEquals(204, code)
        // Body may be null or empty — not required to be exactly null, but must be empty/null
        assertTrue(body.isNullOrEmpty())
    }

    // ========== 7. RequestSigner seam ==========

    @Test
    fun `post calls signer when signer is present`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))

        var signerCalled = false
        var signerMethod: String? = null
        var signerPath: String? = null

        val signer = RequestSigner { method, path, _, _, builder ->
            signerCalled = true
            signerMethod = method
            signerPath = path
            builder.header("X-KM-Test", "signed")
        }

        transport(signer).post("/v1/devices/register", "{}", op = "register", throwOnError = false)

        assertTrue("Signer must be called for POST", signerCalled)
        assertEquals("POST", signerMethod)
        assertEquals("/v1/devices/register", signerPath)

        val req = server.takeRequest()
        assertEquals("signed", req.getHeader("X-KM-Test"))
    }

    @Test
    fun `get calls signer when signer is present`() = runTest {
        server.enqueue(ContractFixtures.response("preferences_query_response").toMockResponse())

        var signerCalled = false
        var signerMethod: String? = null

        val signer = RequestSigner { method, _, _, _, builder ->
            signerCalled = true
            signerMethod = method
            builder.header("X-KM-Test", "signed-get")
        }

        transport(signer).get("/v1/notifications/categories", op = "registerCategories")

        assertTrue("Signer must be called for GET (signing middleware applies to GET)", signerCalled)
        assertEquals("GET", signerMethod)

        val req = server.takeRequest()
        assertEquals("signed-get", req.getHeader("X-KM-Test"))
    }

    @Test
    fun `put calls signer when signer is present`() = runTest {
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())

        var signerCalled = false
        var signerMethod: String? = null
        var signerPath: String? = null

        val signer = RequestSigner { method, path, _, _, builder ->
            signerCalled = true
            signerMethod = method
            signerPath = path
            builder.header("X-KM-Test", "signed-put")
        }

        transport(signer).put("/v1/devices/metadata", """{"push_token":"tok","metadata":{}}""", op = "updateMetadata", throwOnError = false)

        assertTrue("Signer must be called for PUT", signerCalled)
        assertEquals("PUT", signerMethod)
        assertEquals("/v1/devices/metadata", signerPath)

        val req = server.takeRequest()
        assertEquals("signed-put", req.getHeader("X-KM-Test"))
    }

    @Test
    fun `delete calls signer when signer is present`() = runTest {
        // DELETE /v1/devices is NOT exempt from SignatureVerificationMiddleware (contract, endpoint #9)
        server.enqueue(MockResponse().setResponseCode(204))

        var signerCalled = false
        var signerMethod: String? = null
        var signerPath: String? = null

        val signer = RequestSigner { method, path, _, _, builder ->
            signerCalled = true
            signerMethod = method
            signerPath = path
            builder.header("X-KM-Test", "signed-delete")
        }

        transport(signer).delete("/v1/devices", """{"device_id":"dev123"}""", op = "forgetDevice", throwOnError = false)

        assertTrue("Signer must be called for DELETE (not exempt from SignatureVerificationMiddleware)", signerCalled)
        assertEquals("DELETE", signerMethod)
        assertEquals("/v1/devices", signerPath)

        val req = server.takeRequest()
        assertEquals("signed-delete", req.getHeader("X-KM-Test"))
    }

    @Test
    fun `post does not call signer when signer is null`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))

        // No exception expected — signer=null path
        val code = transport(null).post("/v1/devices/register", "{}", op = "register", throwOnError = false)
        assertEquals(200, code)
    }

    // ========== 8. User-Agent header ==========

    @Test
    fun `post sends User-Agent header`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))

        transport().post("/v1/devices/register", "{}", op = "register", throwOnError = false)

        val req = server.takeRequest()
        val ua = req.getHeader("User-Agent") ?: ""
        assertTrue("User-Agent must start with espresso-android/ but was: $ua", ua.startsWith("espresso-android/"))
    }

    // ========== 9. PUT requests ==========

    @Test
    fun `put sends correct method and throws on 4xx`() = runTest {
        server.enqueue(MockResponse().setResponseCode(400))

        try {
            transport().put("/v1/devices/metadata", """{"push_token":"tok","metadata":{}}""", op = "updateMetadata", throwOnError = true)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("[espresso-notify] updateMetadata failed: HTTP 400") == true)
        }
    }

    @Test
    fun `put sends PUT HTTP method`() = runTest {
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())

        transport().put("/v1/devices/metadata", """{"push_token":"tok","metadata":{}}""", op = "updateMetadata", throwOnError = true)

        val req = server.takeRequest()
        assertEquals("PUT", req.method)
    }

    @Test
    fun `put returns 200 without throwing`() = runTest {
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())

        val code = transport().put("/v1/devices/metadata", """{"push_token":"tok","metadata":{}}""", op = "updateMetadata", throwOnError = true)
        assertEquals(200, code)
    }

    // ========== Error message format ==========

    @Test
    fun `error message matches expected format`() = runTest {
        // CONTRACT.md format: [espresso-notify] <op> failed: HTTP <status>: <statusText> — <path>
        // Example: [espresso-notify] unregister failed: HTTP 403: Client Error — /v1/devices/unregister
        server.enqueue(MockResponse().setResponseCode(403))

        try {
            transport().post("/v1/devices/unregister", "{}", op = "unregister", throwOnError = true)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            val msg = e.message ?: ""
            assertTrue("Message must start with [espresso-notify]", msg.startsWith("[espresso-notify]"))
            assertTrue("Message must contain operation name", msg.contains("unregister"))
            assertTrue("Message must contain 'failed: HTTP'", msg.contains("failed: HTTP"))
            assertTrue("Message must contain status code 403", msg.contains("403"))
            assertTrue("Message must contain path separator '—'", msg.contains("—"))
            assertTrue("Message must contain the endpoint path", msg.contains("/v1/devices/unregister"))
        }
    }

    // ========== EspressoApi route constants ==========

    @Test
    fun `EspressoApi route constants are correct`() {
        assertEquals("/v1/devices/register", EspressoApi.REGISTER)
        assertEquals("/v1/devices/identify", EspressoApi.IDENTIFY)
        assertEquals("/v1/devices/unregister", EspressoApi.UNREGISTER)
        assertEquals("/v1/devices/metadata", EspressoApi.METADATA)
        assertTrue("EspressoApi must not declare a SESSION route (the SDK never calls it)", EspressoApi::class.java.declaredFields.none { it.name == "SESSION" })
        assertEquals("/v1/devices/lifecycle", EspressoApi.LIFECYCLE)
        assertEquals("/v1/devices", EspressoApi.FORGET_DEVICE)
        assertEquals("/v1/notifications/track", EspressoApi.TRACK)
        assertEquals("/v1/notifications/categories", EspressoApi.CATEGORIES)
    }

    // ========== postForBody: direct coverage ==========

    @Test
    fun `postForBody sends Authorization Bearer projectId`() = runTest {
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())

        transport().postForBody("/v1/devices/register", """{"pushToken":"tok"}""", op = "register", throwOnError = false)

        val req = server.takeRequest()
        assertEquals("Bearer $projectId", req.getHeader("Authorization"))
    }

    @Test
    fun `postForBody throws IllegalStateException on 4xx when throwOnError is true`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))

        try {
            transport().postForBody("/v1/devices/register", "{}", op = "register", throwOnError = true)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            val msg = e.message ?: ""
            assertTrue("Error must contain [espresso-notify]", msg.startsWith("[espresso-notify]"))
            assertTrue("Error must contain operation name", msg.contains("register"))
            assertTrue("Error must contain 'failed: HTTP'", msg.contains("failed: HTTP"))
            assertTrue("Error must contain status code 401", msg.contains("401"))
            assertTrue("Error must contain path separator '—'", msg.contains("—"))
            assertTrue("Error must contain the endpoint path", msg.contains("/v1/devices/register"))
        }
    }

    @Test
    fun `postForBody throws IllegalStateException on 5xx when throwOnError is true`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))

        try {
            transport().postForBody("/v1/devices/register", "{}", op = "register", throwOnError = true)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("[espresso-notify] register failed: HTTP 500") == true)
        }
    }

    @Test
    fun `postForBody does not throw on non-2xx when throwOnError is false`() = runTest {
        server.enqueue(MockResponse().setResponseCode(400))

        val (code, _) = transport().postForBody("/v1/devices/register", "{}", op = "register", throwOnError = false)
        assertEquals(400, code)
    }

    @Test
    fun `postForBody returns 200 and body on success`() = runTest {
        val fixture = ContractFixtures.response("register_response")
        val responseBody = fixture.body
        server.enqueue(fixture.toMockResponse())

        val (code, body) = transport().postForBody("/v1/devices/register", """{"pushToken":"tok"}""", op = "register", throwOnError = true)

        assertEquals(200, code)
        assertEquals(responseBody, body)
    }

    @Test
    fun `postForBody returns null body on 204`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))

        val (code, body) = transport().postForBody("/v1/devices/register", "{}", op = "register", throwOnError = false)

        assertEquals(204, code)
        assertTrue(body.isNullOrEmpty())
    }

    @Test
    fun `postForBody calls signer when signer is present`() = runTest {
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())

        var signerCalled = false
        var signerMethod: String? = null
        var signerPath: String? = null
        var signerBody: String? = null

        val signer = RequestSigner { method, path, _, body, builder ->
            signerCalled = true
            signerMethod = method
            signerPath = path
            signerBody = body
            builder.header("X-KM-Signed", "yes")
        }

        transport(signer).postForBody(
            "/v1/devices/register",
            """{"pushToken":"tok"}""",
            op = "register",
            throwOnError = false,
        )

        assertTrue("Signer must be invoked on postForBody calls", signerCalled)
        assertEquals("POST", signerMethod)
        assertEquals("/v1/devices/register", signerPath)
        assertEquals("""{"pushToken":"tok"}""", signerBody)

        val req = server.takeRequest()
        assertEquals("yes", req.getHeader("X-KM-Signed"))
    }

    @Test
    fun `postForBody does not invoke signer when signer is null`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))

        // Should not throw — signer=null path must be safe
        val (code, _) = transport(null).postForBody("/v1/devices/register", "{}", op = "register", throwOnError = false)
        assertEquals(200, code)
    }

    @Test
    fun `postForBody error message matches canonical format`() = runTest {
        // CONTRACT.md format: [espresso-notify] <op> failed: HTTP <status>: <statusText> — <path>
        server.enqueue(MockResponse().setResponseCode(403).setStatus("HTTP/1.1 403 Forbidden"))

        try {
            transport().postForBody("/v1/devices/register", "{}", op = "register", throwOnError = true)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            val msg = e.message ?: ""
            // Verify all required parts of the error message format
            assertTrue("Must start with [espresso-notify]", msg.startsWith("[espresso-notify]"))
            assertTrue("Must contain op name", msg.contains("register"))
            assertTrue("Must contain 'failed: HTTP'", msg.contains("failed: HTTP"))
            assertTrue("Must contain status code", msg.contains("403"))
            assertTrue("Must contain '—' separator", msg.contains("—"))
            assertTrue("Must contain path", msg.contains("/v1/devices/register"))
        }
    }

    // ========== DELETE requests ==========

    @Test
    fun `delete sends DELETE HTTP method`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))

        transport().delete("/v1/devices", """{"device_id":"dev123"}""", op = "forgetDevice", throwOnError = true)

        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
    }

    @Test
    fun `delete returns 204 without throwing`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))

        val code = transport().delete("/v1/devices", """{"device_id":"dev123"}""", op = "forgetDevice", throwOnError = true)
        assertEquals(204, code)
    }

    @Test
    fun `delete throws on non-2xx when throwOnError is true`() = runTest {
        server.enqueue(MockResponse().setResponseCode(400))

        try {
            transport().delete("/v1/devices", """{}""", op = "forgetDevice", throwOnError = true)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("[espresso-notify] forgetDevice failed: HTTP 400") == true)
        }
    }
}

// feature: security.private-transport
