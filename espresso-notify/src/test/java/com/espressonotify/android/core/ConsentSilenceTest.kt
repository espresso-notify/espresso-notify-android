@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.core

import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.device.InMemorySecureStore
import com.espressonotify.android.events.EventQueue
import com.espressonotify.android.events.EventQueueWorker
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.notifications.EspressoForegroundObserver
import com.espressonotify.android.notifications.LifecycleRecorder
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * NSDK-06 AC2: while consent is not given the SDK sends no request and keeps nothing but the consent flag. The run below calls
 * everything the app and the OS can call, with `requireConsent = true`, request signing on and `autoTrack` on, and then reads
 * what the SDK left on the device.
 *
 *  CS-1  Nothing reaches the server, nothing is written to the store, the queue or WorkManager; the calls that throw throw.
 *  CS-2  Once consent is given, what waited goes out (so CS-1 exercised real calls).
 *  CS-3  The foreground duties send and store nothing while consent is missing, and run again when it is given.
 *  CS-4  `disableSDK` silences the foreground duties too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConsentSilenceTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()
    private val testScope = TestScope(UnconfinedTestDispatcher())
    private val prefsNames = listOf("espresso_notify_secure_store", "espresso_notify_secure_store_plain")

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
        // The signer fails closed with no key, and Robolectric has no Keystore: it gets a software key (the requests are signed).
        val softwareKey = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair().private
        EspressoNotify.testSigningKey = { softwareKey }
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-silence" }
        EventQueue(context).clear()
        SharedPreferencesSecureStore(context).wipe()
        prefsNames.forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        EventQueue(context).clear()
        server.shutdown()
    }

    private fun initialize(requireConsent: Boolean) = EspressoNotify.initialize(
        context,
        EspressoConfig(
            projectId = "pk_live_silence", baseUrl = server.url("/").toString().trimEnd('/'),
            requireConsent = requireConsent, signingEnabled = true, autoTrack = true,
        ),
        testScope,
    )

    private fun settle() = Thread.sleep(400)
    private fun stored(): Map<String, *> = prefsNames.flatMap { context.getSharedPreferences(it, 0).all.entries }.associate { it.key to it.value }
    private fun filesOfTheSdk(): List<String> = (context.filesDir.list()?.toList().orEmpty()).filter { it.startsWith("espresso_") }

    private suspend fun throwsIllegalState(block: suspend () -> Unit): Boolean = try { block(); false } catch (_: IllegalStateException) { true }

    @Test
    fun `CS-1 no request and nothing stored while consent is missing`() = runTest {
        initialize(requireConsent = true)

        EspressoNotify.internalForegroundObserver!!.onStart()
        EspressoNotify.devices.trackOpen(1); EspressoNotify.devices.trackClick(2); EspressoNotify.trackConversion("3")
        EspressoNotify.devices.trackAppOpened(); EspressoNotify.devices.recordLifecycle("identity", "a", "b")
        EspressoNotify.devices.registerCategories()
        EspressoNotify.trackEvent("signed_up"); EspressoNotify.trackConversion("55")
        EspressoNotify.onNewToken("rotated-fcm-token")
        EspressoNotify.flush()
        assertTrue("register throws", throwsIllegalState { EspressoNotify.devices.register() })
        assertTrue("identify throws", throwsIllegalState { EspressoNotify.devices.identify("user-1") })
        assertTrue("unregister throws", throwsIllegalState { EspressoNotify.devices.unregister() })
        assertTrue("updateMetadata throws", throwsIllegalState { EspressoNotify.devices.updateMetadata(mapOf("a" to "b")) })
        assertTrue("getPreferences throws", throwsIllegalState { EspressoNotify.getPreferences("user-1") })
        assertTrue("setPreferences throws", throwsIllegalState { EspressoNotify.setPreferences(mapOf("a" to true), "user-1") })
        settle()

        assertEquals("requests that reached the server", 0, seen.size)
        assertEquals("what the store holds: ${stored().keys}", emptyMap<String, Any>(), stored())
        assertEquals(0, EventQueue(context).size())
        assertEquals("files of the SDK: ${filesOfTheSdk()}", emptyList<String>(), filesOfTheSdk())
        assertTrue("no drain is scheduled", WorkManager.getInstance(context).getWorkInfosByTag(EventQueueWorker.TAG).get().isEmpty())
    }

    @Test
    fun `CS-2 when consent is given what waited goes out and only the consent flag is added to the store`() = runTest {
        initialize(requireConsent = true)
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-silence")
        EspressoNotify.devices.trackOpen(1)
        EspressoNotify.trackEvent("signed_up")
        settle()
        assertEquals(0, seen.size)

        EspressoNotify.setConsentGiven(true)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (seen.size < 2 && System.nanoTime() < deadline) Thread.sleep(10)

        assertEquals(setOf("opened", "signed_up"), seen.map { org.json.JSONObject(it.body.clone().readUtf8()).getString("event") }.toSet())
        assertTrue(stored().containsKey("consent_given"))
    }

    @Test
    fun `CS-3 the foreground duties send and store nothing while consent is missing and run once it is given`() = runTest {
        val store = InMemorySecureStore().apply { put("push_token", "fcm-token-silence"); put("perm_status", "denied") }
        var allowed = false
        val observer = EspressoForegroundObserver(
            permissionStatusProvider = { PermissionStatus.GRANTED },
            store = store,
            recorder = LifecycleRecorder(HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_silence", OkHttpClient()), store),
            isConsentGranted = { allowed },
            coroutineScope = TestScope(UnconfinedTestDispatcher()),
        )

        observer.onStart()
        settle()
        assertEquals("no lifecycle event", 0, seen.size)
        assertEquals("the baseline is untouched", "denied", store.get("perm_status"))

        allowed = true
        observer.onStart()
        settle()
        assertEquals("the permission change is reported", 1, seen.count { it.path == "/v1/devices/lifecycle" })
        assertEquals("granted", store.get("perm_status"))
    }

    @Test
    fun `CS-4 disableSDK silences the foreground duties`() = runTest {
        initialize(requireConsent = false)
        EspressoNotify.disableSDK()

        EspressoNotify.internalForegroundObserver!!.onStart()
        settle()

        assertEquals(0, seen.size)
        assertFalse(stored().containsKey("perm_status"))
    }
}
