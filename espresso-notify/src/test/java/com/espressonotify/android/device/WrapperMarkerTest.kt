package com.espressonotify.android.device

import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.messaging.TokenRotationHandler
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The `sdk` field of the register body for an SDK that wraps this one (the Flutter plugin): the config names the wrapper and the
 * register, and the register of a token rotation, carry its marker instead of `android-native`. The fixture of the backend names
 * the markers it accepts (`register_request.json`, `error_400_invalid_sdk.json`).
 *
 *  WM-1  A registrar given the marker `flutter` sends `sdk: flutter` and the rest of the fixture body unchanged.
 *  WM-2  An app that names no wrapper keeps `android-native`, through `initialize` and `devices.register`.
 *  WM-3  `EspressoConfig(wrapperSdk = "flutter")` makes `devices.register` send `sdk: flutter`.
 *  WM-4  A wrapper name the SDK does not know keeps `android-native`, so the server never answers 400 `invalid_sdk` for it.
 *  WM-5  The register of a token rotation carries the wrapper's marker too.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WrapperMarkerTest {

    private val fixture = JSONObject(ContractFixtures.request("register_request"))
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-wrapper" }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        server.shutdown()
    }

    private fun deviceInfo() = DeviceInfo(
        appVersion = fixture.getString("app_version"),
        osVersion = fixture.getString("os_version"),
        timezone = fixture.getString("timezone"),
        language = fixture.getString("language"),
        deviceId = fixture.getString("device_id"),
        deviceBrand = fixture.getString("device_brand"),
        deviceModel = fixture.getString("device_model"),
    )

    private fun baseUrl() = server.url("/").toString().trimEnd('/')

    private suspend fun registerThroughTheSdk(config: EspressoConfig): JSONObject {
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())
        EspressoNotify.initialize(RuntimeEnvironment.getApplication(), config, scope)
        EspressoNotify.devices.register()
        return JSONObject(server.takeRequest().body.readUtf8())
    }

    @Test
    fun `WM-1 a registrar given the flutter marker sends it and nothing else of the body changes`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true,"id":1,"user_id":0}"""))
        val registrar = DeviceRegistrar(HttpTransport(baseUrl(), "pk_live_wrapper", OkHttpClient()), InMemorySecureStore(), sdkMarker = "flutter")

        registrar.register(pushToken = fixture.getString("pushToken"), deviceInfo = deviceInfo())

        val sent = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("flutter", sent.getString("sdk"))
        assertEquals("android", sent.getString("platform"))
        assertEquals("fcm", sent.getString("provider"))
        assertEquals(fixture.getString("pushToken"), sent.getString("pushToken"))
    }

    @Test
    fun `WM-2 an app that names no wrapper keeps android-native`() = runTest {
        val sent = registerThroughTheSdk(EspressoConfig(projectId = "pk_live_wrapper", baseUrl = baseUrl()))
        assertEquals("android-native", sent.getString("sdk"))
    }

    @Test
    fun `WM-3 the flutter wrapper in the config makes register send the flutter marker`() = runTest {
        val sent = registerThroughTheSdk(EspressoConfig(projectId = "pk_live_wrapper", baseUrl = baseUrl(), wrapperSdk = "flutter"))
        assertEquals("flutter", sent.getString("sdk"))
    }

    @Test
    fun `WM-4 a wrapper name the SDK does not know keeps android-native`() = runTest {
        val sent = registerThroughTheSdk(EspressoConfig(projectId = "pk_live_wrapper", baseUrl = baseUrl(), wrapperSdk = "dart"))
        assertEquals("android-native", sent.getString("sdk"))
    }

    @Test
    fun `WM-5 the register of a token rotation carries the wrapper marker`() = runTest {
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())
        val store = InMemorySecureStore()
        val handler = TokenRotationHandler(
            transport = HttpTransport(baseUrl(), "pk_live_wrapper", OkHttpClient()),
            store = store,
            deviceInfo = ::deviceInfo,
            sdkMarker = "flutter",
        )

        handler.onNewToken("new-fcm-token-0002")

        val sent = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("new-fcm-token-0002", sent.getString("pushToken"))
        assertEquals("flutter", sent.getString("sdk"))
    }
}

// feature: registration.sdk-marker
