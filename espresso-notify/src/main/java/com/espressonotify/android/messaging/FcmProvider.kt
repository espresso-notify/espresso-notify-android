package com.espressonotify.android.messaging

import com.espressonotify.android.core.EspressoLogger
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.tasks.await

/**
 * Seam interface for FCM token acquisition.
 *
 * Extracted so unit tests can run without google-services.json / Firebase initialization.
 * Production implementation calls [FirebaseMessaging.getInstance().token.await()].
 */
internal fun interface FcmTokenGetter {
    suspend fun getToken(): String
}

/**
 * Seam interface for FCM token deletion.
 *
 * Extracted so unit tests can run without Firebase initialization.
 */
internal fun interface FcmTokenDeleter {
    suspend fun deleteToken()
}

/**
 * Default [FcmTokenGetter] backed by [FirebaseMessaging].
 *
 * Requires that `google-services.json` is present in the host application
 * and that Firebase has been initialized before this is called.
 */
internal object FirebaseFcmTokenGetter : FcmTokenGetter {
    override suspend fun getToken(): String = FirebaseMessaging.getInstance().token.await()
}

/**
 * Default [FcmTokenDeleter] backed by [FirebaseMessaging].
 */
internal object FirebaseFcmTokenDeleter : FcmTokenDeleter {
    override suspend fun deleteToken() {
        FirebaseMessaging.getInstance().deleteToken().await()
    }
}

/**
 * Provides access to the device FCM push token (AND-8 / #822).
 *
 * ### D2 — Android always FCM
 * Android SDKs always use FCM as the push provider. There is no APNs path on Android.
 * The `provider` field on register MUST be `"fcm"` (not empty) or the backend defaults
 * to `"expo"` and the token is never dispatched to FCM.
 *
 * ### getToken()
 * Returns the current FCM registration token via [FcmTokenGetter.getToken].
 * If Firebase throws (e.g. not initialized, no network), the error is passed to [onError]
 * and `null` is returned. Callers must handle null (e.g. defer register until token available).
 *
 * ### deleteToken()
 * Deletes the current FCM token via [FcmTokenDeleter.deleteToken]. Used by `wipeLocalData()`
 * (#887 / AND-30) to force a fresh token on the next app launch. Failure is swallowed
 * (best-effort) per D18 — this should never crash the host.
 *
 * ### Seams
 * [tokenGetter] and [tokenDeleter] are injectable for unit testing without Firebase.
 * Production wiring uses [FirebaseFcmTokenGetter] / [FirebaseFcmTokenDeleter].
 *
 * @param tokenGetter  Strategy for retrieving the FCM token. Default: [FirebaseFcmTokenGetter].
 * @param tokenDeleter Strategy for deleting the FCM token. Default: [FirebaseFcmTokenDeleter].
 * @param onError      Callback invoked when Firebase throws. Must never itself throw (D18).
 */
internal class FcmProvider(
    private val tokenGetter: FcmTokenGetter = FirebaseFcmTokenGetter,
    private val tokenDeleter: FcmTokenDeleter = FirebaseFcmTokenDeleter,
    private val onError: ((Throwable) -> Unit)? = null,
) {

    /**
     * Returns the current FCM registration token, or `null` if Firebase throws.
     *
     * Errors are passed to [onError] and `null` is returned — callers must handle null.
     * This design prevents a Firebase initialization failure from crashing the SDK or host app.
     */
    suspend fun getToken(): String? =
        runCatching { tokenGetter.getToken() }
            .getOrElse { t ->
                EspressoLogger.reportError("FcmProvider", t, onError)
                null
            }

    /**
     * Deletes the current FCM registration token.
     *
     * Best-effort: failures are swallowed. The host app must not depend on this completing
     * successfully. Used by `wipeLocalData()` to force token rotation on the next launch.
     */
    suspend fun deleteToken() {
        runCatching { tokenDeleter.deleteToken() }
        // Intentional: failure is silent. deleteToken is best-effort for wipe flows.
    }
}
