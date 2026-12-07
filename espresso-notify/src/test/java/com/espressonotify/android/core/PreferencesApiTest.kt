@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.core

import com.espressonotify.android.device.DeviceIdentityManager
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.JsonAssertions.assertSameJson
import com.espressonotify.android.transport.EspressoHttpException
import com.espressonotify.android.transport.RequestSigner
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * NSDK-06 AC1 (G-S7, G-29): `getPreferences()` and `setPreferences()` over `POST /v1/preferences/query` and
 * `POST /v1/preferences`. The bodies and the answers are the contract fixtures `preferences_*.json` (AD-208); the validation is
 * the React Native one (1 to 50 preferences, an identifier of 1 to 64 bytes).
 *
 *  PF-1  getPreferences sends the query fixture's body and returns the fixture's answer.
 *  PF-2  setPreferences sends the set fixture's body and returns the number the server updated.
 *  PF-3  Without an external id the identified user is used; an id passed wins.
 *  PF-4  Too many or too few preferences, a blank identifier or one over 64 bytes throw before any request; the limits pass.
 *  PF-5  A 403 `device_mismatch` and a 429 with Retry-After raise the typed error with status, code and Retry-After.
 *  PF-6  No user to ask for, or no push token, throws before any request.
 *  PF-7  While the SDK is disabled, waits for consent, or is not initialized the calls throw and send nothing.
 *  PF-8  The calls go through the transport of the other requests, so they are signed.
 *  PF-9  getPreferences carries the identity token and renews an expired one once.
 *  PF-10 setPreferences carries the identity token and renews an expired one once.
 *  PF-11 A token the app passes wins over the kept one; a 401 with another code never asks the provider.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PreferencesApiTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val testScope = TestScope(UnconfinedTestDispatcher())
    private val queryFixture = JSONObject(ContractFixtures.request("preferences_query_request"))
    private val setFixture = JSONObject(ContractFixtures.request("preferences_set_request"))
    private val token = queryFixture.getString("push_token")
    private val userId = queryFixture.getString("external_id")
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()

    @Before
    fun setUp() {
        server = MockWebServer().also {
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seen.add(request)
                    return answers.poll() ?: MockResponse().setResponseCode(200).setBody("{}")
                }
            }
            it.start()
        }
        EspressoNotify.reset()
        SharedPreferencesSecureStore(context).apply {
            wipe()
            putCommit("push_token", token)
            put(DeviceIdentityManager.KEY_EXTERNAL_ID, userId)
        }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        server.shutdown()
    }

    private fun initialize(requireConsent: Boolean = false) = EspressoNotify.initialize(
        context,
        EspressoConfig(projectId = "pk_live_prefs", baseUrl = server.url("/").toString().trimEnd('/'), autoTrack = false, requireConsent = requireConsent),
        testScope,
    )

    private fun answer(name: String) = answers.add(ContractFixtures.response(name).toMockResponse())
    private fun body(index: Int = 0) = seen.elementAt(index).body.clone().readUtf8()

    @Test
    fun `PF-1 getPreferences sends the query fixture and returns the fixture's answer`() = runTest {
        initialize(); answer("preferences_query_response")

        val result = EspressoNotify.getPreferences()

        assertEquals("/v1/preferences/query", seen.single().path)
        assertEquals("POST", seen.single().method)
        assertSameJson(queryFixture.toString(), body())
        assertEquals(mapOf("offer_actions" to true), result)
    }

    @Test
    fun `PF-2 setPreferences sends the set fixture and returns the updated count`() = runTest {
        initialize(); answer("preferences_set_response")

        val updated = EspressoNotify.setPreferences(mapOf("offer_actions" to true))

        assertEquals("/v1/preferences", seen.single().path)
        assertSameJson(setFixture.toString(), body())
        assertEquals(1, updated)
    }

    @Test
    fun `PF-3 the identified user is used when none is passed and a passed id wins`() = runTest {
        initialize(); answer("preferences_query_response"); answer("preferences_query_response")

        EspressoNotify.getPreferences()
        EspressoNotify.getPreferences(externalId = "user-2002")

        assertEquals(userId, JSONObject(body(0)).getString("external_id"))
        assertEquals("user-2002", JSONObject(body(1)).getString("external_id"))
    }

    @Test
    fun `PF-4 the limits of the React Native SDK are enforced before any request`() = runTest {
        initialize()
        suspend fun refused(preferences: Map<String, Boolean>) {
            try {
                EspressoNotify.setPreferences(preferences)
                fail("must throw for ${preferences.keys.take(2)}")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("[espresso-notify]"))
            }
        }

        refused(emptyMap())
        refused((1..51).associate { "category$it" to true })
        refused(mapOf("" to true))
        refused(mapOf("   " to false))
        refused(mapOf("é".repeat(33) to true)) // 66 bytes
        assertEquals("nothing was sent", 0, seen.size)

        answers.add(MockResponse().setBody("""{"updated":50}"""))
        assertEquals(50, EspressoNotify.setPreferences((1..50).associate { "category$it" to true }))
        answers.add(MockResponse().setBody("""{"updated":1}"""))
        EspressoNotify.setPreferences(mapOf("é".repeat(32) to true)) // 64 bytes
        assertEquals(2, seen.size)
    }

    @Test
    fun `PF-5 a refusal is a typed error with status, code and Retry-After`() = runTest {
        initialize(); answer("error_403_device_mismatch"); answer("error_429_retry_after")

        try {
            EspressoNotify.getPreferences(); fail("must throw")
        } catch (e: EspressoHttpException) {
            assertEquals(403, e.status); assertEquals("device_mismatch", e.code); assertEquals("/v1/preferences/query", e.path)
        }
        try {
            EspressoNotify.setPreferences(mapOf("offer_actions" to true)); fail("must throw")
        } catch (e: EspressoHttpException) {
            assertEquals(429, e.status); assertEquals(30L, e.retryAfterSeconds)
        }
    }

    @Test
    fun `PF-6 no user and no token throw before any request`() = runTest {
        initialize()
        SharedPreferencesSecureStore(context).remove(DeviceIdentityManager.KEY_EXTERNAL_ID)
        // the SDK instance read the user when it started; a new one starts without
        EspressoNotify.reset(); initialize()

        try { EspressoNotify.getPreferences(); fail("no user") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("external id")) }

        SharedPreferencesSecureStore(context).remove("push_token")
        try { EspressoNotify.getPreferences("user-1"); fail("no token") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("register")) }
        assertEquals(0, seen.size)
    }

    @Test
    fun `PF-7 disabled, waiting for consent or not initialized throws and sends nothing`() = runTest {
        try { EspressoNotify.getPreferences(); fail("not initialized") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("initialize")) }

        initialize(requireConsent = true)
        try { EspressoNotify.getPreferences(); fail("no consent") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("setConsentGiven")) }
        try { EspressoNotify.setPreferences(mapOf("a" to true)); fail("no consent") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("setConsentGiven")) }

        EspressoNotify.setConsentGiven(true)
        EspressoNotify.disableSDK()
        try { EspressoNotify.getPreferences(); fail("disabled") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("enableSDK")) }
        assertEquals(0, seen.size)
    }

    @Test
    fun `PF-8 the calls go through the signing transport`() = runTest {
        EspressoNotify.testRequestSigner = RequestSigner { _, path, _, _, builder -> builder.header("X-KM-Signature", "signed:$path") }
        initialize(); answer("preferences_query_response"); answer("preferences_set_response")

        EspressoNotify.getPreferences(); EspressoNotify.setPreferences(mapOf("offer_actions" to true))

        assertEquals(listOf("signed:/v1/preferences/query", "signed:/v1/preferences"), seen.map { it.getHeader("X-KM-Signature") })
    }

    // -- the identity token ------------------------------------------------------------------------------------------------

    private val jwt = "eyJhbGciOiJFUzI1NiIsImtpZCI6ImswMSJ9.eyJzdWIiOiJ1c2VyLTEwMDEifQ.c2lnbmF0dXJl"
    private val renewed = "eyJhbGciOiJFUzI1NiIsImtpZCI6ImswMSJ9.eyJzdWIiOiJ1c2VyLTEwMDEiLCJleHAiOjk5OTk5OTk5OTl9.cmVuZXdlZA"
    private val expiredAnswer get() = MockResponse().setResponseCode(401).setBody("""{"error":"identity_token_expired","code":"identity_token_expired"}""")

    private fun initializeWithProvider(asked: MutableList<String>) {
        SharedPreferencesSecureStore(context).put(DeviceIdentityManager.KEY_IDENTITY_TOKEN, jwt)
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_prefs",
                baseUrl = server.url("/").toString().trimEnd('/'),
                autoTrack = false,
                identityTokenProvider = { id -> asked += id; renewed },
            ),
            testScope,
        )
    }

    private fun tokens() = seen.map { JSONObject(it.body.clone().readUtf8()).optString("identity_token").ifEmpty { null } }

    @Test
    fun `PF-9 getPreferences carries the kept token and renews an expired one once`() = runTest {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        initializeWithProvider(asked)
        answers.add(expiredAnswer); answer("preferences_query_response")

        val result = EspressoNotify.getPreferences()

        assertEquals(mapOf("offer_actions" to true), result)
        assertEquals("one provider call, for the user", listOf(userId), asked.toList())
        assertEquals("the kept token, then one repeat with the new one", listOf<String?>(jwt, renewed), tokens())
    }

    @Test
    fun `PF-10 setPreferences carries the kept token and renews an expired one once`() = runTest {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        initializeWithProvider(asked)
        answers.add(expiredAnswer); answer("preferences_set_response")

        val updated = EspressoNotify.setPreferences(mapOf("offer_actions" to true))

        assertEquals(1, updated)
        assertEquals(listOf(userId), asked.toList())
        assertEquals(listOf<String?>(jwt, renewed), tokens())
        val sentBody = JSONObject(seen.last().body.clone().readUtf8())
        assertEquals(userId, sentBody.getString("external_id"))
        assertEquals(token, sentBody.getString("push_token"))
    }

    @Test
    fun `PF-11 a token the app passes wins over the kept one and another 401 never asks the provider`() = runTest {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        initializeWithProvider(asked)
        answers.add(MockResponse().setResponseCode(200).setBody("[]"))
        EspressoNotify.getPreferences(identityToken = "from-the-app")
        assertEquals(listOf<String?>("from-the-app"), tokens())

        answers.add(MockResponse().setResponseCode(401).setBody("""{"error":"invalid_project_key","code":"invalid_project_key"}"""))
        try {
            EspressoNotify.getPreferences()
            fail("must throw")
        } catch (e: EspressoHttpException) {
            assertEquals(401, e.status)
            assertEquals("invalid_project_key", e.code)
        }
        assertEquals("the provider is never asked", 0, asked.size)
        assertEquals("no repeat", 2, seen.size)
    }
}

// feature: metadata.preferences
