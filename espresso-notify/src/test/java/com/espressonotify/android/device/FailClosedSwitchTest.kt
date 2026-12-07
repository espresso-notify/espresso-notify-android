@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.device

import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.core.DeviceUser
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.events.EventQueue
import com.espressonotify.android.messaging.FcmTokenDeleter
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.messaging.FirebaseFcmTokenDeleter
import com.espressonotify.android.messaging.FirebaseFcmTokenGetter
import com.espressonotify.android.messaging.TokenRotationHandler
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.EspressoHttpException
import com.espressonotify.android.transport.HttpTransport
import com.espressonotify.android.transport.RetryPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * NPA-57 and NPA-58 (Q12 as amended by AD-299 and AD-300; spec P1 "Registration and metadata", criteria 19 to 25): a user switch
 * that fails leaves the device anonymous, and what is left of the previous user after the one pre-switch flush is deleted. The SDK
 * runs through its public facade over the durable queue, against a MockWebServer.
 *
 * feature: identity.identify
 * feature: identity.logout
 *
 *  FC-1   a switch that succeeds: the entry the server refused in the flush is deleted before the identify goes out; an event
 *         tracked during the identify stays, is not sent during it and goes after it.
 *  FC-2   a switch that fails (500 on every try, 403, metadata over 4096 bytes): after the last try one unregister, the identify
 *         error unchanged, the previous user gone, lifecycle from the previous user to none.
 *  FC-3   identify and unregister both fail: the mark holds only the push token; a new process sends one unregister and nothing
 *         of the previous user; a queue entry has no new field.
 *  FC-4   with the mark set the next identify tries the unregister first and goes on whatever it answers.
 *  FC-5   what clears the mark and what keeps it.
 *  FC-6   no timer: a day later nothing more was sent.
 *  FC-7   no push token: only the local identity is cleared, no mark.
 *  FC-8   the identify was committed but its answer lost: the next attempt sends no entry of the previous user.
 *  FC-9   a process killed during the switch, at three points.
 *  FC-10  an `app_opened` queued while one of the previous user is being flushed is kept.
 *  FC-11  `register` with another user is a switch; with no user or the same user it is not.
 *  FC-12  a switch refused by consent or by the disabled SDK.
 *  FC-13  the attempt of a new process goes before an identify called at once; a mark that does not name the stored token does
 *         not sign the stored user out; a register that links a user ends the mark of its token.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class FailClosedSwitchTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()
    private val answers = ConcurrentHashMap<String, () -> MockResponse>()
    private val hooks = ConcurrentHashMap<String, (RecordedRequest) -> Unit>()

    private val token = "fcm-token-failclosed-0001"
    private val userA = "user-1001"
    private val userB = "user-2002"
    private val proofA = "eyJhbGciOiJFUzI1NiIsImtpZCI6ImswMSJ9.eyJzdWIiOiJ1c2VyLTEwMDEifQ.cHJvb2ZB"
    private val eventOfA = "order.completed"
    private val unconfined = TestScope(UnconfinedTestDispatcher())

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
                    val path = request.path!!
                    hooks[path]?.invoke(request)
                    answers[path]?.let { answer -> return answer() }
                    return if (path == EspressoApi.REGISTER) ContractFixtures.response("register_response").toMockResponse() else status(204)
                }
            }
            it.start()
        }
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { token }
        EspressoNotify.fcmTokenDeleter = FcmTokenDeleter { }
        EventQueue(context).clear()
        wipeStore()
        store().put(DeviceRegistrar.KEY_PUSH_TOKEN, token)
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FirebaseFcmTokenGetter
        EspressoNotify.fcmTokenDeleter = FirebaseFcmTokenDeleter
        EventQueue(context).clear()
        wipeStore()
        server.shutdown()
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun store() = SharedPreferencesSecureStore(context)

    private fun wipeStore() {
        store().remove(SecureStore.KEY_UNLINK_PENDING)
        store().wipe()
    }

    private fun status(code: Int, body: String? = null) =
        MockResponse().setResponseCode(code).apply { if (body != null) setBody(body) }

    private fun answer(path: String, code: Int, body: String? = null) {
        answers[path] = { status(code, body) }
    }

    private fun lost(path: String) {
        answers[path] = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
    }

    private fun online() {
        answers.clear()
        hooks.clear()
    }

    private fun initialize(scope: CoroutineScope = unconfined, requireConsent: Boolean = false, attempts: Int = 3) {
        EspressoNotify.testRetryPolicy = RetryPolicy(attempts = attempts, sleep = {})
        EspressoNotify.testDurableQueue = true
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_failclosed",
                baseUrl = server.url("/").toString().trimEnd('/'),
                autoTrack = false,
                requireConsent = requireConsent,
            ),
            scope,
        )
    }

    /** The app closed and opened again over what the last run stored. */
    private suspend fun newProcess(scope: CoroutineScope = unconfined) {
        EspressoNotify.reset()
        seen.clear()
        initialize(scope)
        EspressoNotify.settleUnlink()
    }

    private suspend fun signInA() {
        EspressoNotify.devices.identify(userA, "Ana Example", identityToken = proofA)
        EventQueue(context).clear()
        seen.clear()
    }

    private fun queueEventOfA(event: String = eventOfA) {
        EventQueue(context).enqueue(
            EventQueue.Entry(0, event, token, eventId = "6f1d2c3b-7a41-4c0e-8b55-2f6a9d0c1e44", createdAt = System.currentTimeMillis()),
        )
    }

    private fun queuedEvents() = EventQueue(context).peek().map { it.event }

    private fun identityTransitions() = EventQueue(context).peek().filter { it.kind == "identity" }.map { it.from to it.to }

    private fun paths() = seen.map { it.path }

    private fun count(path: String) = seen.count { it.path == path }

    private fun body(request: RecordedRequest) = JSONObject(request.body.clone().readUtf8())

    private fun unregisteredTokens() = seen.filter { it.path == EspressoApi.UNREGISTER }.map { body(it).getString("pushToken") }

    private fun sentEvents(): List<String> = seen.filter { it.path == EspressoApi.TRACK || it.path == EspressoApi.TRACK_BATCH }.flatMap { r ->
        val json = body(r)
        json.optJSONArray("events")?.let { list -> (0 until list.length()).map { list.getJSONObject(it).getString("event") } }
            ?: listOf(json.getString("event"))
    }

    private fun user() = store().get(DeviceIdentityManager.KEY_EXTERNAL_ID)

    private fun mark(): List<String> {
        val raw = store().get(SecureStore.KEY_UNLINK_PENDING) ?: return emptyList()
        val list = JSONArray(raw)
        return (0 until list.length()).map { list.getString(it) }
    }

    private fun setMark(vararg tokens: String) = store().put(SecureStore.KEY_UNLINK_PENDING, JSONArray(tokens.toList()).toString())

    private suspend fun expectFailure(block: suspend () -> Unit): Throwable {
        try {
            block()
        } catch (t: Throwable) {
            return t
        }
        fail("the call must throw")
        throw AssertionError()
    }

    /** What survives a kill of the process: the secure store and the queue file as they are at this moment. */
    private class Persisted(val values: Map<String, String?>, val queue: List<EventQueue.Entry>)

    private val persistedKeys = listOf(
        DeviceIdentityManager.KEY_EXTERNAL_ID,
        DeviceIdentityManager.KEY_EXTERNAL_NAME,
        DeviceIdentityManager.KEY_IDENTITY_TOKEN,
        DeviceRegistrar.KEY_PUSH_TOKEN,
        SecureStore.KEY_UNLINK_PENDING,
    )

    private fun capture() = Persisted(persistedKeys.associateWith { store().get(it) }, EventQueue(context).peek())

    private suspend fun relaunchFrom(persisted: Persisted) {
        EspressoNotify.reset()
        online()
        persisted.values.forEach { (key, value) -> if (value == null) store().remove(key) else store().put(key, value) }
        EventQueue(context).clear()
        persisted.queue.forEach { EventQueue(context).enqueue(it) }
        newProcess()
    }

    // -------------------------------------------------------------------------
    // FC-1
    // -------------------------------------------------------------------------

    @Test
    fun `FC-1 a switch deletes what the flush left and keeps what is tracked during the identify`() = unconfined.runTest {
        initialize()
        signInA()
        queueEventOfA()
        answer(EspressoApi.TRACK, 503)
        var queuedAtIdentify = emptyList<String>()
        var requestsDuringIdentify = -1
        hooks[EspressoApi.IDENTIFY] = {
            queuedAtIdentify = queuedEvents()
            EspressoNotify.trackEvent("during.switch")
            val before = seen.size
            runBlocking { EspressoNotify.flush() }
            requestsDuringIdentify = seen.size - before
        }

        EspressoNotify.devices.identify(userB)

        assertEquals(listOf(EspressoApi.TRACK, EspressoApi.IDENTIFY), paths())
        assertEquals("the entry of the previous user is gone before the identify goes out", emptyList<String>(), queuedAtIdentify)
        assertEquals("nothing is sent while the switch is in flight", 0, requestsDuringIdentify)
        assertEquals(userB, user())
        assertEquals(listOf("during.switch", "lifecycle:identity"), queuedEvents())
        assertEquals(listOf(userA to userB), identityTransitions())
        assertEquals(emptyList<String>(), mark())

        online()
        seen.clear()
        EspressoNotify.flush()

        assertEquals(listOf("during.switch"), sentEvents())
        assertEquals(0, EventQueue(context).size())
    }

    // -------------------------------------------------------------------------
    // FC-2
    // -------------------------------------------------------------------------

    private fun assertSignedOut() {
        assertNull(user())
        assertNull(store().get(DeviceIdentityManager.KEY_EXTERNAL_NAME))
        assertNull(store().get(DeviceIdentityManager.KEY_IDENTITY_TOKEN))
    }

    @Test
    fun `FC-2a a 500 on every try unregisters once after the last try and the app gets the identify error`() = unconfined.runTest {
        initialize()
        signInA()
        queueEventOfA()
        answer(EspressoApi.TRACK, 503)
        answer(EspressoApi.IDENTIFY, 500)

        val error = expectFailure { EspressoNotify.devices.identify(userB) }

        assertEquals(500, (error as EspressoHttpException).status)
        assertEquals(EspressoApi.IDENTIFY, error.path)
        assertEquals(
            listOf(EspressoApi.TRACK, EspressoApi.IDENTIFY, EspressoApi.IDENTIFY, EspressoApi.IDENTIFY, EspressoApi.UNREGISTER),
            paths(),
        )
        assertEquals(listOf(token), unregisteredTokens())
        assertSignedOut()
        assertEquals(listOf("lifecycle:identity"), queuedEvents())
        assertEquals(listOf(userA to ""), identityTransitions())
        assertEquals(emptyList<String>(), mark())
    }

    @Test
    fun `FC-2b a refused identity proof signs the previous user out and keeps its own error`() = unconfined.runTest {
        initialize()
        signInA()
        answer(EspressoApi.IDENTIFY, 403, """{"code":"identity_verification_failed"}""")
        answer(EspressoApi.UNREGISTER, 500, """{"code":"internal_error"}""")

        val error = expectFailure { EspressoNotify.devices.identify(userB) }

        assertEquals(403, (error as EspressoHttpException).status)
        assertEquals("identity_verification_failed", error.code)
        assertEquals(listOf(EspressoApi.IDENTIFY, EspressoApi.UNREGISTER), paths())
        assertSignedOut()
        assertEquals("the unregister was not confirmed, so no transition is recorded", emptyList<Pair<String?, String?>>(), identityTransitions())
        assertEquals(listOf(token), mark())
    }

    @Test
    fun `FC-2c metadata over 4096 bytes is refused before any request and the switch fails closed`() = unconfined.runTest {
        initialize()
        signInA()
        queueEventOfA()
        answer(EspressoApi.TRACK, 503)

        val error = expectFailure { EspressoNotify.devices.identify(userB, metadata = mapOf("notes" to "x".repeat(4096))) }

        assertTrue("${error.javaClass}", error is IllegalArgumentException)
        assertTrue(error.message, error.message!!.contains("4096"))
        assertEquals(listOf(EspressoApi.TRACK, EspressoApi.UNREGISTER), paths())
        assertSignedOut()
        assertEquals(listOf(userA to ""), identityTransitions())
        assertEquals(listOf("lifecycle:identity"), queuedEvents())
    }

    @Test
    fun `FC-2d an unregister the server answers 404 token_not_found ends the mark`() = unconfined.runTest {
        initialize()
        signInA()
        answer(EspressoApi.IDENTIFY, 403, """{"code":"identity_verification_failed"}""")
        answer(EspressoApi.UNREGISTER, 404, """{"code":"token_not_found"}""")

        expectFailure { EspressoNotify.devices.identify(userB) }

        assertEquals(emptyList<String>(), mark())
        assertEquals(listOf(userA to ""), identityTransitions())
    }

    // -------------------------------------------------------------------------
    // FC-3
    // -------------------------------------------------------------------------

    @Test
    fun `FC-3 with no network the mark holds only the push token and the next process sends one unregister`() = unconfined.runTest {
        initialize()
        signInA()
        queueEventOfA()
        lost(EspressoApi.TRACK)
        lost(EspressoApi.IDENTIFY)
        lost(EspressoApi.UNREGISTER)

        expectFailure { EspressoNotify.devices.identify(userB) }

        assertSignedOut()
        assertEquals(JSONArray(listOf(token)).toString(), store().get(SecureStore.KEY_UNLINK_PENDING))
        assertEquals(emptyList<String>(), queuedEvents())
        assertEquals(
            setOf(
                "notificationId", "event", "pushToken", "eventId", "path", "kind", "from", "to", "externalId", "createdAt",
                "attempts", "notBefore", "actionId",
            ),
            EventQueue.Entry::class.java.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet(),
        )

        online()
        newProcess()

        assertEquals(listOf(EspressoApi.UNREGISTER), paths())
        assertEquals(listOf(token), unregisteredTokens())
        assertEquals(emptyList<String>(), mark())
    }

    // -------------------------------------------------------------------------
    // FC-4
    // -------------------------------------------------------------------------

    @Test
    fun `FC-4 the next identify tries the unregister first and goes on when it fails`() = unconfined.runTest {
        initialize()
        signInA()
        queueEventOfA()
        answer(EspressoApi.TRACK, 503)
        answer(EspressoApi.IDENTIFY, 500)
        answer(EspressoApi.UNREGISTER, 500)
        expectFailure { EspressoNotify.devices.identify(userB) }
        assertEquals(listOf(token), mark())
        online()
        answer(EspressoApi.UNREGISTER, 500)
        seen.clear()

        EspressoNotify.devices.identify(userB)

        assertEquals(listOf(EspressoApi.UNREGISTER, EspressoApi.IDENTIFY), paths())
        assertEquals(userB, user())
        assertEquals(emptyList<String>(), mark())

        online()
        seen.clear()
        EspressoNotify.flush()
        assertEquals("only the new login is left to send", listOf(EspressoApi.LIFECYCLE), paths())
        assertEquals(userB, body(seen.first()).getString("to"))
        assertEquals("", body(seen.first()).getString("from"))
    }

    // -------------------------------------------------------------------------
    // FC-5
    // -------------------------------------------------------------------------

    @Test
    fun `FC-5a a logout the server takes ends the mark`() = unconfined.runTest {
        initialize()
        setMark(token)

        EspressoNotify.devices.unregister()

        assertEquals(emptyList<String>(), mark())
    }

    @Test
    fun `FC-5b a logout answered 404 token_not_found throws and ends the mark`() = unconfined.runTest {
        initialize()
        setMark(token)
        answer(EspressoApi.UNREGISTER, 404, """{"code":"token_not_found"}""")

        val error = expectFailure { EspressoNotify.devices.unregister() }

        assertEquals(404, (error as EspressoHttpException).status)
        assertEquals(emptyList<String>(), mark())
    }

    @Test
    fun `FC-5c a confirmed forgetDevice ends the mark and a failed one keeps it`() = unconfined.runTest {
        initialize()
        setMark(token)
        answer(EspressoApi.FORGET_DEVICE, 500)
        expectFailure { EspressoNotify.forgetDevice(context) }
        assertEquals(listOf(token), mark())

        online()
        EspressoNotify.forgetDevice(context)

        assertEquals(emptyList<String>(), mark())
    }

    @Test
    fun `FC-5d a confirmed wipe ends the mark`() = unconfined.runTest {
        initialize()
        store().put(DeviceInfoCollector.KEY_DEVICE_ID, "device-failclosed-0001")
        setMark(token)

        EspressoNotify.wipeLocalData(context)
        EspressoNotify.settleDeviceErase()

        assertEquals(1, count(EspressoApi.FORGET_DEVICE))
        assertEquals(emptyList<String>(), mark())
    }

    @Test
    fun `FC-5e the mark survives a wipe that is not confirmed destroy consent disable and a failed logout`() = unconfined.runTest {
        initialize(requireConsent = true)
        EspressoNotify.setConsentGiven(true)
        store().put(DeviceInfoCollector.KEY_DEVICE_ID, "device-failclosed-0001")
        setMark(token)
        answer(EspressoApi.UNREGISTER, 500)
        expectFailure { EspressoNotify.devices.unregister() }
        assertEquals("a failed logout", listOf(token), mark())

        answer(EspressoApi.FORGET_DEVICE, 500)
        EspressoNotify.wipeLocalData(context)
        EspressoNotify.settleDeviceErase()
        assertEquals("a wipe the server did not confirm", listOf(token), mark())

        EspressoNotify.setConsentGiven(false)
        assertEquals("consent withdrawn", listOf(token), mark())
        EspressoNotify.disableSDK()
        assertEquals("disableSDK", listOf(token), mark())
        EspressoNotify.destroy()
        assertEquals("destroy", listOf(token), mark())
        EspressoNotify.wipeLocalData(context)
        assertEquals("a wipe before initialize", listOf(token), mark())
    }

    @Test
    fun `FC-5f the release of a rotated token ends its mark`() = unconfined.runTest {
        initialize()
        setMark(token)

        TokenRotationHandler(
            HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_failclosed", OkHttpClient()),
            store(),
        ).onNewToken("fcm-token-failclosed-0002")

        assertEquals(token, unregisteredTokens().first())
        assertEquals(emptyList<String>(), mark())
    }

    // -------------------------------------------------------------------------
    // FC-6
    // -------------------------------------------------------------------------

    @Test
    fun `FC-6 there is no timer`() {
        val scope = TestScope(StandardTestDispatcher())
        scope.runTest {
            setMark(token)
            answer(EspressoApi.UNREGISTER, 500)
            initialize(scope)
            EspressoNotify.settleUnlink()
            assertEquals(1, count(EspressoApi.UNREGISTER))

            testScheduler.advanceTimeBy(24L * 60 * 60 * 1_000)
            testScheduler.runCurrent()
            EspressoNotify.settleUnlink()

            assertEquals(listOf(EspressoApi.UNREGISTER), paths())
            assertEquals(listOf(token), mark())
        }
    }

    // -------------------------------------------------------------------------
    // FC-7
    // -------------------------------------------------------------------------

    @Test
    fun `FC-7 with no push token only the local identity is cleared`() = unconfined.runTest {
        store().remove(DeviceRegistrar.KEY_PUSH_TOKEN)
        store().put(DeviceIdentityManager.KEY_EXTERNAL_ID, userA)
        initialize()
        queueEventOfA()
        answer(EspressoApi.TRACK, 503)

        expectFailure { EspressoNotify.devices.identify(userB) }

        assertNull(user())
        assertEquals(emptyList<String>(), mark())
        assertEquals(emptyList<String>(), queuedEvents())
        assertEquals(listOf(EspressoApi.TRACK), paths())
    }

    // -------------------------------------------------------------------------
    // FC-8
    // -------------------------------------------------------------------------

    @Test
    fun `FC-8 an identify whose answer was lost leaves nothing of the previous user to send`() = unconfined.runTest {
        initialize()
        signInA()
        queueEventOfA()
        answer(EspressoApi.TRACK, 503)
        lost(EspressoApi.IDENTIFY)
        answer(EspressoApi.UNREGISTER, 500)
        expectFailure { EspressoNotify.devices.identify(userB) }

        online()
        newProcess()
        EspressoNotify.flush()

        assertEquals(listOf(EspressoApi.UNREGISTER), paths())
        assertEquals(0, EventQueue(context).size())
    }

    // -------------------------------------------------------------------------
    // FC-9
    // -------------------------------------------------------------------------

    @Test
    fun `FC-9a killed after the identify went out the next start signs the user out and unregisters once`() = unconfined.runTest {
        initialize()
        signInA()
        var killed: Persisted? = null
        hooks[EspressoApi.IDENTIFY] = { killed = capture() }
        answer(EspressoApi.IDENTIFY, 500)
        expectFailure { EspressoNotify.devices.identify(userB) }
        assertEquals("the mark was written before the identify went out", userA, killed!!.values[DeviceIdentityManager.KEY_EXTERNAL_ID])
        assertNotNull(killed!!.values[SecureStore.KEY_UNLINK_PENDING])

        relaunchFrom(killed!!)

        assertSignedOut()
        assertEquals(listOf(EspressoApi.UNREGISTER), paths())
        assertEquals(emptyList<String>(), mark())
    }

    @Test
    fun `FC-9b killed after the previous user was cleared the next start unregisters once`() = unconfined.runTest {
        initialize()
        signInA()
        var killed: Persisted? = null
        hooks[EspressoApi.UNREGISTER] = { killed = capture() }
        answer(EspressoApi.IDENTIFY, 500)
        expectFailure { EspressoNotify.devices.identify(userB) }
        assertNull(killed!!.values[DeviceIdentityManager.KEY_EXTERNAL_ID])
        assertNotNull(killed!!.values[SecureStore.KEY_UNLINK_PENDING])

        relaunchFrom(killed!!)

        assertSignedOut()
        assertEquals(listOf(EspressoApi.UNREGISTER), paths())
        assertEquals(emptyList<String>(), mark())
    }

    @Test
    fun `FC-9c killed during the flush the previous user stays and its entries go under it`() = unconfined.runTest {
        initialize()
        signInA()
        queueEventOfA()
        var killed: Persisted? = null
        hooks[EspressoApi.TRACK] = { if (killed == null) killed = capture() }
        answer(EspressoApi.TRACK, 503)
        EspressoNotify.devices.identify(userB)
        assertNull("no mark yet during the flush", killed!!.values[SecureStore.KEY_UNLINK_PENDING])

        relaunchFrom(killed!!)

        assertEquals(userA, user())
        assertEquals(emptyList<String?>(), paths())
        EspressoNotify.flush()
        assertEquals(listOf(eventOfA), sentEvents())
        assertEquals(0, count(EspressoApi.UNREGISTER))
    }

    // -------------------------------------------------------------------------
    // FC-10
    // -------------------------------------------------------------------------

    @Test
    fun `FC-10 an app_opened queued while the one of the previous user is flushed is kept and sent after the switch`() = unconfined.runTest {
        initialize()
        signInA()
        EspressoNotify.devices.trackAppOpened()
        yield() // the tracker writes on the test scope
        val ofA = EventQueue(context).peek().single()
        answer(EspressoApi.TRACK, 503)
        val tracked = AtomicInteger(0)
        hooks[EspressoApi.TRACK] = { if (tracked.getAndIncrement() == 0) EspressoNotify.devices.trackAppOpened() }

        EspressoNotify.devices.identify(userB)

        val kept = EventQueue(context).peek().filter { it.event == "app_opened" }
        assertEquals(1, kept.size)
        assertNotEquals(ofA.createdAt, kept.single().createdAt)
        assertEquals(ofA.dedupKey, kept.single().dedupKey)
        assertEquals(listOf(EspressoApi.TRACK, EspressoApi.IDENTIFY), paths())

        online()
        seen.clear()
        EspressoNotify.flush()
        assertEquals(listOf("app_opened"), sentEvents())
    }

    // -------------------------------------------------------------------------
    // FC-11
    // -------------------------------------------------------------------------

    @Test
    fun `FC-11a a register of another user that fails on every try signs the previous user out`() = unconfined.runTest {
        initialize()
        signInA()
        queueEventOfA()
        answer(EspressoApi.TRACK, 503)
        answer(EspressoApi.REGISTER, 500)

        val error = expectFailure { EspressoNotify.devices.register(user = DeviceUser(userB)) }

        assertEquals(500, (error as EspressoHttpException).status)
        assertEquals(EspressoApi.REGISTER, error.path)
        assertEquals(
            listOf(EspressoApi.TRACK, EspressoApi.REGISTER, EspressoApi.REGISTER, EspressoApi.REGISTER, EspressoApi.UNREGISTER),
            paths(),
        )
        assertEquals(listOf(token), unregisteredTokens())
        assertSignedOut()
        assertEquals(listOf(userA to ""), identityTransitions())
        assertEquals(emptyList<String>(), mark())
    }

    @Test
    fun `FC-11b a register of another user flushes first and deletes what is left before the register goes out`() = unconfined.runTest {
        initialize()
        signInA()
        queueEventOfA()
        answer(EspressoApi.TRACK, 503)
        var queuedAtRegister: List<String>? = null
        var markAtRegister = emptyList<String>()
        hooks[EspressoApi.REGISTER] = { queuedAtRegister = queuedEvents(); markAtRegister = mark() }

        EspressoNotify.devices.register(user = DeviceUser(userB))

        assertEquals(listOf(EspressoApi.TRACK, EspressoApi.REGISTER), paths())
        assertEquals(emptyList<String>(), queuedAtRegister)
        assertEquals(listOf(token), markAtRegister)
        assertEquals(userB, user())
        assertEquals(emptyList<String>(), mark())
        assertEquals(listOf(userA to userB), identityTransitions())
    }

    @Test
    fun `FC-11c a register with no user or for the same user is no switch`() = unconfined.runTest {
        initialize()
        signInA()
        queueEventOfA()
        answer(EspressoApi.REGISTER, 500)

        expectFailure { EspressoNotify.devices.register() }
        expectFailure { EspressoNotify.devices.register(user = DeviceUser(userA)) }

        assertEquals(setOf(EspressoApi.REGISTER), paths().toSet())
        assertEquals(userA, user())
        assertEquals(listOf(eventOfA), queuedEvents())
        assertEquals(emptyList<String>(), mark())
    }

    @Test
    fun `FC-11d the mark holds the token the register sends and the stored one when they differ`() = unconfined.runTest {
        initialize()
        signInA()
        val rotated = "fcm-token-failclosed-0002"
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { rotated }
        initialize()
        var markAtRegister = emptyList<String>()
        hooks[EspressoApi.REGISTER] = { markAtRegister = mark() }
        answer(EspressoApi.REGISTER, 403, """{"code":"identity_verification_failed"}""")

        expectFailure { EspressoNotify.devices.register(user = DeviceUser(userB)) }

        assertEquals(listOf(token, rotated), markAtRegister)
        assertEquals(listOf(rotated), unregisteredTokens())
        assertEquals("the stored token still has to be unlinked", listOf(token), mark())
    }

    @Test
    fun `FC-11e a register of another user with no FCM token unregisters the stored one`() = unconfined.runTest {
        initialize()
        signInA()
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { throw IllegalStateException("no firebase") }
        initialize()

        val error = expectFailure { EspressoNotify.devices.register(user = DeviceUser(userB)) }

        assertTrue(error.message, error.message!!.contains("no FCM token"))
        assertEquals(listOf(EspressoApi.UNREGISTER), paths())
        assertEquals(listOf(token), unregisteredTokens())
        assertSignedOut()
    }

    // -------------------------------------------------------------------------
    // FC-12
    // -------------------------------------------------------------------------

    @Test
    fun `FC-12a a switch refused for missing consent deletes the previous user's entries and unregisters once consent is given`() =
        unconfined.runTest {
            initialize(requireConsent = true)
            EspressoNotify.setConsentGiven(true)
            signInA()
            queueEventOfA()
            EspressoNotify.setConsentGiven(false)
            EspressoNotify.trackEvent("buffered.event")
            EspressoNotify.devices.trackOpen(5)

            val error = expectFailure { EspressoNotify.devices.identify(userB) }

            assertTrue(error.message, error.message!!.contains("Consent required"))
            assertEquals(emptyList<String?>(), paths())
            assertSignedOut()
            assertEquals(listOf(token), mark())
            assertEquals(emptyList<String>(), queuedEvents())

            EspressoNotify.setConsentGiven(true)
            EspressoNotify.settleUnlink()
            EspressoNotify.flush()

            assertEquals(listOf(EspressoApi.UNREGISTER), paths())
            assertEquals(emptyList<String>(), sentEvents())
            assertEquals(0, EventQueue(context).size())
            assertEquals(emptyList<String>(), mark())
        }

    @Test
    fun `FC-12b a switch refused because the SDK is disabled unregisters once it is enabled`() = unconfined.runTest {
        initialize()
        signInA()
        queueEventOfA()
        EspressoNotify.disableSDK()

        val error = expectFailure { EspressoNotify.devices.identify(userB) }

        assertTrue(error.message, error.message!!.contains("disabled"))
        assertEquals(emptyList<String?>(), paths())
        assertSignedOut()
        assertEquals(listOf(token), mark())
        assertEquals(emptyList<String>(), queuedEvents())

        EspressoNotify.enableSDK()
        EspressoNotify.settleUnlink()
        EspressoNotify.flush()

        assertEquals(listOf(EspressoApi.UNREGISTER), paths())
        assertEquals(emptyList<String>(), mark())
    }

    @Test
    fun `FC-12c a register of another user refused by the gate fails closed too`() = unconfined.runTest {
        initialize(requireConsent = true)
        EspressoNotify.setConsentGiven(true)
        signInA()
        EspressoNotify.setConsentGiven(false)

        val error = expectFailure { EspressoNotify.devices.register(user = DeviceUser(userB)) }

        assertTrue(error.message, error.message!!.contains("Consent required"))
        assertEquals(emptyList<String?>(), paths())
        assertSignedOut()
        assertEquals(listOf(token), mark())
    }

    // -------------------------------------------------------------------------
    // FC-13
    // -------------------------------------------------------------------------

    @Test
    fun `FC-13a the attempt of a new process goes before an identify called at once`() {
        val scope = TestScope(StandardTestDispatcher())
        scope.runTest {
            setMark(token)
            store().put(DeviceIdentityManager.KEY_EXTERNAL_ID, userA)
            initialize(scope)
            assertNull("a user still stored when the mark is found is signed out", user())

            EspressoNotify.devices.identify(userB)

            assertEquals(listOf(EspressoApi.UNREGISTER, EspressoApi.IDENTIFY), paths().take(2))
            assertEquals(userB, user())
            assertEquals(emptyList<String>(), mark())
        }
    }

    @Test
    fun `FC-13b a mark that does not name the stored token does not sign the stored user out`() = unconfined.runTest {
        setMark("fcm-token-failclosed-old")
        store().put(DeviceIdentityManager.KEY_EXTERNAL_ID, userB)
        answer(EspressoApi.UNREGISTER, 500)
        initialize()
        EspressoNotify.settleUnlink()

        assertEquals(userB, user())
        assertEquals(listOf("fcm-token-failclosed-old"), unregisteredTokens())
        assertEquals(listOf("fcm-token-failclosed-old"), mark())
    }

    @Test
    fun `FC-13c a register that links a user ends the mark of its token`() = unconfined.runTest {
        initialize()
        setMark(token)

        EspressoNotify.devices.register(user = DeviceUser(userB))

        assertEquals(listOf(EspressoApi.REGISTER), paths())
        assertEquals(emptyList<String>(), mark())
    }

    @Test
    fun `FC-13d an anonymous register keeps the mark and sends no attempt`() = unconfined.runTest {
        initialize()
        setMark(token)

        EspressoNotify.devices.register()

        assertEquals(listOf(EspressoApi.REGISTER), paths())
        assertEquals(listOf(token), mark())
        assertFalse(paths().contains(EspressoApi.UNREGISTER))
    }
}

// feature: identity.identify
// feature: identity.logout
