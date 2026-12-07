// feature: metadata.override-locale
// feature: metadata.language
package com.espressonotify.android.core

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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * i18n-11-languages T47 (I18N-50, C-27): `Devices.setLanguage` of the Android SDK follows the React Native and iOS one.
 *
 *  SL-1  A device this process registered sends the choice at once, as `language`, with the same metadata.
 *  SL-2  Before the first register the choice only waits; the register carries it.
 *  SL-3  The same choice twice sends one registration.
 *  SL-4  `null` forgets the choice: nothing is sent at once and the next register carries no `language`.
 *  SL-5  The language of the device never fills `language`: it goes in `metadata.locale` only.
 *  SL-6  After `unregister` (logout) and after `forgetDevice` no registration follows, and none names the earlier user.
 *  SL-7  After `identify` as another user the registration carries that user only.
 *  SL-8  A token rotation registers the new token with the choice.
 *  SL-9  A disabled SDK keeps the choice and sends nothing.
 *  SL-10 A text that is not a language tag throws and changes nothing; `pt_BR` is read as `pt-BR`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SetLanguageTest {

    private class Sent(val path: String, val body: JSONObject)

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())
    private val sent = java.util.concurrent.CopyOnWriteArrayList<Sent>()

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
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-set-language" }
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_set_language", baseUrl = server.url("/").toString().trimEnd('/')),
            scope,
        )
        SharedPreferencesSecureStore(context).apply { remove("external_id"); put("push_token", "fcm-token-set-language") }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        server.shutdown()
    }

    private fun registers() = sent.filter { it.path.endsWith("/v1/devices/register") }.map { it.body }
    private fun user(id: String, name: String = "Ana") = DeviceUser(id, name)

    @Test
    fun `SL-1 a registered device sends the choice at once with the same metadata and the user it has`() = runTest {
        EspressoNotify.devices.register(user("user-a"), mapOf("plan" to "pro"))
        val before = registers().size

        EspressoNotify.devices.setLanguage("pt-BR")

        val now = registers().drop(before)
        assertEquals(1, now.size)
        assertEquals("pt-BR", now[0].getString("language"))
        assertEquals("pro", now[0].getJSONObject("metadata").getString("plan"))
        assertEquals("user-a", now[0].getJSONObject("user").getString("external_id"))
        assertEquals("fcm-token-set-language", now[0].getString("pushToken"))
    }

    @Test
    fun `SL-2 before the first register the choice only waits and the register carries it`() = runTest {
        EspressoNotify.devices.setLanguage("es")
        assertEquals(0, registers().size)

        EspressoNotify.devices.register()

        assertEquals("es", registers().single().getString("language"))
    }

    @Test
    fun `SL-3 the same choice twice sends one registration and a new choice sends another`() = runTest {
        EspressoNotify.devices.register()
        val before = registers().size

        EspressoNotify.devices.setLanguage("pt-BR")
        EspressoNotify.devices.setLanguage("pt-BR")
        EspressoNotify.devices.setLanguage("es")

        assertEquals(listOf("pt-BR", "es"), registers().drop(before).map { it.getString("language") })
    }

    @Test
    fun `SL-4 null forgets the choice, sends nothing at once and the next register carries no language`() = runTest {
        EspressoNotify.devices.register()
        EspressoNotify.devices.setLanguage("pt-BR")
        val before = registers().size

        EspressoNotify.devices.setLanguage(null)
        assertEquals(before, registers().size)
        EspressoNotify.devices.register()

        assertFalse(registers().last().has("language"))
    }

    @Test
    fun `SL-5 without a choice no registration has a language, and the language of the device is the locale`() = runTest {
        EspressoNotify.devices.register()

        val body = registers().single()
        assertFalse("the language of the device never fills language", body.has("language"))
        assertEquals(java.util.Locale.getDefault().toLanguageTag(), body.getJSONObject("metadata").getString("locale"))
    }

    @Test
    fun `SL-6a after unregister the choice only waits and nothing names the earlier user`() = runTest {
        EspressoNotify.devices.register(user("user-a"))
        EspressoNotify.devices.unregister()
        val after = sent.size

        EspressoNotify.devices.setLanguage("pt-BR")

        assertEquals("after a logout no registration follows", after, sent.size)
        EspressoNotify.devices.register()
        val body = registers().last()
        assertEquals("pt-BR", body.getString("language"))
        assertFalse(body.toString().contains("user-a"))
    }

    @Test
    fun `SL-6b after forgetDevice the choice only waits and sends nothing`() = runTest {
        EspressoNotify.devices.register(user("user-a"))
        EspressoNotify.forgetDevice(context)
        val after = sent.size

        EspressoNotify.devices.setLanguage("es")

        assertEquals("after the erase no registration follows", after, sent.size)
    }

    @Test
    fun `SL-7 after identify as another user it registers that user only`() = runTest {
        EspressoNotify.devices.register(user("user-a"))
        EspressoNotify.devices.identify("user-b", "Bruno")
        val before = registers().size

        EspressoNotify.devices.setLanguage("fr")

        val now = registers().drop(before)
        assertEquals(1, now.size)
        assertEquals("user-b", now[0].getJSONObject("user").getString("external_id"))
        assertFalse(now[0].toString().contains("user-a"))
        assertEquals("fr", now[0].getString("language"))
    }

    @Test
    fun `SL-8 a token rotation registers the new token with the choice`() = runTest {
        EspressoNotify.devices.register()
        EspressoNotify.devices.setLanguage("ja")
        val before = registers().size

        EspressoNotify.onNewToken("fcm-token-rotated")
        // The rotation runs in the scope of the SDK, off the thread of the test: wait for its register.
        val deadline = System.currentTimeMillis() + 5_000
        while (registers().size == before && System.currentTimeMillis() < deadline) Thread.sleep(20)

        val now = registers().drop(before)
        assertEquals(1, now.size)
        assertEquals("fcm-token-rotated", now[0].getString("pushToken"))
        assertEquals("ja", now[0].getString("language"))
    }

    @Test
    fun `SL-9 a disabled SDK keeps the choice and sends nothing, and the next register carries it`() = runTest {
        EspressoNotify.devices.register()
        EspressoNotify.disableSDK()
        val before = sent.size

        EspressoNotify.devices.setLanguage("pt-BR")
        assertEquals(before, sent.size)

        EspressoNotify.enableSDK()
        EspressoNotify.devices.register()

        assertEquals("pt-BR", registers().last().getString("language"))
    }

    @Test
    fun `SL-10 a value that is not a language tag throws and changes nothing, and pt_BR is read as pt-BR`() = runTest {
        EspressoNotify.devices.register()
        val before = sent.size

        for (bad in listOf("not a tag", "x".repeat(20), "1", "-pt")) {
            try {
                EspressoNotify.devices.setLanguage(bad)
                fail("'$bad' is not a language tag")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message!!.contains("language tag"))
            }
        }
        assertEquals(before, sent.size)

        EspressoNotify.devices.setLanguage(" pt_BR ")
        assertEquals("pt-BR", registers().last().getString("language"))
        val registered = registers().size
        EspressoNotify.devices.setLanguage("")
        assertEquals("an empty text forgets the choice and sends nothing at once", registered, registers().size)
    }
}
