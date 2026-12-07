package com.espressonotify.android.notifications

import android.content.Intent
import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.LogLevel

/**
 * What the app is told when the user taps a notification or one of its action buttons (NSDK-05 AC1, AC3; React Native
 * `NotificationOpenedEvent`).
 *
 * @property notificationId The id of the notification.
 * @property payload        The `data` of the push, as strings: the keys the app sent, the id as `notificationId` and the
 *                          link as `url`. Keys that belong to FCM or to the SDK (`google.*`, `gcm.*`, `from`,
 *                          `collapse_key`) are not in it.
 * @property url            The link of the push (`url`, else `deep_link`), or `null`.
 * @property actionId       The `identifier` of the action button the user chose, or `null` for a tap on the notification.
 * @property replyText      What the user typed into a text-input action, or `null`. It is user input, never data the server
 *                          sent: [verified] does not cover it (Android writes it into the mutable Intent of the reply
 *                          action when the user answers), so treat it as untrusted text.
 * @property verified       `true` when the SDK made the notification that was tapped, and the id, [url], [actionId] and the
 *                          whole [payload] are exactly what it put in the Intent; it never covers [replyText]. `false` when the tap's Intent carries no
 *                          valid proof of that: another app started the Activity with extras of its own, or the system
 *                          drew the notification from a push with a `notification` block (a token registered by the React
 *                          Native SDK). The SDK tracks nothing and opens no link for an unverified tap; [payload] and [url]
 *                          are there for the app to decide, and the app should not trust them.
 */
public class NotificationOpenedEvent(
    public val notificationId: Long,
    public val payload: Map<String, String>,
    public val url: String?,
    public val actionId: String?,
    public val replyText: String?,
    public val verified: Boolean = true,
)

/** Receives [NotificationOpenedEvent]s; see [EspressoNotify.onNotificationOpened]. */
public fun interface NotificationOpenedListener {
    /** Called on the thread that handled the tap (the main thread for a tap on the notification). */
    public fun onOpened(event: NotificationOpenedEvent)
}

/**
 * Delivers [NotificationOpenedEvent]s to the listeners of the app, and opens the link of a tap when the app asked for it.
 *
 *  - A tap that happens while no listener is registered (the one that launched the app, a tap on an action button that
 *    started the process) is kept, up to [MAX_PENDING], and handed once, in order, to the first listener registered.
 *  - A listener that throws does not stop the others, and never reaches the tracking: its error is the app's.
 *  - After the listeners, the link of a verified tap on the notification itself is opened when `handleDeepLinks` is on and
 *    [DeepLinkPolicy] allows it (React Native order). A tap on an action button, or one that is not verified (see [TapSigner]), opens nothing.
 */
internal object NotificationOpenDispatcher {

    /** The most taps kept while no listener is registered. */
    const val MAX_PENDING: Int = 5

    private val lock = Any()
    private val listeners = ArrayList<NotificationOpenedListener>()
    private val pending = ArrayDeque<NotificationOpenedEvent>()

    /** Adds [listener]; closing the result removes it. The first listener gets the taps that waited for one. */
    fun register(listener: NotificationOpenedListener): AutoCloseable {
        val waiting: List<NotificationOpenedEvent>
        synchronized(lock) {
            listeners.add(listener)
            waiting = pending.toList()
            pending.clear()
        }
        waiting.forEach { call(listener, it) }
        return AutoCloseable { synchronized(lock) { listeners.remove(listener) } }
    }

    /** Hands [event] to the listeners (or keeps it for the first one) and opens its link if allowed. */
    fun dispatch(event: NotificationOpenedEvent) {
        val current: List<NotificationOpenedListener>
        synchronized(lock) {
            current = listeners.toList()
            if (current.isEmpty()) {
                pending.addLast(event)
                while (pending.size > MAX_PENDING) pending.removeFirst()
            }
        }
        current.forEach { call(it, event) }
        if (event.actionId == null && event.verified) {
            val config = EspressoNotify.config
            DeepLinkPolicy.openIfAllowed(EspressoNotify.applicationContext, config?.handleDeepLinks == true, config?.deepLinkAllowList.orEmpty(), event.url)
        }
    }

    /** Forgets the listeners and the waiting taps (the SDK was destroyed). */
    fun clear() {
        synchronized(lock) {
            listeners.clear()
            pending.clear()
        }
    }

    private fun call(listener: NotificationOpenedListener, event: NotificationOpenedEvent) {
        try {
            listener.onOpened(event)
        } catch (t: Throwable) {
            EspressoLogger.sdkLog(LogLevel.WARN, "NotificationOpenDispatcher", "a notification listener threw (${EspressoLogger.describe(t)})")
        }
    }
}

/**
 * The payload of a push as the extras of the Intents of a notification, and back. A notification the system draws from a
 * push (a legacy push, app in background) opens the launcher with the keys of `data` as String extras next to FCM's own;
 * the notifications the SDK posts carry the payload the same way, so one reader serves both.
 */
internal object PayloadExtras {

    /** FCM's own keys, and the one extra the SDK adds to the Intent of an action button. */
    private val RESERVED_KEYS = setOf("from", "message_type", "collapse_key", "action_id")
    private val ID_KEYS = setOf("notificationId", "notification_id")

    /** True for a key that belongs to FCM or to the SDK (`google.*`, `gcm.*`, `espresso_*`, `from`, `action_id`...), not to the app's data. */
    fun isReserved(key: String): Boolean =
        key.startsWith("google.") || key.startsWith("gcm.") || key.startsWith("espresso_") || key in RESERVED_KEYS

    /** Puts the keys of the app's data on [intent] as String extras; the ids are the caller's (they are `Long` there). */
    fun put(intent: Intent, payload: Map<String, String?>) {
        for ((key, value) in payload) {
            if (value != null && !isReserved(key) && key !in ID_KEYS) intent.putExtra(key, value)
        }
    }

    /** The app's data in [intent]: its String extras that are not reserved, plus `notificationId`. */
    @Suppress("DEPRECATION") // Bundle.keySet and get: the extras are read whatever type the sender used
    fun read(intent: Intent, notificationId: Long): Map<String, String> {
        val payload = LinkedHashMap<String, String>()
        val extras = intent.extras
        extras?.keySet()?.sorted()?.forEach { key ->
            val value = extras.get(key)
            if (value is String && !isReserved(key)) payload[key] = value
        }
        // `deep_link` is the SDK's own copy of `url` in the Intents it builds; the app sent one of the two.
        if (payload.containsKey("url")) payload.remove("deep_link")
        payload.putIfAbsent("notificationId", notificationId.toString())
        return payload
    }

    /** The link in a payload: `url`, else `deep_link`. */
    fun urlOf(payload: Map<String, String?>): String? =
        payload["url"]?.takeIf { it.isNotEmpty() } ?: payload["deep_link"]?.takeIf { it.isNotEmpty() }
}
