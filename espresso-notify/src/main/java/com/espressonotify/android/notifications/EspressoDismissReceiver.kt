package com.espressonotify.android.notifications

import com.espressonotify.android.core.EspressoLogger
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.espressonotify.android.core.EspressoNotify

/**
 * Executes [block], catching all [Throwable]s and forwarding them to
 * [com.espressonotify.android.core.EspressoConfig.onError] (when the SDK is initialized).
 *
 * Extracted as a package-internal function so that [EspressoDismissReceiverTest] (TC-DR-4b)
 * can verify the real catch semantics without relying on a contrived mechanism (e.g. a null
 * Intent that would trigger Kotlin's call-site null check before the try block).
 *
 * D18: throwing from [BroadcastReceiver.onReceive] can abort the receiver and risk crashing
 * the host app process. We never propagate.
 *
 * @param block The operation to execute safely. Must never throw itself — any exception is
 *              caught here and forwarded to [EspressoNotify.config]'s `onError`.
 */
internal inline fun receiverSafeBlock(block: () -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        // D18: never propagate from a BroadcastReceiver callback.
        EspressoLogger.reportError("EspressoDismissReceiver", t, EspressoNotify.config?.onError)
    }
}

/**
 * Receives notification dismiss events and records them as analytics tracking events
 * (AND-12 / #826, AND-16 / #830, #740).
 *
 * This receiver is set as the `deleteIntent` on every Espresso notification (via
 * [IntentFactory.delete]). The Android system fires it when the user swipes away a
 * notification or presses "Clear All" in the notification shade.
 *
 * ### What fires this receiver
 * - Swipe-to-dismiss on a single notification.
 * - "Clear All" notifications button.
 *
 * ### What does NOT fire this receiver
 * - Tapping the notification (that fires the content PendingIntent and also auto-cancels,
 *   but auto-cancel does NOT trigger the deleteIntent).
 * - The notification expiring on its own (timeout, if set).
 *
 * This is the Android platform contract: `deleteIntent` fires on user-initiated dismissal only.
 * This is documented in SH-12 / #883 as an honest limit — we never conflate "dismissed" with
 * "tapped".
 *
 * ### D18 — crash safety
 * The entire [onReceive] body is wrapped via [receiverSafeBlock]. BroadcastReceiver.onReceive()
 * runs on the main thread with a short (10s) deadline; any uncaught exception aborts the
 * receiver but also risks crashing the host app process. We never propagate.
 *
 * ### Manifest entry (added in AND-12 step 4)
 * Declared in the SDK's `AndroidManifest.xml`:
 * ```xml
 * <receiver
 *     android:name="com.espressonotify.android.notifications.EspressoDismissReceiver"
 *     android:exported="false" />
 * ```
 *
 * `exported="false"` — this receiver must not be accessible to other applications.
 *
 * ### AND-16 — dismissed tracking (completed)
 * The `"dismissed"` event is forwarded to `POST /v1/notifications/track` via
 * [EspressoNotify.internalEventTracker]. Silent, fire-and-forget — any failure is routed to
 * [EspressoNotify.config]'s `onError` and swallowed (SH-5).
 *
 * @see IntentFactory
 * @see NotificationFactory
 */
public class EspressoDismissReceiver : BroadcastReceiver() {

    /**
     * Handles the dismiss broadcast from the system.
     *
     * Extracts the notification ID from the `"notification_id"` extra (Long) and records
     * a "dismissed" tracking event. Fully crash-safe per D18 — any exception is forwarded
     * to [EspressoNotify.config]'s `onError` callback via [receiverSafeBlock]; it is never re-thrown.
     *
     * @param context The receiver context (application context in practice).
     * @param intent  The intent delivered by the system. Expected to contain a
     *                `"notification_id"` long extra set by [IntentFactory.delete].
     */
    override fun onReceive(context: Context, intent: Intent): Unit = receiverSafeBlock {
        val nid = intent.getLongExtra("notification_id", -1L)
        if (nid < 0) return@receiverSafeBlock // no valid notification ID — nothing to track

        // AND-16 / #740: track 'dismissed' event.
        // Fires on swipe-to-dismiss and "Clear All" — does NOT fire on tap (the content
        // intent handles that path; auto-cancel does not trigger deleteIntent).
        // This is the Android platform contract for deleteIntent (SH-12 / #883).
        //
        // AND-29 / #886: route through the consent gate so that trackDismissed is buffered
        // when requireConsent=true and consent has not yet been given.
        EspressoNotify.internalGateOrBuffer {
            EspressoNotify.internalEventTracker?.trackDismissed(nid)
        }

        // AND-32 / #892: cancel the group summary when this was the last individual notification.
        // Android fires deleteIntent after the notification is already removed from the shade,
        // so at this point the dismissed notification is no longer active — query the remaining
        // notifications and cancel the phantom summary if none are left.
        NotificationFactory.cancelSummaryIfGroupEmpty(context)
    }
}
