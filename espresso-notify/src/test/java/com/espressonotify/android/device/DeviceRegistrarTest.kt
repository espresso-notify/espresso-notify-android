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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for [DeviceRegistrar] (AND-6 / #820) using [MockWebServer].
 *
 * Robolectric is used to provide the Android runtime environment (specifically
 * [org.json.JSONObject] which is an Android API not available in plain JVM unit tests).
 *
 * Acceptance criteria (from implementation guide):
 *  1. pushToken is camelCase in the request body (contract: `pushToken`, binding `:232`).
 *  2. platform is exactly "android".
 *  3. provider is "fcm" when non-empty (always for Android — must always be present).
 *  4. provider is OMITTED when explicitly set to empty (back-compat: empty → "expo" default).
 *  5. device_id, app_version, os_version, timezone, language are snake_case in body.
 *  6. user object is present with external_id and name when provided; omitted when absent.
 *  7. user.external_id only when user is present; nested under "user" key (binding requires nesting).
 *  8. metadata is serialized as a nested object when provided.
 *  9. Non-2xx response → throws IllegalStateException with "[espresso-notify] register failed: HTTP <code>".
 * 10. 200 response → returns RegisterResponse with id and user_id.
 * 11. signing_secret in response → persisted in SecureStore under "signing_secret".
 * 12. No signing_secret in response → store key absent (not written).
 * 13. Authorization: Bearer <projectId> header is set.
 * 14. POST /v1/devices/register path is used.
 * 15. Content-Type application/json is set.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceRegistrarTest {

    private lateinit var server: MockWebServer
    private lateinit var transport: Transport
    private lateinit var store: InMemorySecureStore
    private val projectId = "pk_live_test123"

    // Minimal valid DeviceInfo for tests
    private val testDeviceInfo = DeviceInfo(
        appVersion = "1.2.3",
        osVersion = "14",
        timezone = "America/Sao_Paulo",
        language = "pt-BR",
        deviceId = "test-device-uuid-1234",
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store = InMemorySecureStore()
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

    // Helper: enqueue a successful register response
    private fun enqueueSuccess(
        id: Long = 42L,
        userId: Long = 0L,
        signingSecret: String? = null,
    ) {
        val body = buildString {
            append("""{"success":true,"id":$id,"user_id":$userId""")
            if (signingSecret != null) append(""","signing_secret":"$signingSecret"""")
            append("}")
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    // Helper: parse recorded request body
    private fun RecordedRequest.bodyJson(): JSONObject = JSONObject(body.readUtf8())

    // ========== 1. pushToken is camelCase ==========

    @Test
    fun `register sends pushToken in camelCase`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(
            pushToken = "fcm-token-abc",
            deviceInfo = testDeviceInfo,
        )

        val body = server.takeRequest().bodyJson()
        assertTrue("Body must contain camelCase 'pushToken'", body.has("pushToken"))
        assertEquals("pushToken value must match", "fcm-token-abc", body.getString("pushToken"))
        assertFalse("Body must NOT contain snake_case 'push_token'", body.has("push_token"))
    }

    // ========== 2. platform is exactly "android" ==========

    @Test
    fun `register sends platform android`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo)

        val body = server.takeRequest().bodyJson()
        assertEquals("platform must be 'android'", "android", body.getString("platform"))
    }

    // ========== 3. provider is "fcm" when non-empty ==========

    @Test
    fun `register sends provider fcm when provider is fcm`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(
            pushToken = "fcm-token",
            deviceInfo = testDeviceInfo,
            provider = "fcm",
        )

        val body = server.takeRequest().bodyJson()
        assertTrue("Body must contain 'provider' when non-empty", body.has("provider"))
        assertEquals("provider must be 'fcm'", "fcm", body.getString("provider"))
    }

    @Test
    fun `register uses fcm as default provider`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        // Default provider (no explicit arg) → must send "fcm" for Android
        registrar.register(
            pushToken = "fcm-token",
            deviceInfo = testDeviceInfo,
        )

        val body = server.takeRequest().bodyJson()
        assertTrue("Body must contain 'provider' by default", body.has("provider"))
        assertEquals("default provider must be 'fcm'", "fcm", body.getString("provider"))
    }

    // ========== 4. provider omitted when explicitly empty ==========

    @Test
    fun `register omits provider when explicitly empty string`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(
            pushToken = "fcm-token",
            deviceInfo = testDeviceInfo,
            provider = "",  // explicitly empty → OMIT (back-compat)
        )

        val body = server.takeRequest().bodyJson()
        assertFalse(
            "Body must NOT contain 'provider' when empty string is passed",
            body.has("provider"),
        )
    }

    // ========== 5. device_id, app_version, os_version, timezone, language snake_case ==========

    @Test
    fun `register sends device_id app_version os_version timezone language in snake_case`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo, language = "pt-BR")

        val body = server.takeRequest().bodyJson()
        assertEquals("device_id", "test-device-uuid-1234", body.optString("device_id"))
        assertEquals("app_version", "1.2.3", body.optString("app_version"))
        assertEquals("os_version", "14", body.optString("os_version"))
        assertEquals("timezone", "America/Sao_Paulo", body.optString("timezone"))
        assertEquals("language", "pt-BR", body.optString("language"))
    }

    @Test
    fun `register sends no language unless the app chose one, and the device language goes in metadata locale`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo.copy(language = "fr-FR"))

        val body = server.takeRequest().bodyJson()
        assertFalse("the language of the device never fills language", body.has("language"))
        assertEquals("fr-FR", body.getJSONObject("metadata").getString("locale"))
    }

    @Test
    fun `register omits app_version when null`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)
        val infoNoVersion = testDeviceInfo.copy(appVersion = null)

        registrar.register(pushToken = "fcm-token", deviceInfo = infoNoVersion)

        val body = server.takeRequest().bodyJson()
        assertFalse("app_version must be omitted when null", body.has("app_version"))
    }

    // ========== 6. user object nested when provided ==========

    @Test
    fun `register sends user object nested with external_id and name`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(
            pushToken = "fcm-token",
            deviceInfo = testDeviceInfo,
            userExternalId = "user-ext-123",
            userName = "Alice",
        )

        val body = server.takeRequest().bodyJson()
        assertTrue("Body must contain 'user' object", body.has("user"))
        val user = body.getJSONObject("user")
        assertEquals("user.external_id must match", "user-ext-123", user.getString("external_id"))
        assertEquals("user.name must match", "Alice", user.getString("name"))
    }

    @Test
    fun `register sends user object with only external_id when name is null`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(
            pushToken = "fcm-token",
            deviceInfo = testDeviceInfo,
            userExternalId = "user-ext-456",
            userName = null,
        )

        val body = server.takeRequest().bodyJson()
        assertTrue("Body must contain 'user' object", body.has("user"))
        val user = body.getJSONObject("user")
        assertEquals("user.external_id must match", "user-ext-456", user.getString("external_id"))
        assertFalse("user.name must be absent when null", user.has("name"))
    }

    // ========== 7. user object omitted when no externalId ==========

    @Test
    fun `register omits user object when no userExternalId`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo)

        val body = server.takeRequest().bodyJson()
        assertFalse("Body must NOT contain 'user' when no externalId provided", body.has("user"))
    }

    // ========== 8. metadata nested object ==========

    @Test
    fun `register sends metadata as nested JSON object`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(
            pushToken = "fcm-token",
            deviceInfo = testDeviceInfo,
            metadata = mapOf("locale" to "pt-BR", "custom_key" to "custom_value"),
        )

        val body = server.takeRequest().bodyJson()
        assertTrue("Body must contain 'metadata'", body.has("metadata"))
        val meta = body.getJSONObject("metadata")
        assertEquals("locale", "pt-BR", meta.getString("locale"))
        assertEquals("custom_key", "custom_value", meta.getString("custom_key"))
    }

    @Test
    fun `register sends only the automatic fields as metadata when the app gives none`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo, metadata = null)

        // PAR-06: the metadata object always carries the automatic fields (it was omitted before).
        val meta = server.takeRequest().bodyJson().getJSONObject("metadata")
        assertEquals(setOf("locale", "timezone", "app_version", "os_version"), meta.keys().asSequence().toSet())
    }

    // ========== 9. Non-2xx throws ==========

    @Test
    fun `register throws on 401`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        val registrar = DeviceRegistrar(transport, store)

        try {
            registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo)
            fail("Expected IllegalStateException on 401")
        } catch (e: IllegalStateException) {
            val msg = e.message ?: ""
            assertTrue(
                "Error must contain '[espresso-notify] register failed: HTTP 401' but was: $msg",
                msg.contains("[espresso-notify] register failed: HTTP 401"),
            )
        }
    }

    @Test
    fun `register throws on 400`() = runTest {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"bad_request"}"""))
        val registrar = DeviceRegistrar(transport, store)

        try {
            registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo)
            fail("Expected IllegalStateException on 400")
        } catch (e: IllegalStateException) {
            assertTrue(
                e.message?.contains("[espresso-notify] register failed: HTTP 400") == true,
            )
        }
    }

    @Test
    fun `register throws on 500`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        val registrar = DeviceRegistrar(transport, store)

        try {
            registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo)
            fail("Expected IllegalStateException on 500")
        } catch (e: IllegalStateException) {
            assertTrue(
                e.message?.contains("[espresso-notify] register failed: HTTP 500") == true,
            )
        }
    }

    // ========== 10. 200 returns RegisterResponse ==========

    @Test
    fun `register returns RegisterResponse on 200`() = runTest {
        enqueueSuccess(id = 99L, userId = 7L)
        val registrar = DeviceRegistrar(transport, store)

        val response = registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo)

        assertNotNull("RegisterResponse must not be null", response)
        assertEquals("id must match", 99L, response.id)
        assertEquals("userId must match", 7L, response.userId)
        assertNull("signingSecret must be null when absent from response", response.signingSecret)
    }

    // ========== 11. signing_secret persisted when present ==========

    @Test
    fun `register persists signing_secret from response`() = runTest {
        enqueueSuccess(id = 1L, userId = 0L, signingSecret = "base64EncodedHmacKey==")
        val registrar = DeviceRegistrar(transport, store)

        val response = registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo)

        assertEquals(
            "signing_secret must be returned in response",
            "base64EncodedHmacKey==",
            response.signingSecret,
        )
        assertEquals(
            "signing_secret must be persisted in SecureStore",
            "base64EncodedHmacKey==",
            store.get("signing_secret"),
        )
    }

    // ========== 12. No signing_secret → store key absent ==========

    @Test
    fun `register does not write signing_secret to store when absent from response`() = runTest {
        enqueueSuccess(id = 1L, userId = 0L, signingSecret = null)
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo)

        assertFalse(
            "signing_secret must NOT be written to store when absent from response",
            store.contains("signing_secret"),
        )
    }

    // ========== 13. Authorization header ==========

    @Test
    fun `register sends Authorization Bearer header`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo)

        val req = server.takeRequest()
        assertEquals("Bearer $projectId", req.getHeader("Authorization"))
    }

    // ========== 14. POST to correct path ==========

    @Test
    fun `register POSTs to correct path`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals(EspressoApi.REGISTER, req.path)
    }

    // ========== 15. Content-Type application/json ==========

    @Test
    fun `register sends Content-Type application json`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo)

        val req = server.takeRequest()
        val ct = req.getHeader("Content-Type") ?: ""
        assertTrue("Content-Type must contain application/json but was: $ct", ct.contains("application/json"))
    }

    // ========== Full payload shape check ==========

    @Test
    fun `register full payload shape with all fields`() = runTest {
        enqueueSuccess(id = 10L, userId = 5L)
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(
            pushToken = "fcm-token-full",
            deviceInfo = testDeviceInfo,
            provider = "fcm",
            userExternalId = "ext-user-789",
            userName = "Bob",
            metadata = mapOf("app_version" to "1.2.3", "locale" to "pt-BR"),
            language = "pt-BR",
        )

        val body = server.takeRequest().bodyJson()

        // Required camelCase field
        assertEquals("pushToken", "fcm-token-full", body.getString("pushToken"))
        // Required fields
        assertEquals("platform", "android", body.getString("platform"))
        assertEquals("provider", "fcm", body.getString("provider"))
        // Snake_case fields
        assertEquals("device_id", "test-device-uuid-1234", body.getString("device_id"))
        assertEquals("app_version", "1.2.3", body.getString("app_version"))
        assertEquals("os_version", "14", body.getString("os_version"))
        assertEquals("timezone", "America/Sao_Paulo", body.getString("timezone"))
        assertEquals("language", "pt-BR", body.getString("language"))
        // Nested user
        val user = body.getJSONObject("user")
        assertEquals("user.external_id", "ext-user-789", user.getString("external_id"))
        assertEquals("user.name", "Bob", user.getString("name"))
        // Nested metadata
        val meta = body.getJSONObject("metadata")
        assertEquals("metadata.locale", "pt-BR", meta.getString("locale"))
    }

    // ========== push_token must NOT appear ==========

    @Test
    fun `register never sends push_token snake_case field`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(pushToken = "some-fcm-token", deviceInfo = testDeviceInfo)

        val body = server.takeRequest().bodyJson()
        assertFalse(
            "Body must NOT contain snake_case 'push_token' — register uses camelCase 'pushToken'",
            body.has("push_token"),
        )
    }

    // ========== 16. signing_public_key and signing_key_type in request body ==========

    /**
     * Verifies that both [signing_public_key] and [signing_key_type] appear in the
     * request body when provided (AND-23 / #813 signing path).
     *
     * Regression guard: if a refactor silently drops these fields, the AND-23 HMAC
     * provisioning handshake would fail server-side with HTTP 400 and the signing_secret
     * would never be returned — a silent breakage with no on-device indication.
     */
    @Test
    fun `register sends signing_public_key and signing_key_type when provided`() = runTest {
        enqueueSuccess(signingSecret = "deadbeef01020304")
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(
            pushToken = "fcm-token",
            deviceInfo = testDeviceInfo,
            signingPublicKey = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtest==",
            signingKeyType = "ecdsa_p256",
        )

        val body = server.takeRequest().bodyJson()
        assertTrue(
            "Body must contain 'signing_public_key' when provided",
            body.has("signing_public_key"),
        )
        assertEquals(
            "signing_public_key must match the supplied value",
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtest==",
            body.getString("signing_public_key"),
        )
        assertTrue(
            "Body must contain 'signing_key_type' when signing_public_key is present",
            body.has("signing_key_type"),
        )
        assertEquals(
            "signing_key_type must match the supplied value",
            "ecdsa_p256",
            body.getString("signing_key_type"),
        )
    }

    @Test
    fun `register sends signing_key_type hmac with signing_public_key`() = runTest {
        enqueueSuccess(signingSecret = "aabbccddeeff0011")
        val registrar = DeviceRegistrar(transport, store)

        registrar.register(
            pushToken = "fcm-token-hmac",
            deviceInfo = testDeviceInfo,
            signingPublicKey = "hmac-placeholder-key",
            signingKeyType = "hmac",
        )

        val body = server.takeRequest().bodyJson()
        assertEquals(
            "signing_key_type must be 'hmac'",
            "hmac",
            body.getString("signing_key_type"),
        )
        assertEquals(
            "signing_public_key must match",
            "hmac-placeholder-key",
            body.getString("signing_public_key"),
        )
    }

    @Test
    fun `register omits signing_public_key and signing_key_type when not provided`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        // Default call — no signing params
        registrar.register(pushToken = "fcm-token", deviceInfo = testDeviceInfo)

        val body = server.takeRequest().bodyJson()
        assertFalse(
            "Body must NOT contain 'signing_public_key' when not provided",
            body.has("signing_public_key"),
        )
        assertFalse(
            "Body must NOT contain 'signing_key_type' when not provided",
            body.has("signing_key_type"),
        )
    }

    @Test
    fun `register omits signing_key_type when signing_public_key is null even if signing_key_type is set`() = runTest {
        enqueueSuccess()
        val registrar = DeviceRegistrar(transport, store)

        // signingPublicKey=null → neither field should appear, even if signingKeyType is non-null.
        // The contract says signing_key_type is only valid paired with signing_public_key.
        registrar.register(
            pushToken = "fcm-token",
            deviceInfo = testDeviceInfo,
            signingPublicKey = null,
            signingKeyType = "hmac",  // set but should be suppressed since no public key
        )

        val body = server.takeRequest().bodyJson()
        assertFalse(
            "Body must NOT contain 'signing_public_key' when null",
            body.has("signing_public_key"),
        )
        assertFalse(
            "Body must NOT contain 'signing_key_type' when signing_public_key is null",
            body.has("signing_key_type"),
        )
    }
}

// feature: registration.register
// feature: registration.device-id
// feature: registration.dedupe
