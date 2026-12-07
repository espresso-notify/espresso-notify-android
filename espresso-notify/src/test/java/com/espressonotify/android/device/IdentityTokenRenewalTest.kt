package com.espressonotify.android.device

import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.JsonAssertions.assertSameJson
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.EspressoHttpException
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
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

/**
 * JWT-24, JWT-25, JWT-26, JWT-28, JWT-29 — the identity token and its single renewal ([IdentityTokenRenewal]).
 *
 *  IT-1   a call answered 401 `identity_token_expired`: ONE provider call, ONE repeated call with the new token.
 *  IT-2   no provider: the 401 of the server reaches the app, no second call.
 *  IT-3   a provider that throws: the 401 of the server (not the provider's error) reaches the app.
 *  IT-4   a provider that returns an empty token: the 401 reaches the app, no second call.
 *  IT-5   a second failure: the error of the repeat reaches the app, no third call, one provider call.
 *  IT-6   a 401 with another code, a 401 with no code, a 403, a 400 and a 503: the provider is never asked.
 *  IT-7   three expired calls of one user at once share ONE provider call and each repeats once.
 *  IT-8   a late 401 (the token was renewed while the call was on its way) reuses the renewed token.
 *  IT-9   a token the app passes wins over the kept one and is kept for the next call; users do not mix.
 *  IT-10  a call with no user is never renewed.
 *  IT-11  a logout clears the tokens; a renewal that ends after it is dropped.
 *  IT-12  the secure store copy follows a renewal only for the identified user, and only under its own key.
 *  IT-13  the secure store copy is what a restart reads back (the last resort of [IdentityTokenRenewal.run]).
 *
 *  IT-14  the three identity envelopes of the backend (401 expired, 400 hash unsupported, 503 verification unavailable) and the
 *         identify body of the backend run through the real transport: only the 401 is renewed, and the repeat is the fixture.
 *
 * Every answer of the server comes from the contract fixtures the backend generates from its own code (`error_*_identity_*`,
 * `error_403_identity`, `identify_with_token`), read through the real [HttpTransport], so the status and the code are the ones
 * the server sends and no response is written by hand here.
 *
 * feature: identity.token-renewal
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IdentityTokenRenewalTest {

    private val user = "user-1001"

    private lateinit var server: MockWebServer
    private lateinit var expired: EspressoHttpException

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        expired = runBlocking { served("error_401_identity_token_expired") }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val transport by lazy { HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_token_renewal", OkHttpClient()) }

    /** The exception the SDK raises for the contract fixture [name]: the fixture is served and the real transport parses it. */
    private suspend fun served(name: String): EspressoHttpException {
        server.enqueue(ContractFixtures.response(name).toMockResponse())
        try {
            transport.post(EspressoApi.IDENTIFY, "{}", op = "identify", throwOnError = true)
        } catch (e: EspressoHttpException) {
            return e
        }
        fail("$name must raise")
        throw AssertionError()
    }

    /** An error no fixture covers (a 401 of another code, a 401 with no code, a 400 of another code). */
    private fun http(status: Int, code: String?) = EspressoHttpException(status, code, null, "/v1/devices/identify")

    /** The endpoint: answers from a script, in order, and records the token each attempt carried. */
    private class Endpoint(vararg script: Throwable?) {
        private val script = ArrayDeque(script.toList())
        val tokens = mutableListOf<String?>()
        val attempts get() = tokens.size

        fun call(token: String?): String {
            tokens += token
            val next = if (script.isEmpty()) null else script.removeFirst()
            if (next != null) throw next
            return "ok"
        }
    }

    /** The app's provider: records the external ids it was asked for. */
    private class Provider(private val answer: suspend (Int) -> String) {
        val asked = mutableListOf<String>()
        suspend fun call(externalId: String): String {
            asked += externalId
            return answer(asked.size)
        }
    }

    private class Renewed {
        val items = mutableListOf<String>()
        fun add(user: String, token: String) { items += "$user=$token" }
    }

    private fun renewal(
        provider: Provider?,
        renewed: Renewed = Renewed(),
        stored: (String) -> String? = { null },
    ) = IdentityTokenRenewal(
        provider = provider?.let { p -> { id: String -> p.call(id) } },
        stored = stored,
        onRenewed = { id, token -> renewed.add(id, token) },
    )

    private suspend fun IdentityTokenRenewal.call(endpoint: Endpoint, id: String? = user, token: String? = "old") =
        run(id, token) { endpoint.call(it) }

    private suspend fun expectHttp(status: Int, code: String?, block: suspend () -> Unit) {
        try {
            block()
            fail("must throw")
        } catch (e: EspressoHttpException) {
            assertEquals(status, e.status)
            assertEquals(code, e.code)
        }
    }

    // -- IT-1 .. IT-6 the renewal -------------------------------------------------------------------------------------------

    @Test
    fun `IT-1 an expired call asks the provider once and repeats once with the new token`() = runTest {
        val endpoint = Endpoint(expired, null)
        val provider = Provider { "fresh" }

        val answer = renewal(provider).call(endpoint)

        assertEquals("ok", answer)
        assertEquals(listOf(user), provider.asked)
        assertEquals(listOf<String?>("old", "fresh"), endpoint.tokens)
    }

    @Test
    fun `IT-2 without a provider the server answer reaches the app and nothing is repeated`() = runTest {
        val endpoint = Endpoint(expired, null)
        expectHttp(401, "identity_token_expired") { renewal(null).call(endpoint) }
        assertEquals(listOf<String?>("old"), endpoint.tokens)
    }

    @Test
    fun `IT-3 a provider that throws leaves the server answer, not its own error`() = runTest {
        val endpoint = Endpoint(expired, null)
        val provider = Provider { throw IllegalStateException("the app's server is down") }
        expectHttp(401, "identity_token_expired") { renewal(provider).call(endpoint) }
        assertEquals(1, provider.asked.size)
        assertEquals(listOf<String?>("old"), endpoint.tokens)
    }

    @Test
    fun `IT-4 a provider that returns nothing leaves the server answer`() = runTest {
        val endpoint = Endpoint(expired, null)
        val provider = Provider { "" }
        expectHttp(401, "identity_token_expired") { renewal(provider).call(endpoint) }
        assertEquals(1, provider.asked.size)
        assertEquals(listOf<String?>("old"), endpoint.tokens)
    }

    @Test
    fun `IT-5 a second failure reaches the app with no third call`() = runTest {
        val endpoint = Endpoint(expired, expired, null)
        val provider = Provider { "fresh" }
        expectHttp(401, "identity_token_expired") { renewal(provider).call(endpoint) }
        assertEquals("one provider call", 1, provider.asked.size)
        assertEquals("one repeat and no more", listOf<String?>("old", "fresh"), endpoint.tokens)
    }

    private suspend fun assertNeverRenews(failure: EspressoHttpException) {
        val endpoint = Endpoint(failure, null)
        val provider = Provider { "fresh" }
        expectHttp(failure.status, failure.code) { renewal(provider).call(endpoint) }
        assertEquals("the provider is not asked", 0, provider.asked.size)
        assertEquals("no repeat", listOf<String?>("old"), endpoint.tokens)
    }

    @Test
    fun `IT-6a a 401 with another code never asks the provider`() = runTest { assertNeverRenews(http(401, "invalid_project_key")) }

    @Test
    fun `IT-6b a 401 with no code never asks the provider`() = runTest { assertNeverRenews(http(401, null)) }

    @Test
    fun `IT-6c a 403 never asks the provider`() = runTest { assertNeverRenews(served("error_403_identity")) }

    @Test
    fun `IT-6d a 400 never asks the provider`() = runTest { assertNeverRenews(http(400, "identity_token_required")) }

    @Test
    fun `IT-6e a 503 never asks the provider`() = runTest { assertNeverRenews(served("error_503_identity_verification_unavailable")) }

    @Test
    fun `IT-6f a 400 identity_hash_unsupported never asks the provider`() = runTest { assertNeverRenews(served("error_400_identity_hash_unsupported")) }

    // -- IT-7, IT-8 single flight -------------------------------------------------------------------------------------------

    @Test
    fun `IT-7 expired calls of one user share one provider call`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val renewed = Renewed()
        val provider = Provider { gate.await(); "fresh" }
        val subject = renewal(provider, renewed)
        val endpoints = List(3) { Endpoint(expired, null) }

        val calls = endpoints.map { endpoint -> async { subject.call(endpoint) } }
        advanceUntilIdle()
        assertEquals("all three met the 401", 3, endpoints.sumOf { it.attempts })
        gate.complete(Unit)
        val answers = calls.awaitAll()

        assertEquals(listOf("ok", "ok", "ok"), answers)
        assertEquals("one provider call for three expired calls", listOf(user), provider.asked)
        endpoints.forEach { assertEquals(listOf<String?>("old", "fresh"), it.tokens) }
        assertEquals("the store copy is written once, not once per caller", listOf("$user=fresh"), renewed.items)
    }

    @Test
    fun `IT-7b a leader that is cancelled does not strand the callers that waited`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val provider = Provider { n -> if (n == 1) { gate.await(); "first" } else "second" }
        val subject = renewal(provider)
        val leaderEndpoint = Endpoint(expired, null)
        val followerEndpoint = Endpoint(expired, null)

        val leader = async { subject.call(leaderEndpoint) }
        advanceUntilIdle()
        val follower = async { subject.call(followerEndpoint) }
        advanceUntilIdle()
        leader.cancel()
        advanceUntilIdle()

        assertEquals("ok", follower.await())
        assertEquals("the follower asked the provider itself", 2, provider.asked.size)
        assertEquals(listOf<String?>("old", "second"), followerEndpoint.tokens)
    }

    @Test
    fun `IT-8 a late expired answer reuses the renewed token without asking the provider again`() = runTest {
        val provider = Provider { "fresh" }
        val subject = renewal(provider)
        subject.call(Endpoint(), token = "old")            // "old" is the kept token

        // Call B leaves with "old"; its 401 comes back only after call A renewed the token.
        val lateGate = CompletableDeferred<Unit>()
        val lateSeen = mutableListOf<String?>()
        var firstAttempt = true
        val late = async {
            subject.run(user, null) { token ->
                lateSeen += token
                if (firstAttempt) {
                    firstAttempt = false
                    lateGate.await()
                    throw expired
                }
                "done"
            }
        }
        advanceUntilIdle()
        subject.call(Endpoint(expired, null), token = null)   // call A renews "old" -> "fresh"
        assertEquals(1, provider.asked.size)

        lateGate.complete(Unit)
        val answer = late.await()

        assertEquals("done", answer)
        assertEquals("the repeat carries the token call A renewed", listOf<String?>("old", "fresh"), lateSeen)
        assertEquals("the provider is not asked again", 1, provider.asked.size)
    }

    // -- IT-9, IT-10 which token is sent ------------------------------------------------------------------------------------

    @Test
    fun `IT-9a a token the app passes is kept for the next call`() = runTest {
        val subject = renewal(null)
        val first = Endpoint()
        val second = Endpoint()
        subject.call(first, token = "from-app")
        subject.call(second, token = null)
        assertEquals(listOf<String?>("from-app"), first.tokens)
        assertEquals("the kept token is sent when the app passes none", listOf<String?>("from-app"), second.tokens)
    }

    @Test
    fun `IT-9b a new token from the app replaces the kept one`() = runTest {
        val subject = renewal(null)
        subject.call(Endpoint(), token = "one")
        val second = Endpoint()
        val third = Endpoint()
        subject.call(second, token = "two")
        subject.call(third, token = null)
        assertEquals(listOf<String?>("two"), second.tokens)
        assertEquals(listOf<String?>("two"), third.tokens)
    }

    @Test
    fun `IT-9c the token of one user is never sent for another`() = runTest {
        val subject = renewal(null)
        subject.call(Endpoint(), id = "user-1", token = "token-1")
        val other = Endpoint()
        subject.call(other, id = "user-2", token = null)
        assertEquals(listOf<String?>(null), other.tokens)
    }

    @Test
    fun `IT-9d the secure store copy is the last resort`() = runTest {
        val subject = renewal(null, stored = { if (it == user) "from-store" else null })
        val endpoint = Endpoint()
        subject.call(endpoint, token = null)
        assertEquals(listOf<String?>("from-store"), endpoint.tokens)
    }

    @Test
    fun `IT-9e an empty token is no token`() = runTest {
        val endpoint = Endpoint()
        renewal(null).call(endpoint, token = "")
        assertEquals(listOf<String?>(null), endpoint.tokens)
    }

    @Test
    fun `IT-10 a call with no user is never renewed`() = runTest {
        val provider = Provider { "fresh" }
        val endpoint = Endpoint(expired, null)
        expectHttp(401, "identity_token_expired") { renewal(provider).call(endpoint, id = null, token = "old") }
        assertEquals(0, provider.asked.size)
        assertEquals(listOf<String?>("old"), endpoint.tokens)
    }

    // -- IT-11 logout -------------------------------------------------------------------------------------------------------

    @Test
    fun `IT-11a a logout clears the tokens`() = runTest {
        val subject = renewal(null)
        subject.call(Endpoint(), token = "from-app")
        subject.clear()
        val after = Endpoint()
        subject.call(after, token = null)
        assertEquals("no token survives the logout", listOf<String?>(null), after.tokens)
        assertNull(subject.token(user))
    }

    @Test
    fun `IT-11b a renewal that ends after the logout is dropped`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val renewed = Renewed()
        val provider = Provider { gate.await(); "fresh" }
        val subject = renewal(provider, renewed)
        val endpoint = Endpoint(expired, null)

        val pending = async { runCatching { subject.call(endpoint) } }
        advanceUntilIdle()
        assertEquals(1, provider.asked.size)
        subject.clear()                       // the logout, while the provider is still working
        gate.complete(Unit)

        val result = pending.await().exceptionOrNull() as? EspressoHttpException
        assertEquals("the call is not repeated with a token minted for a user who logged out", 401, result?.status)
        assertEquals("identity_token_expired", result?.code)
        assertEquals("no repeat", listOf<String?>("old"), endpoint.tokens)
        assertTrue("nothing is kept", renewed.items.isEmpty())
        val next = Endpoint()
        subject.call(next, token = null)
        assertEquals("and nothing comes back", listOf<String?>(null), next.tokens)
    }

    // -- IT-12, IT-13 the secure store copy ---------------------------------------------------------------------------------

    /** An in-memory store that records every key it was asked to write. */
    private class RecordingStore : SecureStore {
        val written = mutableListOf<String>()
        private val map = HashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) { written += key; map[key] = value }
        override fun putCommit(key: String, value: String): Boolean { put(key, value); return true }
        override fun remove(key: String) { map.remove(key) }
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun wipe() { map.clear() }
    }

    @Test
    fun `IT-12a a renewed token is kept in the secure store for the identified user and nowhere else`() = runTest {
        val store = RecordingStore().also { it.put(DeviceIdentityManager.KEY_EXTERNAL_ID, user); it.written.clear() }
        val subject = IdentityTokenRenewal.create({ "fresh" }, store)

        subject.call(Endpoint(expired, null), token = "old")

        assertEquals("fresh", store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
        assertEquals("only the token key is written", listOf(DeviceIdentityManager.KEY_IDENTITY_TOKEN), store.written)
    }

    @Test
    fun `IT-12b a renewal for another user or after a logout writes nothing`() = runTest {
        val store = RecordingStore().also { it.put(DeviceIdentityManager.KEY_EXTERNAL_ID, "someone-else"); it.written.clear() }
        val subject = IdentityTokenRenewal.create({ "fresh" }, store)
        subject.call(Endpoint(expired, null), token = "old")
        assertNull(store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))

        store.remove(DeviceIdentityManager.KEY_EXTERNAL_ID)        // a logout cleared the user
        subject.call(Endpoint(expired, null), id = "user-2002", token = "old")
        assertNull(store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
        assertTrue(store.written.isEmpty())
    }

    @Test
    fun `IT-13a a restart reads the token back for the identified user only`() = runTest {
        val store = RecordingStore()
        store.put(DeviceIdentityManager.KEY_EXTERNAL_ID, user)
        store.put(DeviceIdentityManager.KEY_IDENTITY_TOKEN, "from-last-run")

        val mine = Endpoint()
        IdentityTokenRenewal.create(null, store).call(mine, token = null)
        assertEquals(listOf<String?>("from-last-run"), mine.tokens)

        val other = Endpoint()
        IdentityTokenRenewal.create(null, store).call(other, id = "user-2002", token = null)
        assertEquals(listOf<String?>(null), other.tokens)
    }

    // -- IT-14 the backend envelopes and bodies through the real transport -------------------------------------------------

    @Test
    fun `IT-14a the expired envelope is renewed once and the repeat is the identify body of the fixture`() = runTest {
        val fixtureText = ContractFixtures.request("identify_with_token")
        val fresh = JSONObject(fixtureText).getString("identity_token")
        val provider = Provider { fresh }
        server.enqueue(ContractFixtures.response("error_401_identity_token_expired").toMockResponse())
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())
        server.takeRequest()                        // the request setUp used to read the expired envelope
        val before = server.requestCount

        renewal(provider).run(user, "old-token") { sent ->
            val body = JSONObject(fixtureText).put("identity_token", sent).toString()
            transport.post(EspressoApi.IDENTIFY, body, op = "identify", throwOnError = true)
        }

        assertEquals(listOf(user), provider.asked)
        assertEquals("one request and one repeat", before + 2, server.requestCount)
        assertEquals("old-token", JSONObject(server.takeRequest().body.readUtf8()).getString("identity_token"))
        assertSameJson(fixtureText, server.takeRequest().body.readUtf8(), message = "the repeated identify body")
    }

    @Test
    fun `IT-14b the other two identity envelopes reach the app with one request and no provider call`() = runTest {
        for (name in listOf("error_400_identity_hash_unsupported", "error_503_identity_verification_unavailable")) {
            val fixture = ContractFixtures.response(name)
            val provider = Provider { "fresh" }
            server.enqueue(fixture.toMockResponse())
            val before = server.requestCount

            expectHttp(fixture.status, fixture.code) {
                renewal(provider).run(user, "old") { transport.post(EspressoApi.IDENTIFY, "{}", op = "identify", throwOnError = true) }
            }

            assertEquals("$name: one request", before + 1, server.requestCount)
            assertEquals("$name: provider not asked", 0, provider.asked.size)
        }
    }
}
