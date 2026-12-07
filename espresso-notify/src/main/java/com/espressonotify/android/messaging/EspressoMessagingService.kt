package com.espressonotify.android.messaging

import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.EspressoNotify
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Executes [block], catching all [Throwable]s and forwarding them to [onError]
 * (when provided) and always to [EspressoNotify.config]'s `onError`, if the SDK is initialized.
 *
 * Extracted as a package-internal function (instead of a private member of
 * [EspressoMessagingService]) so that [EspressoMessagingServiceTest] (TC-10)
 * can verify the real catch semantics without relying on a mirrored standalone copy.
 *
 * D18: throwing from [FirebaseMessagingService] overrides kills the FCM worker process,
 * preventing the host app from receiving push messages until the next restart.
 *
 * @param onError  Optional callback invoked with the caught [Throwable]. Must never throw itself.
 * @param block    The operation to execute safely.
 */
internal inline fun safeBlock(noinline onError: ((Throwable) -> Unit)? = null, block: () -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        onError?.invoke(t)
        // AND-2 integration: forward to the host's configured onError, if the SDK is
        // initialized. EspressoNotify.config is null before initialize() — no-op then.
        EspressoLogger.reportError("EspressoMessagingService", t, EspressoNotify.config?.onError)
    }
}

/**
 * Core received-tracking logic extracted from [EspressoMessagingService.onMessageReceived] so
 * that [com.espressonotify.android.messaging.ReceivedTrackingTest] exercises the **real production
 * code path** rather than a mirrored test helper. This eliminates the regression blind-spot
 * where a change to the wiring in `onMessageReceived` would not be caught by the existing tests.
 *
 * Contract:
 * - Returns immediately (no-op) if [data] is empty — mirrors the guard in [onMessageReceived].
 * - Resolves the notification ID via [NotificationIdResolver] and, when present, calls
 *   [com.espressonotify.android.events.EventTracker.trackReceived] via [EspressoNotify.internalEventTracker].
 * - When no notification ID is found in [data] the call is a no-op (no tracking event fired).
 * - Silent best-effort: never throws (SH-5 / D18).
 *
 * Called by [EspressoMessagingService.onMessageReceived] (the sole production call-site) and by
 * [com.espressonotify.android.messaging.ReceivedTrackingTest] (test call-site).
 *
 * @param data The `RemoteMessage.data` map (or any String→String map in tests).
 */
internal fun trackReceivedFromData(data: Map<String, String>) {
    if (data.isEmpty()) return
    val notificationId: Long = NotificationIdResolver.resolve(data) ?: return
    // AND-29 / #886: route through the consent gate so that trackReceived is buffered when
    // requireConsent=true and consent has not yet been given. internalGateOrBuffer is a no-op
    // when Espresso is not initialized (internals == null).
    EspressoNotify.internalGateOrBuffer {
        EspressoNotify.internalEventTracker?.trackReceived(notificationId)
    }
}

/**
 * Firebase Cloud Messaging service for the Espresso Notify SDK (AND-8 / #822).
 *
 * This service is declared in the SDK's `AndroidManifest.xml` and merged into the host
 * application's manifest automatically. The host app does NOT need to declare this service.
 *
 * ### Responsibilities
 *
 * 1. **[onNewToken]** — handles FCM token rotation (D17):
 *    - Detects token changes via the stored prior value.
 *    - When the token changes, explicitly POSTs unregister(old) BEFORE register(new).
 *    - Records a `subscription` lifecycle event for analytics (#741).
 *    - Deduplicates: if the same token is delivered again, no API calls are made.
 *
 * 2. **[onMessageReceived]** — handles incoming FCM data messages:
 *    - Extracts `notificationId` (or `notification_id` fallback) from message data.
 *    - Dispatches tracking + display (placeholder; full display in AND-11 / #825).
 *
 * ### D18 — Never throw from FCM callbacks
 * Throwing from `onMessageReceived` or `onNewToken` terminates the FCM background process,
 * causing the host app to lose push message delivery indefinitely. All code in both overrides
 * is wrapped in [safe] which delegates to the package-level [safeBlock] function.
 *
 * ### D17 — Token rotation explicit unregister
 * See [TokenRotationHandler] for the full D17 sequence documentation.
 *
 * ### Manifest entry (AND-8)
 * Declared in the SDK's `AndroidManifest.xml`:
 * ```xml
 * <service
 *     android:name="com.espressonotify.android.messaging.EspressoMessagingService"
 *     android:exported="false">
 *     <intent-filter>
 *         <action android:name="com.google.firebase.MESSAGING_EVENT" />
 *     </intent-filter>
 * </service>
 * ```
 *
 * ### Data-only messages (D9 / #411)
 * The backend sends Android push notifications as **data-only** messages with `priority=high`
 * (backed by `native_dispatch.go`). Data-only messages ensure [onMessageReceived] is called
 * even when the app is in the background. Note that Doze and App Standby may still throttle
 * delivery — `received` events may undercount in power-saving modes.
 *
 * ### google-services.json
 * Required in the host application (NOT in the SDK module) for Firebase to initialize.
 * Unit tests use [FcmProvider] with injected [FcmTokenGetter] to bypass this requirement.
 */
public class EspressoMessagingService : FirebaseMessagingService() {

    /**
     * Called by Firebase when a new FCM registration token is generated.
     *
     * Delegates to [TokenRotationHandler] for the D17 rotation sequence.
     * Wrapped in [safe] per D18 — must never throw.
     */
    override fun onNewToken(token: String): Unit = safe {
        // The D17 rotation sequence lives in EspressoMessagingDelegate, shared with the apps that have their own service.
        EspressoMessagingDelegate.onNewToken(token)
    }

    /**
     * Called by Firebase when a data message is received.
     *
     * Shows the push and reports `received` (see [EspressoMessagingDelegate.onMessageReceived]). Wrapped in [safe] per D18 —
     * must never throw.
     */
    override fun onMessageReceived(message: RemoteMessage): Unit = safe {
        EspressoMessagingDelegate.onMessageReceived(applicationContext, message)
    }

    /**
     * Called by Firebase when the server deletes pending messages (e.g. quota exceeded or
     * messages older than 4 weeks). The SDK treats this as an informational callback.
     *
     * Wrapped in [safe] per D18 — must never throw.
     */
    override fun onDeletedMessages(): Unit = safe {
        // No SDK action required on deleted messages — the backend will retry via delivery_class
        // reconciliation. Log at DEBUG level if configured.
        com.espressonotify.android.core.EspressoLogger.sdkLog(
            com.espressonotify.android.core.LogLevel.INFO,
            "EspressoMessagingService",
            "onDeletedMessages: FCM server deleted pending messages (quota or TTL exceeded)",
        )
    }

    // -------------------------------------------------------------------------
    // D18 — safe{} wrapper — delegates to package-level safeBlock for testability
    // -------------------------------------------------------------------------

    private inline fun safe(block: () -> Unit) = safeBlock(onError = null, block = block)
}
