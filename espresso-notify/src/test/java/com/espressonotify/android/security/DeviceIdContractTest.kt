package com.espressonotify.android.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.events.EventQueue
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.messaging.FirebaseFcmTokenGetter
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.EspressoHttpException
import com.espressonotify.android.transport.SignatureDeviceMismatchException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * NPA-12 (Q22, AD-295, AD-296, AD-298): the device id on the wire.
 *
 * The wire shapes are the generated contract fixtures `register_request`, `register_request_signed` and
 * `error_403_device_mismatch`. The SDK runs as an app wires it (`initialize` with `signingEnabled`, the real
 * KeystoreRequestSigner and HttpTransport) over a software key made on first use, because a unit test has no Android Keystore.
 *
 *  DI-1  The register body is read against `register_request`: every field is one of the fixture's, and the device id is a
 *        text of 1 to 128 characters, the same on every register
 *  DI-2  The signed register is read against `register_request_signed`: the five X-KM-* headers of the fixture, X-KM-Device-Id
 *        is the body's device_id, the canonical string the SDK builds from the raw body of the fixture is the fixture's and its
 *        signature verifies with the public key of its body; the SDK's own signed register verifies the same way
 *  DI-3  403 `device_mismatch` (`error_403_device_mismatch`) keeps the generic [EspressoHttpException]: it is not the typed
 *        signing case, and the register is sent once
 *  DI-4  After the app restarts the register carries the same device id, signed with the same key (an id and its key stay
 *        together; a wipe keeps or drops both, see WipeEraseTest)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceIdContractTest {

    /** A software P-256 key made when it is first asked for, never before. */
    private class MemoryKeys {
        private var pair: KeyPair? = null
        var made = 0
            private set

        @Synchronized
        private fun pair(): KeyPair =
            pair ?: KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair().also { pair = it; made++ }

        fun public(): PublicKey = pair().public
        fun private(): PrivateKey = pair().private
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val seen = LinkedBlockingQueue<RecordedRequest>()
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val testScope = TestScope(UnconfinedTestDispatcher())
    private val prefsNames = listOf("espresso_notify_secure_store", "espresso_notify_secure_store_plain")
    private val fiveHeaders = listOf("X-KM-Device-Id", "X-KM-Timestamp", "X-KM-Nonce", "X-KM-Signature", "X-KM-Sig-Alg")

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build(),
        )
        server = MockWebServer().also {
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seen.add(request)
                    answers.poll()?.let { answer -> return answer }
                    return if (request.path == EspressoApi.REGISTER) ContractFixtures.response("register_response").toMockResponse()
                    else MockResponse().setResponseCode(204)
                }
            }
            it.start()
        }
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-device-id" }
        EventQueue(context).clear()
        SharedPreferencesSecureStore(context).wipe()
        prefsNames.forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FirebaseFcmTokenGetter
        EventQueue(context).clear()
        server.shutdown()
    }

    private fun initialize(keys: MemoryKeys) {
        EspressoNotify.testSigningKey = keys::private
        EspressoNotify.testSigningPublicKey = keys::public
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_test_device_id", baseUrl = server.url("/").toString().trimEnd('/'),
                signingEnabled = true, autoTrack = false,
            ),
            testScope,
        )
    }

    private fun nextRegister(): RecordedRequest {
        while (true) {
            val request = seen.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no register")
            if (request.path == EspressoApi.REGISTER) return request
        }
    }

    private fun verifies(publicKeyBase64: String, canonical: String, signatureBase64: String): Boolean {
        val publicKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64)))
        val signature = Signature.getInstance("SHA256withECDSAinP1363Format")
        signature.initVerify(publicKey)
        signature.update(canonical.toByteArray(Charsets.UTF_8))
        return signature.verify(Base64.getDecoder().decode(signatureBase64))
    }

    /** The signature of a signed register verifies with the public key its own body carries, as the device [id]. */
    private fun assertSigned(request: RecordedRequest, id: String) {
        val bytes = request.body.peek().readUtf8()
        val body = JSONObject(bytes)
        assertEquals(id, body.getString("device_id"))
        for (header in fiveHeaders) assertNotNull(header, request.getHeader(header))
        assertEquals(id, request.getHeader("X-KM-Device-Id"))
        val canonical = buildCanonical(
            "POST", EspressoApi.REGISTER, "", bytes, request.getHeader("X-KM-Timestamp")!!.toLong(),
            request.getHeader("X-KM-Nonce")!!, id,
        )
        assertTrue(
            "the signature verifies with the key the body carries",
            verifies(body.getString("signing_public_key"), canonical, request.getHeader("X-KM-Signature")!!),
        )
    }

    @Test
    fun `DI-1 the register body is read against the fixture and the device id is stable`() {
        val fixture = JSONObject(ContractFixtures.request("register_request"))
        assertTrue("the fixture names device_id as a text", fixture.get("device_id") is String)
        initialize(MemoryKeys())

        runBlocking { EspressoNotify.devices.register() }
        runBlocking { EspressoNotify.devices.register() }

        val accepted = fixture.keys().asSequence().toSet()
        val ids = (1..2).map {
            val body = JSONObject(nextRegister().body.peek().readUtf8())
            val fields = body.keys().asSequence().toSet()
            assertTrue("fields outside the fixture: ${fields - accepted}", accepted.containsAll(fields))
            body.getString("device_id").also { id -> assertTrue("1 to 128 characters", id.length in 1..128) }
        }
        assertEquals("the same id on every register", 1, ids.toSet().size)
    }

    @Test
    fun `DI-2 the signed register is read against the signed fixture`() {
        val fixture = JSONObject(ContractFixtures.request("register_request_signed"))
        val fixtureBody = fixture.getJSONObject("body")
        val fixtureHeaders = fixture.getJSONObject("headers").let { h -> h.keys().asSequence().associateWith { h.getString(it) } }
        assertEquals("the fixture names the five headers", fiveHeaders.toSet(), fixtureHeaders.keys)
        assertEquals("the header is the device_id of the body", fixtureBody.getString("device_id"), fixtureHeaders["X-KM-Device-Id"])

        // The fixture itself: the SDK builds its canonical string from the raw body, and its signature verifies.
        val canonical = buildCanonical(
            fixture.getString("method"), fixture.getString("path"), "", fixture.getString("raw_body"),
            fixtureHeaders.getValue("X-KM-Timestamp").toLong(), fixtureHeaders.getValue("X-KM-Nonce"),
            fixtureHeaders.getValue("X-KM-Device-Id"),
        )
        assertEquals("the SDK builds the canonical string of the fixture", fixture.getString("canonical"), canonical)
        assertTrue(
            "the fixture verifies",
            verifies(fixtureBody.getString("signing_public_key"), canonical, fixtureHeaders.getValue("X-KM-Signature")),
        )

        // The SDK: the same headers, the same device id in header and body, the same key type, only fields of the fixture.
        initialize(MemoryKeys())
        runBlocking { EspressoNotify.devices.register() }
        val request = nextRegister()
        val sent = JSONObject(request.body.peek().readUtf8())
        assertEquals(fixtureHeaders.keys, request.headers.names().filter { it.startsWith("X-KM-") }.toSet())
        assertEquals(fixtureHeaders["X-KM-Sig-Alg"], request.getHeader("X-KM-Sig-Alg"))
        assertEquals(fixtureBody.getString("signing_key_type"), sent.getString("signing_key_type"))
        assertTrue(fixtureBody.keys().asSequence().toSet().containsAll(sent.keys().asSequence().toSet()))
        assertSigned(request, sent.getString("device_id"))
    }

    @Test
    fun `DI-3 403 device_mismatch keeps the generic http error and is sent once`() {
        val fixture = ContractFixtures.response("error_403_device_mismatch")
        initialize(MemoryKeys())
        answers.add(fixture.toMockResponse())

        val error = try {
            runBlocking { EspressoNotify.devices.register() }
            null
        } catch (e: EspressoHttpException) {
            e
        }

        assertNotNull("register throws", error)
        assertEquals(403, error!!.status)
        assertEquals("device_mismatch", error.code)
        assertFalse("the generic case, not the typed signing one", error is SignatureDeviceMismatchException)
        assertEquals("a 403 is not tried again", 1, seen.count { it.path == EspressoApi.REGISTER })
    }

    @Test
    fun `DI-4 after a restart the register carries the same device id signed with the same key`() {
        val keys = MemoryKeys()
        initialize(keys)
        runBlocking { EspressoNotify.devices.register() }
        val first = nextRegister()
        val id = JSONObject(first.body.peek().readUtf8()).getString("device_id")
        assertSigned(first, id)

        EspressoNotify.reset()
        initialize(keys)
        runBlocking { EspressoNotify.devices.register() }

        assertSigned(nextRegister(), id)
        assertEquals("one key for the one device id", 1, keys.made)
    }
}

// feature: registration.device-id
