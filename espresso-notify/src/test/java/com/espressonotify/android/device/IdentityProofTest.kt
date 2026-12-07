@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.device

import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.core.DeviceUser
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.messaging.TokenRotationHandler
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.JsonAssertions.assertSameJson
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.TimeUnit

/**
 * NSDK-03 AC4 and AC8 (G-B3, G-S19): the SDK sends the caller's `identityToken` as the top level `identity_token` on
 * `register` with a user, `identify` and the erasure, and a `forgetDevice` the server answers 404 still clears the device.
 * The register body is read against the contract fixture (AD-208); identify and the erasure have no fixture, so their
 * expected bodies are built from the fixture's own token, device id and user.
 *
 *  IP-1   register with a user and a token: the fixture's body plus `identity_token`.
 *  IP-2   register with a user and no token: no `identity_token`.
 *  IP-3   identify with a token: `pushToken`, the nested user and `identity_token`.
 *  IP-4   identify without a token: no `identity_token`.
 *  IP-5   `EspressoNotify.devices.identify(..., identityToken)` reaches the wire.
 *  IP-6   a token rotation identifies the user again with the token it was given.
 *  IP-7   a logout forgets the token.
 *  IP-8   forgetDevice with a token: `DELETE /v1/devices` with `push_token`, `device_id` and `identity_token`.
 *  IP-9   forgetDevice without a token: no `identity_token`.
 *  IP-10  forgetDevice answered 404: no error, the identity, the token and the device id are cleared.
 *  IP-11  forgetDevice answered 403 `identity_verification_failed`: a typed error, and nothing is cleared.
 *  IP-12  forgetDevice answered 500: a typed error, and nothing is cleared.
 *  IP-13  the first load of the manager deletes the key an earlier SDK version kept its proof under.
 *  IP-14  register with a user: 401 `identity_token_expired` is renewed once and the repeat carries the new token.
 *  IP-15  identify: the same, and the renewed token is the one kept with the user.
 *  IP-16  identify with no provider: the 401 reaches the app, one request, the user is not remembered.
 *  IP-17  identify with a provider that throws: the 401 of the server reaches the app.
 *  IP-18  forgetDevice: renewed once, the repeat carries the new token, the device is cleared.
 *  IP-19  forgetDevice(externalId = ...) renews for that user when the SDK has no identified user (a restart).
 *  IP-20  a logout clears the token whatever the server answers.
 *  IP-21  a token rotation that meets an expired stored token renews it once.
 *  IP-22  no log line holds an identity token.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IdentityProofTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val testScope = TestScope(UnconfinedTestDispatcher())

    private val fixtureText = ContractFixtures.request("register_request")
    private val fixture = JSONObject(fixtureText)
    private val token = fixture.getString("pushToken")
    private val deviceId = fixture.getString("device_id")
    private val user = fixture.getJSONObject("user")
    private val jwt = "eyJhbGciOiJFUzI1NiIsImtpZCI6ImswMSJ9.eyJzdWIiOiJ1c2VyLTEwMDEifQ.c2lnbmF0dXJl"

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EspressoNotify.reset()
        SharedPreferencesSecureStore(context).wipe()
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        server.shutdown()
        ShadowLog.clear()
    }

    private fun transport() = HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_proof", OkHttpClient())
    private fun sent(): String = server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()

    private fun deviceInfo() = DeviceInfo(
        appVersion = fixture.getString("app_version"),
        osVersion = fixture.getString("os_version"),
        timezone = fixture.getString("timezone"),
        language = fixture.getString("language"),
        deviceId = deviceId,
        deviceBrand = fixture.getString("device_brand"),
        deviceModel = fixture.getString("device_model"),
    )

    private fun inMemoryWithToken() = InMemorySecureStore().also { it.put("push_token", token) }

    private fun initialize(provider: (suspend (String) -> String)? = null, logLevel: LogLevel = LogLevel.NONE) {
        SharedPreferencesSecureStore(context).apply {
            putCommit("push_token", token)
            putCommit("device_id", deviceId)
        }
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_proof",
                baseUrl = server.url("/").toString().trimEnd('/'),
                autoTrack = false,
                logLevel = logLevel,
                identityTokenProvider = provider,
            ),
            testScope,
        )
    }

    private fun seedIdentity() {
        SharedPreferencesSecureStore(context).apply {
            put(DeviceIdentityManager.KEY_EXTERNAL_ID, user.getString("external_id"))
            put(DeviceIdentityManager.KEY_EXTERNAL_NAME, user.getString("name"))
        }
    }

    @Test
    fun `IP-1 register with a user and a token sends the fixture body plus identity_token`() = runTest {
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())
        val metadata = fixture.getJSONObject("metadata").let { m -> m.keys().asSequence().associateWith { m.get(it) } }

        DeviceRegistrar(transport(), InMemorySecureStore()).register(
            pushToken = token,
            deviceInfo = deviceInfo(),
            provider = fixture.getString("provider"),
            userExternalId = user.getString("external_id"),
            userName = user.getString("name"),
            metadata = metadata,
            signingPublicKey = fixture.getString("signing_public_key"),
            signingKeyType = fixture.getString("signing_key_type"),
            identityToken = jwt,
        )

        // The SDK merges the automatic fields under the app's metadata (PAR-06).
        val expected = ContractFixtures.withAutomaticMetadata(fixture).put("identity_token", jwt).toString()
        assertSameJson(expected, sent(), ignoring = setOf("carrier"))
    }

    @Test
    fun `IP-2 register with a user and no token sends no identity_token`() = runTest {
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())

        DeviceRegistrar(transport(), InMemorySecureStore()).register(
            pushToken = token,
            deviceInfo = deviceInfo(),
            userExternalId = user.getString("external_id"),
            userName = user.getString("name"),
        )

        assertFalse(JSONObject(sent()).has("identity_token"))
    }

    @Test
    fun `IP-3 identify with a token sends pushToken, the nested user and identity_token`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))

        DeviceIdentityManager(transport(), inMemoryWithToken())
            .identify(user.getString("external_id"), user.getString("name"), identityToken = jwt)

        val expected = JSONObject().put("pushToken", token).put("user", user).put("identity_token", jwt)
        assertSameJson(expected.toString(), sent())
    }

    @Test
    fun `IP-4 identify without a token sends no identity_token`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))

        DeviceIdentityManager(transport(), inMemoryWithToken()).identify(user.getString("external_id"), user.getString("name"))

        val expected = JSONObject().put("pushToken", token).put("user", user)
        assertSameJson(expected.toString(), sent())
    }

    @Test
    fun `IP-5 the public identify carries the token to the server`() = testScope.runTest {
        initialize()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))

        EspressoNotify.devices.identify(user.getString("external_id"), user.getString("name"), identityToken = jwt)

        assertEquals(jwt, JSONObject(sent()).getString("identity_token"))
    }

    @Test
    fun `IP-6 a token rotation identifies the user again with the token it was given`() = runTest {
        val store = inMemoryWithToken()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))
        DeviceIdentityManager(transport(), store)
            .identify(user.getString("external_id"), user.getString("name"), identityToken = jwt)
        sent()
        // unregister of the old token, register, identify, lifecycle
        repeat(4) { server.enqueue(ContractFixtures.response("register_response").toMockResponse()) }

        TokenRotationHandler(transport(), store, deviceInfo = ::deviceInfo).onNewToken("rotated-fcm-token-0002")

        sent() // unregister
        sent() // register
        val identify = JSONObject(sent())
        assertEquals("rotated-fcm-token-0002", identify.getString("pushToken"))
        assertEquals(jwt, identify.getString("identity_token"))
        assertEquals(user.getString("external_id"), identify.getJSONObject("user").getString("external_id"))
    }

    @Test
    fun `IP-7 a logout forgets the token`() = runTest {
        val store = inMemoryWithToken()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))
        val manager = DeviceIdentityManager(transport(), store)
        manager.identify(user.getString("external_id"), user.getString("name"), identityToken = jwt)
        assertEquals(jwt, store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))

        manager.unregister()

        assertNull(store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
    }

    @Test
    fun `IP-8 forgetDevice with a token sends push_token, device_id and identity_token`() = testScope.runTest {
        initialize()
        server.enqueue(MockResponse().setResponseCode(204))

        EspressoNotify.forgetDevice(context, identityToken = jwt)

        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("DELETE", request.method)
        assertEquals("/v1/devices", request.path)
        val expected = JSONObject().put("push_token", token).put("device_id", deviceId).put("identity_token", jwt)
        assertSameJson(expected.toString(), request.body.readUtf8())
    }

    @Test
    fun `IP-9 forgetDevice without a token sends no identity_token`() = testScope.runTest {
        initialize()
        server.enqueue(MockResponse().setResponseCode(204))

        EspressoNotify.forgetDevice(context)

        val expected = JSONObject().put("push_token", token).put("device_id", deviceId)
        assertSameJson(expected.toString(), sent())
    }

    @Test
    fun `IP-10 forgetDevice answered 404 clears the identity, the token and the device id`() = testScope.runTest {
        initialize()
        seedIdentity()
        server.enqueue(ContractFixtures.response("error_404_unknown_device").toMockResponse())

        EspressoNotify.forgetDevice(context)

        val after = SharedPreferencesSecureStore(context)
        assertNull(after.get("push_token"))
        assertNull(after.get("device_id"))
        assertNull(after.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
        assertNull(after.get(DeviceIdentityManager.KEY_EXTERNAL_NAME))
    }

    @Test
    fun `IP-11 forgetDevice answered 403 identity_verification_failed throws a typed error and clears nothing`() = testScope.runTest {
        initialize()
        seedIdentity()
        val refusal = ContractFixtures.response("error_403_identity")
        server.enqueue(refusal.toMockResponse())

        try {
            EspressoNotify.forgetDevice(context)
            fail("a refused erasure must throw")
        } catch (e: EspressoHttpException) {
            assertEquals(403, e.status)
            assertEquals(refusal.code, e.code)
        }

        val after = SharedPreferencesSecureStore(context)
        assertEquals(token, after.get("push_token"))
        assertEquals(user.getString("external_id"), after.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
    }

    @Test
    fun `IP-12 forgetDevice answered 500 throws and clears nothing`() = testScope.runTest {
        initialize()
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"internal"}"""))

        try {
            EspressoNotify.forgetDevice(context)
            fail("a failed erasure must throw")
        } catch (e: EspressoHttpException) {
            assertEquals(500, e.status)
        }

        assertTrue(SharedPreferencesSecureStore(context).contains("push_token"))
    }

    // -- NSDK identity token: renewal through the call sites -----------------------------------------------------------------

    private val renewed = "eyJhbGciOiJFUzI1NiIsImtpZCI6ImswMSJ9.eyJzdWIiOiJ1c2VyLTEwMDEiLCJleHAiOjk5OTk5OTk5OTl9.cmVuZXdlZA"
    private val expiredBody = """{"error":"identity_token_expired","code":"identity_token_expired"}"""
    private fun expired() = server.enqueue(MockResponse().setResponseCode(401).setBody(expiredBody))
    private fun ok() = server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))
    private fun tokensSent(count: Int): List<String?> =
        List(count) { JSONObject(sent()).optString("identity_token").ifEmpty { null } }

    private class Asked {
        val ids = java.util.concurrent.CopyOnWriteArrayList<String>()
    }

    private suspend fun expectExpired(block: suspend () -> Unit) {
        try {
            block()
            fail("must throw")
        } catch (e: EspressoHttpException) {
            assertEquals(401, e.status)
            assertEquals("identity_token_expired", e.code)
        }
    }

    @Test
    fun `IP-13 the first load of the manager deletes the key an earlier version used`() = runTest {
        val store = inMemoryWithToken().also {
            it.put(DeviceIdentityManager.LEGACY_PROOF_KEY, "a-value-an-earlier-version-kept")
            it.put(DeviceIdentityManager.KEY_EXTERNAL_ID, user.getString("external_id"))
        }

        DeviceIdentityManager(transport(), store)

        assertNull(store.get(DeviceIdentityManager.LEGACY_PROOF_KEY))
        assertNull("the old value is not taken for a token", store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
        assertEquals("the user stays", user.getString("external_id"), store.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
    }

    @Test
    fun `IP-14 register with a user renews an expired token once`() = testScope.runTest {
        val asked = Asked()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { token }
        initialize(provider = { id -> asked.ids += id; renewed })
        expired(); server.enqueue(ContractFixtures.response("register_response").toMockResponse())

        EspressoNotify.devices.register(DeviceUser(user.getString("external_id"), user.getString("name"), jwt))

        assertEquals(listOf(user.getString("external_id")), asked.ids.toList())
        assertEquals(listOf<String?>(jwt, renewed), tokensSent(2))
        assertEquals(renewed, SharedPreferencesSecureStore(context).get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
    }

    @Test
    fun `IP-15 identify renews an expired token once and keeps the renewed one`() = testScope.runTest {
        val asked = Asked()
        initialize(provider = { id -> asked.ids += id; renewed })
        expired(); ok(); ok()

        EspressoNotify.devices.identify(user.getString("external_id"), user.getString("name"), identityToken = jwt)

        assertEquals("one provider call, for the user", listOf(user.getString("external_id")), asked.ids.toList())
        assertEquals("one call and one repeat", listOf<String?>(jwt, renewed), tokensSent(2))
        val after = SharedPreferencesSecureStore(context)
        assertEquals(renewed, after.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
        assertEquals(user.getString("external_id"), after.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
    }

    @Test
    fun `IP-16 identify with no provider leaves the server answer and remembers no user`() = testScope.runTest {
        initialize()
        expired(); ok()

        expectExpired { EspressoNotify.devices.identify(user.getString("external_id"), user.getString("name"), identityToken = jwt) }

        assertEquals(jwt, JSONObject(sent()).getString("identity_token"))
        assertNull("no repeat", server.takeRequest(300, TimeUnit.MILLISECONDS))
        val after = SharedPreferencesSecureStore(context)
        assertNull(after.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
        assertNull(after.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
    }

    @Test
    fun `IP-17 identify with a provider that throws leaves the server answer`() = testScope.runTest {
        val asked = Asked()
        initialize(provider = { id -> asked.ids += id; throw IllegalStateException("the app's server is down") })
        expired(); ok()

        expectExpired { EspressoNotify.devices.identify(user.getString("external_id"), user.getString("name"), identityToken = jwt) }

        assertEquals(1, asked.ids.size)
        sent()
        assertNull("no repeat", server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `IP-18 forgetDevice renews an expired token once then clears the device`() = testScope.runTest {
        val asked = Asked()
        initialize(provider = { id -> asked.ids += id; renewed })
        seedIdentity()
        SharedPreferencesSecureStore(context).put(DeviceIdentityManager.KEY_IDENTITY_TOKEN, jwt)
        expired(); server.enqueue(MockResponse().setResponseCode(204))

        EspressoNotify.forgetDevice(context)

        assertEquals(listOf(user.getString("external_id")), asked.ids.toList())
        assertEquals("the kept token, then the renewed one", listOf<String?>(jwt, renewed), tokensSent(2))
        val after = SharedPreferencesSecureStore(context)
        assertNull(after.get("push_token"))
        assertNull(after.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
    }

    @Test
    fun `IP-19 forgetDevice renews for the user the app names when the SDK has no identified user`() = testScope.runTest {
        val asked = Asked()
        initialize(provider = { id -> asked.ids += id; renewed })
        expired(); server.enqueue(MockResponse().setResponseCode(204))

        EspressoNotify.forgetDevice(context, identityToken = jwt, externalId = user.getString("external_id"))

        assertEquals(listOf(user.getString("external_id")), asked.ids.toList())
        assertEquals(listOf<String?>(jwt, renewed), tokensSent(2))
    }

    @Test
    fun `IP-19b forgetDevice with no user and no external id never asks the provider`() = testScope.runTest {
        val asked = Asked()
        initialize(provider = { id -> asked.ids += id; renewed })
        expired(); server.enqueue(MockResponse().setResponseCode(204))

        expectExpired { EspressoNotify.forgetDevice(context, identityToken = jwt) }

        assertEquals(0, asked.ids.size)
        sent()
        assertNull("no repeat", server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `IP-20 a logout clears the token whatever the server answers`() = runTest {
        val userId = user.getString("external_id")
        for (answer in listOf(200, 500)) {
            val store = inMemoryWithToken()
            val renewal = IdentityTokenRenewal.create(null, store)
            val manager = DeviceIdentityManager(transport(), store, identityTokens = renewal)
            ok()
            manager.identify(userId, user.getString("name"), identityToken = jwt)
            sent()
            assertEquals(jwt, store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
            assertEquals(jwt, renewal.token(userId))
            server.enqueue(MockResponse().setResponseCode(answer).setBody("{}"))

            runCatching { manager.unregister() }
            sent()

            assertNull("store, answer $answer", store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
            assertNull("memory, answer $answer", renewal.token(userId))
        }
    }

    @Test
    fun `IP-21 a token rotation that meets an expired stored token renews it once`() = runTest {
        val store = inMemoryWithToken()
        val asked = Asked()
        val renewal = IdentityTokenRenewal.create({ id -> asked.ids += id; renewed }, store)
        ok()
        DeviceIdentityManager(transport(), store, identityTokens = renewal)
            .identify(user.getString("external_id"), user.getString("name"), identityToken = jwt)
        sent()
        // unregister of the old token, register, identify (expired), identify again, lifecycle
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())
        expired(); ok(); ok()

        TokenRotationHandler(transport(), store, deviceInfo = ::deviceInfo, identityTokens = renewal).onNewToken("rotated-fcm-token-0002")

        sent() // unregister
        sent() // register
        val first = JSONObject(sent())
        val second = JSONObject(sent())
        assertEquals("the first identify sends the stored token", jwt, first.getString("identity_token"))
        assertEquals("the repeat sends the renewed token", renewed, second.getString("identity_token"))
        assertEquals("rotated-fcm-token-0002", second.getString("pushToken"))
        assertEquals(listOf(user.getString("external_id")), asked.ids.toList())
        assertEquals(renewed, store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
    }

    @Test
    fun `IP-22 no log line holds an identity token`() = testScope.runTest {
        ShadowLog.clear()
        initialize(provider = { renewed }, logLevel = LogLevel.VERBOSE)
        expired(); ok(); ok()
        EspressoNotify.devices.identify(user.getString("external_id"), user.getString("name"), identityToken = jwt)
        SharedPreferencesSecureStore(context).put(DeviceIdentityManager.KEY_IDENTITY_TOKEN, jwt)
        expired(); expired()
        runCatching { EspressoNotify.forgetDevice(context) }

        val lines = ShadowLog.getLogs().flatMap { entry ->
            val thrown = generateSequence(entry.throwable) { it.cause }.map { it.toString() }.toList()
            listOf(entry.tag.orEmpty(), entry.msg.orEmpty()) + thrown
        }
        assertTrue("the flows do log", lines.isNotEmpty())
        assertFalse("a log line holds a token: $lines", lines.any { it.contains(jwt) || it.contains(renewed) || it.contains("cmVuZXdlZA") })
    }
}

// feature: identity.token
// feature: identity.optional-name
