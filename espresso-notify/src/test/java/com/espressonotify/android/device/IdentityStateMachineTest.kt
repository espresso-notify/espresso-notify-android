package com.espressonotify.android.device

import com.espressonotify.android.notifications.LifecycleRecorder
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.HttpTransport
import com.espressonotify.android.transport.Transport
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
 * Unit tests for [IdentityStateMachine] (AND-19 / #833) — identity state transitions
 * wired with [LifecycleRecorder] lifecycle events.
 *
 * State machine:
 *   (a) mount → register anon       (initial registration, no externalId)
 *   (b) null → id  = identify       → POST /v1/devices/identify + lifecycle "identity"
 *   (c) id → null  = unregister anon → POST /v1/devices/unregister + lifecycle "identity" (the device id is kept)
 *   (d) id1 → id2  = re-identify    → one identify of the new id (no unregister, NPA-17) + lifecycle "identity"
 *
 * Contract (SDK_NATIVE_CONTRACT.md SH-4 §6 / AND-19 / backend `:1180`):
 *   POST /v1/devices/lifecycle payload: `{push_token, kind:"identity", from, to}`
 *   - push_token snake_case (NOT pushToken — lifecycle is one of two snake_case endpoints)
 *   - kind (NOT type) — binding:"required"
 *
 * Acceptance criteria:
 *  SM-1  mount: identify() from null emits lifecycle kind=identity, from=null, to=externalId
 *  SM-2  identify() debounce: same externalId → no identify POST, no lifecycle POST
 *  SM-3  logout (unregister anon): id→null emits lifecycle kind=identity, from=id, to=null
 *  SM-4  logout resets externalId to null
 *  SM-5  re-identify: id1→id2 POSTs one identify(new) and no unregister
 *  SM-6  re-identify emits lifecycle kind=identity, from=id1, to=id2
 *  SM-7  LifecycleRecorder uses snake_case push_token (not pushToken)
 *  SM-8  LifecycleRecorder uses key "kind" (not "type")
 *  SM-9  LifecycleRecorder POSTs to /v1/devices/lifecycle (not /session)
 *  SM-10 identify() throws on backend 500; lifecycle NOT posted on failure
 *  SM-11 unregister() is SILENT: lifecycle never throws; errors route to onError
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IdentityStateMachineTest {

    private lateinit var server: MockWebServer
    private lateinit var transport: Transport
    private lateinit var store: InMemorySecureStore
    private val projectId = "pk_test_sm_19"
    private val testPushToken = "fcm-token-sm-test"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store = InMemorySecureStore()
        store.put(DeviceRegistrar.KEY_PUSH_TOKEN, testPushToken)
        transport = HttpTransport(
            baseUrl = server.url("/").toString().trimEnd('/'),
            projectId = projectId,
            client = OkHttpClient(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun enqueue200(body: String = """{"success":true}""") {
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    private fun enqueue204() {
        server.enqueue(MockResponse().setResponseCode(204))
    }

    private fun RecordedRequest.bodyJson(): JSONObject = JSONObject(body.readUtf8())

    private fun lifecycleRecorder(): LifecycleRecorder =
        LifecycleRecorder(transport = transport, store = store, onError = null)

    private fun machine(
        currentExternalId: String? = null,
        recorder: LifecycleRecorder = lifecycleRecorder(),
    ): IdentityStateMachine = IdentityStateMachine(
        lifecycleRecorder = recorder,
        identityManager = DeviceIdentityManager(transport = transport, store = store, currentExternalId = currentExternalId),
    )

    // -------------------------------------------------------------------------
    // SM-1: mount → null identify → POSTs lifecycle identity from=null to=externalId
    // -------------------------------------------------------------------------

    @Test
    fun `SM-1 identify from null emits lifecycle kind identity`() = runTest {
        // identify HTTP call
        enqueue200("""{"success":true,"user_id":1,"external_id":"user-a"}""")
        // lifecycle HTTP call
        enqueue204()

        val sm = machine(currentExternalId = null)
        sm.identify("user-a")

        // Consume the identify request
        val identifyReq = server.takeRequest()
        assertEquals("POST", identifyReq.method)
        assertEquals(EspressoApi.IDENTIFY, identifyReq.path)

        // Lifecycle request: kind=identity, from=null/empty, to=user-a
        val lifecycleReq = server.takeRequest()
        assertEquals("POST", lifecycleReq.method)
        assertEquals(EspressoApi.LIFECYCLE, lifecycleReq.path)

        val body = lifecycleReq.bodyJson()
        assertEquals("lifecycle kind must be 'identity'", "identity", body.getString("kind"))
        assertEquals("lifecycle to must be 'user-a'", "user-a", body.getString("to"))
    }

    // -------------------------------------------------------------------------
    // SM-2: debounce — same externalId → no identify, no lifecycle
    // -------------------------------------------------------------------------

    @Test
    fun `SM-2 identify debounce same externalId produces no network calls`() = runTest {
        val sm = machine(currentExternalId = "user-a")

        sm.identify("user-a")

        assertEquals("No requests when externalId is unchanged", 0, server.requestCount)
    }

    // -------------------------------------------------------------------------
    // SM-3: logout (id → null) emits lifecycle kind=identity from=id to=null
    // -------------------------------------------------------------------------

    @Test
    fun `SM-3 logout emits lifecycle kind identity from id to null`() = runTest {
        // unregister HTTP call
        enqueue200()
        // lifecycle HTTP call
        enqueue204()

        val sm = machine(currentExternalId = "user-a")
        sm.logout()

        // First: unregister
        val unregisterReq = server.takeRequest()
        assertEquals("POST", unregisterReq.method)
        assertEquals(EspressoApi.UNREGISTER, unregisterReq.path)

        // Second: lifecycle
        val lifecycleReq = server.takeRequest()
        assertEquals("POST", lifecycleReq.method)
        assertEquals(EspressoApi.LIFECYCLE, lifecycleReq.path)

        val body = lifecycleReq.bodyJson()
        assertEquals("kind must be identity", "identity", body.getString("kind"))
        assertEquals("from must be old id", "user-a", body.getString("from"))
        // to is null/empty
    }

    // -------------------------------------------------------------------------
    // SM-4: logout resets externalId to null
    // -------------------------------------------------------------------------

    @Test
    fun `SM-4 logout clears currentExternalId`() = runTest {
        enqueue200()
        enqueue204()

        val sm = machine(currentExternalId = "user-a")
        sm.logout()

        assertNull("currentExternalId must be null after logout", sm.currentExternalId)
    }

    // -------------------------------------------------------------------------
    // SM-5: re-identify — one identify call, no unregister (NPA-17, Q12)
    // feature: identity.identify
    // -------------------------------------------------------------------------

    @Test
    fun `SM-5 re-identify sends one identify for the new id and no unregister`() = runTest {
        enqueue200("""{"success":true,"user_id":2,"external_id":"user-b"}""") // identify new
        enqueue204() // lifecycle

        val sm = machine(currentExternalId = "user-a")
        sm.identify("user-b")

        val first = server.takeRequest()
        assertEquals("POST", first.method)
        assertEquals(EspressoApi.IDENTIFY, first.path)
        assertEquals("user-b", first.bodyJson().getJSONObject("user").getString("external_id"))
        assertEquals(EspressoApi.LIFECYCLE, server.takeRequest().path)
        assertEquals("identify and lifecycle only", 2, server.requestCount)
        assertEquals("user-b", sm.currentExternalId)
    }

    // -------------------------------------------------------------------------
    // SM-6: re-identify emits lifecycle kind=identity, from=id1, to=id2
    // -------------------------------------------------------------------------

    @Test
    fun `SM-6 re-identify emits lifecycle from old id to new id`() = runTest {
        enqueue200("""{"success":true,"user_id":2,"external_id":"user-b"}""") // identify new
        enqueue204() // lifecycle

        val sm = machine(currentExternalId = "user-a")
        sm.identify("user-b")

        // consume identify
        server.takeRequest()

        // lifecycle request
        val lifecycleReq = server.takeRequest()
        assertEquals(EspressoApi.LIFECYCLE, lifecycleReq.path)

        val body = lifecycleReq.bodyJson()
        assertEquals("kind must be identity", "identity", body.getString("kind"))
        assertEquals("from must be user-a", "user-a", body.getString("from"))
        assertEquals("to must be user-b", "user-b", body.getString("to"))
    }

    // -------------------------------------------------------------------------
    // SM-7: LifecycleRecorder uses snake_case push_token (NOT pushToken)
    // -------------------------------------------------------------------------

    @Test
    fun `SM-7 lifecycle payload uses snake_case push_token not camelCase pushToken`() = runTest {
        enqueue200("""{"success":true,"user_id":1,"external_id":"user-a"}""")
        enqueue204()

        val sm = machine(currentExternalId = null)
        sm.identify("user-a")

        // consume identify
        server.takeRequest()

        val lifecycleReq = server.takeRequest()
        val body = lifecycleReq.bodyJson()

        assertTrue("lifecycle body must have snake_case 'push_token'", body.has("push_token"))
        assertEquals("push_token value must match stored token", testPushToken, body.getString("push_token"))
        assertTrue("lifecycle body must NOT have camelCase 'pushToken'", !body.has("pushToken"))
    }

    // -------------------------------------------------------------------------
    // SM-8: LifecycleRecorder uses key "kind" (NOT "type")
    // -------------------------------------------------------------------------

    @Test
    fun `SM-8 lifecycle payload uses key kind not type`() = runTest {
        enqueue200("""{"success":true,"user_id":1,"external_id":"user-a"}""")
        enqueue204()

        val sm = machine(currentExternalId = null)
        sm.identify("user-a")

        server.takeRequest() // identify
        val lifecycleReq = server.takeRequest()
        val body = lifecycleReq.bodyJson()

        assertTrue("lifecycle body must have key 'kind'", body.has("kind"))
        assertTrue("lifecycle body must NOT have key 'type' (wrong field name → backend 400)", !body.has("type"))
    }

    // -------------------------------------------------------------------------
    // SM-9: LifecycleRecorder POSTs to /v1/devices/lifecycle (not /session)
    // -------------------------------------------------------------------------

    @Test
    fun `SM-9 lifecycle event POSTs to lifecycle endpoint not session`() = runTest {
        enqueue200("""{"success":true,"user_id":1,"external_id":"user-a"}""")
        enqueue204()

        val sm = machine(currentExternalId = null)
        sm.identify("user-a")

        server.takeRequest() // identify
        val lifecycleReq = server.takeRequest()

        assertEquals(
            "lifecycle must POST to /v1/devices/lifecycle NOT /v1/devices/session",
            EspressoApi.LIFECYCLE,
            lifecycleReq.path,
        )
    }

    // -------------------------------------------------------------------------
    // SM-10: identify() throws on backend 500; lifecycle NOT posted on failure
    // -------------------------------------------------------------------------

    @Test
    fun `SM-10 identify throws on 500 and does not emit lifecycle`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))

        val sm = machine(currentExternalId = null)

        try {
            sm.identify("user-fail")
            fail("Expected IllegalStateException on 500")
        } catch (e: IllegalStateException) {
            val msg = e.message ?: ""
            assertTrue(
                "Error must contain [espresso-notify] identify failed: HTTP 500 but was: $msg",
                msg.contains("[espresso-notify] identify failed: HTTP 500"),
            )
        }

        // Only one request (the failed identify) — NO lifecycle POST after failure
        assertEquals("Only one request should have been made (the failed identify)", 1, server.requestCount)

        // currentExternalId must remain null (not updated on failure)
        assertNull("currentExternalId must remain null after failed identify", sm.currentExternalId)
    }

    // -------------------------------------------------------------------------
    // SM-11: logout lifecycle POST failure is SILENT — error routes to onError, never re-thrown
    // -------------------------------------------------------------------------

    @Test
    fun `SM-11 logout lifecycle POST 500 is silent - error routes to onError not re-thrown`() = runTest {
        // (a) unregister succeeds — mutation contract THROWS, so this must be 200
        enqueue200()
        // (b) lifecycle POST fails — this is the call under test for silence
        server.enqueue(MockResponse().setResponseCode(500))

        var capturedError: Throwable? = null
        val recorder = LifecycleRecorder(
            transport = transport,
            store = store,
            onError = { t -> capturedError = t },
        )

        val sm = machine(currentExternalId = "user-a", recorder = recorder)

        // logout() must NOT throw here: unregister succeeds (200), lifecycle fails (500) silently.
        sm.logout() // must complete without exception

        // Two requests: unregister (200) + lifecycle (500)
        assertEquals("Expected 2 requests: unregister + lifecycle", 2, server.requestCount)

        // currentExternalId must be cleared even when lifecycle POST fails
        assertNull("currentExternalId must be null after logout", sm.currentExternalId)
    }

    // -------------------------------------------------------------------------
    // SM-12: lifecycle body includes external_id field for identity kind
    // -------------------------------------------------------------------------

    @Test
    fun `SM-12 identify lifecycle payload includes external_id field`() = runTest {
        enqueue200("""{"success":true,"user_id":1,"external_id":"user-a"}""")
        enqueue204()

        val sm = machine(currentExternalId = null)
        sm.identify("user-a")

        // Consume identify request
        server.takeRequest()

        val lifecycleReq = server.takeRequest()
        val body = lifecycleReq.bodyJson()

        assertTrue(
            "lifecycle body must include 'external_id' for identity kind (CONTRACT.md:160)",
            body.has("external_id"),
        )
        assertEquals(
            "external_id must equal the identified user",
            "user-a",
            body.getString("external_id"),
        )
    }

    // -------------------------------------------------------------------------
    // SM-13: logout keeps the device id and does not register again (NSDK-07 AC2, SEC1-08)
    // -------------------------------------------------------------------------

    @Test
    fun `SM-13 logout keeps the device id and sends only unregister and the lifecycle event`() = runTest {
        val initialDeviceId = "initial-device-uuid"
        store.put(DeviceInfoCollector.KEY_DEVICE_ID, initialDeviceId)

        // unregister + lifecycle
        enqueue200()
        enqueue204()

        val sm = machine(currentExternalId = "user-a")
        sm.logout()

        assertEquals(
            "the device id must be the same after a logout (React Native parity, SEC1-08)",
            initialDeviceId,
            store.get(DeviceInfoCollector.KEY_DEVICE_ID),
        )
        assertNull("the external id is cleared", sm.currentExternalId)
        assertEquals(
            "a logout sends the unregister and the lifecycle event, no register",
            listOf(EspressoApi.UNREGISTER, EspressoApi.LIFECYCLE),
            listOf(server.takeRequest().path, server.takeRequest().path),
        )
        assertEquals("nothing else was sent", 2, server.requestCount)
    }
}

// feature: identity.lifecycle-event
