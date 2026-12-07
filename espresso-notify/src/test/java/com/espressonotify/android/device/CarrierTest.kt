package com.espressonotify.android.device

import android.telephony.TelephonyManager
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * NSDK-03 AC7 (T92): `register` sends the `carrier` the device reports (the network operator name), and the field of the
 * `register_request.json` fixture, which the first version of the SDK ignored, is now part of the body.
 *
 *  CR-1  A register with a carrier sends the body of the fixture, every field of it.
 *  CR-2  The collector reads the operator name of the telephony service, trimmed and cut to the 80 characters the server keeps.
 *  CR-3  A device that reports no operator (empty name, no service) sends no `carrier`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CarrierTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val fixtureText = ContractFixtures.request("register_request")
    private val fixture = JSONObject(fixtureText)
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true,"id":1,"user_id":0}"""))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun telephony() = shadowOf(context.getSystemService(TelephonyManager::class.java))

    @Test
    fun `CR-1 register with a carrier sends every field of the fixture`() = runTest {
        val info = DeviceInfo(
            appVersion = fixture.getString("app_version"), osVersion = fixture.getString("os_version"), timezone = fixture.getString("timezone"),
            language = fixture.getString("language"), deviceId = fixture.getString("device_id"), carrier = fixture.getString("carrier"),
            deviceBrand = fixture.getString("device_brand"), deviceModel = fixture.getString("device_model"),
        )
        val user = fixture.getJSONObject("user")
        val metadata = fixture.getJSONObject("metadata").let { m -> m.keys().asSequence().associateWith { m.get(it) } }

        DeviceRegistrar(HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_carrier", OkHttpClient()), InMemorySecureStore()).register(
            pushToken = fixture.getString("pushToken"), deviceInfo = info, provider = fixture.getString("provider"),
            userExternalId = user.getString("external_id"), userName = user.getString("name"), metadata = metadata,
            signingPublicKey = fixture.getString("signing_public_key"), signingKeyType = fixture.getString("signing_key_type"),
        )

        // The SDK merges the automatic fields under the app's metadata (PAR-06).
        assertSameJson(ContractFixtures.withAutomaticMetadata(fixture).toString(), server.takeRequest().body.readUtf8())
    }

    @Test
    fun `CR-2 the collector reads the operator name, trimmed and cut to 80 characters`() {
        telephony().setNetworkOperatorName("  Example Mobile  ")
        assertEquals("Example Mobile", DeviceInfoCollector(context, InMemorySecureStore()).collect().carrier)

        telephony().setNetworkOperatorName("x".repeat(120))
        assertEquals(80, DeviceInfoCollector(context, InMemorySecureStore()).collect().carrier!!.length)
    }

    @Test
    fun `CR-3 a device with no operator sends no carrier`() = runTest {
        telephony().setNetworkOperatorName("")
        val info = DeviceInfoCollector(context, InMemorySecureStore()).collect()
        assertNull(info.carrier)

        DeviceRegistrar(HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_carrier", OkHttpClient()), InMemorySecureStore())
            .register(pushToken = fixture.getString("pushToken"), deviceInfo = info)
        assertFalse(JSONObject(server.takeRequest().body.readUtf8()).has("carrier"))
        assertNull(DeviceInfoCollector(null, InMemorySecureStore()).collect().carrier)
    }
}

// feature: metadata.carrier
