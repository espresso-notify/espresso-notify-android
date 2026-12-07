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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * NSDK-03 AC7 and NSDK-02 AC1 through the public facade: `register` and `identify` accept the `user` and `metadata` that the
 * backend accepts (`register_request.json` names them), and `register` marks the token as `android-native`.
 *
 *  RI-1  `register(user, metadata)` sends the user and the metadata of the fixture and the sdk marker.
 *  RI-2  A device registered with a user is that user afterwards: a `register()` without arguments carries it again.
 *  RI-3  `identify(externalId, name, metadata)` sends the metadata inside `user`, where the backend reads it.
 *  RI-4  `identify` of the user the device already is does nothing, unless it brings metadata.
 *  RI-5  `register()` without arguments sends no user and only the automatic metadata (PAR-06).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RegisterIdentifyPayloadTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())
    private val fixture = JSONObject(ContractFixtures.request("register_request"))
    private val fixtureUser = fixture.getJSONObject("user")
    private val fixtureMetadata: Map<String, Any?> =
        fixture.getJSONObject("metadata").let { m -> m.keys().asSequence().associateWith { m.get(it) } }

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-register-payload" }
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_register_payload", baseUrl = server.url("/").toString().trimEnd('/')),
            scope,
        )
        SharedPreferencesSecureStore(context).apply { remove("external_id"); put("push_token", "fcm-token-register-payload") }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        server.shutdown()
    }

    private fun ok() = server.enqueue(ContractFixtures.response("register_response").toMockResponse())

    private fun sent(): JSONObject = JSONObject(server.takeRequest().body.readUtf8())

    private fun user() = DeviceUser(fixtureUser.getString("external_id"), fixtureUser.getString("name"))

    @Test
    fun `RI-1 register with user and metadata sends both and the sdk marker`() = runTest {
        ok()
        EspressoNotify.devices.register(user(), fixtureMetadata)

        val body = sent()
        assertEquals(fixtureUser.getString("external_id"), body.getJSONObject("user").getString("external_id"))
        assertEquals(fixtureUser.getString("name"), body.getJSONObject("user").getString("name"))
        assertEquals(fixtureMetadata["plan"], body.getJSONObject("metadata").getString("plan"))
        assertEquals(fixture.getString("sdk"), body.getString("sdk"))
    }

    @Test
    fun `RI-2 a device registered with a user stays that user`() = runTest {
        ok(); EspressoNotify.devices.register(user())
        server.takeRequest()

        ok(); EspressoNotify.devices.register()

        assertEquals(fixtureUser.getString("external_id"), sent().getJSONObject("user").getString("external_id"))
    }

    @Test
    fun `RI-3 identify sends the metadata inside the user`() = runTest {
        ok(); server.enqueue(MockResponse().setResponseCode(204))
        EspressoNotify.devices.identify(fixtureUser.getString("external_id"), fixtureUser.getString("name"), fixtureMetadata)

        val body = sent()
        val user = body.getJSONObject("user")
        assertEquals(fixtureUser.getString("external_id"), user.getString("external_id"))
        assertEquals(fixtureMetadata["plan"], user.getJSONObject("metadata").getString("plan"))
        assertFalse("the metadata belongs to the user, not to the request", body.has("metadata"))
    }

    @Test
    fun `RI-4 identify of the same user is skipped without metadata and sent with it`() = runTest {
        ok(); server.enqueue(MockResponse().setResponseCode(204)) // identify, then its lifecycle event
        EspressoNotify.devices.identify("user-1001")
        assertEquals(2, server.requestCount)

        EspressoNotify.devices.identify("user-1001")
        assertEquals("same user, no metadata: nothing is sent", 2, server.requestCount)

        ok()
        EspressoNotify.devices.identify("user-1001", metadata = mapOf("plan" to "pro"))
        assertEquals("same user with metadata: one more request", 3, server.requestCount)
        server.takeRequest(); server.takeRequest()
        assertEquals("pro", sent().getJSONObject("user").getJSONObject("metadata").getString("plan"))
    }

    @Test
    fun `RI-5 register without arguments sends no user and only the automatic metadata`() = runTest {
        ok()
        EspressoNotify.devices.register()

        val body = sent()
        assertNull(body.optJSONObject("user"))
        // The test application has no version name, so `app_version` is left out (MD-4 of DeviceRegistrarMetadataTest).
        assertEquals(setOf("locale", "timezone", "os_version"), body.getJSONObject("metadata").keys().asSequence().toSet())
    }
}

// feature: registration.sdk-marker
