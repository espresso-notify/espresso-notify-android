package com.espressonotify.android.security

import com.espressonotify.android.device.DeviceIdentityManager
import com.espressonotify.android.device.DeviceInfoCollector
import com.espressonotify.android.device.DeviceRegistrar
import com.espressonotify.android.device.IdentityStateMachine
import com.espressonotify.android.device.InMemorySecureStore
import com.espressonotify.android.events.SendOutcome
import com.espressonotify.android.events.classifySendError
import com.espressonotify.android.notifications.LifecycleRecorder
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * NSDK-07 AC2 and the signer that follows it (SEC1-08: the signer's device is the token's device), and NSDK-04 AC6 (a request
 * that must be signed is never sent unsigned). A unit test has no Android Keystore, so the signer gets a software EC key.
 *
 *  SG-1  A signed request carries the device id now and a signature that verifies against the 7-line canonical.
 *  SG-2  Without a key the signer throws SigningUnavailableException and adds no header (fail closed).
 *  SG-3  A key that cannot sign throws SigningUnavailableException and adds no header.
 *  SG-4  With no key the attest routes (exempt) and the register (which goes unsigned) add no header and do not throw.
 *  SG-5  The device id is read at each signature, so a new id after an erase is the one signed.
 *  SG-6  Through the transport: a request the signer cannot sign never reaches the server.
 *  SG-7  The queue judges a signing failure as a failure that can pass, never as a refusal or an SDK error.
 *  SG-8  Logout then a new login: the device id and the signing key are the same, the external id is cleared, and the signed
 *        identify after the login carries the same device id as the one before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SigningFailClosedTest {

    private lateinit var server: MockWebServer
    private lateinit var store: InMemorySecureStore
    private lateinit var keyPair: KeyPair

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        store = InMemorySecureStore().also { it.put(DeviceRegistrar.KEY_PUSH_TOKEN, "fcm-token-signing") }
        keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun signer(deviceId: () -> String, key: (() -> PrivateKey?)? = { keyPair.private }) =
        KeystoreRequestSigner(store = store, deviceId = deviceId, privateKeyProvider = key ?: { null })

    private fun signed(signer: KeystoreRequestSigner, path: String, body: String = "{}"): Request.Builder {
        val builder = Request.Builder().url("https://api.example.test$path")
        signer.sign("POST", path, "", body, builder)
        return builder
    }

    private fun verifies(deviceId: String, path: String, body: String, headers: (String) -> String?): Boolean {
        val canonical = buildCanonical("POST", path, "", body, headers("X-KM-Timestamp")!!.toLong(), headers("X-KM-Nonce")!!, deviceId)
        val sig = Signature.getInstance("SHA256withECDSAinP1363Format")
        sig.initVerify(keyPair.public)
        sig.update(canonical.toByteArray(Charsets.UTF_8))
        return sig.verify(Base64.getDecoder().decode(headers("X-KM-Signature")!!))
    }

    @Test
    fun `SG-1 a signed request carries the device id and a signature that verifies against the canonical`() {
        val request = signed(signer({ "device-aaa" }), "/v1/devices/identify", """{"a":1}""").build()

        assertEquals("device-aaa", request.header("X-KM-Device-Id"))
        assertEquals("ES256", request.header("X-KM-Sig-Alg"))
        assertTrue("the signature verifies for the canonical of this device", verifies("device-aaa", "/v1/devices/identify", """{"a":1}""") { request.header(it) })
        assertTrue("and not for another device", !verifies("device-bbb", "/v1/devices/identify", """{"a":1}""") { request.header(it) })
    }

    @Test
    fun `SG-2 without a key the signer throws and adds no header`() {
        val builder = Request.Builder().url("https://api.example.test/v1/devices/identify")
        try {
            signer({ "device-aaa" }, key = null).sign("POST", "/v1/devices/identify", "", "{}", builder)
            fail("a request that must be signed was let through without a signature")
        } catch (e: SigningUnavailableException) {
            assertTrue("it is an IOException so the queue keeps the event", e is IOException)
        }
        val request = builder.build()
        assertNull(request.header("X-KM-Signature"))
        assertNull(request.header("X-KM-Device-Id"))
    }

    @Test
    fun `SG-3 a key that cannot sign throws and adds no header`() {
        val brokenKey = object : PrivateKey {
            override fun getAlgorithm() = "EC"
            override fun getFormat() = null
            override fun getEncoded() = null
        }
        val builder = Request.Builder().url("https://api.example.test/v1/devices/identify")
        try {
            signer({ "device-aaa" }, key = { brokenKey }).sign("POST", "/v1/devices/identify", "", "{}", builder)
            fail("a signing failure must not send the request unsigned")
        } catch (e: SigningUnavailableException) {
            assertTrue(e.cause != null)
        }
        assertNull(builder.build().header("X-KM-Signature"))
    }

    @Test
    fun `SG-4 with no key the attest routes and the register go unsigned without throwing`() {
        for (path in listOf("/v1/devices/register", "/v1/attest/challenge", "/v1/attest/verify")) {
            val request = signed(signer({ "device-aaa" }, key = null), path).build()
            assertNull("$path is not signed", request.header("X-KM-Signature"))
            assertNull("$path carries no signing device id", request.header("X-KM-Device-Id"))
        }
    }

    @Test
    fun `SG-5 the device id is read at each signature`() {
        var id = "device-before-erase"
        val s = signer({ id })
        val first = signed(s, "/v1/devices/identify").build()
        id = "device-after-erase"
        val second = signed(s, "/v1/devices/identify").build()

        assertEquals("device-before-erase", first.header("X-KM-Device-Id"))
        assertEquals("device-after-erase", second.header("X-KM-Device-Id"))
    }

    @Test
    fun `SG-6 through the transport a request the signer cannot sign never reaches the server`() = runTest {
        val transport = HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_signing", OkHttpClient(), signer({ "device-aaa" }, key = null))
        server.enqueue(MockResponse().setResponseCode(200))

        try {
            transport.post(EspressoApi.IDENTIFY, """{"pushToken":"t"}""", op = "identify", throwOnError = true)
            fail("the call must fail")
        } catch (e: SigningUnavailableException) {
            // expected
        }
        assertEquals("nothing was sent", 0, server.requestCount)
    }

    @Test
    fun `SG-7 the queue judges a signing failure as a failure that can pass`() {
        val outcome = classifySendError(SigningUnavailableException("the signing key is not available", null))

        assertTrue("a signing failure is kept and tried again", outcome is SendOutcome.Retry)
    }

    @Test
    fun `SG-8 logout then login keeps the device id and the signing key and the signed identify carries the same device`() = runTest {
        val deviceId = "device-fixed-id"
        store.put(DeviceInfoCollector.KEY_DEVICE_ID, deviceId)
        val transport = HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_signing", OkHttpClient(), signer({ store.get(DeviceInfoCollector.KEY_DEVICE_ID)!! }))
        val machine = IdentityStateMachine(
            lifecycleRecorder = LifecycleRecorder(transport = transport, store = store, onError = null),
            identityManager = DeviceIdentityManager(transport = transport, store = store),
        )
        fun ok() = server.enqueue(ContractFixtures.response("register_response").toMockResponse())
        fun noContent() = server.enqueue(MockResponse().setResponseCode(204))

        ok(); noContent()
        machine.identify("user-1001")
        assertEquals("user-1001", machine.currentExternalId)
        ok(); noContent()
        machine.logout()
        assertNull("the logout cleared the external id", machine.currentExternalId)
        ok(); noContent()
        machine.identify("user-1001")
        assertEquals("the new login set it again", "user-1001", machine.currentExternalId)
        assertEquals("the device id did not change", deviceId, store.get(DeviceInfoCollector.KEY_DEVICE_ID))
        val requests = (1..server.requestCount).map { server.takeRequest() }
        assertEquals(
            listOf(EspressoApi.IDENTIFY, EspressoApi.LIFECYCLE, EspressoApi.UNREGISTER, EspressoApi.LIFECYCLE, EspressoApi.IDENTIFY, EspressoApi.LIFECYCLE),
            requests.map { it.path },
        )
        for (r in requests) {
            assertEquals("every call is signed by this device", deviceId, r.getHeader("X-KM-Device-Id"))
            assertTrue("with the same signing key", verifies(deviceId, r.path!!, r.body.peek().readUtf8()) { r.getHeader(it) })
        }
    }
}

// feature: security.request-signing
