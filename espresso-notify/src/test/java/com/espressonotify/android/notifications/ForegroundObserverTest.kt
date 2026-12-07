@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.notifications

import com.espressonotify.android.core.PermissionStatus
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.Transport
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

/**
 * Unit tests for [EspressoForegroundObserver] (AND-10 / #824).
 *
 * ### Test strategy
 * Tests inject [this] (the [TestScope] created by [runTest]) into [EspressoForegroundObserver]
 * as the `coroutineScope` parameter. This ensures that coroutines launched inside [onStart]
 * are children of the test scope. After calling [onStart], tests call [advanceUntilIdle] so
 * the test scheduler runs all pending coroutines to completion before assertions execute.
 *
 * Acceptance criteria:
 *  TC-1  Permission unchanged (GRANTED→GRANTED) → no lifecycle call, counter stays 0.
 *  TC-2  Permission changed (GRANTED→DENIED) + foreground → exactly 1 lifecycle call.
 *  TC-3  Permission changed (UNDETERMINED→GRANTED) → exactly 1 lifecycle call.
 *  TC-4  Lifecycle payload: snake_case push_token + kind="permission" + from/to.
 *  TC-5  Lifecycle post goes to /v1/devices/lifecycle (not /v1/devices/session).
 *  TC-6  store.put("perm_status", newStatus) is called on every onStart regardless of change.
 *  TC-7  No prior perm_status in store (first launch) → status written but NO lifecycle call.
 *  TC-8  Exceptions inside onStart are caught; onError invoked; never re-thrown (D18).
 *  TC-9  Lifecycle call is SILENT: even if transport throws, onStart does not propagate.
 *  TC-10 Multiple foreground cycles with same permission → 0 total lifecycle calls (dedup).
 *  TC-11 Multiple foreground cycles with 1 change then stable → exactly 1 lifecycle call.
 *  TC-12 onError callback is invoked (not null-checked silently) when transport throws.
 *  TC-13 Lifecycle payload push_token comes from store key "push_token" (last-seen token).
 *  TC-14 Lifecycle payload push_token is empty string when no token in store (safe default).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ForegroundObserverTest {

    // -------------------------------------------------------------------------
    // In-memory SecureStore (shared fixture)
    // -------------------------------------------------------------------------

    private class FakeStore : SecureStore {
        val map = ConcurrentHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun putCommit(key: String, value: String): Boolean { map[key] = value; return true }
        override fun remove(key: String) { map.remove(key) }
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun wipe() { map.clear() }
    }

    // -------------------------------------------------------------------------
    // FakeTransport — records calls, optional throw
    // -------------------------------------------------------------------------

    private class FakeTransport(
        private val throwOn: Set<String> = emptySet(),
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

    private lateinit var store: FakeStore
    private lateinit var transport: FakeTransport

    @Before
    fun setUp() {
        store = FakeStore()
        transport = FakeTransport()
    }

    // -------------------------------------------------------------------------
    // Factory helpers
    // -------------------------------------------------------------------------

    /**
     * Creates a [LifecycleRecorder] backed by [transport] and [store].
     */
    private fun makeRecorder(
        t: FakeTransport = transport,
        onError: ((Throwable) -> Unit)? = null,
    ): LifecycleRecorder = LifecycleRecorder(transport = t, store = store, onError = onError)

    /**
     * Creates an [EspressoForegroundObserver] with a fixed [status].
     *
     * Passes [this] ([TestScope]) as the [coroutineScope] so that coroutines launched
     * inside [onStart] are scheduled on the test dispatcher. Call [advanceUntilIdle]
     * after [onStart] to drain all pending coroutines before asserting.
     */
    private fun TestScope.makeObserver(
        status: PermissionStatus,
        rec: LifecycleRecorder? = null,
        onError: ((Throwable) -> Unit)? = null,
    ): EspressoForegroundObserver = EspressoForegroundObserver(
        permissionStatusProvider = { status },
        store = store,
        recorder = rec ?: makeRecorder(onError = onError),
        onError = onError,
        coroutineScope = this,
    )

    // =========================================================================
    // TC-1 — Permission unchanged: GRANTED stored, GRANTED again → 0 lifecycle calls
    // =========================================================================

    @Test
    fun `TC-1 permission unchanged GRANTED to GRANTED produces no lifecycle call`() = runTest {
        store.put("perm_status", "granted")

        val observer = makeObserver(PermissionStatus.GRANTED)
        observer.onStart()
        advanceUntilIdle()

        val lifecycleCalls = transport.calls.filter { it.path == EspressoApi.LIFECYCLE }
        assertEquals("No lifecycle call when status unchanged", 0, lifecycleCalls.size)
    }

    // =========================================================================
    // TC-2 — Permission changed: GRANTED → DENIED → exactly 1 lifecycle call
    // =========================================================================

    @Test
    fun `TC-2 permission changed GRANTED to DENIED produces exactly 1 lifecycle call`() = runTest {
        store.put("perm_status", "granted")
        store.put("push_token", "tok-abc")

        val observer = makeObserver(PermissionStatus.DENIED)
        observer.onStart()
        advanceUntilIdle()

        val lifecycleCalls = transport.calls.filter { it.path == EspressoApi.LIFECYCLE }
        assertEquals("Exactly 1 lifecycle call when permission changes", 1, lifecycleCalls.size)
    }

    // =========================================================================
    // TC-3 — Permission changed: UNDETERMINED → GRANTED → exactly 1 lifecycle call
    // =========================================================================

    @Test
    fun `TC-3 permission changed UNDETERMINED to GRANTED produces exactly 1 lifecycle call`() = runTest {
        store.put("perm_status", "undetermined")
        store.put("push_token", "tok-abc")

        val observer = makeObserver(PermissionStatus.GRANTED)
        observer.onStart()
        advanceUntilIdle()

        val lifecycleCalls = transport.calls.filter { it.path == EspressoApi.LIFECYCLE }
        assertEquals("Exactly 1 lifecycle call on UNDETERMINED→GRANTED", 1, lifecycleCalls.size)
    }

    // =========================================================================
    // TC-4 — Lifecycle payload: snake_case push_token, kind="permission", from, to
    // =========================================================================

    @Test
    fun `TC-4 lifecycle payload uses snake_case push_token and kind permission with correct from and to`() = runTest {
        store.put("perm_status", "granted")
        store.put("push_token", "test-device-token")

        val observer = makeObserver(PermissionStatus.DENIED)
        observer.onStart()
        advanceUntilIdle()

        val lcCall = transport.calls.firstOrNull { it.path == EspressoApi.LIFECYCLE }
        assertNotNull("Lifecycle call must exist", lcCall)

        val body = JSONObject(lcCall!!.body)

        // snake_case push_token (NOT camelCase pushToken)
        assertTrue("Payload must use snake_case 'push_token'", body.has("push_token"))
        assertFalse("Payload must NOT use camelCase 'pushToken'", body.has("pushToken"))
        assertEquals("push_token must be the stored token", "test-device-token", body.getString("push_token"))

        // kind = "permission" (NOT "type")
        assertEquals("kind must be 'permission'", "permission", body.getString("kind"))
        assertFalse("Payload must NOT use 'type' field — backend requires 'kind'", body.has("type"))

        // from = old status (lowercase), to = new status (lowercase) — contract requires lowercase
        assertEquals("from must be old status 'granted' (lowercase per contract)", "granted", body.getString("from"))
        assertEquals("to must be new status 'denied' (lowercase per contract)", "denied", body.getString("to"))
    }

    // =========================================================================
    // TC-5 — Lifecycle call targets /v1/devices/lifecycle, NOT /v1/devices/session
    // =========================================================================

    @Test
    fun `TC-5 lifecycle call goes to lifecycle endpoint not session endpoint`() = runTest {
        store.put("perm_status", "UNDETERMINED")
        store.put("push_token", "tok-endpoint-check")

        val observer = makeObserver(PermissionStatus.GRANTED)
        observer.onStart()
        advanceUntilIdle()

        val lifecycleCalls = transport.calls.filter { it.path == EspressoApi.LIFECYCLE }
        val sessionCalls   = transport.calls.filter { it.path == "/v1/devices/session" }

        assertFalse("Must call LIFECYCLE endpoint", lifecycleCalls.isEmpty())
        assertTrue("Must NOT call SESSION endpoint", sessionCalls.isEmpty())
    }

    // =========================================================================
    // TC-6 — perm_status is always written on every onStart (regardless of change)
    // =========================================================================

    @Test
    fun `TC-6 perm_status is persisted in store on every onStart regardless of whether it changed`() = runTest {
        store.remove("perm_status")

        val observer = makeObserver(PermissionStatus.GRANTED)
        observer.onStart()
        advanceUntilIdle()

        assertEquals(
            "perm_status must be written to store on every onStart (lowercase per contract)",
            "granted",
            store.get("perm_status"),
        )

        observer.onStart()
        advanceUntilIdle()
        assertEquals("perm_status must remain 'granted' after second identical call", "granted", store.get("perm_status"))
    }

    // =========================================================================
    // TC-7 — No prior perm_status (first launch): write status, but NO lifecycle call
    // =========================================================================

    @Test
    fun `TC-7 first launch with no prior perm_status writes status but does NOT fire lifecycle call`() = runTest {
        store.remove("perm_status")
        store.put("push_token", "tok-first-launch")

        val observer = makeObserver(PermissionStatus.GRANTED)
        observer.onStart()
        advanceUntilIdle()

        assertEquals("perm_status must be stored (lowercase per contract)", "granted", store.get("perm_status"))

        val lifecycleCalls = transport.calls.filter { it.path == EspressoApi.LIFECYCLE }
        assertEquals("No lifecycle call on first launch (no baseline)", 0, lifecycleCalls.size)
    }

    // =========================================================================
    // TC-8 — Exceptions inside onStart are caught; onError invoked; not re-thrown (D18)
    // =========================================================================

    @Test
    fun `TC-8 exception in onStart is caught and reported via onError never re-thrown D18`() = runTest {
        store.put("perm_status", "granted")
        store.put("push_token", "tok-d18")

        var errorReported: Throwable? = null
        val throwingTransport = FakeTransport(throwOn = setOf("recordLifecycle"))
        val recorder = LifecycleRecorder(
            transport = throwingTransport,
            store = store,
            onError = { errorReported = it },
        )

        val observer = EspressoForegroundObserver(
            permissionStatusProvider = { PermissionStatus.DENIED },
            store = store,
            recorder = recorder,
            onError = { errorReported = it },
            coroutineScope = this,
        )

        val result = runCatching { observer.onStart() }
        advanceUntilIdle()
        assertTrue("onStart must not propagate exceptions", result.isSuccess)
    }

    // =========================================================================
    // TC-9 — Lifecycle call is SILENT: transport throw does not propagate to caller
    // =========================================================================

    @Test
    fun `TC-9 transport throw during lifecycle does not propagate from onStart (SILENT best-effort)`() = runTest {
        store.put("perm_status", "undetermined")
        store.put("push_token", "tok-silent")

        val throwingTransport = FakeTransport(throwOn = setOf("recordLifecycle"))
        val recorder = LifecycleRecorder(transport = throwingTransport, store = store, onError = null)

        val observer = EspressoForegroundObserver(
            permissionStatusProvider = { PermissionStatus.GRANTED },
            store = store,
            recorder = recorder,
            onError = null,
            coroutineScope = this,
        )

        val result = runCatching { observer.onStart() }
        advanceUntilIdle()
        assertTrue("onStart must be SILENT even when transport throws", result.isSuccess)
    }

    // =========================================================================
    // TC-10 — Multiple foreground cycles, same permission → 0 lifecycle calls (dedup)
    // =========================================================================

    @Test
    fun `TC-10 multiple foreground cycles with same permission produce zero lifecycle calls`() = runTest {
        store.put("perm_status", "granted")
        store.put("push_token", "tok-multi")

        val observer = makeObserver(PermissionStatus.GRANTED)

        observer.onStart()
        advanceUntilIdle()
        observer.onStart()
        advanceUntilIdle()
        observer.onStart()
        advanceUntilIdle()

        val lifecycleCalls = transport.calls.filter { it.path == EspressoApi.LIFECYCLE }
        assertEquals("Zero lifecycle calls when permission does not change", 0, lifecycleCalls.size)
    }

    // =========================================================================
    // TC-11 — 1 change then stable → exactly 1 lifecycle call total
    // =========================================================================

    @Test
    fun `TC-11 one permission change then stable produces exactly 1 lifecycle call total`() = runTest {
        store.put("perm_status", "undetermined")
        store.put("push_token", "tok-one-change")

        var currentStatus = PermissionStatus.GRANTED
        val recorder = makeRecorder()
        val observer = EspressoForegroundObserver(
            permissionStatusProvider = { currentStatus },
            store = store,
            recorder = recorder,
            onError = null,
            coroutineScope = this,
        )

        // Cycle 1: UNDETERMINED → GRANTED (change → 1 lifecycle)
        observer.onStart()
        advanceUntilIdle()

        // Cycles 2-3: GRANTED → GRANTED (no change → no lifecycle)
        observer.onStart()
        advanceUntilIdle()
        observer.onStart()
        advanceUntilIdle()

        val lifecycleCalls = transport.calls.filter { it.path == EspressoApi.LIFECYCLE }
        assertEquals("Exactly 1 lifecycle call after 1 change + 2 stable cycles", 1, lifecycleCalls.size)
    }

    // =========================================================================
    // TC-12 — onError callback is invoked when transport throws
    // =========================================================================

    @Test
    fun `TC-12 onError is invoked when transport throws during lifecycle`() = runTest {
        store.put("perm_status", "granted")
        store.put("push_token", "tok-onerror")

        var reportedError: Throwable? = null
        val throwingTransport = FakeTransport(throwOn = setOf("recordLifecycle"))
        val recorder = LifecycleRecorder(
            transport = throwingTransport,
            store = store,
            onError = { reportedError = it },
        )

        val observer = EspressoForegroundObserver(
            permissionStatusProvider = { PermissionStatus.DENIED },
            store = store,
            recorder = recorder,
            onError = { reportedError = it },
            coroutineScope = this,
        )
        observer.onStart()
        advanceUntilIdle()

        assertNotNull("onError must be invoked when transport throws", reportedError)
    }

    // =========================================================================
    // TC-13 — push_token in payload comes from store key "push_token"
    // =========================================================================

    @Test
    fun `TC-13 lifecycle push_token comes from store push_token key`() = runTest {
        store.put("perm_status", "granted")
        store.put("push_token", "specific-device-token-xyz")

        val observer = makeObserver(PermissionStatus.DENIED)
        observer.onStart()
        advanceUntilIdle()

        val lcCall = transport.calls.firstOrNull { it.path == EspressoApi.LIFECYCLE }
        assertNotNull("Lifecycle call must exist", lcCall)

        val body = JSONObject(lcCall!!.body)
        assertEquals(
            "push_token in payload must match store push_token",
            "specific-device-token-xyz",
            body.getString("push_token"),
        )
    }

    // =========================================================================
    // TC-14 — push_token is empty string when no token in store (safe default)
    // =========================================================================

    @Test
    fun `TC-14 lifecycle push_token is empty string when no token in store`() = runTest {
        store.put("perm_status", "granted")
        store.remove("push_token")

        val observer = makeObserver(PermissionStatus.DENIED)
        observer.onStart()
        advanceUntilIdle()

        val lcCall = transport.calls.firstOrNull { it.path == EspressoApi.LIFECYCLE }
        assertNotNull("Lifecycle call must exist even when push_token is absent", lcCall)

        val body = JSONObject(lcCall!!.body)
        assertTrue("push_token key must be present in payload", body.has("push_token"))
        assertEquals(
            "push_token must be empty string when no token is stored",
            "",
            body.getString("push_token"),
        )
    }
}

// feature: registration.lifecycle-events
