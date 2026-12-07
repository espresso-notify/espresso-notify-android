package com.espressonotify.android.device

import com.espressonotify.android.core.PreferencesApi
import com.espressonotify.android.notifications.LifecycleRecorder
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * PAR-01 and PAR-02: an `identify` for the user the device already has, with a new identity token and no metadata, skips the
 * network call but still keeps the new token, so the next request that carries the token (preferences, erase) sends the new one.
 *
 * feature: identity.token-renewal
 *
 *  TK-1  identify U/T1, then U/T2 with no metadata: no second identify request, and the next preferences request carries T2.
 *  TK-2  the same after a restart over the same secure store (PAR-02): a new SDK process reads T2, not T1, from the store.
 *  TK-3  the secure store holds T2 after the skipped identify (what a token rotation after a restart sends).
 *  TK-4  a skipped identify that brings no token keeps the one the device has (it does not drop it).
 *  TK-5  a skipped identify for the same user with an empty token keeps the one the device has.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IdentityStateMachineTokenTest {

    private lateinit var server: MockWebServer
    private lateinit var store: SecureStore
    private val user = "user-1001"
    private val firstToken = "token-one-example"
    private val secondToken = JSONObject(ContractFixtures.request("identify_with_token")).getString("identity_token")

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        store = InMemorySecureStore().also { it.put(DeviceRegistrar.KEY_PUSH_TOKEN, "fcm-token-renewal") }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val transport by lazy { HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_token_state", OkHttpClient()) }

    /** One run of the SDK over the shared [store]: its own renewal, manager, machine and preferences, like a process start. */
    private inner class Process {
        val tokens = IdentityTokenRenewal.create(null, store)
        val manager = DeviceIdentityManager(transport = transport, store = store, identityTokens = tokens)
        val machine = IdentityStateMachine(LifecycleRecorder(transport = transport, store = store, onError = null), manager)
        val preferences = PreferencesApi(transport, store, { manager.currentExternalId }, { }, tokens)
    }

    private fun answerIdentifyAndLifecycle() {
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())
        server.enqueue(MockResponse().setResponseCode(204))
    }

    private fun answerPreferences() = server.enqueue(ContractFixtures.response("preferences_query_response").toMockResponse())

    private fun drain() = repeat(server.requestCount) { server.takeRequest() }

    private fun sentToken(): String? = JSONObject(server.takeRequest().body.readUtf8()).optString("identity_token").ifEmpty { null }

    @Test
    fun `TK-1 a skipped identify keeps the new token and the next preferences request sends it`() = runTest {
        val sdk = Process()
        answerIdentifyAndLifecycle()
        sdk.machine.identify(user, identityToken = firstToken)
        drain()
        val before = server.requestCount

        sdk.machine.identify(user, identityToken = secondToken)
        assertEquals("the skip makes no request", before, server.requestCount)

        answerPreferences()
        sdk.preferences.get(null)
        assertEquals(secondToken, sentToken())
    }

    @Test
    fun `TK-2 after a restart the new token is read in the next authenticated request`() = runTest {
        val first = Process()
        answerIdentifyAndLifecycle()
        first.machine.identify(user, identityToken = firstToken)
        drain()

        val restarted = Process()
        val before = server.requestCount
        restarted.machine.identify(user, identityToken = secondToken)
        assertEquals("the skip makes no request", before, server.requestCount)

        answerPreferences()
        restarted.preferences.get(null)
        assertEquals(secondToken, sentToken())

        val afterSecondRestart = Process()
        answerPreferences()
        afterSecondRestart.preferences.get(null)
        assertEquals("a third start reads the same token back", secondToken, sentToken())
    }

    @Test
    fun `TK-3 the secure store holds the new token after the skipped identify`() = runTest {
        val sdk = Process()
        answerIdentifyAndLifecycle()
        sdk.machine.identify(user, identityToken = firstToken)
        assertEquals(firstToken, store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))

        sdk.machine.identify(user, identityToken = secondToken)

        assertEquals(secondToken, store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
        assertEquals(secondToken, sdk.tokens.token(user))
    }

    @Test
    fun `TK-4 a skipped identify with no token keeps the token the device has`() = runTest {
        val sdk = Process()
        answerIdentifyAndLifecycle()
        sdk.machine.identify(user, identityToken = firstToken)
        drain()

        sdk.machine.identify(user)

        assertEquals(firstToken, store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
        answerPreferences()
        sdk.preferences.get(null)
        assertEquals(firstToken, sentToken())
    }

    @Test
    fun `TK-5 a skipped identify with an empty token keeps the token the device has`() = runTest {
        val sdk = Process()
        answerIdentifyAndLifecycle()
        sdk.machine.identify(user, identityToken = firstToken)

        sdk.machine.identify(user, identityToken = "")

        assertEquals(firstToken, store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
        assertEquals(firstToken, sdk.tokens.token(user))
    }
}
