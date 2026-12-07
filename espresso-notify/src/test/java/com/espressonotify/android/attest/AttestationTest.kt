@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.attest

import com.espressonotify.android.core.AttestationApi
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.device.DeviceIdentityManager
import com.espressonotify.android.device.DeviceInfoCollector
import com.espressonotify.android.device.DeviceRegistrar
import com.espressonotify.android.device.InMemorySecureStore
import com.espressonotify.android.security.KeystoreRequestSigner
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.ParityConstants
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.EspressoHttpException
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * NSDK-07 AC5 and AC6, T44: `EspressoNotify.attest()` with Play Integrity standard requests. A unit test has no Google Play, so
 * the token source is a fake; the wire shapes come from the contract fixtures generated from the backend (AD-208).
 *
 *  AT-1   The requestHash is the fixture's: SHA-256 hex of challenge, line feed, device id.
 *  AT-2   The verify request is the contract fixture, sent to the challenge and verify routes without a signature.
 *  AT-3   A device that cannot get a token throws AttestationUnavailableException and sends nothing.
 *  AT-4   Without a Google Cloud project number the same, with its own code.
 *  AT-5   Verify answers 401 attestation_failed: a typed error with status and code.
 *  AT-6   Verify answers 503 attestation_provider_unavailable (soft mode keeps working): a typed error, and identify still works.
 *  AT-7   A hard project refuses an unattested identify with 401 attestation_required, typed.
 *  AT-8   An expired provider is prepared again once and the token asked again.
 *  AT-9   The prepared provider is kept for the next attest; one that failed to prepare is not.
 *  AT-10  attest() obeys the gate of the other calls: not initialized, waiting for consent, disabled.
 *  AT-11  A device with no push token (not registered) throws before anything is sent.
 *  AT-12  A challenge answer without a challenge throws before the token is asked.
 *  AT-13  warmUp prepares the provider once and swallows a failure.
 *  AT-14  The provider name sent on verify is in the shared list `attestation.providers` (T71).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AttestationTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var store: InMemorySecureStore
    private lateinit var source: FakeSource

    private val hashFixture by lazy { JSONObject(ContractFixtures.request("attest_play_integrity_request_hash")) }
    private val verifyFixture by lazy { JSONObject(ContractFixtures.request("attest_verify_play_integrity_request")) }

    /** A Google Play that answers from lists, and records what it was asked. */
    private class FakeSource : IntegrityTokenSource {
        val prepared = mutableListOf<Long>()
        val hashes = mutableListOf<String>()
        val prepareErrors = ArrayDeque<IntegrityException>()
        val tokenErrors = ArrayDeque<IntegrityException>()
        var token = "integrity-token-example"

        override suspend fun prepare(cloudProjectNumber: Long): IntegrityTokenSource.TokenProvider {
            prepared += cloudProjectNumber
            prepareErrors.removeFirstOrNull()?.let { throw it }
            return object : IntegrityTokenSource.TokenProvider {
                override suspend fun token(requestHash: String): String {
                    hashes += requestHash
                    tokenErrors.removeFirstOrNull()?.let { throw it }
                    return token
                }
            }
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        store = InMemorySecureStore().also {
            it.put(DeviceRegistrar.KEY_PUSH_TOKEN, "fcm-token-attest")
            it.put(DeviceInfoCollector.KEY_DEVICE_ID, hashFixture.getString("device_id"))
        }
        source = FakeSource()
        EspressoNotify.reset()
    }

    @After
    fun tearDown() {
        server.shutdown()
        EspressoNotify.reset()
    }

    private fun transport(signer: com.espressonotify.android.transport.RequestSigner? = null) =
        HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_attest", OkHttpClient(), signer)

    private fun provider(number: Long? = 123456789012L) = PlayIntegrityStandardProvider(source, cloudProjectNumber = { number })

    private fun api(provider: PlayIntegrityStandardProvider = provider(), signer: com.espressonotify.android.transport.RequestSigner? = null) =
        AttestationApi(transport(signer), store, provider, deviceId = { store.get(DeviceInfoCollector.KEY_DEVICE_ID)!! }, checkAllowed = {})

    private fun fixture(name: String) = ContractFixtures.response(name).toMockResponse()

    private fun unavailable(failure: IntegrityFailure = IntegrityFailure.UNAVAILABLE) = IntegrityException(failure, "-1")

    @Test
    fun `AT-1 the requestHash is the lowercase hex SHA-256 of challenge, a line feed and the device id`() = runTest {
        server.enqueue(fixture("attest_challenge_response"))
        server.enqueue(fixture("attest_verify_response"))

        api().attest()

        val challengeRequest = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("the challenge request carries the device id (a challenge bound to this device)", hashFixture.getString("device_id"), challengeRequest.getString("device_id"))
        assertEquals("and nothing else", setOf("device_id"), challengeRequest.keys().asSequence().toSet())
        val verify = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("the challenge the server issued is the one that was hashed", hashFixture.getString("challenge"), verify.getString("challenge"))
        assertEquals("and the device id is the one of the hash fixture", hashFixture.getString("device_id"), verify.getString("device_id"))
        assertEquals(listOf(hashFixture.getString("request_hash")), source.hashes)
    }

    @Test
    fun `AT-2 the verify request is the contract fixture and neither route is signed`() = runTest {
        server.enqueue(fixture("attest_challenge_response"))
        server.enqueue(fixture("attest_verify_response"))
        // A signer with no key fails closed on every signed route; these two are exempt, so it must not get in the way.
        val noKeySigner = KeystoreRequestSigner(store = store, deviceId = { "ignored" }, privateKeyProvider = { null })

        api(signer = noKeySigner).attest()

        val challenge = server.takeRequest()
        val verify = server.takeRequest()
        assertEquals(EspressoApi.ATTEST_CHALLENGE, challenge.path)
        assertEquals("/v1/attest/challenge", EspressoApi.ATTEST_CHALLENGE)
        assertEquals("/v1/attest/verify", verify.path)
        assertEquals("Bearer pk_live_attest", verify.getHeader("Authorization"))
        assertNull("the challenge request is not signed", challenge.getHeader("X-KM-Signature"))
        assertNull("the verify request is not signed", verify.getHeader("X-KM-Signature"))
        val sent = JSONObject(verify.body.readUtf8())
        assertEquals("the body has the fields of the fixture and no other", verifyFixture.keys().asSequence().toSet(), sent.keys().asSequence().toSet())
        for (key in verifyFixture.keys()) assertEquals("field $key", verifyFixture.getString(key), sent.getString(key))
        assertEquals(listOf(123456789012L), source.prepared)
    }

    @Test
    fun `AT-14 the provider name sent on verify is in the shared list`() = runTest {
        server.enqueue(fixture("attest_challenge_response"))
        server.enqueue(fixture("attest_verify_response"))

        api().attest()

        server.takeRequest()
        val sent = JSONObject(server.takeRequest().body.readUtf8())
        val shared = ParityConstants.strings("attestation.providers")
        assertTrue("${sent.getString("provider")} is not in $shared", sent.getString("provider") in shared)
        assertTrue(AttestationApi.PROVIDER in shared)
    }

    @Test
    fun `AT-2b attest returns a typed result from the verify answer`() = runTest {
        server.enqueue(fixture("attest_challenge_response"))
        server.enqueue(fixture("attest_verify_response"))

        val result: AttestationResult = api().attest()

        assertEquals(AttestationResult(attested = true, environment = "production"), result)
    }

    @Test
    fun `AT-3 a device that cannot get a token throws the typed error and sends nothing`() = runTest {
        source.prepareErrors.add(unavailable())

        try {
            api().attest()
            fail("attest returned on a device without Play Integrity")
        } catch (e: AttestationUnavailableException) {
            assertEquals(AttestationUnavailableException.CODE_PLAY_INTEGRITY_UNAVAILABLE, e.code)
            assertTrue("it is an IllegalStateException like the other calls", e is IllegalStateException)
        }
        assertEquals("nothing reached the server", 0, server.requestCount)
    }

    @Test
    fun `AT-4 without a Google Cloud project number the typed error has its own code and nothing is sent`() = runTest {
        try {
            api(provider(number = null)).attest()
            fail("attest returned with no Google Cloud project")
        } catch (e: AttestationUnavailableException) {
            assertEquals(AttestationUnavailableException.CODE_CLOUD_PROJECT_MISSING, e.code)
        }
        assertEquals(0, server.requestCount)
        assertTrue("Google was not asked either", source.prepared.isEmpty())

        // Google refusing the number is the same code.
        source.prepareErrors.add(unavailable(IntegrityFailure.CLOUD_PROJECT_INVALID))
        try {
            api().attest()
            fail("attest returned with a refused project number")
        } catch (e: AttestationUnavailableException) {
            assertEquals(AttestationUnavailableException.CODE_CLOUD_PROJECT_MISSING, e.code)
        }
    }

    @Test
    fun `AT-5 a refused token is a typed error with the status and the code`() = runTest {
        server.enqueue(fixture("attest_challenge_response"))
        server.enqueue(fixture("error_401_attestation_failed"))

        try {
            api().attest()
            fail("attest returned although the server refused the token")
        } catch (e: EspressoHttpException) {
            assertEquals(401, e.status)
            assertEquals("attestation_failed", e.code)
        }
    }

    @Test
    fun `AT-6 an unavailable provider is a typed 503 and a soft project keeps accepting the device`() = runTest {
        server.enqueue(fixture("attest_challenge_response"))
        server.enqueue(fixture("error_503_attestation_provider_unavailable"))

        try {
            api().attest()
            fail("attest returned although the provider was unavailable")
        } catch (e: EspressoHttpException) {
            assertEquals(503, e.status)
            assertEquals("attestation_provider_unavailable", e.code)
        }

        // soft: the device stays unattested and its identity write is accepted
        server.enqueue(fixture("register_response"))
        DeviceIdentityManager(transport = transport(), store = store).identify("user-1001")
        assertEquals("identify went through", "user-1001", store.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
    }

    @Test
    fun `AT-7 a hard project refuses the unattested identify with a typed attestation_required`() = runTest {
        server.enqueue(fixture("error_401_attestation"))

        try {
            DeviceIdentityManager(transport = transport(), store = store).identify("user-1001")
            fail("identify went through on a hard project")
        } catch (e: EspressoHttpException) {
            assertEquals(401, e.status)
            assertEquals("attestation_required", e.code)
        }
        assertNull("the user was not linked", store.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
    }

    @Test
    fun `AT-8 an expired provider is prepared again once and the token is asked again`() = runTest {
        server.enqueue(fixture("attest_challenge_response"))
        server.enqueue(fixture("attest_verify_response"))
        source.tokenErrors.add(unavailable(IntegrityFailure.PROVIDER_INVALID))

        api().attest()

        assertEquals("prepared twice", 2, source.prepared.size)
        assertEquals("asked twice with the same hash", listOf(hashFixture.getString("request_hash"), hashFixture.getString("request_hash")), source.hashes)
    }

    @Test
    fun `AT-9 the prepared provider is kept and one that failed to prepare is not`() = runTest {
        source.prepareErrors.add(unavailable())
        val provider = provider()
        val api = api(provider)
        try { api.attest(); fail("the first prepare failed") } catch (_: AttestationUnavailableException) { }

        server.enqueue(fixture("attest_challenge_response")); server.enqueue(fixture("attest_verify_response"))
        api.attest()
        server.enqueue(fixture("attest_challenge_response")); server.enqueue(fixture("attest_verify_response"))
        api.attest()

        assertEquals("one failed prepare, one that stayed", 2, source.prepared.size)
        assertEquals("two tokens", 2, source.hashes.size)
    }

    @Test
    fun `AT-10 attest obeys the gate of the other calls`() = runTest {
        try { EspressoNotify.attest(); fail("attest worked before initialize") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("initialize"))
        }

        val scope = TestScope(UnconfinedTestDispatcher())
        EspressoNotify.testPlayIntegrity = provider()
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_attest", baseUrl = server.url("/").toString().trimEnd('/'), requireConsent = true, autoTrack = false),
            scope,
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-attest")
        try { EspressoNotify.attest(); fail("attest worked without consent") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Consent required"))
        }
        assertEquals("nothing was sent without consent", 0, server.requestCount)

        EspressoNotify.setConsentGiven(true)
        server.enqueue(fixture("attest_challenge_response")); server.enqueue(fixture("attest_verify_response"))
        EspressoNotify.attest()
        assertEquals("with consent the two requests went out", 2, server.requestCount)

        EspressoNotify.disableSDK()
        try { EspressoNotify.attest(); fail("attest worked on a disabled SDK") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("disabled"))
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `AT-11 a device that is not registered throws before anything is sent`() = runTest {
        store.remove(DeviceRegistrar.KEY_PUSH_TOKEN)

        try {
            api().attest()
            fail("attest worked for a device with no push token")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("register"))
        }
        assertEquals(0, server.requestCount)
        assertTrue(source.prepared.isEmpty())
    }

    @Test
    fun `AT-12 a challenge answer without a challenge throws before the token is asked`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        try {
            api().attest()
            fail("attest worked without a challenge")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("challenge"))
        }
        assertTrue("no token was asked", source.hashes.isEmpty())
        assertEquals("no verify request", 1, server.requestCount)
    }

    @Test
    fun `AT-13 warmUp prepares the provider once and swallows a failure`() = runTest {
        val scope = TestScope(UnconfinedTestDispatcher())
        val warm = provider()

        warm.warmUp(scope)
        warm.warmUp(scope)
        assertEquals("prepared once for two warm-ups", listOf(123456789012L), source.prepared)

        source.prepareErrors.add(unavailable())
        val cold = provider()
        cold.warmUp(scope) // must not throw
        assertNotNull(cold)
        assertEquals("the failed warm-up asked Google", 2, source.prepared.size)
        server.enqueue(fixture("attest_challenge_response")); server.enqueue(fixture("attest_verify_response"))
        AttestationApi(transport(), store, cold, deviceId = { store.get(DeviceInfoCollector.KEY_DEVICE_ID)!! }, checkAllowed = {}).attest()
        assertEquals("the next attest prepared again", 3, source.prepared.size)
    }
}

// feature: security.attestation

// feature: security.attestation
