@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.core

import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.events.EventQueue
import com.espressonotify.android.events.EventQueueWorker
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.runBlocking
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
 * NSDK-06 (T98, parity with iOS T96): `disableSDK()` survives a restart of the app. A restart is `reset()` and a new `initialize`
 * over the same storage.
 *
 *  PO-1  After a restart nothing is sent (events, flush) and the calls that change the device throw as `checkAllowed` does.
 *  PO-2  The queue an earlier launch left is not sent while the opt-out is set, and is sent after `enableSDK()`.
 *  PO-3  `enableSDK()` clears the stored opt-out: the next restart is enabled again.
 *  PO-4  A push token that arrives while the SDK is disabled is held and registered by `enableSDK()`.
 *  PO-5  An erase keeps the opt-out, in the running SDK, after a restart and when the SDK is not running.
 *  PO-6  The opt-out is one entry of the SDK's encrypted store, and `disableSDK()` before `enableSDK()` is a plain toggle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PersistedOptOutTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()
    private val storedToken = "fcm-token-before-optout"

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
                    return if (request.path == "/v1/devices/register") ContractFixtures.response("register_response").toMockResponse()
                    else MockResponse().setResponseCode(204)
                }
            }
            it.start()
        }
        EspressoNotify.reset()
        EventQueue(context).clear()
        SharedPreferencesSecureStore(context).wipe()
        SharedPreferencesSecureStore(context).remove(SecureStore.KEY_SDK_DISABLED)
        SharedPreferencesSecureStore(context).putCommit("push_token", storedToken)
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FcmTokenGetter { "fcm-token-current" }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EventQueue(context).clear()
        SharedPreferencesSecureStore(context).wipe()
        SharedPreferencesSecureStore(context).remove(SecureStore.KEY_SDK_DISABLED)
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        server.shutdown()
    }

    /** A launch of the app: the SDK starts over the storage the previous launch left. */
    private fun launch(requireConsent: Boolean = false) {
        EspressoNotify.reset()
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_optout", baseUrl = server.url("/").toString().trimEnd('/'),
                requireConsent = requireConsent, autoTrack = false,
            ),
            TestScope(UnconfinedTestDispatcher()),
        )
    }

    private fun queueOne() = EventQueue(context).enqueue(EventQueue.Entry(8123L, "opened", storedToken, createdAt = System.currentTimeMillis()))

    private fun runWorker() = runBlocking { TestListenableWorkerBuilder<EventQueueWorker>(context).build().doWork() }

    private fun paths() = seen.map { it.path }

    private suspend fun assertRefused(operation: String, block: suspend () -> Unit) {
        try {
            block()
            fail("$operation worked on a disabled SDK")
        } catch (e: IllegalStateException) {
            assertTrue("$operation: ${e.message}", e.message!!.contains("SDK is disabled") && e.message!!.contains("enableSDK"))
        }
    }

    @Test
    fun `PO-1 after a restart nothing is sent and the calls that change the device throw`() = runTest {
        launch()
        EspressoNotify.disableSDK()

        launch()

        EspressoNotify.devices.trackOpen(1); EspressoNotify.devices.trackClick(2); EspressoNotify.devices.trackAppOpened()
        EspressoNotify.trackEvent("signed_up"); EspressoNotify.trackConversion("55")
        EspressoNotify.flush()
        assertRefused("register") { EspressoNotify.devices.register() }
        assertRefused("identify") { EspressoNotify.devices.identify("user-1") }
        assertRefused("unregister") { EspressoNotify.devices.unregister() }
        assertRefused("updateMetadata") { EspressoNotify.devices.updateMetadata(mapOf("a" to "b")) }
        assertRefused("getPreferences") { EspressoNotify.getPreferences("user-1") }
        assertRefused("attest") { EspressoNotify.attest() }
        assertEquals("nothing reached the server: $seen", 0, seen.size)
    }

    @Test
    fun `PO-2 the queue an earlier launch left waits while the opt-out is set and goes out after enableSDK`() = runTest {
        launch()
        queueOne()
        EspressoNotify.disableSDK()

        launch()

        runWorker()
        EspressoNotify.flush()
        assertEquals("a worker and a flush send nothing while disabled", 0, seen.size)
        assertEquals("the entry is still queued", 1, EventQueue(context).size())
        assertTrue("no drain is scheduled by the start", WorkManager.getInstance(context).getWorkInfosByTag(EventQueueWorker.TAG).get().isEmpty())

        EspressoNotify.enableSDK()
        EspressoNotify.flush()

        assertEquals(listOf("/v1/notifications/track"), paths())
        assertEquals("opened", JSONObject(seen.single().body.readUtf8()).getString("event"))
        assertEquals(0, EventQueue(context).size())
    }

    @Test
    fun `PO-3 enableSDK clears the stored opt-out so the next restart is enabled`() = runTest {
        launch()
        EspressoNotify.disableSDK()
        launch()
        EspressoNotify.enableSDK()

        launch()

        EspressoNotify.devices.register()
        assertEquals(listOf("/v1/devices/register"), paths())
        assertEquals("false", SharedPreferencesSecureStore(context).get(SecureStore.KEY_SDK_DISABLED))
    }

    @Test
    fun `PO-4 a token that arrives while the SDK is disabled is held and registered by enableSDK`() = runTest {
        launch()
        EspressoNotify.disableSDK()
        launch()

        EspressoNotify.onNewToken("fcm-token-rotated")
        assertEquals("a disabled SDK registers nothing", 0, seen.size)
        assertEquals("and stores nothing: the stored token is still the old one", storedToken, SharedPreferencesSecureStore(context).get("push_token"))

        EspressoNotify.enableSDK()

        val deadline = System.nanoTime() + 5_000_000_000L
        while (seen.none { it.path == "/v1/devices/register" } && System.nanoTime() < deadline) Thread.sleep(10)
        val register = seen.first { it.path == "/v1/devices/register" }
        assertEquals("fcm-token-rotated", JSONObject(register.body.readUtf8()).getString("pushToken"))
        val storeDeadline = System.nanoTime() + 5_000_000_000L
        while (SharedPreferencesSecureStore(context).get("push_token") != "fcm-token-rotated" && System.nanoTime() < storeDeadline) Thread.sleep(10)
        assertEquals("the new token is stored once the server has it", "fcm-token-rotated", SharedPreferencesSecureStore(context).get("push_token"))
    }

    @Test
    fun `PO-4b without a held token enableSDK registers nothing`() = runTest {
        launch()
        EspressoNotify.disableSDK()
        launch()

        EspressoNotify.enableSDK()

        assertEquals(0, seen.size)
    }

    @Test
    fun `PO-5 an erase keeps the opt-out in the running SDK and after a restart`() = runTest {
        launch()
        EspressoNotify.disableSDK()

        EspressoNotify.wipeLocalData(context)

        assertRefused("register after the erase") { EspressoNotify.devices.register() }
        assertEquals("true", SharedPreferencesSecureStore(context).get(SecureStore.KEY_SDK_DISABLED))
        assertEquals("the erase did erase the rest", null, SharedPreferencesSecureStore(context).get("push_token"))

        launch()
        assertRefused("register after the erase and a restart") { EspressoNotify.devices.register() }
        assertEquals(0, seen.size)
    }

    @Test
    fun `PO-5c an erase while the SDK is not running keeps the opt-out too`() = runTest {
        launch()
        EspressoNotify.disableSDK()
        EspressoNotify.reset()

        EspressoNotify.wipeLocalData(context)

        launch()
        assertRefused("register") { EspressoNotify.devices.register() }
    }

    @Test
    fun `PO-5b an erase of an enabled SDK leaves no opt-out behind`() = runTest {
        launch()
        EspressoNotify.wipeLocalData(context)

        launch()

        EspressoNotify.devices.register()
        assertEquals(listOf("/v1/devices/register"), paths())
    }

    @Test
    fun `PO-6 the opt-out is an entry of the SDK store and works with requireConsent too`() = runTest {
        launch(requireConsent = true)
        EspressoNotify.setConsentGiven(true)
        EspressoNotify.disableSDK()

        assertEquals("true", SharedPreferencesSecureStore(context).get(SecureStore.KEY_SDK_DISABLED))
        launch(requireConsent = true)
        assertRefused("register") { EspressoNotify.devices.register() }

        EspressoNotify.enableSDK()
        EspressoNotify.setConsentGiven(true)
        EspressoNotify.devices.register()
        assertEquals(listOf("/v1/devices/register"), paths())
    }
}

// feature: privacy.disable-sdk
