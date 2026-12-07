package com.espressonotify.android.messaging

import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.Transport
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

/**
 * Unit tests for [FcmProvider], [EspressoMessagingService] callback logic,
 * and token-rotation D17 semantics (AND-8 / #822).
 *
 * Tests use:
 *  - [InMemoryTokenStore] — simple in-memory SecureStore fake.
 *  - [FakeTransport] — records calls to register/unregister/lifecycle so we can assert
 *    the correct ordering and payloads without a real OkHttp/MockWebServer stack.
 *  - [TokenRotationHandler] — extracted pure logic for onNewToken D17 sequence so it
 *    can be unit-tested independently of FirebaseMessagingService lifecycle.
 *
 * Acceptance criteria (AND-8 / #822):
 *  TC-1  getToken returns null and invokes onError when FCM throws.
 *  TC-2  onNewToken with a brand-new token (no prior): persists token, calls register, calls lifecycle.
 *  TC-3  onNewToken with a changed token: calls unregister(old) BEFORE register(new) (D17).
 *  TC-4  onNewToken with same token as stored: NO unregister, NO register, NO lifecycle (dedup).
 *  TC-5  onNewToken: exceptions inside callback are caught; onError called; never re-thrown (D18).
 *  TC-6  Lifecycle payload uses snake_case push_token + kind="subscription" + from/to.
 *  TC-7  Unregister-of-old-token uses camelCase pushToken per contract.
 *  TC-8  notificationId extracted from "notificationId" key in message data.
 *  TC-9  notificationId extracted from "notification_id" fallback key.
 *  TC-10 onMessageReceived does not throw even when callback body throws (D18).
 *  TC-11 deleteToken() can be called safely (no throw expected).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EspressoMessagingServiceTest {

    // -------------------------------------------------------------------------
    // In-memory SecureStore
    // -------------------------------------------------------------------------

    private class InMemoryTokenStore : SecureStore {
        val map = ConcurrentHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun putCommit(key: String, value: String): Boolean { map[key] = value; return true }
        override fun remove(key: String) { map.remove(key) }
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun wipe() { map.clear() }
    }

    // -------------------------------------------------------------------------
    // FakeTransport — records calls for assertion
    // -------------------------------------------------------------------------

    /**
     * Records every call to post()/put()/postForBody() so tests can inspect the
     * sequence and payloads of SDK→backend calls during token rotation.
     */
    private class FakeTransport(
        private val throwOn: Set<String> = emptySet(), // op names that should throw
    ) : Transport {
        data class Call(val method: String, val path: String, val body: String)
        val calls = mutableListOf<Call>()

        override suspend fun post(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int {
            calls.add(Call("POST", path, bodyJson))
            if (op in throwOn) throw IllegalStateException("[espresso-notify] $op failed: HTTP 500")
            return 200
        }

        override suspend fun put(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int {
            calls.add(Call("PUT", path, bodyJson))
            return 200
        }

        override suspend fun get(path: String, op: String): Pair<Int, String?> {
            calls.add(Call("GET", path, ""))
            return 200 to null
        }

        override suspend fun delete(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int {
            calls.add(Call("DELETE", path, bodyJson))
            return 204
        }

        override suspend fun postForBody(path: String, bodyJson: String, op: String, throwOnError: Boolean): Pair<Int, String?> {
            calls.add(Call("POST", path, bodyJson))
            if (op in throwOn) throw IllegalStateException("[espresso-notify] $op failed: HTTP 500")
            return 200 to """{"success":true,"id":1,"user_id":0}"""
        }
    }

    // -------------------------------------------------------------------------
    // Setup
    // -------------------------------------------------------------------------

    private lateinit var store: InMemoryTokenStore
    private lateinit var fakeTransport: FakeTransport
    private val KEY_PUSH_TOKEN = "push_token"

    @Before
    fun setUp() {
        store = InMemoryTokenStore()
        fakeTransport = FakeTransport()
    }

    // =========================================================================
    // TC-1 — FcmProvider.getToken returns null + calls onError on exception
    // =========================================================================

    @Test
    fun `TC-1 FcmProvider getToken returns null and notifies onError when Firebase throws`() {
        // FcmProvider relies on FirebaseMessaging which isn't available in Robolectric.
        // We test the error-handling wrapper via the FcmTokenGetter interface.
        var errorReported: Throwable? = null
        val onError: (Throwable) -> Unit = { errorReported = it }
        val expected = RuntimeException("Firebase not initialized")

        val getter = FakeFcmTokenGetter(throwWith = expected)
        val provider = FcmProvider(tokenGetter = getter, onError = onError)

        runTest {
            val token = provider.getToken()
            assertNull("getToken must return null when Firebase throws", token)
            assertNotNull("onError must have been invoked", errorReported)
            assertEquals("onError must receive the original exception", expected, errorReported)
        }
    }

    // =========================================================================
    // TC-2 — onNewToken brand-new (no prior): persist, register, lifecycle
    // =========================================================================

    @Test
    fun `TC-2 onNewToken with no prior token persists token calls register and lifecycle`() {
        store.remove(KEY_PUSH_TOKEN) // ensure no prior token

        val handler = TokenRotationHandler(transport = fakeTransport, store = store)

        runTest {
            handler.onNewToken("new-token-abc")
        }

        // Token must be persisted
        assertEquals("Token must be persisted in store", "new-token-abc", store.get(KEY_PUSH_TOKEN))

        // No unregister call (no prior token)
        val unregisterCalls = fakeTransport.calls.filter { it.path == EspressoApi.UNREGISTER }
        assertTrue("unregister must NOT be called when no prior token", unregisterCalls.isEmpty())

        // Register must be called
        val registerCalls = fakeTransport.calls.filter { it.path == EspressoApi.REGISTER }
        assertFalse("register must be called", registerCalls.isEmpty())

        // Lifecycle must be called
        val lifecycleCalls = fakeTransport.calls.filter { it.path == EspressoApi.LIFECYCLE }
        assertFalse("lifecycle must be called after register", lifecycleCalls.isEmpty())

        // CONTRACT: from must be "" (empty string) on first registration, not "null" or absent.
        // Regression guard for TokenRotationHandler.kt:194 (from ?: "").
        val lcBody = org.json.JSONObject(lifecycleCalls.first().body)
        assertEquals(
            "from must be empty string on first registration (CONTRACT: from:\"\")",
            "",
            lcBody.optString("from"),
        )
    }

    // =========================================================================
    // TC-3 — onNewToken changed: unregister(old) BEFORE register(new) (D17)
    // =========================================================================

    @Test
    fun `TC-3 onNewToken with changed token calls unregister old BEFORE register new (D17)`() {
        store.put(KEY_PUSH_TOKEN, "old-token-xyz")

        val handler = TokenRotationHandler(transport = fakeTransport, store = store)

        runTest {
            handler.onNewToken("new-token-abc")
        }

        // Must have exactly: unregister(old), register(new), lifecycle
        val paths = fakeTransport.calls.map { it.path }
        val unregIdx = paths.indexOf(EspressoApi.UNREGISTER)
        val regIdx   = paths.indexOf(EspressoApi.REGISTER)
        val lcIdx    = paths.indexOf(EspressoApi.LIFECYCLE)

        assertTrue("unregister must be called", unregIdx >= 0)
        assertTrue("register must be called", regIdx >= 0)
        assertTrue("lifecycle must be called", lcIdx >= 0)
        assertTrue("unregister(old) must happen BEFORE register(new) — D17", unregIdx < regIdx)
        assertTrue("register must happen BEFORE lifecycle", regIdx < lcIdx)
    }

    // =========================================================================
    // TC-3b — register payload during rotation: provider="fcm", platform="android"
    // =========================================================================

    @Test
    fun `TC-3b register payload during token rotation contains provider fcm and platform android (D2 CONTRACT)`() {
        store.put(KEY_PUSH_TOKEN, "old-token-payload-check")

        val handler = TokenRotationHandler(transport = fakeTransport, store = store)

        runTest {
            handler.onNewToken("new-token-payload-check")
        }

        val registerCall = fakeTransport.calls.firstOrNull { it.path == EspressoApi.REGISTER }
        assertNotNull("register call must exist during token rotation", registerCall)

        val body = org.json.JSONObject(registerCall!!.body)

        // D2: provider must be "fcm" — backend defaults to "expo" if absent, skipping native dispatch
        assertEquals(
            "provider must be 'fcm' (D2 — Android always FCM; omitting causes backend to default to 'expo')",
            "fcm",
            body.getString("provider"),
        )
        // CONTRACT: platform must be "android" (oneof=ios|android validated server-side)
        assertEquals(
            "platform must be 'android' (CONTRACT: oneof=ios android validated server-side)",
            "android",
            body.getString("platform"),
        )
        // camelCase pushToken per contract
        assertTrue("register payload must use camelCase 'pushToken'", body.has("pushToken"))
        assertEquals(
            "pushToken in register must be the NEW token",
            "new-token-payload-check",
            body.getString("pushToken"),
        )
    }

    // =========================================================================
    // TC-4 — onNewToken same token: dedup — no calls at all
    // =========================================================================

    @Test
    fun `TC-4 onNewToken same token as stored is a no-op dedup`() {
        store.put(KEY_PUSH_TOKEN, "same-token-111")

        val handler = TokenRotationHandler(transport = fakeTransport, store = store)

        runTest {
            handler.onNewToken("same-token-111")
        }

        assertTrue(
            "No API calls should be made when token has not changed",
            fakeTransport.calls.isEmpty(),
        )
    }

    // =========================================================================
    // TC-5 — D18: exceptions inside onNewToken are caught; onError; never re-thrown
    // =========================================================================

    @Test
    fun `TC-5 onNewToken exceptions are caught and reported via onError never re-thrown (D18)`() {
        store.put(KEY_PUSH_TOKEN, "old-token")
        var errorReported: Throwable? = null

        // Transport that throws on register to simulate a network failure
        val throwingTransport = FakeTransport(throwOn = setOf("register"))
        val handler = TokenRotationHandler(
            transport = throwingTransport,
            store = store,
            onError = { errorReported = it },
        )

        runTest {
            // Must NOT throw — D18 contract
            handler.onNewToken("new-token-after-error")
        }

        assertNotNull("onError must be called when register throws", errorReported)
        assertTrue(
            "Error message must contain [espresso-notify]",
            errorReported!!.message?.contains("[espresso-notify]") == true,
        )
    }

    // =========================================================================
    // TC-6 — Lifecycle payload: snake_case push_token + kind="subscription"
    // =========================================================================

    @Test
    fun `TC-6 lifecycle payload uses snake_case push_token and kind subscription with from and to`() {
        store.put(KEY_PUSH_TOKEN, "old-token-for-lc")

        val handler = TokenRotationHandler(transport = fakeTransport, store = store)

        runTest {
            handler.onNewToken("new-token-for-lc")
        }

        val lcCall = fakeTransport.calls.firstOrNull { it.path == EspressoApi.LIFECYCLE }
        assertNotNull("lifecycle call must exist", lcCall)

        val body = org.json.JSONObject(lcCall!!.body)

        // snake_case push_token (not camelCase pushToken) — per contract SH-4 §6
        assertTrue(
            "Lifecycle payload must use snake_case 'push_token'",
            body.has("push_token"),
        )
        assertFalse(
            "Lifecycle payload must NOT use camelCase 'pushToken'",
            body.has("pushToken"),
        )
        assertEquals(
            "push_token in lifecycle must be the NEW token",
            "new-token-for-lc",
            body.getString("push_token"),
        )
        assertEquals("kind must be 'subscription'", "subscription", body.getString("kind"))
        assertEquals("from must be the OLD token", "old-token-for-lc", body.optString("from"))
        assertEquals("to must be the NEW token", "new-token-for-lc", body.optString("to"))
    }

    // =========================================================================
    // TC-7 — Unregister of old token uses camelCase pushToken per contract
    // =========================================================================

    @Test
    fun `TC-7 unregister-old-token request uses camelCase pushToken`() {
        store.put(KEY_PUSH_TOKEN, "old-camel-token")

        val handler = TokenRotationHandler(transport = fakeTransport, store = store)

        runTest {
            handler.onNewToken("new-token-camel")
        }

        val unregCall = fakeTransport.calls.firstOrNull { it.path == EspressoApi.UNREGISTER }
        assertNotNull("unregister call must exist", unregCall)

        val body = org.json.JSONObject(unregCall!!.body)
        assertTrue(
            "Unregister payload must use camelCase 'pushToken' (contract :834)",
            body.has("pushToken"),
        )
        assertFalse(
            "Unregister payload must NOT use snake_case 'push_token'",
            body.has("push_token"),
        )
        assertEquals(
            "Unregister pushToken must be the OLD token",
            "old-camel-token",
            body.getString("pushToken"),
        )
    }

    // =========================================================================
    // TC-8 — notificationId extracted from "notificationId" key
    // =========================================================================

    @Test
    fun `TC-8 notificationId is extracted from notificationId key in message data`() {
        val resolver = NotificationIdResolver
        val data = mapOf("notificationId" to "42", "title" to "Hello")
        val nid = resolver.resolve(data)
        assertEquals("notificationId from 'notificationId' key", 42L, nid)
    }

    // =========================================================================
    // TC-9 — notificationId falls back to notification_id key
    // =========================================================================

    @Test
    fun `TC-9 notificationId falls back to notification_id when notificationId is absent`() {
        val resolver = NotificationIdResolver
        val data = mapOf("notification_id" to "99", "title" to "Hello")
        val nid = resolver.resolve(data)
        assertEquals("notificationId from 'notification_id' fallback", 99L, nid)
    }

    @Test
    fun `TC-9b notificationId wins over notification_id when both keys are present`() {
        val resolver = NotificationIdResolver
        val data = mapOf("notificationId" to "10", "notification_id" to "20")
        val nid = resolver.resolve(data)
        // "notificationId" wins per spec (checked first): data["notificationId"] ?: data["notification_id"]
        assertEquals("notificationId key wins when both present", 10L, nid)
    }

    @Test
    fun `TC-9c returns null when neither notificationId nor notification_id is present`() {
        val resolver = NotificationIdResolver
        val data = mapOf("title" to "Hello", "body" to "World")
        val nid = resolver.resolve(data)
        assertNull("Returns null when no notification ID key present", nid)
    }

    @Test
    fun `TC-9d returns null when notificationId is non-numeric`() {
        val resolver = NotificationIdResolver
        val data = mapOf("notificationId" to "not-a-number")
        val nid = resolver.resolve(data)
        assertNull("Returns null when notificationId is not parseable as Long", nid)
    }

    // =========================================================================
    // TC-10 — onMessageReceived: D18 — never re-throws even if callback throws
    // =========================================================================

    @Test
    fun `TC-10 onMessageReceived exception in body is caught by safeBlock (D18)`() {
        var errorCaught: Throwable? = null
        val bomb = RuntimeException("bang")

        // Uses the real safeBlock() extracted from EspressoMessagingService (not a mirror copy).
        // This exercises the actual catch semantics that protect onNewToken / onMessageReceived.
        val safeResult = runCatching {
            safeBlock(onError = { errorCaught = it }) {
                throw bomb
            }
        }

        assertTrue("safeBlock must not propagate the exception", safeResult.isSuccess)
        assertEquals("onError must receive the original exception", bomb, errorCaught)
    }

    // =========================================================================
    // TC-11 — deleteToken does not throw
    // =========================================================================

    @Test
    fun `TC-11 FcmProvider deleteToken does not throw when Firebase is not initialized`() {
        val getter = FakeFcmTokenGetter(throwWith = RuntimeException("not initialized"))
        val deleter = FakeFcmTokenDeleter(throwWith = RuntimeException("delete failed"))
        val provider = FcmProvider(tokenGetter = getter, tokenDeleter = deleter, onError = {})

        runTest {
            // Must complete without exception
            provider.deleteToken()
        }
        // Test passes if no exception escapes — D18 / #887 contract
    }
}

// =============================================================================
// Fakes for Firebase isolation
// =============================================================================
//
// NOTE: FcmTokenGetter and FcmTokenDeleter are NOT re-declared here.
// They are `internal` interfaces defined in FcmProvider.kt (same package) and
// imported directly. Duplicating them here would create a fragile shadow: if the
// production interface gains a new method, the test copy silently diverges and
// FakeFcmTokenGetter would implement a stale interface with no compile error.

internal class FakeFcmTokenGetter(private val throwWith: Throwable? = null, private val token: String = "test-token") : FcmTokenGetter {
    override suspend fun getToken(): String = throwWith?.let { throw it } ?: token
}

internal class FakeFcmTokenDeleter(private val throwWith: Throwable? = null) : FcmTokenDeleter {
    override suspend fun deleteToken() { throwWith?.let { throw it } }
}
// TC-10 uses the package-level safeBlock() from EspressoMessagingService.kt directly.
// No local mirror function needed.

// feature: registration.token-provider

// feature: integration.mode
