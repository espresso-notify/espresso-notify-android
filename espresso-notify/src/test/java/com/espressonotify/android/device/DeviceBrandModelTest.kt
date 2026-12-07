package com.espressonotify.android.device

import android.os.Build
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * device-model-2026-11 (COLL-04, DVM-07): the Android SDK tells the server which phone the user has.
 *
 *  BM-1  a register carries the brand and the model of the device, top-level, beside app_version and os_version.
 *  BM-2  the text of the brand and of the model is trimmed and single-spaced; a text with nothing in it is not sent.
 *  BM-3  the collector reads the manufacturer and the model of the device.
 *  BM-4  a device that reports neither sends neither field.
 *  BM-5  the personal name the person gave the device is never read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceBrandModelTest {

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

    private fun registrar() = DeviceRegistrar(
        HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_brand_model", OkHttpClient()),
        InMemorySecureStore(),
    )

    private fun sent(): String = server.takeRequest().body.readUtf8()

    @Test
    fun `BM-1 a register carries the brand and the model of the device`() = runTest {
        val info = DeviceInfo(
            appVersion = fixture.getString("app_version"), osVersion = fixture.getString("os_version"),
            timezone = fixture.getString("timezone"), language = fixture.getString("language"),
            deviceId = fixture.getString("device_id"),
            deviceBrand = fixture.getString("device_brand"), deviceModel = fixture.getString("device_model"),
        )
        val user = fixture.getJSONObject("user")
        val metadata = fixture.getJSONObject("metadata").let { m -> m.keys().asSequence().associateWith { m.get(it) } }

        registrar().register(
            pushToken = fixture.getString("pushToken"), deviceInfo = info, provider = fixture.getString("provider"),
            userExternalId = user.getString("external_id"), userName = user.getString("name"), metadata = metadata,
            signingPublicKey = fixture.getString("signing_public_key"), signingKeyType = fixture.getString("signing_key_type"),
        )

        val body = sent()
        val json = JSONObject(body)
        assertEquals("Samsung", json.getString("device_brand"))
        assertEquals("Galaxy S23", json.getString("device_model"))
        // The fields travel top-level, beside the version of the system.
        assertEquals(fixture.getString("os_version"), json.getString("os_version"))
        // And the body is the fixture, field by field.
        assertSameJson(
            ContractFixtures.withAutomaticMetadata(fixture).toString(),
            body,
            ignoring = setOf("carrier"),
        )
    }

    @Test
    fun `BM-2 the text of the brand and of the model is trimmed and single-spaced`() {
        assertEquals("Samsung Galaxy", DeviceInfoCollector.normalizeDeviceText("  Samsung   Galaxy  "))
        assertEquals("Galaxy S23", DeviceInfoCollector.normalizeDeviceText("Galaxy S23"))
        assertEquals("Galaxy S23", DeviceInfoCollector.normalizeDeviceText("Galaxy\nS23"))
        assertNull("a text with nothing in it is not sent", DeviceInfoCollector.normalizeDeviceText("   "))
        assertNull("no text at all is not sent", DeviceInfoCollector.normalizeDeviceText(null))
    }

    @Test
    fun `BM-3 the collector reads the manufacturer and the model of the device`() {
        val info = DeviceInfoCollector(context, InMemorySecureStore()).collect()

        val manufacturer = DeviceInfoCollector.normalizeDeviceText(Build.MANUFACTURER)
        val model = DeviceInfoCollector.normalizeDeviceText(Build.MODEL)
        assertEquals(manufacturer, info.deviceBrand)
        assertEquals(model, info.deviceModel)
        assertTrue("the test device reports a brand", manufacturer != null)
    }

    @Test
    fun `BM-4 a device that reports neither sends neither field`() = runTest {
        val info = DeviceInfo(
            appVersion = fixture.getString("app_version"), osVersion = fixture.getString("os_version"),
            timezone = fixture.getString("timezone"), language = fixture.getString("language"),
            deviceId = fixture.getString("device_id"),
        )

        registrar().register(pushToken = fixture.getString("pushToken"), deviceInfo = info)

        val body = JSONObject(sent())
        assertFalse(body.has("device_brand"))
        assertFalse(body.has("device_model"))
    }

    @Test
    fun `BM-5 the personal name of the device is never read`() {
        val sources = File("src/main/java/com/espressonotify/android")
        val files = sources.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("the sources of the SDK are there", files.isNotEmpty())

        val offenders = files.filter { file ->
            val text = file.readText().replace(Regex("""/\*[\s\S]*?\*/"""), "").replace(Regex("""//[^\n]*"""), "")
            text.contains("DEVICE_NAME") || text.contains("deviceName")
        }.map { it.path }

        assertEquals("the personal name of the device is never read", emptyList<String>(), offenders)
    }
}

// feature: devices.brand-model
