@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.core

import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.events.EventQueue
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * NSDK-03 AC3 (T100, parity with iOS T64): a push token FCM hands over while `requireConsent` is on and consent is missing is
 * held in memory, nothing is stored or sent, and `setConsentGiven(true)` registers it in the same session.
 *
 *  CT-1  Token before consent: nothing is sent or stored; consent given: one register with that token, then it is stored.
 *  CT-2  No token held: consent given registers nothing.
 *  CT-3  Several tokens before consent: the newest is the one registered, once.
 *  CT-4  Consent given again registers nothing more.
 *  CT-5  Consent given while the SDK is disabled registers nothing; `enableSDK()` registers the held token.
 *  CT-6  An erase drops the held token.
 *  CT-7  A token that arrives when consent is already given registers at once and holds nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConsentTokenRegistrationTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()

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
        SharedPreferencesSecureStore(context).remove("consent_given")
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_consent_token", baseUrl = server.url("/").toString().trimEnd('/'),
                requireConsent = true, autoTrack = false,
            ),
            TestScope(UnconfinedTestDispatcher()),
        )
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EventQueue(context).clear()
        SharedPreferencesSecureStore(context).wipe()
        SharedPreferencesSecureStore(context).remove(SecureStore.KEY_SDK_DISABLED)
        server.shutdown()
    }

    private fun registers(): List<RecordedRequest> = seen.filter { it.path == "/v1/devices/register" }

    private fun settle() = Thread.sleep(400)

    private fun awaitRegisters(count: Int) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (registers().size < count && System.nanoTime() < deadline) Thread.sleep(10)
        settle()
    }

    private fun token(request: RecordedRequest) = JSONObject(request.body.clone().readUtf8()).getString("pushToken")

    private fun storedToken() = SharedPreferencesSecureStore(context).get("push_token")

    @Test
    fun `CT-1 a token before consent is held and registered when consent is given`() {
        EspressoNotify.onNewToken("fcm-token-before-consent")
        settle()
        assertEquals("nothing is sent before consent", 0, seen.size)
        assertNull("and nothing is stored", storedToken())

        EspressoNotify.setConsentGiven(true)
        awaitRegisters(1)

        assertEquals("exactly one register", 1, registers().size)
        assertEquals("fcm-token-before-consent", token(registers().single()))
        assertEquals("the token is stored once the server has it", "fcm-token-before-consent", storedToken())
    }

    @Test
    fun `CT-2 with no token held consent registers nothing`() {
        EspressoNotify.setConsentGiven(true)
        settle()

        assertEquals(0, registers().size)
        assertNull(storedToken())
    }

    @Test
    fun `CT-3 the newest of several tokens is the one registered, once`() {
        EspressoNotify.onNewToken("fcm-token-first")
        EspressoNotify.onNewToken("fcm-token-second")
        settle()

        EspressoNotify.setConsentGiven(true)
        awaitRegisters(1)

        assertEquals(1, registers().size)
        assertEquals("fcm-token-second", token(registers().single()))
    }

    @Test
    fun `CT-4 consent given again registers nothing more`() {
        EspressoNotify.onNewToken("fcm-token-before-consent")
        EspressoNotify.setConsentGiven(true)
        awaitRegisters(1)

        EspressoNotify.setConsentGiven(true)
        settle()

        assertEquals(1, registers().size)
    }

    @Test
    fun `CT-5 consent given while the SDK is disabled registers nothing and enableSDK registers the held token`() {
        EspressoNotify.onNewToken("fcm-token-before-consent")
        EspressoNotify.disableSDK()

        EspressoNotify.setConsentGiven(true)
        settle()
        assertEquals("a disabled SDK registers nothing", 0, registers().size)

        EspressoNotify.enableSDK()
        awaitRegisters(1)

        assertEquals(1, registers().size)
        assertEquals("fcm-token-before-consent", token(registers().single()))
    }

    @Test
    fun `CT-6 an erase drops the held token`() {
        EspressoNotify.onNewToken("fcm-token-before-consent")

        EspressoNotify.wipeLocalData(context)
        EspressoNotify.setConsentGiven(true)
        settle()

        assertEquals(0, registers().size)
    }

    @Test
    fun `CT-7 a token that arrives with consent given registers at once`() {
        EspressoNotify.setConsentGiven(true)

        EspressoNotify.onNewToken("fcm-token-after-consent")
        awaitRegisters(1)

        assertEquals(1, registers().size)
        assertEquals("fcm-token-after-consent", token(registers().single()))
        EspressoNotify.setConsentGiven(true)
        settle()
        assertEquals("and nothing was held for later", 1, registers().size)
    }
}

// feature: privacy.consent
