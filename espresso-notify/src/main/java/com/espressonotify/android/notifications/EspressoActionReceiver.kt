package com.espressonotify.android.notifications

import com.espressonotify.android.core.EspressoLogger
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.annotation.RestrictTo
import androidx.core.app.RemoteInput
import com.espressonotify.android.core.EspressoNotify

/**
 * Receives notification action-button taps (including inline-reply submissions) and records
 * them as `clicked` analytics tracking events (AND-13 / #827).
 *
 * This receiver is the target of every [androidx.core.app.NotificationCompat.Action]
 * [android.app.PendingIntent] built by [CategoryManager.applyActions] via
 * [IntentFactory.action].
 *
 * ### What fires this receiver
 * - Tapping any action button rendered from a cached category (e.g. "Buy now", "Acknowledge").
 * - Submitting an inline-reply ([androidx.core.app.RemoteInput]) action — the system delivers
 *   the reply text as part of this same broadcast's extras before invoking [onReceive].
 *
 * ### trackClick (silent, SH-5)
 * Forwards the notification id and the id of the tapped action to [EspressoNotify.devices]`.trackClick` — a **silent**
 * best-effort call (SH-5); failures never propagate from this receiver.
 *
 * ### D18 — crash safety
 * The entire [onReceive] body is wrapped in try/catch, matching [EspressoDismissReceiver].
 * [BroadcastReceiver.onReceive] runs on the main thread with a short deadline; an uncaught
 * exception here would crash the host app process — never propagate.
 *
 * ### Auto-cancel the notification on tap
 * Action taps do not auto-dismiss the notification shade entry by default (unlike the content
 * intent, which has `setAutoCancel(true)`). We explicitly cancel the notification by the `(tag, id)` it was
 * posted under (the collapse key of the push, else its id: [NotificationFactory.cancel]) so a tapped action behaves
 * like a normal interaction, consistent with the tap-to-open path.
 *
 * ### Manifest entry
 * Declared in the SDK's `AndroidManifest.xml`:
 * ```xml
 * <receiver
 *     android:name="com.espressonotify.android.notifications.EspressoActionReceiver"
 *     android:exported="false" />
 * ```
 *
 * `exported="false"` — this receiver must not be accessible to other applications.
 *
 * @see IntentFactory.action
 * @see CategoryManager
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public class EspressoActionReceiver : BroadcastReceiver() {

    /**
     * Handles the action broadcast from the system.
     *
     * Extracts `"notification_id"` (Long) and `"action_id"` (String) extras set by
     * [IntentFactory.action] and forwards them to [EspressoNotify.devices]`.trackClick`. For
     * inline-reply actions, the reply text is read via [RemoteInput.getResultsFromIntent] and
     * handed to the app's listener (the contract defines no backend field for free-text
     * replies); the click is tracked exactly as for a regular action tap.
     *
     * @param context The receiver context (application context in practice).
     * @param intent  The intent delivered by the system, expected to contain `"notification_id"`
     *                (Long) and `"action_id"` (String) extras.
     */
    override fun onReceive(context: Context, intent: Intent) {
        try {
            val nid = intent.getLongExtra("notification_id", -1L)
            val actionId = intent.getStringExtra("action_id")
            if (nid < 0 || actionId == null) return // no valid (notification, action) pair

            // Inline-reply: the system injects the reply text into this same intent's extras. It goes to the app's listener
            // (NSDK-05 AC3); the backend has no field for free text, so it is not sent anywhere else.
            val replyText = RemoteInput.getResultsFromIntent(intent)
                ?.getCharSequence(CategoryManager.KEY_REPLY)?.toString()

            // Only an Intent the SDK made is acted on (TapSigner); the receiver is not exported, this is defense in depth.
            val payload = PayloadExtras.read(intent, nid)
            val url = PayloadExtras.urlOf(payload)
            val verified = TapSigner.verify(context, nid, url, actionId, payload, intent.getStringExtra(TapSigner.EXTRA_TAG))
            if (!verified) {
                NotificationOpenDispatcher.dispatch(
                    NotificationOpenedEvent(nid, payload, url, actionId, replyText, verified = false),
                )
                return
            }

            EspressoNotify.devices.trackClick(nid, actionId)

            // Dismiss the notification from the shade, mirroring tap-to-open's auto-cancel. It was posted under the collapse key
            // of the push when it had one, else under its id: NotificationFactory.cancel finds the tag it carries.
            NotificationFactory.cancel(context, nid)

            // AND-32 / #892: cancel the group summary when this was the last individual
            // notification. The cancel() above already removed the actioned notification, so
            // cancelSummaryIfGroupEmpty sees the up-to-date shade state.
            NotificationFactory.cancelSummaryIfGroupEmpty(context)

            // NPA-06: an action is an interaction with the notification: clears the badge as an open does.
            BadgeController.onOpen(context)

            // Tell the app which action was chosen, with the payload and the reply (NSDK-05 AC1, AC3). After the tracking, so
            // a listener that fails never costs the `clicked` event.
            NotificationOpenDispatcher.dispatch(
                NotificationOpenedEvent(
                    notificationId = nid,
                    payload = payload,
                    url = url,
                    actionId = actionId,
                    replyText = replyText,
                ),
            )
        } catch (t: Throwable) {
            // D18: never propagate from a BroadcastReceiver callback.
            EspressoLogger.reportError("EspressoActionReceiver", t, EspressoNotify.config?.onError)
        }
    }
}
