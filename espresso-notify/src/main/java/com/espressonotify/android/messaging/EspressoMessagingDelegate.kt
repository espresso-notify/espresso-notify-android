package com.espressonotify.android.messaging

import android.content.Context
import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.notifications.ChannelManager
import com.espressonotify.android.notifications.EspressoForegroundPresentation
import com.espressonotify.android.notifications.EspressoForegroundNotification
import com.espressonotify.android.notifications.ForegroundDecision
import com.espressonotify.android.notifications.ForegroundHook
import com.espressonotify.android.notifications.ForegroundState
import com.espressonotify.android.notifications.NotificationFactory
import com.espressonotify.android.notifications.RichNotificationWorker
import com.espressonotify.android.notifications.SilentPushDispatcher
import com.espressonotify.android.notifications.SilentPushEvent
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.launch

/**
 * What the Espresso Notify SDK does with a message and with a token from FCM (NSDK-03 AC11, G-S10), in one place for the two
 * ways in: the SDK's own [EspressoMessagingService], and an app that already has a `FirebaseMessagingService` of its own and
 * hands both callbacks to [EspressoNotify.onMessageReceived] and [EspressoNotify.onNewToken].
 *
 * Never throws; the callers are FCM callbacks (D18).
 */
internal object EspressoMessagingDelegate {

    /**
     * Shows the push in [message] and reports `received`.
     *
     *  - What is shown comes from [NotificationFactory.displayData]: the `data` keys, and the `notification` block of a push
     *    sent to a token registered by the React Native SDK.
     *  - A message without a notification id is not an Espresso push: nothing is done.
     *  - A push with neither title nor body is silent (NSDK-02 AC4, NPA-01): nothing is posted and nothing is reported; it is
     *    handed to the listeners of [EspressoNotify.onSilentPush] (or queued for the first one) before this returns.
     *  - While the app is in the foreground, [EspressoConfig.foregroundPresentation] decides how it shows (NPA-02): with no
     *    list entry nothing is posted (`received` is still reported once), with no banner or no sound it is posted quiet.
     *  - A push with an image is posted by an expedited worker once the image is downloaded (the callback has about ten
     *    seconds); a push without one is posted at once.
     *
     * @return `true` when the message is an Espresso push (it carries a notification id), whether it was shown or silent;
     *         `false` when it is not, so the app's own service can handle it.
     */
    fun onMessageReceived(context: Context, message: RemoteMessage): Boolean {
        val content = NotificationFactory.displayData(message)
        // The backend puts the notification id in the data of every push it sends. A message without one is not an Espresso
        // push (the app's own, or a test from the Firebase console): the SDK leaves it alone and says so.
        if (NotificationIdResolver.resolve(content) == null) return false

        // A push with neither title nor body is silent: nothing is posted and no `received` is reported (NSDK-02 AC4).
        if (NotificationFactory.isSilent(content)) {
            dispatchSilent(message)
            return true
        }

        // Track 'received' event for data-only messages (AND-16 / #718, D9).
        // Delegates to the extracted package-internal function so ReceivedTrackingTest exercises
        // the real wiring (not a mirrored helper copy). See trackReceivedFromData() KDoc.
        trackReceivedFromData(message.data)

        // AND-11 (#825): dispatch notification display.
        // Rich media (image URL present) → offload to expedited WorkManager (D9: onMessageReceived
        // has a limited execution window — inline download is not viable).
        // Text-only → post synchronously from the FCM callback (safe within the window).
        // NPA-02: how the push shows while the app is in the foreground. The decision is made here, once, and the worker
        // receives it serialized, so a change of state before the worker runs cannot change it. `received` is already
        // reported above, so a push with no list entry is still counted once.
        val default = EspressoNotify.config?.foregroundPresentation ?: EspressoForegroundPresentation()
        // NPA-44: in the foreground the app's hook, when set, decides this push in place of the default.
        val decision = if (ForegroundState.isForeground()) {
            ForegroundHook.decide(foregroundNotification(content, message.data), default)
        } else {
            ForegroundDecision.FULL
        }
        if (!decision.post) return true

        val imageUrl = content["image"]
        if (!imageUrl.isNullOrEmpty()) {
            RichNotificationWorker.enqueue(context, content, imageUrl, decision)
        } else {
            // Ensure channels exist before posting (idempotent, fast on repeated calls)
            ChannelManager.ensure(context)
            NotificationFactory.post(context, content, null, decision)
        }
        return true
    }

    /** What the app's foreground hook sees of a visible push: the id, the title and body shown, and the data without internal keys. */
    private fun foregroundNotification(content: Map<String, String?>, raw: Map<String, String>): EspressoForegroundNotification {
        val data = raw.filterKeys { !isInternalKey(it) }
        val id = (data["notificationId"] ?: data["notification_id"])?.takeIf { it.isNotEmpty() }
        return EspressoForegroundNotification(id, content["title"]?.takeIf { it.isNotEmpty() }, content["body"]?.takeIf { it.isNotEmpty() }, data)
    }

    /** Keys that belong to FCM or to the SDK: the app does not see them in a [SilentPushEvent]. */
    private fun isInternalKey(key: String): Boolean =
        key.startsWith("google.") || key.startsWith("gcm.") || key.startsWith("espresso_") || key == "from" || key == "collapse_key"

    /** Hands a silent push to the app's listeners. Never throws: a failure here must not break the FCM callback. */
    private fun dispatchSilent(message: RemoteMessage) {
        try {
            val data = message.data.filterKeys { !isInternalKey(it) }
            val id = (data["notificationId"] ?: data["notification_id"])?.takeIf { it.isNotEmpty() }
            SilentPushDispatcher.dispatch(SilentPushEvent(id, data), message.messageId)
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoMessagingDelegate", t, EspressoNotify.config?.onError)
        }
    }

    /**
     * Registers a rotated FCM token (D17, see [TokenRotationHandler]). A no-op before [EspressoNotify.initialize]: there is
     * nothing to rotate without a configured backend.
     */
    fun onNewToken(token: String) {
        val handler = EspressoNotify.internalTokenRotationHandler ?: return
        val scope = EspressoNotify.internalScope ?: return

        scope.launch {
            // D18: wrap the coroutine body in its own try/catch so that any exception thrown
            // by handler.onNewToken() (or the TokenRotationHandler internals) is caught here
            // and forwarded to onError. Without this, an uncaught coroutine exception propagates
            // to the SupervisorJob's uncaught-exception handler and bypasses both the
            // TokenRotationHandler.onError callback and EspressoConfig.onError, silently
            // losing the error notification from the host app.
            try {
                handler.onNewToken(token)
            } catch (t: Throwable) {
                EspressoLogger.reportError("EspressoMessagingDelegate", t, EspressoNotify.config?.onError)
            }
        }
    }
}
