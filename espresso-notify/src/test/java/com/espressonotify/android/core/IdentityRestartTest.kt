package com.espressonotify.android.core

import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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

/**
 * NSDK-03 AC1 and G-S20 through the public facade: after `identify`, `register` carries the user (it used to read an identity
 * manager that `identify` never updated), and after a restart of the SDK the user and the device id are still there before any
 * call is made.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IdentityRestartTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-restart" }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        server.shutdown()
    }

    private fun start() {
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_restart", baseUrl = server.url("/").toString().trimEnd('/')),
            scope,
        )
    }

    private fun ok() = server.enqueue(ContractFixtures.response("register_response").toMockResponse())

    @Test
    fun `register after identify carries the identified user`() = runTest {
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-restart")
        start()
        ok() // identify
        server.enqueue(MockResponse().setResponseCode(204)) // lifecycle
        EspressoNotify.devices.identify("user-1001", "Ana Example")
        server.takeRequest(); server.takeRequest()

        ok() // register
        EspressoNotify.devices.register()

        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("user-1001", body.getJSONObject("user").getString("external_id"))
    }

    @Test
    fun `after a restart register still carries the user and the same device id`() = runTest {
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-restart")
        start()
        ok(); server.enqueue(MockResponse().setResponseCode(204))
        EspressoNotify.devices.identify("user-1001")
        server.takeRequest(); server.takeRequest()
        ok()
        EspressoNotify.devices.register()
        val before = JSONObject(server.takeRequest().body.readUtf8())

        EspressoNotify.reset() // the process ends
        start()              // and starts again
        ok()
        EspressoNotify.devices.register()

        val after = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("user-1001", after.getJSONObject("user").getString("external_id"))
        assertEquals(before.getString("device_id"), after.getString("device_id"))
    }

    @Test
    fun `after a restart the same user is not identified again`() = runTest {
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-restart")
        start()
        ok(); server.enqueue(MockResponse().setResponseCode(204))
        EspressoNotify.devices.identify("user-1001")
        val sent = server.requestCount

        EspressoNotify.reset()
        start()
        EspressoNotify.devices.identify("user-1001")

        assertEquals(sent, server.requestCount)
    }

    @Test
    fun `a first start has no user`() = runTest {
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-restart")
        SharedPreferencesSecureStore(context).remove("external_id")
        start()
        ok()
        EspressoNotify.devices.register()

        assertNull(JSONObject(server.takeRequest().body.readUtf8()).optJSONObject("user"))
    }
}
