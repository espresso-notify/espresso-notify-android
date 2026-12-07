package com.espressonotify.android.core

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The notification permission for an activity that is not a `ComponentActivity` (the default activity of a Flutter app): the prompt
 * goes through `Activity.requestPermissions` and the host forwards the answer to `EspressoNotify.onRequestPermissionsResult`.
 *
 *  PAA-1  API 33, never asked: the prompt asks for POST_NOTIFICATIONS; a grant answers GRANTED and the status reads GRANTED.
 *  PAA-2  A refusal answers DENIED and the status reads DENIED, never UNDETERMINED.
 *  PAA-3  A request code that is not the SDK's is not consumed and tells nobody.
 *  PAA-4  A prompt the system cancelled (empty results) is not a refusal: the status stays UNDETERMINED.
 *  PAA-5  A second request while a prompt is on screen shows no second prompt and gets the same answer.
 *  PAA-6  API 32: no prompt, GRANTED at once.
 *  PAA-7  A result with no prompt waiting is not consumed.
 *  PAA-8  An app that targets below API 33: the system never asks, so the answer is the current status at once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PermissionActivityTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = TestScope(UnconfinedTestDispatcher())
    private val post = Manifest.permission.POST_NOTIFICATIONS

    @Before
    fun setUp() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { "fcm-token-activity-permission" }
        EspressoNotify.initialize(context, EspressoConfig(projectId = "pk_live_permission_activity"), scope)
        SharedPreferencesSecureStore(context).remove("permission_asked")
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
    }

    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    private fun code(activity: Activity): Int {
        val request = shadowOf(activity).lastRequestedPermission
        assertNotNull("the SDK asked for a permission", request)
        assertEquals(listOf(post), request.requestedPermissions.toList())
        return request.requestCode
    }

    private fun granted(value: Boolean) = intArrayOf(if (value) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED)

    @Test
    fun `PAA-1 a grant answers GRANTED and the status reads GRANTED`() {
        val activity = activity()
        val answers = mutableListOf<PermissionStatus>()
        assertEquals(PermissionStatus.UNDETERMINED, EspressoNotify.permissionStatus())

        EspressoNotify.requestPermission(activity) { answers += it }
        assertTrue("the answer waits for the system", answers.isEmpty())
        shadowOf(context).grantPermissions(post)
        val consumed = EspressoNotify.onRequestPermissionsResult(code(activity), arrayOf(post), granted(true))

        assertTrue(consumed)
        assertEquals(listOf(PermissionStatus.GRANTED), answers)
        assertEquals(PermissionStatus.GRANTED, EspressoNotify.permissionStatus())
    }

    @Test
    fun `PAA-2 a refusal answers DENIED and the status reads DENIED, not UNDETERMINED`() {
        val activity = activity()
        val answers = mutableListOf<PermissionStatus>()

        EspressoNotify.requestPermission(activity) { answers += it }
        EspressoNotify.onRequestPermissionsResult(code(activity), arrayOf(post), granted(false))

        assertEquals(listOf(PermissionStatus.DENIED), answers)
        assertEquals(PermissionStatus.DENIED, EspressoNotify.permissionStatus())
    }

    @Test
    fun `PAA-3 another request code is not consumed and tells nobody`() {
        val activity = activity()
        val answers = mutableListOf<PermissionStatus>()
        EspressoNotify.requestPermission(activity) { answers += it }

        val consumed = EspressoNotify.onRequestPermissionsResult(code(activity) + 1, arrayOf(post), granted(false))

        assertFalse(consumed)
        assertTrue(answers.isEmpty())
        assertEquals(PermissionStatus.UNDETERMINED, EspressoNotify.permissionStatus())
    }

    @Test
    fun `PAA-4 a cancelled prompt leaves the status UNDETERMINED and answers it`() {
        val activity = activity()
        val answers = mutableListOf<PermissionStatus>()
        EspressoNotify.requestPermission(activity) { answers += it }

        val consumed = EspressoNotify.onRequestPermissionsResult(code(activity), emptyArray(), IntArray(0))

        assertTrue(consumed)
        assertEquals(listOf(PermissionStatus.UNDETERMINED), answers)
        assertEquals(PermissionStatus.UNDETERMINED, EspressoNotify.permissionStatus())
        assertNull("a cancellation is not an answer of the user", SharedPreferencesSecureStore(context).get("permission_asked"))
    }

    @Test
    fun `PAA-5 a second request while the prompt is on screen shows no second prompt`() {
        val activity = activity()
        val first = mutableListOf<PermissionStatus>()
        val second = mutableListOf<PermissionStatus>()

        EspressoNotify.requestPermission(activity) { first += it }
        val shown = shadowOf(activity).lastRequestedPermission
        EspressoNotify.requestPermission(activity) { second += it }
        assertSame("no second prompt was shown", shown, shadowOf(activity).lastRequestedPermission)
        EspressoNotify.onRequestPermissionsResult(code(activity), arrayOf(post), granted(false))

        assertEquals(listOf(PermissionStatus.DENIED), first)
        assertEquals(listOf(PermissionStatus.DENIED), second)
    }

    @Test
    @Config(sdk = [32])
    fun `PAA-6 on API 32 no prompt is shown and the answer is GRANTED at once`() {
        val activity = activity()
        val answers = mutableListOf<PermissionStatus>()

        EspressoNotify.requestPermission(activity) { answers += it }

        assertEquals(listOf(PermissionStatus.GRANTED), answers)
        assertNull("no prompt was shown", shadowOf(activity).lastRequestedPermission)
    }

    @Test
    fun `PAA-7 a result with no prompt waiting is not consumed`() {
        assertFalse(EspressoNotify.onRequestPermissionsResult(PermissionApi.ACTIVITY_REQUEST_CODE, arrayOf(post), granted(true)))
        assertEquals(PermissionStatus.UNDETERMINED, EspressoNotify.permissionStatus())
    }

    @Test
    fun `PAA-8 an app that targets below API 33 is never asked and the answer is the current status`() {
        context.applicationInfo.targetSdkVersion = 32
        val activity = activity()
        val answers = mutableListOf<PermissionStatus>()

        EspressoNotify.requestPermission(activity) { answers += it }

        assertNull("no prompt was shown", shadowOf(activity).lastRequestedPermission)
        assertEquals(listOf(PermissionStatus.UNDETERMINED), answers)
    }
}

// feature: registration.permission-request
// feature: registration.permission-state
