package com.espressonotify.android.device

import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.HttpTransport
import com.espressonotify.android.transport.Transport
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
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
import org.robolectric.annotation.Config

/**
 * Unit tests for [DeviceIdentityManager] using [MockWebServer].
 *
 * Tests cover identify(), unregister(), and updateMetadata() per the API contract.
 *
 * Acceptance criteria:
 *
 * ### identify()
 *  - Sends POST to /v1/devices/identify
 *  - pushToken is camelCase in the body (per the backend)
 *  - User object is nested — not flat — with external_id binding:required inside user
 *  - external_id is present in user object
 *  - Name is present in user object when supplied
 *  - Name is absent from user object when null
 *  - Throws IllegalStateException on non-2xx (with [espresso-notify] prefix)
 *  - Succeeds on 200
 *  - Debounce: same externalId → no network request (returns without calling backend)
 *  - re-identify: different externalId → posts new request, updates local state
 *  - Authorization: Bearer <projectId> header is set
 *  - Content-Type: application/json is set
 *  - Flat body (no nested user) is NOT what we send (safety regression)
 *  - snake_case push_token must NOT appear in body (camelCase required)
 *
 * ### unregister()
 *  - Sends POST to /v1/devices/unregister
 *  - pushToken is camelCase in the body (per the backend)
 *  - Body has ONLY pushToken — no user object or external_id
 *  - Throws on non-2xx
 *  - Succeeds on 200
 *  - Clears the local externalId state after success (identity → anonymous)
 *  - snake_case push_token must NOT appear in body (camelCase required)
 *  - Authorization: Bearer header is set
 *
 * ### updateMetadata()
 *  - Sends PUT to /v1/devices/metadata
 *  - push_token is snake_case in the body (per the backend)
 *  - Metadata is serialized as a nested JSON object
 *  - Throws on non-2xx
 *  - Succeeds on 200
 *  - Empty metadata map → sends empty metadata object (not absent)
 *  - Metadata supports String, Int, Boolean, Double, Long values
 *  - Metadata supports null values (serialized as JSON null)
 *  - camelCase pushToken must NOT appear in body (snake_case required here)
 *  - Authorization: Bearer header is set
 *  - PUT HTTP method is used (not POST)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceIdentityManagerTest {

    private lateinit var server: MockWebServer
    private lateinit var transport: Transport
    private lateinit var store: InMemorySecureStore
    private val projectId = "pk_live_test456"
    private val testPushToken = "fcm-token-identity-test"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store = InMemorySecureStore()
        // Pre-populate the store with a push token, as identify/unregister read it from store.
        store.put(DeviceRegistrar.KEY_PUSH_TOKEN, testPushToken)
        transport = HttpTransport(
            baseUrl = server.url("/").toString().trimEnd('/'),
            projectId = projectId,
            client = OkHttpClient.Builder().build(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // Helper: enqueue a 200 JSON success response
    private fun enqueueSuccess(body: String = """{"success":true}""") {
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    // Helper: parse the recorded request body as JSONObject
    private fun RecordedRequest.bodyJson(): JSONObject = JSONObject(body.readUtf8())

    // Helper: build a DeviceIdentityManager backed by the test server
    private fun manager(
        currentExternalId: String? = null,
    ): DeviceIdentityManager = DeviceIdentityManager(
        transport = transport,
        store = store,
        currentExternalId = currentExternalId,
    )

    // =========================================================================
    // identify() tests
    // =========================================================================

    // Correct path
    @Test
    fun `identify POSTs to correct path`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":1,"external_id":"user-ext-001"}""")
        val m = manager()

        m.identify("user-ext-001")

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals(EspressoApi.IDENTIFY, req.path)
    }

    // camelCase pushToken (not push_token)
    @Test
    fun `identify sends pushToken in camelCase`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":1,"external_id":"user-ext-002"}""")
        val m = manager()

        m.identify("user-ext-002")

        val body = server.takeRequest().bodyJson()
        assertTrue("Body must contain camelCase 'pushToken'", body.has("pushToken"))
        assertEquals("pushToken value must match stored token", testPushToken, body.getString("pushToken"))
        assertFalse("Body must NOT contain snake_case 'push_token'", body.has("push_token"))
    }

    // User object is nested (not flat)
    @Test
    fun `identify sends user object nested not flat`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":1,"external_id":"user-ext-003"}""")
        val m = manager()

        m.identify("user-ext-003")

        val body = server.takeRequest().bodyJson()
        assertTrue("Body must contain 'user' object", body.has("user"))
        val user = body.getJSONObject("user")
        // external_id and name must be INSIDE the user object, not at the top level
        assertTrue("user.external_id must be present", user.has("external_id"))
        assertFalse("external_id must NOT be at top-level (must be nested)", body.has("external_id"))
    }

    // external_id in user
    @Test
    fun `identify sends correct external_id in user object`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":5,"external_id":"user-xyz"}""")
        val m = manager()

        m.identify("user-xyz")

        val body = server.takeRequest().bodyJson()
        val user = body.getJSONObject("user")
        assertEquals("user.external_id must match", "user-xyz", user.getString("external_id"))
    }

    // Name present when supplied
    @Test
    fun `identify sends name in user object when provided`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":7,"external_id":"user-with-name"}""")
        val m = manager()

        m.identify("user-with-name", name = "Alice")

        val body = server.takeRequest().bodyJson()
        val user = body.getJSONObject("user")
        assertTrue("user.name must be present when supplied", user.has("name"))
        assertEquals("user.name must match", "Alice", user.getString("name"))
    }

    // Name absent when null
    @Test
    fun `identify omits name from user object when null`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":8,"external_id":"user-no-name"}""")
        val m = manager()

        m.identify("user-no-name", name = null)

        val body = server.takeRequest().bodyJson()
        val user = body.getJSONObject("user")
        assertFalse("user.name must be absent when null", user.has("name"))
    }

    // Throws on non-2xx
    @Test
    fun `identify throws IllegalStateException on 404`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        val m = manager()

        try {
            m.identify("user-missing")
            fail("Expected IllegalStateException on 404")
        } catch (e: IllegalStateException) {
            val msg = e.message ?: ""
            assertTrue(
                "Error must contain '[espresso-notify] identify failed: HTTP 404' but was: $msg",
                msg.contains("[espresso-notify] identify failed: HTTP 404"),
            )
        }
    }

    @Test
    fun `identify throws IllegalStateException on 401`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        val m = manager()

        try {
            m.identify("user-auth-fail")
            fail("Expected IllegalStateException on 401")
        } catch (e: IllegalStateException) {
            assertTrue(
                e.message?.contains("[espresso-notify] identify failed: HTTP 401") == true,
            )
        }
    }

    @Test
    fun `identify throws IllegalStateException on 409`() = runTest {
        server.enqueue(MockResponse().setResponseCode(409))
        val m = manager()

        try {
            m.identify("user-conflict")
            fail("Expected IllegalStateException on 409")
        } catch (e: IllegalStateException) {
            assertTrue(
                e.message?.contains("[espresso-notify] identify failed: HTTP 409") == true,
            )
        }
    }

    // Succeeds on 200
    @Test
    fun `identify succeeds on 200`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":10,"external_id":"user-ok"}""")
        val m = manager()

        // Must not throw
        m.identify("user-ok")
    }

    // Debounce — same externalId → no network request
    @Test
    fun `identify is debounced when externalId is unchanged`() = runTest {
        val m = manager(currentExternalId = "user-same")
        // No enqueued response — if a request is made, MockWebServer will fail with a timeout

        // Should return without making any network call
        m.identify("user-same")

        assertEquals(
            "No request must be made when externalId is unchanged",
            0,
            server.requestCount,
        )
    }

    // re-identify — different externalId → posts new request
    @Test
    fun `identify re-identifies when switching to a different externalId`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":20,"external_id":"user-new"}""")
        val m = manager(currentExternalId = "user-old")

        m.identify("user-new")

        assertEquals("One request must be made on re-identify", 1, server.requestCount)
        val body = server.takeRequest().bodyJson()
        val user = body.getJSONObject("user")
        assertEquals("user.external_id must be the new id", "user-new", user.getString("external_id"))
    }

    // Continued: verify externalId state is updated after re-identify
    @Test
    fun `identify updates local externalId state after success`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":21,"external_id":"user-new"}""")
        val m = manager(currentExternalId = null)

        m.identify("user-new")

        assertEquals("currentExternalId must be updated after identify", "user-new", m.currentExternalId)
    }

    // Authorization header
    @Test
    fun `identify sends Authorization Bearer header`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":1,"external_id":"user-auth"}""")
        val m = manager()

        m.identify("user-auth")

        val req = server.takeRequest()
        assertEquals("Bearer $projectId", req.getHeader("Authorization"))
    }

    // Content-Type
    @Test
    fun `identify sends Content-Type application json`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":1,"external_id":"user-ct"}""")
        val m = manager()

        m.identify("user-ct")

        val req = server.takeRequest()
        val ct = req.getHeader("Content-Type") ?: ""
        assertTrue("Content-Type must contain application/json but was: $ct", ct.contains("application/json"))
    }

    // Flat body is NOT sent (regression guard)
    @Test
    fun `identify does not send external_id at top level`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":1,"external_id":"user-flat-check"}""")
        val m = manager()

        m.identify("user-flat-check")

        val body = server.takeRequest().bodyJson()
        assertFalse(
            "external_id must NOT be at top-level (flat body fails backend binding)",
            body.has("external_id"),
        )
    }

    // snake_case push_token must NOT appear
    @Test
    fun `identify never sends snake_case push_token field`() = runTest {
        enqueueSuccess("""{"success":true,"user_id":1,"external_id":"user-snake-check"}""")
        val m = manager()

        m.identify("user-snake-check")

        val body = server.takeRequest().bodyJson()
        assertFalse(
            "Body must NOT contain snake_case 'push_token' — identify uses camelCase 'pushToken'",
            body.has("push_token"),
        )
    }

    // =========================================================================
    // unregister() tests
    // =========================================================================

    // Correct path
    @Test
    fun `unregister POSTs to correct path`() = runTest {
        enqueueSuccess()
        val m = manager(currentExternalId = "user-to-unregister")

        m.unregister()

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals(EspressoApi.UNREGISTER, req.path)
    }

    // camelCase pushToken
    @Test
    fun `unregister sends pushToken in camelCase`() = runTest {
        enqueueSuccess()
        val m = manager(currentExternalId = "user-to-unregister")

        m.unregister()

        val body = server.takeRequest().bodyJson()
        assertTrue("Body must contain camelCase 'pushToken'", body.has("pushToken"))
        assertEquals("pushToken value must match stored token", testPushToken, body.getString("pushToken"))
        assertFalse("Body must NOT contain snake_case 'push_token'", body.has("push_token"))
    }

    // Body has ONLY pushToken (no user object or external_id)
    @Test
    fun `unregister body contains only pushToken field`() = runTest {
        enqueueSuccess()
        val m = manager(currentExternalId = "user-to-unregister")

        m.unregister()

        val body = server.takeRequest().bodyJson()
        assertEquals("body must have exactly 1 key (pushToken only)", 1, body.length())
        assertTrue("Body must contain 'pushToken'", body.has("pushToken"))
        assertFalse("Body must NOT contain 'user'", body.has("user"))
        assertFalse("Body must NOT contain 'external_id'", body.has("external_id"))
    }

    // Throws on non-2xx
    @Test
    fun `unregister throws on 404`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        val m = manager(currentExternalId = "user-to-unregister")

        try {
            m.unregister()
            fail("Expected IllegalStateException on 404")
        } catch (e: IllegalStateException) {
            val msg = e.message ?: ""
            assertTrue(
                "Error must contain '[espresso-notify] unregister failed: HTTP 404' but was: $msg",
                msg.contains("[espresso-notify] unregister failed: HTTP 404"),
            )
        }
    }

    @Test
    fun `unregister throws on 500`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        val m = manager()

        try {
            m.unregister()
            fail("Expected IllegalStateException on 500")
        } catch (e: IllegalStateException) {
            assertTrue(
                e.message?.contains("[espresso-notify] unregister failed: HTTP 500") == true,
            )
        }
    }

    // Succeeds on 200
    @Test
    fun `unregister succeeds on 200`() = runTest {
        enqueueSuccess()
        val m = manager(currentExternalId = "user-to-unregister")

        // Must not throw
        m.unregister()
    }

    // Clears local externalId after success (anonymizes)
    @Test
    fun `unregister clears local externalId state after success`() = runTest {
        enqueueSuccess()
        val m = manager(currentExternalId = "user-to-clear")

        m.unregister()

        assertNull(
            "currentExternalId must be null after unregister (anonymized, not deleted)",
            m.currentExternalId,
        )
    }

    // externalId is NOT cleared when unregister throws
    @Test
    fun `unregister does not clear local state when it throws`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        val m = manager(currentExternalId = "user-stays-on-failure")

        try {
            m.unregister()
        } catch (_: IllegalStateException) {
            // expected
        }

        assertEquals(
            "currentExternalId must remain unchanged when unregister fails",
            "user-stays-on-failure",
            m.currentExternalId,
        )
    }

    // snake_case push_token must NOT appear
    @Test
    fun `unregister never sends snake_case push_token`() = runTest {
        enqueueSuccess()
        val m = manager()

        m.unregister()

        val body = server.takeRequest().bodyJson()
        assertFalse(
            "Body must NOT contain snake_case 'push_token' — unregister uses camelCase 'pushToken'",
            body.has("push_token"),
        )
    }

    // Authorization header
    @Test
    fun `unregister sends Authorization Bearer header`() = runTest {
        enqueueSuccess()
        val m = manager()

        m.unregister()

        val req = server.takeRequest()
        assertEquals("Bearer $projectId", req.getHeader("Authorization"))
    }

    // =========================================================================
    // updateMetadata() tests
    // =========================================================================

    // Correct path
    @Test
    fun `updateMetadata PUTs to correct path`() = runTest {
        enqueueSuccess()
        val m = manager()

        m.updateMetadata(mapOf("key" to "value"))

        val req = server.takeRequest()
        assertEquals("PUT", req.method)
        assertEquals(EspressoApi.METADATA, req.path)
    }

    // snake_case push_token (not camelCase pushToken!)
    @Test
    fun `updateMetadata sends push_token in snake_case`() = runTest {
        enqueueSuccess()
        val m = manager()

        m.updateMetadata(mapOf("key" to "value"))

        val body = server.takeRequest().bodyJson()
        assertTrue("Body must contain snake_case 'push_token'", body.has("push_token"))
        assertEquals("push_token value must match stored token", testPushToken, body.getString("push_token"))
        assertFalse("Body must NOT contain camelCase 'pushToken'", body.has("pushToken"))
    }

    // Metadata as nested JSON object
    @Test
    fun `updateMetadata sends metadata as nested JSON object`() = runTest {
        enqueueSuccess()
        val m = manager()

        m.updateMetadata(mapOf("locale" to "pt-BR", "custom_flag" to "true"))

        val body = server.takeRequest().bodyJson()
        assertTrue("Body must contain 'metadata'", body.has("metadata"))
        val meta = body.getJSONObject("metadata")
        assertEquals("locale", "pt-BR", meta.getString("locale"))
        assertEquals("custom_flag", "true", meta.getString("custom_flag"))
    }

    // Throws on non-2xx
    @Test
    fun `updateMetadata throws on 400`() = runTest {
        server.enqueue(MockResponse().setResponseCode(400))
        val m = manager()

        try {
            m.updateMetadata(mapOf("key" to "value"))
            fail("Expected IllegalStateException on 400")
        } catch (e: IllegalStateException) {
            val msg = e.message ?: ""
            assertTrue(
                "Error must contain '[espresso-notify] updateMetadata failed: HTTP 400' but was: $msg",
                msg.contains("[espresso-notify] updateMetadata failed: HTTP 400"),
            )
        }
    }

    @Test
    fun `updateMetadata throws on 500`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        val m = manager()

        try {
            m.updateMetadata(mapOf("key" to "value"))
            fail("Expected IllegalStateException on 500")
        } catch (e: IllegalStateException) {
            assertTrue(
                e.message?.contains("[espresso-notify] updateMetadata failed: HTTP 500") == true,
            )
        }
    }

    // Succeeds on 200
    @Test
    fun `updateMetadata succeeds on 200`() = runTest {
        enqueueSuccess()
        val m = manager()

        // Must not throw
        m.updateMetadata(mapOf("key" to "value"))
    }

    // Empty metadata map → sends empty metadata object (not absent)
    @Test
    fun `updateMetadata sends empty metadata object when map is empty`() = runTest {
        enqueueSuccess()
        val m = manager()

        m.updateMetadata(emptyMap())

        val body = server.takeRequest().bodyJson()
        assertTrue("Body must contain 'metadata' even when map is empty", body.has("metadata"))
        val meta = body.getJSONObject("metadata")
        assertEquals("metadata must be an empty object", 0, meta.length())
    }

    // Metadata supports String, Int, Boolean, Double, Long values
    @Test
    fun `updateMetadata serializes various value types correctly`() = runTest {
        enqueueSuccess()
        val m = manager()

        m.updateMetadata(
            mapOf(
                "str_key" to "hello",
                "int_key" to 42,
                "bool_key" to true,
                "double_key" to 3.14,
                "long_key" to 9876543210L,
            ),
        )

        val body = server.takeRequest().bodyJson()
        val meta = body.getJSONObject("metadata")
        assertEquals("str_key", "hello", meta.getString("str_key"))
        assertEquals("int_key", 42, meta.getInt("int_key"))
        assertEquals("bool_key", true, meta.getBoolean("bool_key"))
        assertEquals("double_key", 3.14, meta.getDouble("double_key"), 0.001)
        assertEquals("long_key", 9876543210L, meta.getLong("long_key"))
    }

    // Metadata Float values serialize as JSON numbers, not strings
    @Test
    fun `updateMetadata serializes Float values as JSON numbers not strings`() = runTest {
        enqueueSuccess()
        val m = manager()

        m.updateMetadata(mapOf("float_key" to 3.14f))

        val body = server.takeRequest().bodyJson()
        val meta = body.getJSONObject("metadata")
        assertTrue("float_key must be present", meta.has("float_key"))
        // Verify it is a numeric type (getDouble works), not a string (getString would also work but
        // the JSON type would be wrong — isNull() returns false for strings too, so we check optString
        // is not equal to "3.14" or similar; the clean way is to check the raw token type via opt()).
        val raw = meta.opt("float_key")
        assertFalse(
            "float_key must NOT be serialized as a string (was: ${raw?.javaClass?.simpleName} = $raw)",
            raw is String,
        )
        assertEquals("float_key numeric value must be ~3.14", 3.14, meta.getDouble("float_key"), 0.01)
    }

    // Metadata supports null values
    @Test
    fun `updateMetadata serializes null values as JSON null`() = runTest {
        enqueueSuccess()
        val m = manager()

        m.updateMetadata(mapOf("null_key" to null))

        val body = server.takeRequest().bodyJson()
        val meta = body.getJSONObject("metadata")
        assertTrue("null_key must be present in metadata", meta.has("null_key"))
        assertTrue("null_key must be JSON null", meta.isNull("null_key"))
    }

    // camelCase pushToken must NOT appear
    @Test
    fun `updateMetadata never sends camelCase pushToken field`() = runTest {
        enqueueSuccess()
        val m = manager()

        m.updateMetadata(mapOf("key" to "value"))

        val body = server.takeRequest().bodyJson()
        assertFalse(
            "Body must NOT contain camelCase 'pushToken' — metadata endpoint uses snake_case 'push_token'",
            body.has("pushToken"),
        )
    }

    // Authorization header
    @Test
    fun `updateMetadata sends Authorization Bearer header`() = runTest {
        enqueueSuccess()
        val m = manager()

        m.updateMetadata(mapOf("key" to "value"))

        val req = server.takeRequest()
        assertEquals("Bearer $projectId", req.getHeader("Authorization"))
    }

    // PUT method (not POST)
    @Test
    fun `updateMetadata uses PUT HTTP method`() = runTest {
        enqueueSuccess()
        val m = manager()

        m.updateMetadata(mapOf("key" to "value"))

        val req = server.takeRequest()
        assertEquals("PUT", req.method)
    }

    // =========================================================================
    // Failure-safety: state must NOT be mutated on error
    // =========================================================================

    // Inverse: identify() must leave currentExternalId unchanged on 500
    @Test
    fun `identify does not update currentExternalId when backend returns 500`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        val m = manager(currentExternalId = "user-old")

        try {
            m.identify("user-new")
            fail("Expected IllegalStateException on 500")
        } catch (_: IllegalStateException) {
            // expected — verify state is unchanged
        }

        assertEquals(
            "currentExternalId must remain 'user-old' when identify() throws on 500",
            "user-old",
            m.currentExternalId,
        )
    }

    // =========================================================================
    // Missing push token guard (IMPORTANT)
    //
    // When DeviceRegistrar.KEY_PUSH_TOKEN is absent from the store (i.e., register()
    // was never called), identify/unregister/updateMetadata must throw locally with a
    // clear human-readable message instead of sending an empty string to the backend
    // (which would result in a backend 404 — correct per the contract but confusing to debug).
    // =========================================================================

    // identify() throws locally when push token is missing
    @Test
    fun `identify throws locally when push token is not registered`() = runTest {
        // Store has NO push token — register() was never called
        val emptyStore = InMemorySecureStore()
        val mgr = DeviceIdentityManager(
            transport = transport,
            store = emptyStore,
            currentExternalId = null,
        )

        try {
            mgr.identify("user-no-token")
            fail("Expected IllegalStateException when no push token is stored")
        } catch (e: IllegalStateException) {
            val msg = e.message ?: ""
            assertTrue(
                "Error must mention device not registered. Was: $msg",
                msg.contains("not registered") || msg.contains("register first"),
            )
            // Must NOT have made any network call
            assertEquals("No network request must be made when token is missing", 0, server.requestCount)
        }
    }

    // unregister() throws locally when push token is missing
    @Test
    fun `unregister throws locally when push token is not registered`() = runTest {
        val emptyStore = InMemorySecureStore()
        val mgr = DeviceIdentityManager(
            transport = transport,
            store = emptyStore,
            currentExternalId = null,
        )

        try {
            mgr.unregister()
            fail("Expected IllegalStateException when no push token is stored")
        } catch (e: IllegalStateException) {
            val msg = e.message ?: ""
            assertTrue(
                "Error must mention device not registered. Was: $msg",
                msg.contains("not registered") || msg.contains("register first"),
            )
            assertEquals("No network request must be made when token is missing", 0, server.requestCount)
        }
    }

    // updateMetadata() throws locally when push token is missing
    @Test
    fun `updateMetadata throws locally when push token is not registered`() = runTest {
        val emptyStore = InMemorySecureStore()
        val mgr = DeviceIdentityManager(
            transport = transport,
            store = emptyStore,
            currentExternalId = null,
        )

        try {
            mgr.updateMetadata(mapOf("key" to "value"))
            fail("Expected IllegalStateException when no push token is stored")
        } catch (e: IllegalStateException) {
            val msg = e.message ?: ""
            assertTrue(
                "Error must mention device not registered. Was: $msg",
                msg.contains("not registered") || msg.contains("register first"),
            )
            assertEquals("No network request must be made when token is missing", 0, server.requestCount)
        }
    }

    // =========================================================================
    // Identity state machine tests
    // =========================================================================

    @Test
    fun `identity state transitions anonymous to identified to anonymous`() = runTest {
        // Anonymous → identified via identify()
        enqueueSuccess("""{"success":true,"user_id":30,"external_id":"user-state-machine"}""")
        val m = manager(currentExternalId = null)

        assertNull("Initial state must be anonymous", m.currentExternalId)

        m.identify("user-state-machine")
        assertEquals("After identify, must be IDENTIFIED", "user-state-machine", m.currentExternalId)

        // Identified → anonymous via unregister()
        enqueueSuccess()
        m.unregister()
        assertNull("After unregister, must be ANONYMOUS (anonymized, not deleted)", m.currentExternalId)
    }

    @Test
    fun `re-identify transitions from identified to new identity`() = runTest {
        // Already identified as user-A
        enqueueSuccess("""{"success":true,"user_id":40,"external_id":"user-B"}""")
        val m = manager(currentExternalId = "user-A")

        // Re-identify as user-B
        m.identify("user-B")

        assertEquals("After re-identify, must be IDENTIFIED with new id", "user-B", m.currentExternalId)
        assertEquals("Exactly one request must be made", 1, server.requestCount)
    }
}

// feature: identity.identify
// feature: identity.logout
