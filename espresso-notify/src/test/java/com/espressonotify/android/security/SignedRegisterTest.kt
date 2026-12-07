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
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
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
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * NPA-12 AC8 (Q24, D-285): the register is signed.
 *
 * The SDK runs as an app wires it (`initialize` with `signingEnabled`, the real KeystoreRequestSigner and HttpTransport) over a
 * software key made on first use, because a unit test has no Android Keystore. In a project that requires signing, the server
 * checks the first register of a new device against the public key its own body carries.
 *
 *  SR-1  first run: the key is made before the register; the request carries the five X-KM-* headers, X-KM-Device-Id is the
 *        body's device_id and the signature over the canonical string of that request verifies with the body's signing_public_key
 *  SR-2  /v1/attest/challenge and /v1/attest/verify stay unsigned, and ask for no key
 *  SR-3  no key can be made: the register goes unsigned, with no public key, and identify is not sent
 *  SR-4  a key that cannot sign: the register goes unsigned all the same, and identify is not sent
 *  SR-5  a token that arrives on first run registers signed the same way
 *  SR-6  with no key a token that arrives still registers, unsigned
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SignedRegisterTest {

    private enum class Broken { CANNOT_MAKE, CANNOT_SIGN }

    /** A software P-256 key made when it is first asked for, never before. */
    private class MemoryKeys(private val broken: Broken? = null) {
        private var pair: KeyPair? = null
        var made = 0
            private set

        @Synchronized
        private fun pair(): KeyPair? {
            if (broken == Broken.CANNOT_MAKE) throw IllegalStateException("no key on this device")
            return pair ?: KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair().also { pair = it; made++ }
        }

        fun public(): PublicKey? = pair()?.public

        fun private(): PrivateKey? {
            val real = pair()?.private
            if (broken != Broken.CANNOT_SIGN) return real
            return object : PrivateKey {
                override fun getAlgorithm() = "EC"
                override fun getFormat() = null
                override fun getEncoded() = null
            }
        }
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val seen = LinkedBlockingQueue<RecordedRequest>()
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
                    return if (request.path == EspressoApi.REGISTER) ContractFixtures.response("register_response").toMockResponse()
                    else MockResponse().setResponseCode(204)
                }
            }
            it.start()
        }
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-first-run" }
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
                projectId = "pk_test_signing", baseUrl = server.url("/").toString().trimEnd('/'),
                signingEnabled = true, autoTrack = false,
            ),
            testScope,
        )
    }

    private fun nextRequest(path: String): RecordedRequest {
        while (true) {
            val request = seen.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no request to $path")
            if (request.path == path) return request
        }
    }

    private fun assertSignedWithTheKeyOfItsBody(request: RecordedRequest) {
        val bytes = request.body.peek().readUtf8()
        val body = JSONObject(bytes)
        for (header in fiveHeaders) assertNotNull(header, request.getHeader(header))
        assertEquals(body.getString("device_id"), request.getHeader("X-KM-Device-Id"))
        assertEquals("ES256", request.getHeader("X-KM-Sig-Alg"))
        assertEquals("ecdsa_p256", body.getString("signing_key_type"))
        val publicKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(body.getString("signing_public_key"))))
        val canonical = buildCanonical(
            "POST", EspressoApi.REGISTER, "", bytes, request.getHeader("X-KM-Timestamp")!!.toLong(),
            request.getHeader("X-KM-Nonce")!!, body.getString("device_id"),
        )
        val signature = Signature.getInstance("SHA256withECDSAinP1363Format")
        signature.initVerify(publicKey)
        signature.update(canonical.toByteArray(Charsets.UTF_8))
        assertTrue("the signature verifies with the key the body carries", signature.verify(Base64.getDecoder().decode(request.getHeader("X-KM-Signature")!!)))
    }

    private fun assertUnsignedWithNoKey(request: RecordedRequest) {
        for (header in fiveHeaders) assertNull(header, request.getHeader(header))
        val body = JSONObject(request.body.peek().readUtf8())
        assertTrue(body.getString("device_id").isNotEmpty())
        assertFalse(body.has("signing_public_key"))
        assertFalse(body.has("signing_key_type"))
    }

    private fun assertIdentifyIsNotSent() {
        try {
            runBlocking { EspressoNotify.devices.identify("user-1001") }
            fail("identify must throw")
        } catch (e: SigningUnavailableException) {
            // expected: every other call fails closed
        }
        assertTrue("identify never left", seen.none { it.path == EspressoApi.IDENTIFY })
    }

    @Test
    fun `SR-1 the first register is signed with the key its body carries`() {
        val keys = MemoryKeys()
        initialize(keys)
        assertEquals("first run: no key yet", 0, keys.made)

        runBlocking { EspressoNotify.devices.register() }

        assertSignedWithTheKeyOfItsBody(nextRequest(EspressoApi.REGISTER))
        assertEquals("one key: the body's is the one that signs", 1, keys.made)
    }

    @Test
    fun `SR-2 the attestation calls stay unsigned and ask for no key`() = runBlocking {
        val keys = MemoryKeys()
        val signer = KeystoreRequestSigner(
            store = SharedPreferencesSecureStore(context), deviceId = { "device-first-run-1" },
            privateKeyProvider = keys::private, publicKeyProvider = keys::public,
        )
        val transport = HttpTransport(server.url("/").toString().trimEnd('/'), "pk_test_signing", OkHttpClient(), signer)

        for (path in listOf(EspressoApi.ATTEST_CHALLENGE, EspressoApi.ATTEST_VERIFY)) {
            transport.post(path, "{}", op = "attest", throwOnError = true)
            val request = nextRequest(path)
            for (header in fiveHeaders) assertNull(header, request.getHeader(header))
        }
        assertEquals(0, keys.made)
    }

    @Test
    fun `SR-3 with no key the register goes unsigned and identify is not sent`() {
        initialize(MemoryKeys(Broken.CANNOT_MAKE))

        runBlocking { EspressoNotify.devices.register() }

        assertUnsignedWithNoKey(nextRequest(EspressoApi.REGISTER))
        assertIdentifyIsNotSent()
    }

    @Test
    fun `SR-4 with a key that cannot sign the register goes unsigned and identify is not sent`() {
        initialize(MemoryKeys(Broken.CANNOT_SIGN))

        runBlocking { EspressoNotify.devices.register() }

        val request = nextRequest(EspressoApi.REGISTER)
        for (header in fiveHeaders) assertNull(header, request.getHeader(header))
        assertIdentifyIsNotSent()
    }

    @Test
    fun `SR-5 a token that arrives on first run registers signed`() {
        val keys = MemoryKeys()
        initialize(keys)

        EspressoNotify.onNewToken("fcm-token-first-run")

        assertSignedWithTheKeyOfItsBody(nextRequest(EspressoApi.REGISTER))
        assertEquals(1, keys.made)
    }

    @Test
    fun `SR-6 with no key a token that arrives still registers unsigned`() {
        initialize(MemoryKeys(Broken.CANNOT_MAKE))

        EspressoNotify.onNewToken("fcm-token-first-run")

        assertUnsignedWithNoKey(nextRequest(EspressoApi.REGISTER))
    }
}

// feature: registration.device-id
