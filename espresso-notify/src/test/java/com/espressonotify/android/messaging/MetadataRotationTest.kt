package com.espressonotify.android.messaging

import com.espressonotify.android.device.DeviceIdentityManager
import com.espressonotify.android.device.DeviceInfo
import com.espressonotify.android.device.DeviceRegistrar
import com.espressonotify.android.device.InMemorySecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.JsonAssertions.assertSameJson
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * PAR-11, SDK half: the app's metadata survives a token rotation. A recording fake server keeps what the backend keeps (a
 * `PUT /v1/devices/metadata` replaces the object; a register of a `device_id` it already holds merges the incoming metadata per
 * top-level key and removes a key sent as null, PAR-07, PAR-08), so the SDK's rotation request must carry the `device_id` of the
 * registration and nothing that would erase an app key.
 *
 * feature: metadata.register-merge
 *
 *  MR-1  register, `updateMetadata`, then a token rotation: the stored metadata still holds every `updateMetadata` key.
 *  MR-2  The rotation request carries the `device_id` of the first register, a new `pushToken`, and in `metadata` only the
 *        automatic fields: no app key, and no value sent as null.
 *  MR-3  The `updateMetadata` request is the body of the `metadata_update` fixture (the replace call is not changed).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MetadataRotationTest {

    private val registerFixture = JSONObject(ContractFixtures.request("register_android_auto_metadata"))
    private val updateFixtureText = ContractFixtures.request("metadata_update")
    private val updateFixture = JSONObject(updateFixtureText)
    private val oldToken = updateFixture.getString("push_token")
    private val newToken = "fcm-token-after-rotation"
    private val deviceId = registerFixture.getString("device_id")

    private lateinit var server: MockWebServer
    private lateinit var store: InMemorySecureStore
    private val registers = mutableListOf<JSONObject>()
    private val updates = mutableListOf<String>()

    /** What the fake backend holds per `device_id`: the metadata object of the device's latest record. */
    private val stored = HashMap<String, JSONObject>()

    @Before
    fun setUp() {
        store = InMemorySecureStore()
        server = MockWebServer().also {
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body.readUtf8()
                    when (request.path) {
                        "/v1/devices/register" -> synchronized(this@MetadataRotationTest) {
                            val incoming = JSONObject(body)
                            registers.add(incoming)
                            val kept = stored[incoming.getString("device_id")] ?: JSONObject()
                            val next = JSONObject(kept.toString())
                            incoming.optJSONObject("metadata")?.let { meta ->
                                meta.keys().forEach { key -> if (meta.isNull(key)) next.remove(key) else next.put(key, meta.get(key)) }
                            }
                            stored[incoming.getString("device_id")] = next
                        }
                        "/v1/devices/metadata" -> synchronized(this@MetadataRotationTest) {
                            updates.add(body)
                            stored[deviceId] = JSONObject(body).getJSONObject("metadata")
                        }
                    }
                    return when (request.path) {
                        "/v1/devices/register" -> ContractFixtures.response("register_response").toMockResponse()
                        else -> MockResponse().setResponseCode(200).setBody("""{"success":true}""")
                    }
                }
            }
            it.start()
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val transport by lazy { HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_metadata_rotation", OkHttpClient()) }

    private fun deviceInfo() = DeviceInfo(
        appVersion = registerFixture.getString("app_version"),
        osVersion = registerFixture.getString("os_version"),
        timezone = registerFixture.getString("timezone"),
        language = registerFixture.getString("language"),
        deviceId = deviceId,
    )

    private fun handler() = TokenRotationHandler(
        transport = transport,
        store = store,
        deviceInfo = ::deviceInfo,
        signingPublicKey = { null },
        isAllowed = { true },
    )

    /** Register with `plan`, replace the metadata with the fixture's, rotate the token. */
    private suspend fun registerUpdateRotate() {
        DeviceRegistrar(transport, store).register(pushToken = oldToken, deviceInfo = deviceInfo(), metadata = mapOf("plan" to "pro"))
        DeviceIdentityManager(transport, store).updateMetadata(mapOf("plan" to "pro", "tier" to "gold"))
        handler().onNewToken(newToken)
    }

    @Test
    fun `MR-1 the metadata of updateMetadata is still stored after the token rotates`() = runTest {
        registerUpdateRotate()

        val metadata = stored.getValue(deviceId)
        assertEquals("pro", metadata.getString("plan"))
        assertEquals("gold", metadata.getString("tier"))
        assertEquals("the automatic fields are refreshed, not lost", registerFixture.getString("timezone"), metadata.getString("timezone"))
    }

    @Test
    fun `MR-2 the rotation request carries the device id and only the automatic metadata, no null`() = runTest {
        registerUpdateRotate()

        assertEquals("one register and one rotation", 2, registers.size)
        val rotation = registers.last()
        assertEquals(newToken, rotation.getString("pushToken"))
        assertEquals(deviceId, rotation.getString("device_id"))
        val metadata = rotation.getJSONObject("metadata")
        assertEquals(setOf("locale", "timezone", "app_version", "os_version"), metadata.keys().asSequence().toSet())
        assertFalse("no app key travels on a rotation", metadata.has("plan") || metadata.has("tier"))
        assertTrue("no automatic key is sent as null", metadata.keys().asSequence().none { metadata.isNull(it) })
    }

    @Test
    fun `MR-3 the updateMetadata request is the body of the fixture`() = runTest {
        registerUpdateRotate()

        assertEquals(1, updates.size)
        assertSameJson(updateFixtureText, updates.single())
    }
}
