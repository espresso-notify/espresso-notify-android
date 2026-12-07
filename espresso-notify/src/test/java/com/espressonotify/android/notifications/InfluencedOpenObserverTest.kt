@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.notifications

import com.espressonotify.android.core.PermissionStatus
import com.espressonotify.android.events.EventTracker
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.Transport
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

/**
 * Unit tests for influenced_open (app_opened) emission from [EspressoForegroundObserver]
 * — AND-17 / #831.
 *
 * ### Spec
 * On every ON_START (foreground), [EspressoForegroundObserver] MUST fire one
 * `app_opened` track event via [EventTracker.trackAppOpened]:
 *   POST /v1/notifications/track
 *   { "notification_id": 0, "event": "app_opened", "push_token": "<token>" }
 *
 * An [AtomicBoolean] `sentThisSession` flag debounces: exactly ONE `app_opened` per
 * foreground session. [onStop] resets the flag so the NEXT foreground fires again.
 *
 * ### Acceptance criteria
 *  TC-IO-1  onStart fires exactly 1 app_opened track event to /v1/notifications/track.
 *  TC-IO-2  app_opened payload: event="app_opened", notification_id=0, push_token present.
 *  TC-IO-3  Second onStart in same foreground session (no intervening onStop) → 0 extra calls (debounce).
 *  TC-IO-4  onStop + onStart (new foreground session) → fires app_opened again (debounce reset).
 *  TC-IO-5  app_opened is SILENT — exception in tracker does not propagate from onStart.
 *  TC-IO-6  app_opened fires regardless of permission status (even DENIED).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InfluencedOpenObserverTest {

    // -------------------------------------------------------------------------
    // In-memory SecureStore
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
    // FakeTransport — records all calls
    // -------------------------------------------------------------------------

    private class FakeTransport(
        private val throwOn: Set<String> = emptySet(),
    ) : Transport {
        data class Call(val method: String, val path: String, val body: String)
        val calls = mutableListOf<Call>()

        override suspend fun post(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int {
            calls.add(Call("POST", path, bodyJson))
            if (op in throwOn) throw IllegalStateException("[espresso-notify] $op failed: HTTP 500")
            return if (throwOnError) 200 else 204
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
            return 200 to """{"success":true,"id":1,"user_id":0}"""
        }
    }

    private lateinit var store: FakeStore
    private lateinit var transport: FakeTransport

    @Before
    fun setUp() {
        store = FakeStore()
        transport = FakeTransport()
        // Pre-seed push token so EventTracker can build the payload
        store.put("push_token", "fcm-token-io-test")
    }

    // -------------------------------------------------------------------------
    // Factory helpers
    // -------------------------------------------------------------------------

    private fun makeTracker(
        t: FakeTransport = transport,
        scope: TestScope,
        onError: ((Throwable) -> Unit)? = null,
    ): EventTracker = EventTracker(
        transport = t,
        store = store,
        scope = scope,
        onError = onError,
    )

    private fun TestScope.makeObserver(
        status: PermissionStatus = PermissionStatus.GRANTED,
        tracker: EventTracker? = null,
        onError: ((Throwable) -> Unit)? = null,
    ): EspressoForegroundObserver = EspressoForegroundObserver(
        permissionStatusProvider = { status },
        store = store,
        recorder = LifecycleRecorder(transport = transport, store = store, onError = onError),
        eventTracker = tracker ?: makeTracker(scope = this, onError = onError),
        onError = onError,
        coroutineScope = this,
    )

    // =========================================================================
    // TC-IO-1  onStart fires exactly 1 app_opened event to TRACK endpoint
    // =========================================================================

    @Test
    fun `TC-IO-1 onStart fires exactly 1 app_opened track event`() = runTest {
        val observer = makeObserver()
        observer.onStart()
        advanceUntilIdle()

        val trackCalls = transport.calls.filter { it.path == EspressoApi.TRACK }
        assertEquals("Exactly 1 track call on first onStart", 1, trackCalls.size)
    }

    // =========================================================================
    // TC-IO-2  app_opened payload: event, notification_id=0, push_token
    // =========================================================================

    @Test
    fun `TC-IO-2 app_opened payload has correct event notification_id and push_token`() = runTest {
        val observer = makeObserver()
        observer.onStart()
        advanceUntilIdle()

        val call = transport.calls.firstOrNull { it.path == EspressoApi.TRACK }
        assertTrue("Track call to TRACK endpoint must exist", call != null)

        val body = JSONObject(call!!.body)
        assertEquals("event must be app_opened", "app_opened", body.getString("event"))
        assertEquals("notification_id must be 0 (sentinel)", 0L, body.getLong("notification_id"))
        assertEquals("push_token must be the stored token", "fcm-token-io-test", body.getString("push_token"))
    }

    // =========================================================================
    // TC-IO-3  Second onStart in same session → no extra app_opened (debounce)
    // =========================================================================

    @Test
    fun `TC-IO-3 second onStart in same session does not fire another app_opened`() = runTest {
        val observer = makeObserver()
        observer.onStart()
        advanceUntilIdle()
        observer.onStart() // same session, no onStop in between
        advanceUntilIdle()

        val trackCalls = transport.calls.filter { it.path == EspressoApi.TRACK }
        assertEquals("Only 1 app_opened even on second onStart (debounce)", 1, trackCalls.size)
    }

    // =========================================================================
    // TC-IO-4  onStop + onStart → new session, fires again
    // =========================================================================

    @Test
    fun `TC-IO-4 onStop then onStart fires app_opened again for new session`() = runTest {
        val observer = makeObserver()

        observer.onStart()
        advanceUntilIdle()
        observer.onStop() // background — resets session flag
        observer.onStart() // new foreground session
        advanceUntilIdle()

        val trackCalls = transport.calls.filter { it.path == EspressoApi.TRACK }
        assertEquals("2 app_opened events: one per foreground session", 2, trackCalls.size)
    }

    // =========================================================================
    // TC-IO-5  SILENT — exception in tracker does not propagate from onStart
    // =========================================================================

    @Test
    fun `TC-IO-5 app_opened is SILENT — exception does not propagate from onStart`() = runTest {
        val throwingTransport = FakeTransport(throwOn = setOf("track"))
        val tracker = makeTracker(t = throwingTransport, scope = this)
        val observer = makeObserver(tracker = tracker)

        val result = runCatching { observer.onStart() }
        advanceUntilIdle()

        assertTrue("onStart must not propagate exceptions from tracker (D18)", result.isSuccess)
    }

    // =========================================================================
    // TC-IO-6  fires regardless of permission status (even DENIED)
    // =========================================================================

    @Test
    fun `TC-IO-6 app_opened fires regardless of permission status including DENIED`() = runTest {
        // No prior perm_status in store → first launch with DENIED permission
        store.remove("perm_status")
        val observer = makeObserver(status = PermissionStatus.DENIED)
        observer.onStart()
        advanceUntilIdle()

        val trackCalls = transport.calls.filter { it.path == EspressoApi.TRACK }
        assertEquals("app_opened must fire even when permission is DENIED", 1, trackCalls.size)

        val body = JSONObject(trackCalls.first().body)
        assertEquals("event must be app_opened", "app_opened", body.getString("event"))
    }
}
