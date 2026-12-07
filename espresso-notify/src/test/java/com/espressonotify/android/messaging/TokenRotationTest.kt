package com.espressonotify.android.messaging

import com.espressonotify.android.device.DeviceIdentityManager
import com.espressonotify.android.device.DeviceInfo
import com.espressonotify.android.device.InMemorySecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.JsonAssertions.assertSameJson
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * NSDK-03 AC2 and G-B5: when the push token changes the SDK registers the new token with the fields `register()` sends,
 * identifies the user the device already has, and does so even if unregistering the old token fails. The bodies are read
 * against the contract fixtures (AD-208).
 *
 *  TR-1  The old token's unregister answers 404 `unknown_device`: the new token is still registered, the user identified.
 *  TR-2  The old token's unregister answers 500: the same.
 *  TR-3  The register body is the fixture's: device id, versions, time zone, language, `sdk`, provider, signing key.
 *  TR-4  The user is identified with the stored external id and name, on the new token, after the register.
 *  TR-5  A device without a user sends no identify.
 *  TR-6  An identify that fails does not stop the `subscription` event.
 *  TR-7  A register that fails leaves the stored token alone, sends neither identify nor event, and reports the error.
 *  TR-8  While the SDK is disabled or waits for consent a rotation sends nothing and stores nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TokenRotationTest {

    private val fixture = JSONObject(ContractFixtures.request("register_request"))
    private val oldToken = "old-fcm-token-0001"
    private val newToken = fixture.getString("pushToken")

    private lateinit var server: MockWebServer
    private lateinit var store: InMemorySecureStore
    private val answers = mutableMapOf<String, MockResponse>()
    private val seen = mutableListOf<RecordedRequest>()

    @Before
    fun setUp() {
        store = InMemorySecureStore()
        store.put("push_token", oldToken)
        server = MockWebServer().also {
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    synchronized(seen) { seen.add(request) }
                    return answers[request.path] ?: when (request.path) {
                        "/v1/devices/register" -> ContractFixtures.response("register_response").toMockResponse()
                        else -> MockResponse().setResponseCode(200).setBody("""{"success":true}""")
                    }
                }
            }
            it.start()
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun deviceInfo() = DeviceInfo(
        appVersion = fixture.getString("app_version"),
        osVersion = fixture.getString("os_version"),
        timezone = fixture.getString("timezone"),
        language = fixture.getString("language"),
        deviceId = fixture.getString("device_id"),
        deviceBrand = fixture.getString("device_brand"),
        deviceModel = fixture.getString("device_model"),
    )

    private fun handler(
        allowed: Boolean = true,
        signing: String? = fixture.getString("signing_public_key"),
        onError: ((Throwable) -> Unit)? = null,
    ) = TokenRotationHandler(
        transport = HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_rotation", OkHttpClient()),
        store = store,
        onError = onError,
        deviceInfo = ::deviceInfo,
        signingPublicKey = { signing },
        isAllowed = { allowed },
    )

    private fun paths(): List<String> = synchronized(seen) { seen.map { it.path!! } }
    private fun bodyOf(path: String): JSONObject = JSONObject(synchronized(seen) { seen.first { it.path == path } }.body.readUtf8())

    private fun identifyUser(name: String? = "Ana Example") {
        store.put(DeviceIdentityManager.KEY_EXTERNAL_ID, fixture.getJSONObject("user").getString("external_id"))
        if (name != null) store.put(DeviceIdentityManager.KEY_EXTERNAL_NAME, name)
    }

    @Test
    fun `TR-1 an unregister of the old token that answers 404 does not stop the rotation`() = runTest {
        identifyUser()
        val missing = ContractFixtures.response("error_404_unknown_device")
        answers["/v1/devices/unregister"] = missing.toMockResponse()

        handler().onNewToken(newToken)

        assertEquals(
            listOf("/v1/devices/unregister", "/v1/devices/register", "/v1/devices/identify", "/v1/devices/lifecycle"),
            paths(),
        )
        assertEquals(newToken, store.get("push_token"))
    }

    @Test
    fun `TR-2 an unregister of the old token that answers 500 does not stop the rotation`() = runTest {
        identifyUser()
        answers["/v1/devices/unregister"] = MockResponse().setResponseCode(500).setBody("""{"error":"internal"}""")

        handler().onNewToken(newToken)

        assertEquals(
            listOf("/v1/devices/unregister", "/v1/devices/register", "/v1/devices/identify", "/v1/devices/lifecycle"),
            paths(),
        )
        assertEquals(newToken, store.get("push_token"))
    }

    @Test
    fun `TR-3 the register body of a rotation is the one register sends`() = runTest {
        handler().onNewToken(newToken)

        // The fixture is a register with a user, metadata and a carrier; a rotation brings none of the three, only the automatic
        // metadata fields every register carries (PAR-06).
        val expected = ContractFixtures.withAutomaticMetadata(JSONObject(fixture.toString()).apply { remove("user"); remove("metadata"); remove("carrier") })
        assertSameJson(expected.toString(), bodyOf("/v1/devices/register").toString())
    }

    @Test
    fun `TR-4 the user is identified on the new token with the stored external id and name`() = runTest {
        identifyUser()

        handler().onNewToken(newToken)

        val user = fixture.getJSONObject("user")
        val identify = bodyOf("/v1/devices/identify")
        assertEquals(newToken, identify.getString("pushToken"))
        assertEquals(user.getString("external_id"), identify.getJSONObject("user").getString("external_id"))
        assertEquals(user.getString("name"), identify.getJSONObject("user").getString("name"))
        assertTrue("the identify follows the register", paths().indexOf("/v1/devices/identify") > paths().indexOf("/v1/devices/register"))
        assertEquals(user.getString("external_id"), store.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
    }

    @Test
    fun `TR-5 a device without a user sends no identify`() = runTest {
        handler().onNewToken(newToken)

        assertEquals(listOf("/v1/devices/unregister", "/v1/devices/register", "/v1/devices/lifecycle"), paths())
    }

    @Test
    fun `TR-6 an identify that fails does not stop the subscription event`() = runTest {
        identifyUser()
        answers["/v1/devices/identify"] = ContractFixtures.response("error_403_identity").toMockResponse()

        handler().onNewToken(newToken)

        val lifecycle = bodyOf("/v1/devices/lifecycle")
        assertEquals("subscription", lifecycle.getString("kind"))
        assertEquals(oldToken, lifecycle.getString("from"))
        assertEquals(newToken, lifecycle.getString("to"))
        assertEquals(newToken, store.get("push_token"))
    }

    @Test
    fun `TR-7 a register that fails keeps the stored token, sends no identify and reports the error`() = runTest {
        identifyUser()
        answers["/v1/devices/register"] = MockResponse().setResponseCode(500).setBody("""{"error":"internal"}""")
        var reported: Throwable? = null

        handler(onError = { reported = it }).onNewToken(newToken)

        assertNotNull("the failure reaches onError", reported)
        assertEquals(oldToken, store.get("push_token"))
        assertEquals(listOf("/v1/devices/unregister", "/v1/devices/register"), paths())
    }

    @Test
    fun `TR-8 a rotation while the SDK is gated sends nothing and stores nothing`() = runTest {
        handler(allowed = false).onNewToken(newToken)

        assertEquals(0, server.requestCount)
        assertEquals(oldToken, store.get("push_token"))
        assertNull(store.get("external_id"))
    }
}

// feature: registration.token-rotation
