// feature: security.attestation
package com.espressonotify.android.core

import com.espressonotify.android.attest.IntegrityException
import com.espressonotify.android.attest.IntegrityFailure
import com.espressonotify.android.attest.IntegrityTokenSource
import com.espressonotify.android.attest.PlayIntegrityStandardProvider
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * native-parity-2026-12 T69 (NPA-19, decision Q13): `attestAfterRegister` runs the attestation once after a successful register.
 *
 *  AR-1  With the option on, a register is followed by one challenge and one verify; a second register sends no more
 *  AR-2  Off by default: a register sends no attestation request
 *  AR-3  With consent missing nothing is attested; after consent and a register it is
 *  AR-4  A disabled SDK attests nothing
 *  AR-5  A failure (server 401) does not throw out of register, logs one warning with the fixed code, and the next register tries again
 *  AR-6  A device that cannot attest (no Google Play) does not throw either
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AttestAfterRegisterTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())
    private val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile private var verifyStatus = 200
    private var tokenError: IntegrityException? = null

    private val source = object : IntegrityTokenSource {
        override suspend fun prepare(cloudProjectNumber: Long) = object : IntegrityTokenSource.TokenProvider {
            override suspend fun token(requestHash: String): String {
                tokenError?.let { throw it }
                return "integrity-token-example"
            }
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.body.readUtf8()
                val path = request.path.orEmpty()
                paths.add(path)
                return when {
                    path.endsWith("/v1/attest/challenge") -> MockResponse().setResponseCode(200).setBody("""{"challenge":"challenge-example"}""")
                    path.endsWith("/v1/attest/verify") ->
                        if (verifyStatus == 200) MockResponse().setResponseCode(200).setBody("""{"attested":true,"environment":"production"}""")
                        else MockResponse().setResponseCode(verifyStatus).setBody("""{"error":"attestation_failed","code":"attestation_failed"}""")
                    else -> MockResponse().setResponseCode(200).setBody("""{"success":true,"id":1,"user_id":0}""")
                }
            }
        }
        EspressoNotify.reset()
        SharedPreferencesSecureStore(context).wipe()
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.testPlayIntegrity = null
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        server.shutdown()
    }

    private fun start(attestAfterRegister: Boolean = true, requireConsent: Boolean = false) {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-attest-after" }
        EspressoNotify.testPlayIntegrity = PlayIntegrityStandardProvider(source, cloudProjectNumber = { 123456789012L })
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_attest_after",
                baseUrl = server.url("/").toString().trimEnd('/'),
                requireConsent = requireConsent,
                attestAfterRegister = attestAfterRegister,
                logLevel = LogLevel.VERBOSE,
            ),
            scope,
        )
    }

    private fun count(suffix: String) = paths.count { it.endsWith(suffix) }
    private fun warnings() = ShadowLog.getLogs().count { it.msg.contains("attestation_failed") }

    private fun settle() {
        scope.testScheduler.runCurrent()
        Thread.sleep(150)
    }

    @Test
    fun `AR-1 a register is followed by one attestation, a second register sends no more`() = runTest {
        start()
        EspressoNotify.devices.register()
        settle()
        assertEquals(1, count("/v1/attest/challenge"))
        assertEquals(1, count("/v1/attest/verify"))
        EspressoNotify.devices.register()
        settle()
        assertEquals(1, count("/v1/attest/challenge"))
        assertEquals(2, count("/v1/devices/register"))
    }

    @Test
    fun `AR-2 off by default a register sends no attestation request`() = runTest {
        start(attestAfterRegister = false)
        EspressoNotify.devices.register()
        settle()
        assertEquals(1, count("/v1/devices/register"))
        assertEquals(0, count("/v1/attest/challenge"))
        assertFalse(EspressoConfig("pk_x").attestAfterRegister)
    }

    @Test
    fun `AR-3 with consent missing nothing is attested, after consent and a register it is`() = runTest {
        start(requireConsent = true)
        runCatching { EspressoNotify.devices.register() }
        settle()
        assertEquals(0, count("/v1/attest/challenge"))
        EspressoNotify.setConsentGiven(true)
        settle()
        EspressoNotify.devices.register()
        settle()
        assertEquals(1, count("/v1/attest/challenge"))
    }

    @Test
    fun `AR-4 a disabled SDK attests nothing`() = runTest {
        start()
        EspressoNotify.disableSDK()
        runCatching { EspressoNotify.devices.register() }
        settle()
        assertEquals(0, count("/v1/attest/challenge"))
    }

    @Test
    fun `AR-5 a failure does not throw, logs one warning and the next register tries again`() = runTest {
        verifyStatus = 401
        start()
        EspressoNotify.devices.register()
        settle()
        assertEquals(1, count("/v1/attest/verify"))
        assertEquals(1, warnings())
        verifyStatus = 200
        EspressoNotify.devices.register()
        settle()
        assertEquals(2, count("/v1/attest/verify"))
        assertEquals(1, warnings())
        assertTrue(ShadowLog.getLogs().none { it.msg.contains("integrity-token-example") })
    }

    @Test
    fun `AR-6 a device that cannot attest does not throw out of register`() = runTest {
        tokenError = IntegrityException(IntegrityFailure.UNAVAILABLE, "-1")
        start()
        EspressoNotify.devices.register()
        settle()
        assertEquals(1, count("/v1/devices/register"))
        assertEquals(1, warnings())
    }
}
