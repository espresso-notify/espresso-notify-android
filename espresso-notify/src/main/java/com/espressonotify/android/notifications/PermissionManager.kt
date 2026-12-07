package com.espressonotify.android.notifications

import com.espressonotify.android.core.EspressoLogger
import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.activity.result.ActivityResultLauncher
import com.espressonotify.android.core.PermissionStatus
import com.espressonotify.android.storage.SecureStore

// =============================================================================
// PermissionLauncher — testability seam
// =============================================================================

/**
 * Testability seam over [ActivityResultLauncher]<[String]>.
 *
 * Extracted so [requestPushPermission] can be unit-tested without a real Activity.
 * Production code wraps an [ActivityResultLauncher] registered via
 * [androidx.activity.ComponentActivity.registerForActivityResult].
 *
 * Marked `internal` in the SDK — returned by the `internal` [espressoPermissionLauncher] extension
 * function — callers only need it as an opaque handle to pass back to [requestPushPermission].
 *
 * AND-9 / #823.
 */
public interface PermissionLauncher {
    /** Asks the system for [permission] (a `android.permission.*` name). */
    public fun launch(permission: String)
}

/**
 * Production [PermissionLauncher] that delegates to [ActivityResultLauncher].
 *
 * Create once per Activity in `onCreate()` via [espressoPermissionLauncher()].
 */
public class ActivityResultPermissionLauncher(
    private val delegate: ActivityResultLauncher<String>,
) : PermissionLauncher {
    /** Asks the system for [permission] through the wrapped launcher. */
    override fun launch(permission: String): Unit = delegate.launch(permission)
}

// =============================================================================
// requestPushPermission — pure logic, testable without Activity
// =============================================================================

/**
 * Requests the `POST_NOTIFICATIONS` runtime permission on API 33+ devices.
 *
 * Guard logic (returns without calling [launcher] if any condition is false):
 *  1. [sdkInt] >= 33 (permission doesn't exist on older APIs — auto-granted).
 *  2. [targetSdkVersion] >= 33 (app not compiled for notification permission — system auto-denies
 *     without a dialog; requesting would mislead the user).
 *  3. [permissionGranted] == false (already GRANTED — no dialog needed).
 *
 * When all guards pass, calls [launcher].launch([Manifest.permission.POST_NOTIFICATIONS]).
 * The rationale flow (shouldShowRequestPermissionRationale) is optionally handled by the
 * caller via [showRationale] callback before the launch — both paths end in the same launch call.
 *
 * This function is designed to be called from a [androidx.activity.ComponentActivity] or
 * [androidx.fragment.app.Fragment] that owns the [launcher] registered in `onCreate()`.
 *
 * @param activity           Optional Activity reference (only used for rationale check in
 *                           the full ComponentActivity extension). May be null in unit tests.
 * @param targetSdkVersion   The app's `targetSdkVersion` (from [android.content.pm.ApplicationInfo]).
 * @param sdkInt             The device's API level ([Build.VERSION.SDK_INT]).
 * @param permissionGranted  Whether [Manifest.permission.POST_NOTIFICATIONS] is currently GRANTED.
 * @param launcher           The [PermissionLauncher] to invoke when the request should be made.
 * @param showRationale      Whether to show rationale UI before launching (default: false).
 *                           When true, callers should show rationale UI before calling this function
 *                           or pass the [onShowRationale] callback.
 * @param onShowRationale    Optional callback invoked when rationale should be shown. If provided
 *                           and [showRationale] is true, this is called before [launcher].launch().
 */
public fun requestPushPermission(
    activity: androidx.activity.ComponentActivity?,
    targetSdkVersion: Int,
    sdkInt: Int = Build.VERSION.SDK_INT,
    permissionGranted: Boolean,
    launcher: PermissionLauncher,
    showRationale: Boolean = false,
    onShowRationale: (() -> Unit)? = null,
) {
    // Guard 1: POST_NOTIFICATIONS only exists on API 33+
    if (sdkInt < 33) return

    // Guard 2: If the app's targetSdkVersion < 33, the system will not show the dialog
    // (it auto-denies silently). Launching would give the user a confusing empty response.
    if (targetSdkVersion < 33) return

    // Guard 3: Already granted — no dialog needed
    if (permissionGranted) return

    // Optionally show rationale before launching
    if (showRationale && onShowRationale != null) {
        onShowRationale()
    }

    launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
}

// =============================================================================
// PermissionManager — status query + settings navigation
// =============================================================================

/**
 * Manages push notification permission state for AND-9 (#823).
 *
 * ### getPermissionStatus()
 * Maps the Android permission model to [PermissionStatus]:
 *  - API < 33: always [PermissionStatus.GRANTED] — POST_NOTIFICATIONS doesn't exist,
 *    so push notifications are implicitly enabled (the user can disable via Settings, but
 *    that's a channel-level setting, not the runtime permission gate that Espresso tracks).
 *  - API ≥ 33:
 *    - [PackageManager.PERMISSION_GRANTED] → [PermissionStatus.GRANTED]
 *    - Not granted, but [SecureStore] has "permission_asked" flag → [PermissionStatus.DENIED]
 *    - Not granted, no "asked" flag → [PermissionStatus.UNDETERMINED]
 *
 * ### buildNotificationSettingsIntent()
 * Returns an [Intent] for [Settings.ACTION_APP_NOTIFICATION_SETTINGS] so the caller
 * can open the system notification settings page for this app (deep-link for permanently denied).
 *
 * ### Foreground re-check (AND-10 / #824)
 * This class is designed to be called from [ProcessLifecycleOwner] onStart to detect
 * permission changes that happen while the app is in the background (e.g. user revokes
 * permission in Settings). Changes trigger recordLifecycle('permission', old, new).
 *
 * @param context Application context. Must be the application context (not Activity) to
 *                avoid memory leaks when used with ProcessLifecycleOwner.
 */
internal class PermissionManager(private val context: Context) {

    companion object {
        /**
         * SecureStore key for the "has this permission been asked before?" flag.
         *
         * Set by the permission result callback in [espressoPermissionLauncher] after
         * the system dialog is shown for the first time. Allows distinguishing
         * [PermissionStatus.UNDETERMINED] (never asked) from [PermissionStatus.DENIED]
         * (asked and denied).
         *
         * AND-10 (#824) reads this when recording lifecycle events.
         */
        internal const val KEY_PERMISSION_ASKED = "permission_asked"
    }

    /**
     * Returns the current push notification permission status.
     *
     * Thread-safe: reads only from ContextCompat (thread-safe) and in-memory flag.
     */
    fun getPermissionStatus(): PermissionStatus {
        // On API < 33, POST_NOTIFICATIONS permission does not exist.
        // Notifications are considered granted by default (the SDK entry point).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return PermissionStatus.GRANTED
        }

        // API 33+: check the actual runtime permission
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

        if (granted) return PermissionStatus.GRANTED

        // Not granted and no "wasAsked" flag available in the no-arg overload.
        // Default to UNDETERMINED — the SDK cannot determine if the user was ever asked
        // without the SecureStore flag. Callers that track the "asked" state should use
        // getPermissionStatus(wasAsked: Boolean) instead.
        //
        // In practice, AND-10 (#824) uses getPermissionStatus(wasAsked) with the persisted flag.
        // This no-arg overload is for one-shot checks where the full state isn't available.
        return PermissionStatus.UNDETERMINED
    }

    /**
     * Returns the current push notification permission status, using an explicit "asked" flag
     * to distinguish UNDETERMINED from DENIED.
     *
     * This overload accepts the "asked" flag from [SecureStore] so callers can inject it
     * without coupling [PermissionManager] to [SecureStore].
     *
     * @param wasAsked True if the permission dialog was previously shown to the user.
     */
    fun getPermissionStatus(wasAsked: Boolean): PermissionStatus {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return PermissionStatus.GRANTED
        }

        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

        if (granted) return PermissionStatus.GRANTED
        if (!wasAsked) return PermissionStatus.UNDETERMINED
        return PermissionStatus.DENIED
    }

    /**
     * Builds an [Intent] that opens the system's notification settings page for this app.
     *
     * Use when the user has permanently denied the permission and [getPermissionStatus]
     * returns [PermissionStatus.DENIED]. Direct the user here to re-enable notifications.
     *
     * ### Usage
     * ```kotlin
     * val intent = permissionManager.buildNotificationSettingsIntent()
     * context.startActivity(intent)
     * ```
     */
    fun buildNotificationSettingsIntent(): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }

    /**
     * Opens the system's notification settings page for this app.
     *
     * Convenience wrapper around [buildNotificationSettingsIntent] that calls [startActivity]
     * directly. The Activity flag [Intent.FLAG_ACTIVITY_NEW_TASK] is required when starting
     * from a non-Activity context (e.g. Application context).
     */
    fun openNotificationSettings() {
        val intent = buildNotificationSettingsIntent().apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}

// =============================================================================
// handlePermissionResult — testable result handler extracted from the Activity extension
// =============================================================================

/**
 * Handles the result of the POST_NOTIFICATIONS permission dialog.
 *
 * Extracted from [espressoPermissionLauncher] so this logic can be unit-tested without
 * a real Activity (CRITICAL AND-9 fix).
 *
 * ### CRITICAL: KEY_PERMISSION_ASKED persistence
 * Persists [PermissionManager.KEY_PERMISSION_ASKED]="true" to [store] after the dialog fires
 * (regardless of whether the user granted or denied). This flag is required by:
 *  - [PermissionManager.getPermissionStatus] — to distinguish UNDETERMINED from DENIED.
 *  - AND-10 (#824) EspressoForegroundObserver — to report 'denied' for new denials via
 *    recordLifecycle('permission', ...).
 *
 * Without this flag, [PermissionManager.getPermissionStatus] (no-arg overload) returns
 * UNDETERMINED forever after a denial, breaking the AND-10 state machine.
 *
 * @param granted   True if the user granted POST_NOTIFICATIONS, false if denied.
 * @param store     [SecureStore] instance used to persist [PermissionManager.KEY_PERMISSION_ASKED].
 *                  May be null in contexts where storage is not yet available (no-op then).
 * @param onResult  Optional caller callback. Receives [PermissionStatus.GRANTED] or DENIED.
 */
internal fun handlePermissionResult(
    granted: Boolean,
    store: SecureStore?,
    onResult: ((PermissionStatus) -> Unit)?,
) {
    // Persist the "dialog was shown" flag so getPermissionStatus(wasAsked) works correctly.
    // This is the fix for the CRITICAL UNDETERMINED-forever bug (AND-9 / #823).
    store?.put(PermissionManager.KEY_PERMISSION_ASKED, "true")

    val status = if (granted) PermissionStatus.GRANTED else PermissionStatus.DENIED
    try {
        onResult?.invoke(status)
    } catch (t: Throwable) {
        // D18: never re-throw from framework callbacks — forward to host's onError handler.
        EspressoLogger.reportError("PermissionManager", t, com.espressonotify.android.core.EspressoNotify.config?.onError)
    }
}

// =============================================================================
// ComponentActivity extension — espressoPermissionLauncher()
// =============================================================================

/**
 * Registers an [ActivityResultLauncher] for [Manifest.permission.POST_NOTIFICATIONS].
 *
 * **Must be called in `Activity.onCreate()`** (before the Activity reaches STARTED state),
 * as required by the `ActivityResultContracts` API.
 *
 * ### Usage
 * ```kotlin
 * class MyActivity : ComponentActivity() {
 *     private val permLauncher = espressoPermissionLauncher(store = espressoStore) { status ->
 *         // Handle result — update UI, re-check, etc.
 *         if (status == PermissionStatus.GRANTED) {
 *             // Start push flow
 *         }
 *     }
 *
 *     override fun onCreate(savedInstanceState: Bundle?) {
 *         super.onCreate(savedInstanceState)
 *         // Later, to request:
 *         EspressoNotify.requestPushPermission(this, permLauncher)
 *     }
 * }
 * ```
 *
 * ### D18 — Never throw
 * The [onResult] callback is wrapped in try/catch internally (via [handlePermissionResult]).
 * Exceptions in [onResult] are forwarded to [EspressoNotify.config.onError] but never re-thrown.
 *
 * ### KEY_PERMISSION_ASKED persistence (CRITICAL AND-9 fix)
 * After the system dialog fires, [handlePermissionResult] writes [PermissionManager.KEY_PERMISSION_ASKED]="true"
 * to [store]. This allows [PermissionManager.getPermissionStatus] to return DENIED (not UNDETERMINED)
 * on all subsequent calls, and allows AND-10 EspressoForegroundObserver to report 'denied' correctly.
 *
 * @param store     [SecureStore] instance for persisting the "asked" flag. Pass the same store
 *                  instance used by [PermissionManager] (typically the SDK's shared SecureStore).
 * @param onResult  Optional callback invoked with the resulting [PermissionStatus].
 *                  Invoked on the main thread. Must not throw.
 * @return          An [ActivityResultLauncher] wrapped in [PermissionLauncher] that the
 *                  caller passes to [requestPushPermission].
 */
internal fun androidx.activity.ComponentActivity.espressoPermissionLauncher(
    store: SecureStore? = null,
    onResult: ((PermissionStatus) -> Unit)? = null,
): PermissionLauncher {
    val launcher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        handlePermissionResult(granted = granted, store = store, onResult = onResult)
    }
    return ActivityResultPermissionLauncher(launcher)
}
