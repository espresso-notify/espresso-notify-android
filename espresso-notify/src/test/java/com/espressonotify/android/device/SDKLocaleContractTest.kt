// feature: metadata.language
// feature: metadata.override-locale
package com.espressonotify.android.device

import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * i18n-11-languages T47 (I18N-50, I18N-51): the Android SDK follows the language contract of the SDKs
 * (`i18n/sdk-locale-contract.json`, read here): `locale` is the language of the device, with its region, and goes in
 * `metadata.locale`; `language` is written only by the explicit choice of the app (`setLanguage`); the notification channel
 * takes its name and description from string resources the app can override. The wire names, the example and the status of the
 * rows come from the contract, so a change of the contract fails this test until the SDK follows it. The contract lives at the
 * root of the monorepo: a copy of this module taken out of it (the public mirror) skips the suite instead of failing.
 *
 *  LC-1  The contract names the wire fields this suite reads.
 *  LC-2  Every row of this SDK is ok.
 *  LC-3  A device in `pt-BR` sends `pt-BR` in `metadata.locale` and no top-level `language`.
 *  LC-4  A device whose region is another sends its language and region, never the region alone.
 *  LC-5  The language the app chose is the top-level `language`, and the locale stays the language of the device.
 *  LC-6  The resource names of the channel are the ones the contract lists, in the three files of the SDK.
 */
class SDKLocaleContractTest {

    private lateinit var contract: JSONObject
    private lateinit var server: MockWebServer
    private lateinit var registrar: DeviceRegistrar

    @Before
    fun setUp() {
        val file = listOf("../../i18n/sdk-locale-contract.json", "../i18n/sdk-locale-contract.json", "i18n/sdk-locale-contract.json")
            .map { File(it) }.firstOrNull { it.isFile }
        assumeTrue("i18n/sdk-locale-contract.json is not next to this module (it is out of the monorepo)", file != null)
        contract = JSONObject(file!!.readText())
        server = MockWebServer().also { it.start() }
        registrar = DeviceRegistrar(
            HttpTransport(baseUrl = server.url("/").toString().trimEnd('/'), projectId = "pk_live_locale_contract", client = OkHttpClient()),
            InMemorySecureStore(),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true,"id":1,"user_id":0}"""))
    }

    @After
    fun tearDown() {
        if (::server.isInitialized) server.shutdown()
    }

    private fun field(name: String) = contract.getJSONObject("fields").getJSONObject(name)
    private val row get() = contract.getJSONObject("sdks").getJSONObject("sdk-android")

    private fun info(language: String) =
        DeviceInfo(appVersion = "1.0.0", osVersion = "14", timezone = "UTC", language = language, deviceId = "device-1")

    private suspend fun registerBody(language: String, chosen: String? = null): JSONObject {
        registrar.register(pushToken = "fcm-token", deviceInfo = info(language), language = chosen)
        return JSONObject(server.takeRequest().body.readUtf8())
    }

    private fun value(body: JSONObject, wire: String): String? {
        var node: Any? = body
        for (part in wire.split(".")) node = (node as? JSONObject)?.opt(part)
        return node as? String
    }

    @Test
    fun `LC-1 the contract names the wire fields this suite reads`() {
        assertEquals("metadata.locale", field("locale").getString("wire"))
        assertEquals("language", field("language").getString("wire"))
        assertTrue(field("ownText").isNull("wire"))
        assertEquals("espresso_default_channel_name", field("channelStrings").getString("example"))
    }

    @Test
    fun `LC-2 every row of this SDK is ok`() {
        for (name in listOf("locale", "language", "ownText", "channelStrings")) {
            assertEquals("the row $name follows the contract", "ok", row.getJSONObject(name).getString("status"))
        }
    }

    @Test
    fun `LC-3 a pt-BR device sends pt-BR in metadata locale and no top-level language`() = runTest {
        val example = field("locale").getString("example")

        val body = registerBody(example)

        assertEquals(example, value(body, field("locale").getString("wire")))
        assertEquals(null, value(body, field("language").getString("wire")))
        assertFalse(body.has("language"))
    }

    @Test
    fun `LC-4 a device with another region sends its language and region, never the region alone`() = runTest {
        val body = registerBody("pt-US")

        assertEquals("pt-US", value(body, "metadata.locale"))
        assertFalse(body.toString().contains("\"US\""))
    }

    @Test
    fun `LC-5 the choice of the app is the top-level language and the locale stays the device`() = runTest {
        val body = registerBody("en-US", chosen = field("language").getString("example"))

        assertEquals(field("language").getString("example"), value(body, field("language").getString("wire")))
        assertEquals("en-US", value(body, field("locale").getString("wire")))
    }

    @Test
    fun `LC-6 the resource names of the channel are the contract ones, in the three files of the SDK`() {
        val res = listOf("src/main/res", "espresso-notify/src/main/res").map { File(it) }.first { it.isDirectory }
        val names = listOf(field("channelStrings").getString("example"), field("channelStrings").getString("rule").let { rule ->
            Regex("`(espresso_default_channel_description)`").find(rule)!!.groupValues[1]
        })
        for (folder in listOf("values", "values-pt-rBR", "values-es-rES")) {
            val text = File(res, "$folder/strings.xml").readText()
            for (name in names) assertTrue("$folder/strings.xml has $name", text.contains("name=\"$name\""))
        }
    }
}
