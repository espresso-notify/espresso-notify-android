// feature: metadata.override-locale
package com.espressonotify.android.core

import android.content.Intent
import android.os.Looper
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
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.Locale
import java.util.TimeZone

/**
 * native-parity-2026-12 T64 (NPA-16, NPA-49, decision Q11): `setLanguage` survives a restart and the SDK registers the device
 * again once per change of the time zone (and of the locale, while the app chose no language). There is no `setTimezone`.
 *
 *  TZ-1  setLanguage("pt-BR") is kept on the device: a new start registers with it; `null` clears it for good
 *  TZ-2  a refused tag logs one warning, never with the text, and the previous choice stays (on disk too)
 *  TZ-3  with consent missing the choice is not written; it is written once consent is given
 *  TZ-4  a time zone broadcast registers the device once, with the new zone, the same token, metadata and user
 *  TZ-5  broadcasts close together fold into one registration, and the same zone again sends nothing
 *  TZ-6  no consent, a disabled SDK, a logged-out or never registered device: nothing is sent; the next register carries the zone
 *  TZ-7  a locale broadcast registers with the new locale only while the app chose no language
 *  TZ-8  forgetDevice erases the choice and a stopped SDK no longer reacts
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TimeZoneResendTest {

    private class Sent(val path: String, val body: JSONObject)

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())
    private val sent = java.util.concurrent.CopyOnWriteArrayList<Sent>()
    private val originalZone = TimeZone.getDefault()
    private val originalLocale = Locale.getDefault()

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val text = request.body.readUtf8()
                sent.add(Sent(request.path.orEmpty(), if (text.isBlank()) JSONObject() else JSONObject(text)))
                return MockResponse().setResponseCode(200).setBody("""{"success":true,"id":1,"user_id":0}""")
            }
        }
        TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"))
        Locale.setDefault(Locale.forLanguageTag("de-DE"))
        EspressoNotify.reset()
        SharedPreferencesSecureStore(context).wipe()
        ShadowLog.clear()
        start()
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        TimeZone.setDefault(originalZone)
        Locale.setDefault(originalLocale)
        server.shutdown()
    }

    /** One start of the app over the same encrypted store. */
    private fun start(requireConsent: Boolean = false) {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-tz" }
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_tz_resend",
                baseUrl = server.url("/").toString().trimEnd('/'),
                requireConsent = requireConsent,
                logLevel = LogLevel.VERBOSE,
            ),
            scope,
        )
    }

    private fun registers() = sent.filter { it.path.endsWith("/v1/devices/register") }.map { it.body }

    /** The system announces a change; the SDK waits its pause (virtual time) before it reads the device again. */
    private fun broadcast(action: String, pause: Boolean = true) {
        context.sendBroadcast(Intent(action))
        shadowOf(Looper.getMainLooper()).idle()
        if (pause) {
            scope.testScheduler.advanceTimeBy(5_001)
            scope.testScheduler.runCurrent()
            // The request runs on the IO threads of the SDK, off the thread of the test: give it time to finish (a send arrives well
            // before this; a send that must not happen has nothing to arrive).
            val deadline = System.currentTimeMillis() + 400
            val seen = sent.size
            while (sent.size == seen && System.currentTimeMillis() < deadline) Thread.sleep(10)
            Thread.sleep(50)
        }
    }

    private fun changeZone(id: String) {
        TimeZone.setDefault(TimeZone.getTimeZone(id))
        broadcast(Intent.ACTION_TIMEZONE_CHANGED)
    }

    @Test
    fun `TZ-1 the language choice survives a restart and null clears it for good`() = runTest {
        EspressoNotify.devices.setLanguage("pt-BR")

        start()
        EspressoNotify.devices.register()
        assertEquals("pt-BR", registers().last().getString("language"))

        EspressoNotify.devices.setLanguage(null)
        start()
        EspressoNotify.devices.register()
        assertFalse(registers().last().has("language"))
    }

    @Test
    fun `TZ-2 a refused tag logs one warning without the text and the previous choice stays`() = runTest {
        EspressoNotify.devices.setLanguage("es")
        ShadowLog.clear()

        try {
            EspressoNotify.devices.setLanguage("not a tag")
            fail("a text that is not a language tag must throw")
        } catch (expected: IllegalArgumentException) {
        }

        val warnings = ShadowLog.getLogs().filter { it.type == android.util.Log.WARN }
        assertEquals(1, warnings.size)
        assertFalse(warnings.single().msg.contains("not a tag"))
        start()
        EspressoNotify.devices.register()
        assertEquals("es", registers().last().getString("language"))
    }

    @Test
    fun `TZ-3 with consent missing the choice is not written and consent writes it`() = runTest {
        start(requireConsent = true)
        EspressoNotify.devices.setLanguage("es")
        assertNull(SharedPreferencesSecureStore(context).get(Internals.KEY_LANGUAGE))

        EspressoNotify.setConsentGiven(true)

        assertEquals("es", SharedPreferencesSecureStore(context).get(Internals.KEY_LANGUAGE))
    }

    @Test
    fun `TZ-4 a time zone change registers once with the new zone, the token, the metadata and the user`() = runTest {
        EspressoNotify.devices.register(DeviceUser("user-a", "Ana"), mapOf("plan" to "pro"))
        val before = registers().size
        assertEquals("America/Sao_Paulo", registers().last().getJSONObject("metadata").getString("timezone"))

        changeZone("Europe/Lisbon")

        val now = registers().drop(before)
        assertEquals(1, now.size)
        assertEquals("Europe/Lisbon", now[0].getJSONObject("metadata").getString("timezone"))
        assertEquals("pro", now[0].getJSONObject("metadata").getString("plan"))
        assertEquals("fcm-token-tz", now[0].getString("pushToken"))
        assertEquals("user-a", now[0].getJSONObject("user").getString("external_id"))
    }

    @Test
    fun `TZ-5 broadcasts close together fold into one registration and the same zone sends nothing`() = runTest {
        EspressoNotify.devices.register()
        val before = registers().size

        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Lisbon"))
        broadcast(Intent.ACTION_TIMEZONE_CHANGED, pause = false)
        broadcast(Intent.ACTION_TIMEZONE_CHANGED, pause = false)
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        broadcast(Intent.ACTION_TIMEZONE_CHANGED)
        assertEquals(1, registers().size - before)
        assertEquals("Asia/Tokyo", registers().last().getJSONObject("metadata").getString("timezone"))

        broadcast(Intent.ACTION_TIMEZONE_CHANGED)
        assertEquals("the same zone again sends nothing", 1, registers().size - before)
    }

    @Test
    fun `TZ-6 no consent, a disabled SDK or no registered device send nothing and the next register carries the zone`() = runTest {
        // A device never registered.
        changeZone("Europe/Lisbon")
        assertEquals(0, registers().size)

        // A logged-out device.
        EspressoNotify.devices.register()
        EspressoNotify.devices.unregister()
        val afterLogout = sent.size
        changeZone("Asia/Tokyo")
        assertEquals(afterLogout, sent.size)

        // A disabled SDK.
        EspressoNotify.devices.register()
        EspressoNotify.disableSDK()
        val disabled = sent.size
        changeZone("Europe/Paris")
        assertEquals(disabled, sent.size)
        EspressoNotify.enableSDK()
        EspressoNotify.devices.register()
        assertEquals("Europe/Paris", registers().last().getJSONObject("metadata").getString("timezone"))

        // Consent missing.
        start(requireConsent = true)
        val noConsent = sent.size
        changeZone("Asia/Kolkata")
        assertEquals(noConsent, sent.size)
    }

    @Test
    fun `TZ-7 a locale change registers with the new locale only while the app chose no language`() = runTest {
        EspressoNotify.devices.register()
        val before = registers().size

        Locale.setDefault(Locale.forLanguageTag("fr-FR"))
        broadcast(Intent.ACTION_LOCALE_CHANGED)
        assertEquals(1, registers().size - before)
        assertEquals("fr-FR", registers().last().getJSONObject("metadata").getString("locale"))
        assertFalse(registers().last().has("language"))

        EspressoNotify.devices.setLanguage("pt-BR")
        val chosen = registers().size
        Locale.setDefault(Locale.forLanguageTag("ja-JP"))
        broadcast(Intent.ACTION_LOCALE_CHANGED)
        assertEquals("the app language is the choice of the app, not the locale", chosen, registers().size)
    }

    @Test
    fun `TZ-8 forgetDevice erases the choice and a destroyed SDK no longer reacts`() = runTest {
        EspressoNotify.devices.register()
        EspressoNotify.devices.setLanguage("pt-BR")
        assertEquals("pt-BR", SharedPreferencesSecureStore(context).get(Internals.KEY_LANGUAGE))

        EspressoNotify.forgetDevice(context)
        assertNull(SharedPreferencesSecureStore(context).get(Internals.KEY_LANGUAGE))
        start()
        EspressoNotify.devices.register()
        assertFalse(registers().last().has("language"))

        val before = sent.size
        EspressoNotify.reset()
        changeZone("Europe/Lisbon")
        assertTrue(sent.size == before)
    }
}
