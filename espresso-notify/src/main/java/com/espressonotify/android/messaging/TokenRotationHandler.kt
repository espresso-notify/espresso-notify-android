package com.espressonotify.android.messaging

import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.device.DeviceIdentityManager
import com.espressonotify.android.device.DeviceInfo
import com.espressonotify.android.device.DeviceInfoCollector
import com.espressonotify.android.device.DeviceRegistrar
import com.espressonotify.android.device.IdentityTokenRenewal
import com.espressonotify.android.notifications.LifecycleRecorder
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.RetryPolicy
import com.espressonotify.android.transport.Transport
import com.espressonotify.android.transport.withRetry
import kotlinx.coroutines.CancellationException

/**
 * Handles FCM token rotation events (AND-8 / #822, NSDK-03 AC2, G-B5).
 *
 * Extracted from [EspressoMessagingService] so that the rotation sequence can be unit-tested without a
 * [com.google.firebase.messaging.FirebaseMessagingService] subclass (which needs Android instrumentation). The service and
 * the delegation of an app with its own service ([com.espressonotify.android.core.EspressoNotify.onNewToken]) both end here
 * through [EspressoMessagingDelegate.onNewToken].
 *
 * ### The sequence (D17)
 * When the FCM token changes (reinstall, app restore, periodic rotation) the backend may still hold an active row for the
 * OLD token, so:
 *  1. If `old != null && old != newToken` → POST /v1/devices/unregister with `{"pushToken": <old>}`. A failure of this step
 *     (the server never knew the old token: 404; a 5xx; no network) is logged and does NOT stop the rotation: the old row
 *     is reaped by the 410 of the next send anyway, and a device that loses its new token is worse than one that keeps a
 *     stale row.
 *  2. POST /v1/devices/register with the new token, built like [DeviceRegistrar] builds the body of `register()`: device id,
 *     app and OS versions, time zone, the chosen language (when the app chose one) and the signing key. The new token is stored once the server has it.
 *  3. POST /v1/devices/identify for the user the device already has (the server holds the new token anonymous, so a
 *     personalized send by external id would not reach it). A device without a user skips this step. A failure is logged
 *     and does not stop the rotation.
 *  4. POST /v1/devices/lifecycle with `{"push_token": <new>, "kind": "subscription", "from": <old>, "to": <new>}`.
 *
 * The first rotation of a device that never registered (`old == null`) runs steps 2 to 4 only.
 *
 * ### Consent and the disabled SDK
 * [isAllowed] is the consent gate of the SDK (`requireConsent` without consent, or `disableSDK()`): while it says no, a
 * rotation sends nothing and stores nothing (NSDK-06 AC2). The app's next `register()` reads the current FCM token.
 *
 * ### Dedup guard
 * When the token FCM hands over is the one already stored, [onNewToken] is a no-op.
 *
 * ### Error handling (D18)
 * A failure of the register step is reported through [onError] and never thrown: the callers are FCM callbacks.
 *
 * ### Field naming
 * The lifecycle endpoint uses snake_case `push_token` (`project_token_controller.go`) and `kind`; unregister uses
 * camelCase `pushToken` (`project_token_controller.go`).
 *
 * @param transport          HTTP transport — injected for testability.
 * @param store              Secure key-value store — reads/writes `"push_token"`.
 * @param lifecycleRecorder  Posts the `subscription` event. Defaults to a new instance sharing [transport] and [store].
 * @param onError            Receives the failure of the register step. Must never itself throw (D18).
 * @param deviceInfo         The device fields of the register body. Defaults to a collector without an app context.
 * @param signingPublicKey   The SPKI of the signing key to send with `register`, or null when signing is off.
 * @param isAllowed          The consent gate; true lets the rotation run.
 * @param onBlocked          Called with the new token when the gate said no, so the SDK can hold it: a token that arrives
 *                           while the SDK is disabled is registered by `enableSDK()` (it decides whether to keep it).
 * @param retry              How the register and the identify retry a failure that can pass (NSDK-03 AC5): the SDK passes
 *                           its production policy, a unit test that does not ask for retries gets a single try.
 * @param identityTokens     Renews an expired stored identity token once when the rotation identifies the user again (JWT-27);
 *                           the SDK passes the one it shares with the other calls.
 * @param language           The language the app chose with `setLanguage`, or null while it chose none: the register of the new
 *                           token carries it as `language`, so a rotation never drops the choice.
 * @param sdkMarker          The `sdk` the register of the new token carries: the wrapper's, when the app uses one.
 */
internal class TokenRotationHandler(
    private val transport: Transport,
    private val store: SecureStore,
    private val lifecycleRecorder: LifecycleRecorder = LifecycleRecorder(transport = transport, store = store),
    private val onError: ((Throwable) -> Unit)? = null,
    private val deviceInfo: () -> DeviceInfo = { DeviceInfoCollector(context = null, store = store).collect() },
    private val signingPublicKey: () -> String? = { null },
    private val isAllowed: () -> Boolean = { true },
    private val onBlocked: (String) -> Unit = {},
    private val retry: RetryPolicy = RetryPolicy.None,
    private val identityTokens: IdentityTokenRenewal = IdentityTokenRenewal.create(null, store),
    private val language: () -> String? = { null },
    private val sdkMarker: String = DeviceRegistrar.SDK_MARKER,
) {

    companion object {
        /** Key used to persist and read the last-seen FCM token in [SecureStore]. */
        internal const val KEY_PUSH_TOKEN = DeviceRegistrar.KEY_PUSH_TOKEN
    }

    /**
     * Handles a new FCM token, applying the rotation sequence if the token has changed.
     *
     * Called from [EspressoMessagingDelegate.onNewToken] inside a `try/catch`. Never throws (D18).
     *
     * @param newToken The new FCM registration token reported by Firebase.
     */
    suspend fun onNewToken(newToken: String) {
        if (!isAllowed()) {
            EspressoLogger.sdkLog(LogLevel.INFO, "TokenRotationHandler", "token rotation skipped: the SDK is disabled or waits for consent")
            onBlocked(newToken)
            return
        }
        val old = store.get(KEY_PUSH_TOKEN)

        // Dedup guard: if the token has not changed, do nothing.
        if (old != null && old == newToken) return

        try {
            if (old != null) unregisterOldToken(old)

            // Register the new token with the fields register() sends. The registrar stores the token once the server has it.
            registerNewToken(newToken)

            reidentify()

            // Record the subscription change (the dedup guard already passed above).
            lifecycleRecorder.recordLifecycle(kind = "subscription", from = old, to = newToken)
            EspressoLogger.sdkLog(LogLevel.INFO, "TokenRotationHandler", "push token registered")
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            EspressoLogger.reportError("TokenRotationHandler", t, onError)
        }
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /**
     * Posts the unregister request for the OLD token (camelCase `pushToken`); a 200 or a 404 `token_not_found` also ends the
     * unlink mark of that token (NPA-57). Its failure is logged and swallowed: the new token must still be registered.
     */
    private suspend fun unregisterOldToken(oldToken: String) {
        try {
            DeviceIdentityManager(transport = transport, store = store, identityTokens = identityTokens).unlink(oldToken)
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            EspressoLogger.sdkLog(LogLevel.WARN, "TokenRotationHandler", "old token not unregistered, registering the new one anyway (${EspressoLogger.describe(t)})")
        }
    }

    /** Registers the NEW token with the body `register()` builds (provider `fcm`, platform `android`, `sdk`, device fields, signing key). */
    private suspend fun registerNewToken(newToken: String) {
        val publicKey = try {
            signingPublicKey()
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            EspressoLogger.sdkLog(LogLevel.WARN, "TokenRotationHandler", "the signing key is unavailable, registering without it (${EspressoLogger.describe(t)})")
            null
        }
        withRetry(retry) {
            DeviceRegistrar(transport, store, sdkMarker).register(
                pushToken = newToken,
                deviceInfo = deviceInfo(),
                provider = "fcm",
                signingPublicKey = publicKey,
                signingKeyType = if (publicKey != null) "ecdsa_p256" else null,
                language = language(),
            )
        }
    }

    /** Identifies the user the device already has on the new token. A failure is logged: the next identity change tries again. */
    private suspend fun reidentify() {
        try {
            withRetry(retry) { DeviceIdentityManager(transport = transport, store = store, identityTokens = identityTokens).reidentify() }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            EspressoLogger.sdkLog(LogLevel.WARN, "TokenRotationHandler", "the user was not identified on the new token (${EspressoLogger.describe(t)})")
        }
    }
}
