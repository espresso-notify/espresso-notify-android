@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.core

import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.device.DeviceIdentityManager
import com.espressonotify.android.events.EventQueue
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.storage.AesGcmCipher
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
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
import javax.crypto.spec.SecretKeySpec

/**
 * NSDK-06 AC3 (G-S19, G-36): when `forgetDevice` or `wipeLocalData` completes, no identity, token or queued event
 * remains on the device. The device is filled through the SDK's own calls (register with a user and an identity token, identify, the
 * foreground status, the cached categories, consent) plus queue entries on disk, and then every file under the app's data
 * directory is scanned for the values that were put in.
 *
 *  ER-1  forgetDevice: the preference files are empty, the queue files are gone, no file holds any of the values.
 *  ER-2  forgetDevice with the identity token and the external id of the user: the same.
 *  ER-3  wipeLocalData alone leaves the same once its one erase request is answered 204, and the SDK forgets the user and the
 *        consent it held in memory.
 *  ER-4  forgetDevice answered 404: the same.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EraseCompletenessTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val testScope = TestScope(UnconfinedTestDispatcher())
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val prefsNames = listOf("espresso_notify_secure_store", "espresso_notify_secure_store_plain")

    private val token = "SENTINEL-FCM-TOKEN-erase-0123456789abcdef"
    private val userId = "sentinel-user-ana-erase"
    private val userName = "Sentinel Ana Erase"
    private val proof = "eyJhbGciOiJFUzI1NiIsImtpZCI6ImswMSJ9.eyJzdWIiOiJ1c2VyLTEwMDEifQ.ZXJhc2VUb2tlbg"
    private val signingSecret = "5ec7e75ec7e75ec7e75ec7e7deadbeefdeadbeefdeadbeef"
    private val deviceId = "sentinel-device-id-erase-0001"
    private val secrets get() = listOf(token, userId, userName, proof, signingSecret, deviceId)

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
                    return answers.poll() ?: when (request.path) {
                        "/v1/notifications/categories" -> MockResponse().setResponseCode(200).setBody(ContractFixtures.response("categories_response").body)
                        else -> MockResponse().setResponseCode(204)
                    }
                }
            }
            it.start()
        }
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { token }
        EventQueue(context).clear()
        SharedPreferencesSecureStore(context).wipe()
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        EventQueue(context).clear()
        server.shutdown()
    }

    /** Fills the device through the SDK, then puts events with the same values in the queue file. */
    private suspend fun fillTheDevice() {
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_erase", baseUrl = server.url("/").toString().trimEnd('/'), requireConsent = true, autoTrack = true),
            testScope,
        )
        EspressoNotify.setConsentGiven(true)
        answers.add(MockResponse().setResponseCode(200).setBody("""{"success":true,"id":1,"user_id":1,"signing_secret":"$signingSecret"}"""))
        SharedPreferencesSecureStore(context).put("device_id", deviceId)
        EspressoNotify.devices.register(DeviceUser(userId, userName, proof))
        EspressoNotify.devices.identify(userId, userName, identityToken = proof)
        EspressoNotify.internalForegroundObserver!!.onStart()
        EspressoNotify.devices.registerCategories()

        // The offline queue, on disk, with a delivery event, a custom event and the lifecycle events that name a token and a user.
        val sealed = EventQueue(context, AesGcmCipher { SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES") })
        val now = System.currentTimeMillis()
        sealed.enqueue(EventQueue.Entry(8123, "opened", token, createdAt = now))
        sealed.enqueue(EventQueue.Entry(0, "order.completed", token, eventId = "6f1d2c3b-7a41-4c0e-8b55-2f6a9d0c1e44", createdAt = now))
        sealed.enqueue(EventQueue.Entry(0, "lifecycle:identity", token, eventId = "0a1b2c3d-0000-4000-8000-0000000000aa", path = "/v1/devices/lifecycle", kind = "identity", from = "", to = userId, externalId = userId, createdAt = now))
        sealed.enqueue(EventQueue.Entry(0, "lifecycle:subscription", token, eventId = "0a1b2c3d-0000-4000-8000-0000000000bb", path = "/v1/devices/lifecycle", kind = "subscription", from = token, to = "$token-2", createdAt = now))
        seen.clear()
    }

    private fun dataDir(): File = context.filesDir.parentFile!!

    private fun assertNothingLeft() {
        for (name in prefsNames) {
            assertEquals("preferences $name: ${context.getSharedPreferences(name, 0).all.keys}", emptyMap<String, Any?>(), context.getSharedPreferences(name, 0).all)
        }
        assertEquals("queue files: ${context.filesDir.list()?.toList()}", emptyList<String>(), context.filesDir.list()?.filter { it.startsWith("espresso_event_queue") })
        val leaks = dataDir().walkTopDown().filter { it.isFile }.flatMap { file ->
            val text = String(file.readBytes(), Charsets.ISO_8859_1)
            secrets.filter { text.contains(it) }.map { "${file.relativeTo(dataDir())} holds $it" }
        }.toList()
        assertEquals("values still on the device: $leaks", emptyList<String>(), leaks)
    }

    @Test
    fun `ER-1 forgetDevice leaves no identity, token, queued event or secret on the device`() = testScope.runTest {
        fillTheDevice()
        // the values really are on the device before the erase, or the scan proves nothing
        val before = dataDir().walkTopDown().filter { it.isFile }.joinToString("\n") { String(it.readBytes(), Charsets.ISO_8859_1) }
        assertTrue("token on the device", before.contains(token))
        assertTrue("user id on the device", before.contains(userId))
        assertTrue("signing secret on the device", before.contains(signingSecret))

        EspressoNotify.forgetDevice(context, identityToken = proof)

        assertNothingLeft()
        assertEquals(0, EspressoNotify.queueStats().pending)
        // the consent went with the erase, and so did the user the SDK held in memory
        try { EspressoNotify.getPreferences(); fail("consent must be asked again") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("setConsentGiven")) }
        EspressoNotify.setConsentGiven(true)
        try { EspressoNotify.getPreferences(); fail("the SDK must not remember the user") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("external id")) }
    }

    @Test
    fun `ER-2 forgetDevice with the identity token and the user leaves nothing either`() = testScope.runTest {
        fillTheDevice()

        EspressoNotify.forgetDevice(context, identityToken = proof, externalId = userId)

        assertNothingLeft()
    }

    @Test
    fun `ER-3 wipeLocalData alone clears the files and what the SDK holds in memory`() = testScope.runTest {
        fillTheDevice()

        EspressoNotify.wipeLocalData(context)
        EspressoNotify.settleDeviceErase()

        assertEquals("one request: the erase of the device (AD-298)", listOf("DELETE"), seen.map { it.method })
        assertNothingLeft()
        assertFalse("the consent held in memory is gone with the stored flag", EspressoNotify.capabilities()["consentGiven"] as Boolean)
    }

    @Test
    fun `ER-4 forgetDevice answered 404 leaves nothing`() = testScope.runTest {
        fillTheDevice()
        answers.add(ContractFixtures.response("error_404_unknown_device").toMockResponse())

        EspressoNotify.forgetDevice(context)

        assertNothingLeft()
        assertEquals("one DELETE", listOf("DELETE"), seen.map { it.method })
    }
}

// feature: privacy.erase
// feature: privacy.wipe-local-data
