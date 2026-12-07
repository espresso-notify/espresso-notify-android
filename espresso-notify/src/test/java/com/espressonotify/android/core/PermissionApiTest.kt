package com.espressonotify.android.core

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * NSDK-05 AC4 and NSDK-03 AC9 (G-S12, G-S13): the permission calls are public and the SDK can be turned off and back on.
 *
 *  PA-1  API 32 has no runtime permission: the status is GRANTED, `requestPermission` shows no dialog and answers GRANTED.
 *  PA-2  API 33, never asked: UNDETERMINED; `requestPermission` asks for POST_NOTIFICATIONS, a grant gives GRANTED.
 *  PA-3  API 33, the user refuses: the answer and the status are DENIED (and stay so).
 *  PA-4  `openNotificationSettings` opens the notification settings of the app.
 *  PA-5  `disableSDK` then `enableSDK`: `register` throws while disabled and works after.
 *  PA-6  Every method that an error message names exists on `EspressoNotify`.
 *  PA-7  Before `initialize` the status is UNDETERMINED and nothing throws.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PermissionApiTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-permission" }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        server.shutdown()
    }

    private fun start() {
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_permission", baseUrl = server.url("/").toString().trimEnd('/')),
            scope,
        )
        SharedPreferencesSecureStore(context).remove("permission_asked")
    }

    private fun activity(): ComponentActivity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()

    /** Answers the permission request the SDK made as the system would. */
    private fun answer(activity: ComponentActivity, granted: Boolean) {
        val request = shadowOf(activity).lastRequestedPermission
        assertNotNull("the SDK asked for a permission", request)
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions.toList())
        if (granted) shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        activity.onRequestPermissionsResult(
            request.requestCode,
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            intArrayOf(if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED),
        )
    }

    @Test
    @Config(sdk = [32])
    fun `PA-1 on API 32 the status is GRANTED and no dialog is shown`() {
        start()
        val activity = activity()
        var answered: PermissionStatus? = null

        EspressoNotify.requestPermission(activity) { answered = it }

        assertEquals(PermissionStatus.GRANTED, EspressoNotify.permissionStatus())
        assertEquals(PermissionStatus.GRANTED, answered)
        assertNull("no permission was requested", shadowOf(activity).lastRequestedPermission)
    }

    @Test
    fun `PA-2 on API 33 an unasked app is UNDETERMINED and a grant makes it GRANTED`() {
        start()
        val activity = activity()
        var answered: PermissionStatus? = null
        assertEquals(PermissionStatus.UNDETERMINED, EspressoNotify.permissionStatus())

        EspressoNotify.requestPermission(activity) { answered = it }
        answer(activity, granted = true)

        assertEquals(PermissionStatus.GRANTED, answered)
        assertEquals(PermissionStatus.GRANTED, EspressoNotify.permissionStatus())
    }

    @Test
    fun `PA-3 on API 33 a refusal is DENIED, in the answer and afterwards`() {
        start()
        val activity = activity()
        var answered: PermissionStatus? = null

        EspressoNotify.requestPermission(activity) { answered = it }
        answer(activity, granted = false)

        assertEquals(PermissionStatus.DENIED, answered)
        assertEquals(PermissionStatus.DENIED, EspressoNotify.permissionStatus())
    }

    @Test
    fun `PA-4 openNotificationSettings opens the settings of the app`() {
        EspressoNotify.openNotificationSettings(context)

        val started = shadowOf(context).nextStartedActivity
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, started.action)
        assertEquals(context.packageName, started.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }

    @Test
    fun `PA-5 register throws while the SDK is disabled and works once it is enabled`() = runTest {
        start()
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())
        EspressoNotify.disableSDK()
        try {
            EspressoNotify.devices.register()
            fail("register must throw while disabled")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!, e.message!!.contains("SDK is disabled"))
        }
        assertEquals("nothing was sent while disabled", 0, server.requestCount)

        EspressoNotify.enableSDK()
        EspressoNotify.devices.register()

        assertEquals("/v1/devices/register", server.takeRequest().path)
    }

    @Test
    fun `PA-6 every method an error message names exists`() = runTest {
        start()
        val messages = mutableListOf<String>()
        suspend fun collect(block: suspend () -> Unit) { try { block() } catch (e: IllegalStateException) { messages += e.message.orEmpty() } }

        EspressoNotify.disableSDK()
        collect { EspressoNotify.devices.register() }
        EspressoNotify.destroy()
        collect { EspressoNotify.devices.register() }
        EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_permission", requireConsent = true), scope)
        collect { EspressoNotify.devices.register() }
        SharedPreferencesSecureStore(context).remove("push_token")
        EspressoNotify.setConsentGiven(true)
        collect { EspressoNotify.devices.identify("user-1001") }

        assertEquals(4, messages.size)
        val methods = EspressoNotify.javaClass.methods.map { it.name }.toSet()
        val named = messages.flatMap { Regex("EspressoNotify\\.([A-Za-z]+)").findAll(it).map { m -> m.groupValues[1] }.toList() }
        assertTrue("the messages name some methods: $messages", named.isNotEmpty())
        named.forEach { assertTrue("$it is named by an error message but is not a method of EspressoNotify", it in methods || it == "devices") }
        val bare = messages.flatMap { Regex("call ([A-Za-z.]+)\\(").findAll(it).map { m -> m.groupValues[1] }.toList() }
        bare.forEach { assertTrue("$it: a bare method in a message must be reachable from EspressoNotify", it.startsWith("EspressoNotify.")) }
    }

    @Test
    fun `PA-7 before initialize the status is UNDETERMINED and nothing throws`() {
        assertEquals(PermissionStatus.UNDETERMINED, EspressoNotify.permissionStatus())
        EspressoNotify.enableSDK()
        EspressoNotify.openNotificationSettings(context)
        EspressoNotify.requestPermission(activity())
    }
}

// feature: registration.permission-request
// feature: registration.open-settings
