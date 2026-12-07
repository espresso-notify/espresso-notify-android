package com.espressonotify.android.core

import com.espressonotify.android.device.DeviceInfo
import com.espressonotify.android.device.DeviceIdentityManager
import com.espressonotify.android.device.InMemorySecureStore
import com.espressonotify.android.testing.ParityConstants
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.messaging.TokenRotationHandler
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.transport.EspressoHttpException
import com.espressonotify.android.transport.HttpTransport
import com.espressonotify.android.transport.RetryPolicy
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

/**
 * NSDK-03 AC5 through the public facade and the token rotation: `register` and `identify` retry a failure that can pass,
 * with the answers of the contract fixtures (a 429 with `Retry-After`, a 403 identity refusal), and give up on one that
 * cannot. The retry rules themselves are in [com.espressonotify.android.transport.RetryTest].
 *
 *  RR-1  register answered 503, 503, 200: three requests, and the call returns.
 *  RR-2  register answered 429 with `Retry-After: 30`: the wait before the second try honors it.
 *  RR-3  register answered 403: one request, a typed error.
 *  RR-4  register answered 500 every time: six requests, then a typed error.
 *  RR-5  identify answered 500, 200: two identify requests, and the call returns.
 *  RR-6  identify answered 403 `identity_verification_failed`: one request, a typed error.
 *  RR-7  a token rotation retries its register and its identify.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RegisterRetryTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())
    private val answers = ConcurrentHashMap<String, ConcurrentLinkedQueue<MockResponse>>()
    private val counts = ConcurrentHashMap<String, Int>()
    private val waits = mutableListOf<Long>()

    @Before
    fun setUp() {
        server = MockWebServer().also {
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path!!
                    counts.merge(path, 1, Int::plus)
                    return answers[path]?.poll() ?: if (path == "/v1/devices/register") {
                        ContractFixtures.response("register_response").toMockResponse()
                    } else {
                        MockResponse().setResponseCode(200).setBody("""{"success":true}""")
                    }
                }
            }
            it.start()
        }
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-retry" }
        EspressoNotify.testRetryPolicy = RetryPolicy(sleep = { synchronized(waits) { waits.add(it) } })
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_retry", baseUrl = server.url("/").toString().trimEnd('/'), autoTrack = false),
            scope,
        )
        SharedPreferencesSecureStore(context).apply { remove("external_id"); put("push_token", "fcm-token-retry") }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        server.shutdown()
    }

    private fun answer(path: String, vararg responses: MockResponse) {
        answers.getOrPut(path) { ConcurrentLinkedQueue() }.addAll(responses)
    }

    private fun failure(status: Int) = MockResponse().setResponseCode(status).setBody("""{"error":"x"}""")
    private fun count(path: String) = counts[path] ?: 0

    @Test
    fun `RR-1 register answered 503 twice then 200 is sent three times and returns`() = runTest {
        answer("/v1/devices/register", failure(503), failure(503))

        EspressoNotify.devices.register()

        assertEquals(3, count("/v1/devices/register"))
        assertEquals(2, waits.size)
    }

    @Test
    fun `RR-2 a 429 with Retry-After makes the next try wait what the server asked`() = runTest {
        answer("/v1/devices/register", ContractFixtures.response("error_429_retry_after").toMockResponse())

        EspressoNotify.devices.register()

        assertEquals(2, count("/v1/devices/register"))
        assertEquals(1, waits.size)
        assertTrue("waited ${waits[0]} ms for a Retry-After of 30 s", waits[0] in 30_000L..37_500L)
    }

    @Test
    fun `RR-3 register answered 403 is sent once and raises a typed error`() = runTest {
        answer("/v1/devices/register", ContractFixtures.response("error_403_identity").toMockResponse())

        try {
            EspressoNotify.devices.register()
            fail("must throw")
        } catch (e: EspressoHttpException) {
            assertEquals(403, e.status)
            assertEquals("identity_verification_failed", e.code)
        }
        assertEquals(1, count("/v1/devices/register"))
        assertTrue(waits.isEmpty())
    }

    @Test
    fun `RR-4 register answered 500 every time is sent six times and then raises a typed error`() = runTest {
        answer("/v1/devices/register", *Array(10) { failure(500) })

        try {
            EspressoNotify.devices.register()
            fail("must throw")
        } catch (e: EspressoHttpException) {
            assertEquals(500, e.status)
        }
        // sdk-parity T48: the number of tries is read from the shared constants (retry.attempts is 6), not a literal.
        val attempts = ParityConstants.int("retry.attempts")
        assertEquals(attempts, count("/v1/devices/register"))
        assertEquals(attempts - 1, waits.size)
    }

    @Test
    fun `RR-5 identify answered 500 then 200 is sent twice and returns`() = runTest {
        answer("/v1/devices/identify", failure(500))

        EspressoNotify.devices.identify("user-1001", "Ana Example")

        assertEquals(2, count("/v1/devices/identify"))
    }

    @Test
    fun `RR-6 identify answered 403 identity_verification_failed is sent once and raises a typed error`() = runTest {
        answer("/v1/devices/identify", ContractFixtures.response("error_403_identity").toMockResponse())

        try {
            EspressoNotify.devices.identify("user-1001", "Ana Example")
            fail("must throw")
        } catch (e: EspressoHttpException) {
            assertEquals(403, e.status)
        }
        assertEquals(1, count("/v1/devices/identify"))
    }

    @Test
    fun `RR-7 a token rotation retries its register and its identify`() = runTest {
        answer("/v1/devices/register", failure(502))
        answer("/v1/devices/identify", failure(503))
        val store = InMemorySecureStore().apply {
            put("push_token", "old-token")
            put(DeviceIdentityManager.KEY_EXTERNAL_ID, "user-1001")
        }
        val info = DeviceInfo(appVersion = "1.0", osVersion = "14", timezone = "UTC", language = "en", deviceId = "device-1")

        TokenRotationHandler(
            transport = HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_retry", OkHttpClient()),
            store = store,
            deviceInfo = { info },
            retry = RetryPolicy(sleep = { }),
        ).onNewToken("new-token")

        assertEquals(2, count("/v1/devices/register"))
        assertEquals(2, count("/v1/devices/identify"))
        assertEquals("new-token", store.get("push_token"))
        assertEquals(1, count("/v1/devices/lifecycle"))
    }
}

// feature: queue.retry
