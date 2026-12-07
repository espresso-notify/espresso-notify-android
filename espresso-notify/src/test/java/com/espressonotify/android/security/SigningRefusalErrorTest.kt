package com.espressonotify.android.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.events.EventQueue
import com.espressonotify.android.events.EventQueueDrain
import com.espressonotify.android.events.SendOutcome
import com.espressonotify.android.events.classifySendError
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.messaging.FirebaseFcmTokenGetter
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.EspressoHttpException
import com.espressonotify.android.transport.HttpTransport
import com.espressonotify.android.transport.RetryPolicy
import com.espressonotify.android.transport.SignatureDeviceMismatchException
import com.espressonotify.android.transport.UnknownSigningKeyException
import com.espressonotify.android.transport.isRetryable
import com.espressonotify.android.transport.withRetry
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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * NPA-56 (Q22, AD-295, AD-296, AD-298): 403 `signature_device_mismatch` and 401 `unknown_signing_key` surface as typed subclasses of
 * [EspressoHttpException] that carry the server code; `register` and every signed call throw them, the SDK logs one fixed-code
 * warning and never retries them. Every other 401 and 403 keeps the generic type, and a caller that catches
 * [EspressoHttpException] (or [IllegalStateException]) keeps working.
 *
 * The bodies are built the way the contract fixture `error_403_device_mismatch` is built (its code, `device_mismatch`, keeps the
 * generic type): the same JSON shape with the code of the signing refusal.
 *
 *  SE-1  `register` answered 403 `signature_device_mismatch` throws [SignatureDeviceMismatchException]; 401 `unknown_signing_key`
 *        throws [UnknownSigningKeyException]; one request each, signed
 *  SE-2  A signed call (identify, put, delete, track, postForBody) answered with either code throws its subclass
 *  SE-3  The subclass is an [EspressoHttpException] with the status, the server code, the path and the `Retry-After`, and an
 *        [IllegalStateException]; the message never carries the body
 *  SE-4  Another 403 or 401 code, or those codes under another status, keeps the generic type and logs no warning
 *  SE-5  Neither is retryable: the retry policy makes one try and the event queue drops the event for good
 *  SE-6  One fixed-code warning per refusal, with no path, id, token or key in it
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SigningRefusalErrorTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val testScope = TestScope(UnconfinedTestDispatcher())
    private val prefsNames = listOf("espresso_notify_secure_store", "espresso_notify_secure_store_plain")
    private val fiveHeaders = listOf("X-KM-Device-Id", "X-KM-Timestamp", "X-KM-Nonce", "X-KM-Signature", "X-KM-Sig-Alg")

    /** A software P-256 key made when it is first asked for. */
    private class MemoryKeys {
        private var pair: KeyPair? = null

        @Synchronized
        private fun pair(): KeyPair = pair ?: KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair().also { pair = it }

        fun public(): PublicKey = pair().public
        fun private(): PrivateKey = pair().private
    }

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
                    return answers.poll() ?: MockResponse().setResponseCode(204)
                }
            }
            it.start()
        }
        ShadowLog.clear()
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-signing-refusal" }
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

    private val baseUrl get() = server.url("/").toString().trimEnd('/')

    /** The body of `error_403_device_mismatch`, with [code] in place of its own and [status] as the answer. */
    private fun refusal(status: Int, code: String, retryAfter: String? = null): MockResponse {
        val fixture = ContractFixtures.response("error_403_device_mismatch")
        val body = JSONObject(fixture.body).put("code", code)
        return MockResponse().setResponseCode(status).setBody(body.toString()).also { r -> retryAfter?.let { r.addHeader("Retry-After", it) } }
    }

    private fun mismatch() = refusal(403, "signature_device_mismatch")
    private fun unknownKey() = refusal(401, "unknown_signing_key")

    private fun signedTransport(): HttpTransport {
        val keys = MemoryKeys()
        val signer = KeystoreRequestSigner(
            store = SharedPreferencesSecureStore(context), deviceId = { "device-signing-refusal-1" },
            privateKeyProvider = keys::private, publicKeyProvider = keys::public,
        )
        return HttpTransport(baseUrl, "pk_test_refusal", OkHttpClient(), signer)
    }

    private fun initialize() {
        val keys = MemoryKeys()
        EspressoNotify.testSigningKey = keys::private
        EspressoNotify.testSigningPublicKey = keys::public
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_test_refusal", baseUrl = baseUrl,
                signingEnabled = true, autoTrack = false, logLevel = LogLevel.WARN,
            ),
            testScope,
        )
    }

    private suspend fun failure(block: suspend () -> Any?): EspressoHttpException {
        try {
            block()
        } catch (e: EspressoHttpException) {
            return e
        }
        fail("expected an EspressoHttpException")
        throw AssertionError()
    }

    private fun warnings(): List<String> =
        ShadowLog.getLogs().filter { it.type == android.util.Log.WARN && it.tag == "Transport" }.map { it.msg }

    private fun assertSigned(request: RecordedRequest) {
        for (header in fiveHeaders) assertNotNull("$header on ${request.path}", request.getHeader(header))
    }

    @Test
    fun `SE-1 register answered 403 signature_device_mismatch throws its subclass and is sent once, signed`() {
        initialize()
        answers.add(mismatch())

        val error = try {
            runBlocking { EspressoNotify.devices.register() }
            null
        } catch (e: EspressoHttpException) {
            e
        }

        assertTrue("register throws the typed error: $error", error is SignatureDeviceMismatchException)
        assertEquals(403, error!!.status)
        assertEquals("signature_device_mismatch", error.code)
        assertEquals(EspressoApi.REGISTER, error.path)
        val registers = seen.filter { it.path == EspressoApi.REGISTER }
        assertEquals("never retried", 1, registers.size)
        assertSigned(registers.single())
        assertEquals(1, warnings().size)
    }

    @Test
    fun `SE-1 register answered 401 unknown_signing_key throws its subclass and is sent once, signed`() {
        initialize()
        answers.add(unknownKey())

        val error = try {
            runBlocking { EspressoNotify.devices.register() }
            null
        } catch (e: EspressoHttpException) {
            e
        }

        assertTrue("register throws the typed error: $error", error is UnknownSigningKeyException)
        assertEquals(401, error!!.status)
        assertEquals("unknown_signing_key", error.code)
        assertEquals(EspressoApi.REGISTER, error.path)
        val registers = seen.filter { it.path == EspressoApi.REGISTER }
        assertEquals("never retried", 1, registers.size)
        assertSigned(registers.single())
        assertEquals(1, warnings().size)
    }

    @Test
    fun `SE-2 every signed call answered with either code throws its subclass`() = runBlocking {
        val transport = signedTransport()
        val calls: List<Pair<String, suspend () -> Any?>> = listOf(
            "post" to { transport.post(EspressoApi.IDENTIFY, "{}", "identify", true) },
            "put" to { transport.put(EspressoApi.METADATA, "{}", "metadata", true) },
            "delete" to { transport.delete(EspressoApi.FORGET_DEVICE, "{}", "forget", true) },
            "track" to { transport.post(EspressoApi.TRACK, "{}", "track", true) },
            "postForBody" to { transport.postForBody(EspressoApi.REGISTER, "{}", "register", true) },
        )
        for ((name, call) in calls) {
            answers.add(mismatch())
            val mismatched = failure(call)
            assertTrue("$name: 403 signature_device_mismatch -> $mismatched", mismatched is SignatureDeviceMismatchException)
            assertEquals("$name code", "signature_device_mismatch", mismatched.code)
            assertSigned(seen.last())

            answers.add(unknownKey())
            val unknown = failure(call)
            assertTrue("$name: 401 unknown_signing_key -> $unknown", unknown is UnknownSigningKeyException)
            assertEquals("$name code", "unknown_signing_key", unknown.code)
            assertSigned(seen.last())
        }
    }

    @Test
    fun `SE-2 identify through the facade throws the typed error after a good register`() {
        initialize()
        answers.add(ContractFixtures.response("register_response").toMockResponse())
        runBlocking { EspressoNotify.devices.register() }
        answers.add(unknownKey())

        val error = try {
            runBlocking { EspressoNotify.devices.identify("user-1001") }
            null
        } catch (e: EspressoHttpException) {
            e
        }

        assertTrue("identify throws the typed error: $error", error is UnknownSigningKeyException)
        assertEquals(EspressoApi.IDENTIFY, error!!.path)
        assertSigned(seen.last())
    }

    @Test
    fun `SE-3 the typed errors are EspressoHttpException and IllegalStateException with the status, code, path and Retry-After`() = runBlocking {
        val transport = HttpTransport(baseUrl, "pk_test_refusal", OkHttpClient())
        answers.add(refusal(403, "signature_device_mismatch", retryAfter = "12"))
        val mismatched: IllegalStateException = failure { transport.post("/v1/notifications/track?token=secret-value", "{}", "track", true) }
        mismatched as EspressoHttpException
        assertEquals(403, mismatched.status)
        assertEquals("signature_device_mismatch", mismatched.code)
        assertEquals("/v1/notifications/track", mismatched.path)
        assertEquals(12L, mismatched.retryAfterSeconds)
        assertTrue(mismatched.message!!, mismatched.message!!.startsWith("[espresso-notify] track failed: HTTP 403"))
        assertFalse(mismatched.message!!, mismatched.message!!.contains("secret-value") || mismatched.message!!.contains("belong"))

        answers.add(unknownKey())
        val unknown = failure { transport.post(EspressoApi.IDENTIFY, "{}", "identify", true) }
        assertEquals(401, unknown.status)
        assertEquals("unknown_signing_key", unknown.code)
        assertEquals(EspressoApi.IDENTIFY, unknown.path)
        assertTrue(unknown.message!!, unknown.message!!.startsWith("[espresso-notify] identify failed: HTTP 401"))
    }

    @Test
    fun `SE-4 any other 403 or 401 code keeps the generic type and logs no warning`() = runBlocking {
        initializeLogging()
        val transport = HttpTransport(baseUrl, "pk_test_refusal", OkHttpClient())
        val generic = listOf(
            ContractFixtures.response("error_403_device_mismatch").toMockResponse() to (403 to "device_mismatch"),
            refusal(403, "identity_verification_failed") to (403 to "identity_verification_failed"),
            refusal(401, "signature_expired") to (401 to "signature_expired"),
            refusal(401, "invalid_signature") to (401 to "invalid_signature"),
            refusal(401, "signature_required") to (401 to "signature_required"),
            // The right code under the wrong status is not the typed case.
            refusal(401, "signature_device_mismatch") to (401 to "signature_device_mismatch"),
            refusal(403, "unknown_signing_key") to (403 to "unknown_signing_key"),
            refusal(409, "signature_device_mismatch") to (409 to "signature_device_mismatch"),
        )
        for ((response, expected) in generic) {
            answers.add(response)
            val e = failure { transport.post(EspressoApi.IDENTIFY, "{}", "identify", true) }
            assertEquals("the generic type for ${expected.first} ${expected.second}", EspressoHttpException::class.java, e.javaClass)
            assertEquals(expected.first, e.status)
            assertEquals(expected.second, e.code)
        }
        assertTrue("no warning for a generic answer: ${warnings()}", warnings().isEmpty())
    }

    @Test
    fun `SE-5 the retry policy makes one try for either code and a retryable status still retries`() = runBlocking {
        val transport = HttpTransport(baseUrl, "pk_test_refusal", OkHttpClient())
        val policy = RetryPolicy(attempts = 5, random = { 0.0 }, sleep = {})

        for (response in listOf(mismatch(), unknownKey())) {
            seen.clear(); answers.clear()
            answers.add(response)
            answers.add(ContractFixtures.response("register_response").toMockResponse())
            val e = try {
                withRetry(policy) { transport.postForBody(EspressoApi.REGISTER, "{}", "register", true) }
                null
            } catch (e: EspressoHttpException) {
                e
            }
            assertNotNull(e)
            assertFalse("not retryable: ${e!!.code}", isRetryable(e))
            assertEquals("one try for ${e.code}", 1, seen.size)
        }

        // The control: a 503 is still tried again and then goes through.
        seen.clear(); answers.clear()
        answers.add(MockResponse().setResponseCode(503))
        answers.add(ContractFixtures.response("register_response").toMockResponse())
        withRetry(policy) { transport.postForBody(EspressoApi.REGISTER, "{}", "register", true) }
        assertEquals(2, seen.size)
    }

    @Test
    fun `SE-5 the event queue drops an event refused with either code for good`() = runBlocking {
        for (response in listOf(mismatch(), unknownKey())) {
            assertTrue(
                "classified as a final refusal",
                classifySendError(
                    try {
                        answers.add(response)
                        HttpTransport(baseUrl, "pk_test_refusal", OkHttpClient()).post(EspressoApi.TRACK, "{}", "track", true)
                        error("expected a refusal")
                    } catch (e: EspressoHttpException) {
                        e
                    },
                ) is SendOutcome.Refused,
            )
        }

        val queue = EventQueue(context)
        queue.clear()
        val token = JSONObject(ContractFixtures.request("track_request")).getString("push_token")
        val now = 1_700_000_000_000L
        for (response in listOf(mismatch(), unknownKey())) {
            seen.clear(); answers.clear()
            queue.enqueue(EventQueue.Entry(notificationId = 1, event = "opened", pushToken = token, createdAt = now))
            answers.add(response)

            val result = EventQueueDrain(
                queue, HttpTransport(baseUrl, "pk_test_refusal", OkHttpClient()),
                currentToken = { token }, clock = { now }, random = { 0.5 },
            ).run()

            assertEquals("one request, never repeated", 1, seen.size)
            assertEquals(0, result.delivered)
            assertEquals("dropped for good", 1, result.dropped)
            assertEquals(0, result.kept)
            assertTrue(queue.peek().isEmpty())
        }
        queue.clear()
    }

    @Test
    fun `SE-6 each refusal logs one fixed-code warning with no path, id, token or key`() = runBlocking {
        initializeLogging()
        val transport = HttpTransport(baseUrl, "pk_test_refusal", OkHttpClient())

        answers.add(mismatch())
        failure { transport.post("/v1/notifications/track?token=secret-value", "{}", "track", true) }
        assertEquals(1, warnings().size)
        assertTrue(warnings().single(), warnings().single().startsWith("signature_device_mismatch:"))

        ShadowLog.clear()
        answers.add(unknownKey())
        failure { transport.post(EspressoApi.IDENTIFY, "{}", "identify", true) }
        assertEquals(1, warnings().size)
        assertTrue(warnings().single(), warnings().single().startsWith("unknown_signing_key:"))

        for (line in ShadowLog.getLogs().map { it.msg }) {
            assertFalse(line, line.contains("secret-value") || line.contains("/v1/") || line.contains("pk_test_refusal"))
        }
    }

    /** The SDK reads the log level from its configuration, so the transport-only tests set one. */
    private fun initializeLogging() {
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_test_refusal", baseUrl = baseUrl, autoTrack = false, logLevel = LogLevel.WARN),
            testScope,
        )
        ShadowLog.clear()
        seen.clear()
        answers.clear()
    }
}

// feature: queue.typed-http-error
// feature: security.request-signing
