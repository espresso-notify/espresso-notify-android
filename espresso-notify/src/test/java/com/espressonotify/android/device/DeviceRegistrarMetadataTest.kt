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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * PAR-06: a register sends `locale`, `timezone`, `app_version` and `os_version` inside the `metadata` object, with the app's own
 * keys merged on top, as the other SDKs do. The expected body is the contract fixture `register_android_auto_metadata.json`.
 *
 * feature: metadata.auto-fields
 *
 *  MD-1  The body of a register with the app key `plan` is the fixture (the `sdk` marker is covered by RC-2).
 *  MD-2  An app key wins over an automatic key of the same name.
 *  MD-3  A register with no app metadata sends the four automatic fields, and the top-level fields stay.
 *  MD-4  An unknown app version leaves `app_version` out of the metadata.
 *  MD-5  An app key whose value is null is sent as null (the server removes the key).
 *  MD-6  A merged object of exactly 4096 bytes is sent; one byte more is refused before any request, even when the app's own
 *        keys alone are under the limit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceRegistrarMetadataTest {

    private lateinit var server: MockWebServer
    private lateinit var registrar: DeviceRegistrar
    private val fixtureText = ContractFixtures.request("register_android_auto_metadata")
    private val fixture = JSONObject(fixtureText)

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        registrar = DeviceRegistrar(
            HttpTransport(baseUrl = server.url("/").toString().trimEnd('/'), projectId = "pk_live_auto_metadata", client = OkHttpClient()),
            InMemorySecureStore(),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true,"id":1,"user_id":0}"""))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun info(appVersion: String? = fixture.getString("app_version")) = DeviceInfo(
        appVersion = appVersion,
        osVersion = fixture.getString("os_version"),
        timezone = fixture.getString("timezone"),
        language = fixture.getString("language"),
        deviceId = fixture.getString("device_id"),
    )

    private suspend fun register(metadata: Map<String, Any?>?, deviceInfo: DeviceInfo = info(), language: String? = null) =
        registrar.register(pushToken = fixture.getString("pushToken"), deviceInfo = deviceInfo, metadata = metadata, language = language)

    private fun sent(): JSONObject = JSONObject(server.takeRequest().body.readUtf8())

    @Test
    fun `MD-1 the body of a register with an app key is the fixture`() = runTest {
        // The fixture's top-level language is the explicit choice of the app: the SDK writes it only when the app chose one.
        register(mapOf("plan" to "pro"), language = fixture.getString("language"))

        val body = sent().also { it.remove("sdk") }
        assertSameJson(fixtureText, body.toString())
    }

    @Test
    fun `MD-2 an app key wins over the automatic key of the same name`() = runTest {
        register(mapOf("locale" to "en-GB", "plan" to "pro"))

        val body = sent()
        val meta = body.getJSONObject("metadata")
        assertEquals("en-GB", meta.getString("locale"))
        assertEquals("the other automatic fields stay", fixture.getString("timezone"), meta.getString("timezone"))
        assertFalse("the top-level language is the choice of the app only, and there is none", body.has("language"))
    }

    @Test
    fun `MD-3 a register with no app metadata sends the four automatic fields and keeps the top-level ones`() = runTest {
        register(null)

        val body = sent()
        val meta = body.getJSONObject("metadata")
        assertEquals(setOf("locale", "timezone", "app_version", "os_version"), meta.keys().asSequence().toSet())
        assertEquals("pt-BR", meta.getString("locale"))
        assertEquals("America/Sao_Paulo", meta.getString("timezone"))
        assertEquals("1.4.0", meta.getString("app_version"))
        assertEquals("14", meta.getString("os_version"))
        assertEquals("1.4.0", body.getString("app_version"))
        assertEquals("14", body.getString("os_version"))
        assertEquals("America/Sao_Paulo", body.getString("timezone"))
        assertFalse("no choice of the app: no top-level language, the device language is the locale above", body.has("language"))
    }

    @Test
    fun `MD-3b the language the app chose is the top-level language and never the locale`() = runTest {
        register(null, language = "fr")

        val body = sent()
        assertEquals("fr", body.getString("language"))
        assertEquals("the locale stays the language of the device", "pt-BR", body.getJSONObject("metadata").getString("locale"))
    }

    @Test
    fun `MD-4 an unknown app version leaves app_version out of the metadata`() = runTest {
        register(mapOf("plan" to "pro"), info(appVersion = null))

        val body = sent()
        assertFalse(body.getJSONObject("metadata").has("app_version"))
        assertFalse(body.has("app_version"))
    }

    @Test
    fun `MD-5 an app key with a null value is sent as null`() = runTest {
        register(mapOf("plan" to null))

        val meta = sent().getJSONObject("metadata")
        assertTrue(meta.has("plan"))
        assertTrue(meta.isNull("plan"))
    }

    /** The bytes the automatic fields take together with a `blob` key of [length] characters. */
    private fun mergedBytes(length: Int): Int {
        val meta = JSONObject()
            .put("locale", fixture.getString("language")).put("timezone", fixture.getString("timezone"))
            .put("app_version", fixture.getString("app_version")).put("os_version", fixture.getString("os_version"))
            .put("blob", "x".repeat(length))
        return meta.toString().toByteArray(Charsets.UTF_8).size
    }

    @Test
    fun `MD-6a a merged object of exactly 4096 bytes is sent`() = runTest {
        val length = 4096 - mergedBytes(0)
        assertEquals(4096, mergedBytes(length))

        register(mapOf("blob" to "x".repeat(length)))

        assertEquals("x".repeat(length), sent().getJSONObject("metadata").getString("blob"))
    }

    @Test
    fun `MD-6b one byte more is refused before any request, though the app keys alone are under the limit`() = runTest {
        val length = 4096 - mergedBytes(0) + 1
        val appOnly = JSONObject().put("blob", "x".repeat(length)).toString().toByteArray(Charsets.UTF_8).size
        assertTrue("the app's own object is under the limit", appOnly <= 4096)

        try {
            register(mapOf("blob" to "x".repeat(length)))
            fail("a merged object of 4097 bytes must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message, e.message!!.contains("4097 bytes serialized; the limit is 4096"))
        }
        assertEquals("nothing was sent", 0, server.requestCount)
    }
}

// feature: metadata.update
// feature: metadata.size-limit
