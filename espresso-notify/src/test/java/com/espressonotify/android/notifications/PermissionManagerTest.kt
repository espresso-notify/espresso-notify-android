package com.espressonotify.android.notifications

import android.Manifest
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.espressonotify.android.core.PermissionStatus
import com.espressonotify.android.storage.SecureStore
import java.util.concurrent.ConcurrentHashMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Unit tests for [PermissionManager] (AND-9 / #823).
 *
 * Robolectric is used so we can simulate SDK_INT (28 vs 33) without a real device.
 *
 * Acceptance criteria:
 *  TC-1  SDK < 33 → getPermissionStatus() returns GRANTED without any permission check.
 *  TC-2  SDK ≥ 33, permission GRANTED → GRANTED.
 *  TC-3  SDK ≥ 33, permission denied + wasAsked=true → DENIED.
 *  TC-4  SDK ≥ 33, permission never asked → UNDETERMINED.
 *  TC-5  areNotificationsEnabled() == false on SDK < 33 → still GRANTED (old API, no runtime perm).
 *  TC-6  openNotificationSettings() builds an intent with ACTION_APP_NOTIFICATION_SETTINGS.
 *  TC-7  targetSdkVersion < 33 on API33+ device: requestPushPermission returns without launching.
 *  TC-8  SDK < 33 (sdkInt=28), targetSdkVersion ≥ 33: no dialog possible (SDK_INT guard wins).
 *  TC-9  Permission already granted: launcher not invoked.
 *  TC-10 SDK 33, targetSdk 33, not granted: launcher IS invoked (happy path).
 *  TC-11 handlePermissionResult denied → persists KEY_PERMISSION_ASKED="true" in SecureStore.
 *  TC-12 handlePermissionResult granted → persists KEY_PERMISSION_ASKED="true" in SecureStore.
 */

// =============================================================================
// Minimal in-memory SecureStore for permission tests (no dep on device package)
// =============================================================================

internal class PermissionTestStore : SecureStore {
    val map = ConcurrentHashMap<String, String>()
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String) { map[key] = value }
    override fun putCommit(key: String, value: String): Boolean { map[key] = value; return true }
    override fun remove(key: String) { map.remove(key) }
    override fun contains(key: String): Boolean = map.containsKey(key)
    override fun wipe() { map.clear() }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PermissionManagerSdk28Test {

    private lateinit var permissionManager: PermissionManager

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        permissionManager = PermissionManager(context)
    }

    // =========================================================================
    // TC-1 — SDK 28 (< 33): getPermissionStatus() returns GRANTED, no dialog possible
    // =========================================================================

    @Test
    fun `TC-1 getPermissionStatus on SDK 28 returns GRANTED without runtime prompt`() {
        // On API < 33, POST_NOTIFICATIONS doesn't exist; notifications are implicitly granted.
        val status = permissionManager.getPermissionStatus()
        assertEquals(
            "On API 28, permission is implicitly GRANTED (no runtime dialog exists)",
            PermissionStatus.GRANTED,
            status,
        )
    }

    // =========================================================================
    // TC-5 — SDK 28: areNotificationsEnabled == false doesn't change permission status.
    //         Verifies that even when NotificationManagerCompat.areNotificationsEnabled()
    //         returns false (user disabled the channel via Settings), getPermissionStatus()
    //         still returns GRANTED because POST_NOTIFICATIONS doesn't exist below API 33.
    // =========================================================================

    @Test
    fun `TC-5 SDK 28 getPermissionStatus returns GRANTED even when notifications are disabled in system settings`() {
        val app = RuntimeEnvironment.getApplication()
        // Shadow NotificationManager so areNotificationsEnabled() returns false.
        val notifManager = app.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadow = Shadows.shadowOf(notifManager)
        shadow.setNotificationsEnabled(false)

        // Verify that areNotificationsEnabled is indeed false in this test context.
        val notifManagerCompat = NotificationManagerCompat.from(app)
        assertEquals(
            "Precondition: areNotificationsEnabled must be false for this test to be meaningful",
            false,
            notifManagerCompat.areNotificationsEnabled(),
        )

        // The POST_NOTIFICATIONS runtime permission gate doesn't exist below API 33.
        // Channel-level disabling does NOT affect the permission status Espresso tracks.
        val status = permissionManager.getPermissionStatus()
        assertEquals(
            "On API 28, getPermissionStatus returns GRANTED regardless of areNotificationsEnabled()",
            PermissionStatus.GRANTED,
            status,
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PermissionManagerSdk33Test {

    private lateinit var permissionManager: PermissionManager

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        permissionManager = PermissionManager(context)
    }

    // =========================================================================
    // TC-2 — API 33, permission GRANTED → GRANTED
    // =========================================================================

    @Test
    fun `TC-2 getPermissionStatus returns GRANTED when POST_NOTIFICATIONS is granted on API 33`() {
        val app = RuntimeEnvironment.getApplication()
        // Grant the permission in Robolectric shadow
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val status = permissionManager.getPermissionStatus()
        assertEquals(
            "GRANTED when POST_NOTIFICATIONS is granted on API 33",
            PermissionStatus.GRANTED,
            status,
        )
    }

    // =========================================================================
    // TC-3 — API 33, permission denied + wasAsked=true → DENIED
    // =========================================================================

    @Test
    fun `TC-3 getPermissionStatus returns DENIED when POST_NOTIFICATIONS is denied and user was previously asked on API 33`() {
        val app = RuntimeEnvironment.getApplication()
        // Deny the permission in Robolectric shadow
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        // wasAsked=true simulates that the launcher was previously invoked and the user
        // dismissed the dialog with "Don't allow". The SDK tracks this via SecureStore.
        val status = permissionManager.getPermissionStatus(wasAsked = true)
        assertEquals(
            "DENIED when POST_NOTIFICATIONS is denied AND user was previously asked on API 33",
            PermissionStatus.DENIED,
            status,
        )
    }

    // =========================================================================
    // TC-4 — API 33, permission never asked → UNDETERMINED
    // =========================================================================

    @Test
    fun `TC-4 getPermissionStatus returns UNDETERMINED when permission never requested on API 33`() {
        // In Robolectric, permissions are DENIED by default (not GRANTED).
        // On a real API33+ device, a freshly installed app has "never asked" status →
        // ContextCompat.checkSelfPermission returns PERMISSION_DENIED but
        // shouldShowRequestPermissionRationale returns false (never-denied-explicitly).
        // We model UNDETERMINED as: denied + shouldShowRationale == false + not-explicitly-denied.
        //
        // The PermissionManager distinguishes UNDETERMINED from DENIED by tracking whether
        // the user has previously been asked. The simplest approach: check ContextCompat.
        // Robolectric's default state (permission not granted, not explicitly denied) maps to
        // UNDETERMINED in our implementation (the "asked" flag is not set).
        val status = permissionManager.getPermissionStatus()
        // In Robolectric, default state with no explicit grant/deny = not asked = UNDETERMINED
        assertEquals(
            "UNDETERMINED when permission not explicitly granted or denied on API 33",
            PermissionStatus.UNDETERMINED,
            status,
        )
    }

    // =========================================================================
    // TC-6 — openNotificationSettings builds correct intent
    // =========================================================================

    @Test
    fun `TC-6 openNotificationSettings returns intent with ACTION_APP_NOTIFICATION_SETTINGS`() {
        val intent = permissionManager.buildNotificationSettingsIntent()
        assertEquals(
            "Intent action must be ACTION_APP_NOTIFICATION_SETTINGS",
            android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS,
            intent.action,
        )
        // Must include the app package name so the system opens the right settings page
        val packageName = RuntimeEnvironment.getApplication().packageName
        val extras = intent.extras
        val hasPackage = extras?.containsKey(android.provider.Settings.EXTRA_APP_PACKAGE) == true
        assertEquals(
            "Intent must include EXTRA_APP_PACKAGE = $packageName",
            packageName,
            intent.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE),
        )
    }
}

/**
 * Tests for the [requestPushPermission] guard logic — verifying that the launcher is NOT
 * invoked when SDK < 33 or targetSdk < 33.
 *
 * Robolectric @Config(sdk=33) simulates a device running API 33.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RequestPermissionGuardTest {

    // =========================================================================
    // TC-7 — targetSdkVersion < 33 on API 33 device: no dialog launched
    // =========================================================================

    @Test
    fun `TC-7 requestPushPermission does not launch when targetSdkVersion is less than 33`() {
        // Simulate targetSdkVersion = 28 (app not compiled for API 33 notifications).
        // The requestPushPermission guard must return early without calling launcher.launch().
        var launcherInvoked = false
        val fakeLauncher = FakePermissionLauncher { launcherInvoked = true }

        val context = RuntimeEnvironment.getApplication()
        // Override targetSdkVersion to < 33
        val appInfo = context.applicationInfo
        appInfo.targetSdkVersion = 28

        requestPushPermission(
            activity = null,        // activity is not needed for this guard path
            targetSdkVersion = 28,  // below threshold
            sdkInt = Build.VERSION.SDK_INT, // 33 in this config
            permissionGranted = false,
            launcher = fakeLauncher,
        )

        assertEquals(
            "Launcher must NOT be invoked when targetSdkVersion < 33",
            false,
            launcherInvoked,
        )
    }

    // =========================================================================
    // TC-8 — SDK_INT < 33 with targetSdkVersion >= 33: SDK_INT guard wins, no launch.
    //         This is the spec scenario: sdkInt=28, targetSdk=33. The device is too old
    //         for the POST_NOTIFICATIONS permission — even if the app targets API 33.
    // =========================================================================

    @Test
    fun `TC-8 requestPushPermission does not launch when sdkInt is 28 even if targetSdkVersion is 33`() {
        // The device is running API 28 — POST_NOTIFICATIONS doesn't exist at all.
        // Guard 1 (sdkInt < 33) must return early regardless of targetSdkVersion.
        var launcherInvoked = false
        val fakeLauncher = FakePermissionLauncher { launcherInvoked = true }

        requestPushPermission(
            activity = null,
            targetSdkVersion = 33,  // app targets API 33
            sdkInt = 28,            // but device is only API 28 — SDK_INT guard wins
            permissionGranted = false,
            launcher = fakeLauncher,
        )

        assertEquals(
            "Launcher must NOT be invoked when sdkInt < 33, regardless of targetSdkVersion",
            false,
            launcherInvoked,
        )
    }

    // =========================================================================
    // TC-9 — permission already granted: launcher not invoked
    // =========================================================================

    @Test
    fun `TC-9 requestPushPermission does not launch when permission is already granted`() {
        var launcherInvoked = false
        val fakeLauncher = FakePermissionLauncher { launcherInvoked = true }

        requestPushPermission(
            activity = null,
            targetSdkVersion = 33,
            sdkInt = 33,
            permissionGranted = true, // already granted
            launcher = fakeLauncher,
        )

        assertEquals(
            "Launcher must NOT be invoked when permission is already granted",
            false,
            launcherInvoked,
        )
    }

    // =========================================================================
    // TC-10 — SDK 33, targetSdk >= 33, not granted: launcher invoked
    // =========================================================================

    @Test
    fun `TC-10 requestPushPermission invokes launcher when API 33 plus targetSdk 33 plus not granted`() {
        var launcherInvoked = false
        val fakeLauncher = FakePermissionLauncher { launcherInvoked = true }

        requestPushPermission(
            activity = null,
            targetSdkVersion = 33,
            sdkInt = 33,
            permissionGranted = false,
            launcher = fakeLauncher,
        )

        assertEquals(
            "Launcher MUST be invoked when API 33+, targetSdk >= 33, and not yet granted",
            true,
            launcherInvoked,
        )
    }
}

/**
 * Tests for [handlePermissionResult] — the internal result handler extracted from
 * [espressoPermissionLauncher] to make the KEY_PERMISSION_ASKED persistence testable
 * without a real Activity (CRITICAL AND-9 fix).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PermissionResultHandlerTest {

    // =========================================================================
    // TC-11 — denied result persists KEY_PERMISSION_ASKED="true" in SecureStore
    // =========================================================================

    @Test
    fun `TC-11 handlePermissionResult denied persists KEY_PERMISSION_ASKED in SecureStore`() {
        val store = PermissionTestStore()
        var receivedStatus: PermissionStatus? = null

        handlePermissionResult(
            granted = false,
            store = store,
            onResult = { receivedStatus = it },
        )

        assertEquals(
            "Denied result must call onResult with DENIED",
            PermissionStatus.DENIED,
            receivedStatus,
        )
        assertEquals(
            "Denied result must persist KEY_PERMISSION_ASKED=true so getPermissionStatus(wasAsked) can return DENIED",
            "true",
            store.map[PermissionManager.KEY_PERMISSION_ASKED],
        )
    }

    // =========================================================================
    // TC-12 — granted result also persists KEY_PERMISSION_ASKED="true" in SecureStore
    //         (the dialog was shown; AND-10 foreground observer must know that).
    // =========================================================================

    @Test
    fun `TC-12 handlePermissionResult granted persists KEY_PERMISSION_ASKED in SecureStore`() {
        val store = PermissionTestStore()

        handlePermissionResult(
            granted = true,
            store = store,
            onResult = null,
        )

        assertEquals(
            "Granted result must also persist KEY_PERMISSION_ASKED=true (dialog was shown)",
            "true",
            store.map[PermissionManager.KEY_PERMISSION_ASKED],
        )
    }

    // =========================================================================
    // TC-13 — after denied dialog + getPermissionStatus(wasAsked) returns DENIED
    //         End-to-end: handlePermissionResult writes flag → getPermissionStatus reads it.
    // =========================================================================

    @Test
    fun `TC-13 after denied dialog getPermissionStatus with wasAsked from store returns DENIED`() {
        val store = PermissionTestStore()

        // Simulate the launcher callback firing after user denies
        handlePermissionResult(granted = false, store = store, onResult = null)

        val wasAsked = store.get(PermissionManager.KEY_PERMISSION_ASKED) == "true"
        assertTrue("Store must contain KEY_PERMISSION_ASKED after denial", wasAsked)

        val context = RuntimeEnvironment.getApplication()
        // Ensure POST_NOTIFICATIONS is NOT granted in Robolectric
        Shadows.shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val permissionManager = PermissionManager(context)
        val status = permissionManager.getPermissionStatus(wasAsked = wasAsked)
        assertEquals(
            "After denial + KEY_PERMISSION_ASKED persisted, getPermissionStatus(wasAsked=true) must return DENIED",
            PermissionStatus.DENIED,
            status,
        )
    }
}

// =============================================================================
// Test helpers
// =============================================================================

/**
 * Minimal fake for [PermissionLauncher] that records whether launch() was called.
 *
 * [PermissionLauncher] is a testability seam extracted from [ActivityResultLauncher<String>]
 * so that [requestPushPermission] can be tested without a real Activity.
 */
internal class FakePermissionLauncher(private val onLaunch: () -> Unit) : PermissionLauncher {
    override fun launch(permission: String) {
        onLaunch()
    }
}

// feature: registration.permission-state
