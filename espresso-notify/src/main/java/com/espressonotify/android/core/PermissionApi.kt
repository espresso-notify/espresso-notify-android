package com.espressonotify.android.core

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.espressonotify.android.notifications.ActivityResultPermissionLauncher
import com.espressonotify.android.notifications.PermissionLauncher
import com.espressonotify.android.notifications.PermissionManager
import com.espressonotify.android.notifications.handlePermissionResult
import com.espressonotify.android.notifications.requestPushPermission
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import java.util.concurrent.atomic.AtomicInteger

/**
 * The notification permission, behind `EspressoNotify.permissionStatus`, `requestPermission` and `openNotificationSettings`
 * (NSDK-05 AC4, G-S12; React Native `usePushPermission` parity).
 *
 * POST_NOTIFICATIONS is a runtime permission from Android 13 (API 33); below it notifications are on unless the user turns them
 * off in the settings, and there is nothing to ask.
 */
internal object PermissionApi {

    private val requests = AtomicInteger()

    /**
     * The request code of the prompt [request] shows for a plain [Activity] (an app whose activity is not a `ComponentActivity`, such as
     * the default activity of a Flutter app). It is below 65536, so a `FragmentActivity` accepts it too.
     */
    internal const val ACTIVITY_REQUEST_CODE = 24731

    /** The prompt of a plain [Activity] that waits for its answer, and the callers to tell when it comes. */
    private class PendingPrompt(
        val context: Context,
        val store: SecureStore,
        val callbacks: MutableList<((PermissionStatus) -> Unit)?>,
    )

    private var pending: PendingPrompt? = null

    /** The status: GRANTED, DENIED once the user was asked and refused, UNDETERMINED when never asked. */
    fun status(context: Context, store: SecureStore): PermissionStatus =
        PermissionManager(context).getPermissionStatus(store.contains(PermissionManager.KEY_PERMISSION_ASKED))

    /**
     * Asks for POST_NOTIFICATIONS when the system needs it asked (API 33 and up, an app that targets 33 or more, not yet
     * granted); otherwise answers with the status at once. The launcher is registered with the activity's registry directly,
     * so this works at any moment of the activity's life, not only before it starts, and is released after the answer.
     */
    fun request(activity: ComponentActivity, store: SecureStore, onResult: ((PermissionStatus) -> Unit)?) {
        val context = activity.applicationContext
        val current = status(context, store)
        if (current == PermissionStatus.GRANTED) {
            respond(onResult, current)
            return
        }
        val key = "espresso_notify_permission_${requests.incrementAndGet()}"
        var registered: androidx.activity.result.ActivityResultLauncher<String>? = null
        registered = activity.activityResultRegistry.register(key, ActivityResultContracts.RequestPermission()) { granted ->
            registered?.unregister()
            handlePermissionResult(granted = granted, store = store, onResult = onResult)
        }
        val launcher: PermissionLauncher = ActivityResultPermissionLauncher(registered)
        var launched = false
        requestPushPermission(
            activity = activity,
            targetSdkVersion = activity.applicationInfo.targetSdkVersion,
            permissionGranted = false,
            launcher = object : PermissionLauncher {
                override fun launch(permission: String) {
                    launched = true
                    launcher.launch(permission)
                }
            },
        )
        if (!launched) {
            // The system does not ask in this case (below API 33, or an app that targets below 33): nothing to wait for.
            registered.unregister()
            respond(onResult, current)
        }
    }

    /**
     * [request] for a plain [Activity]: the system prompt goes through `Activity.requestPermissions` and its answer comes back
     * through [onActivityResult], which the host forwards from `onRequestPermissionsResult`. A call made while a prompt is on
     * screen waits for that prompt and gets its answer; no second prompt is shown. Same rules as [request] for when the system
     * does not ask: [onResult] then runs at once with the current status.
     */
    @Synchronized
    fun requestWithActivity(activity: Activity, store: SecureStore, onResult: ((PermissionStatus) -> Unit)?) {
        val context = activity.applicationContext
        val current = status(context, store)
        if (current == PermissionStatus.GRANTED) {
            respond(onResult, current)
            return
        }
        pending?.let {
            it.callbacks += onResult
            return
        }
        var launched = false
        requestPushPermission(
            activity = null,
            targetSdkVersion = activity.applicationInfo.targetSdkVersion,
            permissionGranted = false,
            launcher = object : PermissionLauncher {
                override fun launch(permission: String) {
                    pending = PendingPrompt(context, store, mutableListOf(onResult))
                    try {
                        activity.requestPermissions(arrayOf(permission), ACTIVITY_REQUEST_CODE)
                        launched = true
                    } catch (t: Throwable) {
                        pending = null
                        throw t
                    }
                }
            },
        )
        if (!launched) {
            // The system does not ask in this case (below API 33, or an app that targets below 33): nothing to wait for.
            respond(onResult, current)
        }
    }

    /**
     * The answer of the prompt [requestWithActivity] showed. True when it was this SDK's prompt (the host then has nothing more to
     * do with the result), false for any other request code or when no prompt of the SDK is waiting. A refusal is remembered as
     * "asked", so the status reads DENIED afterwards; a prompt the system cancelled (empty results, for example when the activity
     * was recreated) is not a refusal and leaves the status as it was.
     */
    @Synchronized
    fun onActivityResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray): Boolean {
        if (requestCode != ACTIVITY_REQUEST_CODE) return false
        val prompt = pending ?: return false
        pending = null
        val index = permissions.indexOf(Manifest.permission.POST_NOTIFICATIONS)
        if (index < 0 || index >= grantResults.size) {
            val unchanged = status(prompt.context, prompt.store)
            prompt.callbacks.forEach { respond(it, unchanged) }
            return true
        }
        val granted = grantResults[index] == PackageManager.PERMISSION_GRANTED
        handlePermissionResult(granted = granted, store = prompt.store) { result ->
            prompt.callbacks.forEach { respond(it, result) }
        }
        return true
    }

    /** Forgets a prompt that waits for its answer. For the tests of the SDK. */
    @Synchronized
    fun resetPending() {
        pending = null
    }

    /** Opens the notification settings of the app. Never throws. */
    fun openSettings(context: Context) {
        try {
            PermissionManager(context.applicationContext).openNotificationSettings()
        } catch (t: Throwable) {
            EspressoLogger.reportError("PermissionApi", t, EspressoNotify.config?.onError)
        }
    }

    /** The store to remember that the user was asked: the SDK's, or the same file opened directly before `initialize`. */
    fun storeFor(context: Context): SecureStore = EspressoNotify.internalStore ?: SharedPreferencesSecureStore(context.applicationContext)

    private fun respond(onResult: ((PermissionStatus) -> Unit)?, status: PermissionStatus) {
        try {
            onResult?.invoke(status)
        } catch (t: Throwable) {
            EspressoLogger.reportError("PermissionApi", t, EspressoNotify.config?.onError)
        }
    }
}
