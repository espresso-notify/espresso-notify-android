package com.espressonotify.android.device

import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.JsonAssertions.assertSameJson
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * NSDK-02 AC1 and NSDK-03 AC7 for the request body of `POST /v1/devices/register`: it is read against the
 * `register_request.json` fixture, which the backend generates from its own request struct (AD-208), so a field the SDK
 * invents or forgets fails here and not in production.
 *
 *  RC-1  The body of a register with a user, metadata and a signing key is the fixture, field by field (`sdk` included).
 *  RC-2  The sdk marker is `android-native`, the value the backend sends the data-only push to.
 *  RC-3  A register without user or signing key sends the fixture's required fields, `sdk` and the automatic `metadata`, nothing more.
 *
 * The one field of the fixture the SDK does not send is `carrier`: nothing in the library collects it yet (the TODO in
 * `DeviceRegistrar`), and the backend accepts its absence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceRegistrarContractTest {

    private lateinit var server: MockWebServer
    private lateinit var registrar: DeviceRegistrar
    private val fixtureText = ContractFixtures.request("register_request")
    private val fixture = JSONObject(fixtureText)

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        registrar = DeviceRegistrar(
            HttpTransport(baseUrl = server.url("/").toString().trimEnd('/'), projectId = "pk_live_contract", client = OkHttpClient()),
            InMemorySecureStore(),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true,"id":1,"user_id":0}"""))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun fixtureDeviceInfo() = DeviceInfo(
        appVersion = fixture.getString("app_version"),
        osVersion = fixture.getString("os_version"),
        timezone = fixture.getString("timezone"),
        language = fixture.getString("language"),
        deviceId = fixture.getString("device_id"),
        deviceBrand = fixture.getString("device_brand"),
        deviceModel = fixture.getString("device_model"),
    )

    private fun sent(): String = server.takeRequest().body.readUtf8()

    @Test
    fun `RC-1 a register with user, metadata and signing key sends the body of the fixture`() = runTest {
        val user = fixture.getJSONObject("user")
        val metadata = fixture.getJSONObject("metadata").let { m -> m.keys().asSequence().associateWith { m.get(it) } }

        registrar.register(
            pushToken = fixture.getString("pushToken"),
            deviceInfo = fixtureDeviceInfo(),
            provider = fixture.getString("provider"),
            userExternalId = user.getString("external_id"),
            userName = user.getString("name"),
            metadata = metadata,
            signingPublicKey = fixture.getString("signing_public_key"),
            signingKeyType = fixture.getString("signing_key_type"),
        )

        // The SDK merges the automatic fields under the app's keys (PAR-06); the fixture of the backend struct does not list them.
        val expected = ContractFixtures.withAutomaticMetadata(fixture)
        assertSameJson(expected.toString(), sent(), ignoring = setOf("carrier"))
    }

    @Test
    fun `RC-2 the sdk marker is android-native`() = runTest {
        registrar.register(pushToken = fixture.getString("pushToken"), deviceInfo = fixtureDeviceInfo())

        assertEquals("android-native", JSONObject(sent()).getString("sdk"))
        assertEquals("the fixture names the same marker", "android-native", fixture.getString("sdk"))
    }

    @Test
    fun `RC-3 a register without user, metadata or signing key sends only the required fields and sdk`() = runTest {
        registrar.register(pushToken = fixture.getString("pushToken"), deviceInfo = fixtureDeviceInfo())

        // The metadata object is always sent now: it holds the automatic fields (PAR-06).
        // `language` is the choice of the app (`setLanguage`), so a register without one has none.
        val optional = setOf("carrier", "user", "signing_public_key", "signing_key_type", "language")
        val expectedKeys = fixture.keys().asSequence().filter { it !in optional }.toSet()
        assertEquals(expectedKeys, JSONObject(sent()).keys().asSequence().toSet())
    }
}

// feature: registration.register
