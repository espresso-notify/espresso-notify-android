package com.espressonotify.android.events

import com.espressonotify.android.core.EspressoLogger
import android.content.Context
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Records notification events to POST /v1/notifications/track (AND-2 / #816 wiring;
 * durable offline queue implemented in AND-22 / #836).
 *
 * ### Contract (SDK_NATIVE_CONTRACT.md SH-4 §7)
 * ```
 * POST /v1/notifications/track
 * {
 *   "notification_id": <uint>,   // omit/0 only for "app_opened"
 *   "event": "<event>",          // "opened" | "clicked" | "converted" | ...
 *   "push_token": "<token>"
 * }
 * ```
 * Response: HTTP 204. Idempotent on `(notification_id, push_token, event)` — server-side
 * `ON CONFLICT DO NOTHING`. **SILENT best-effort** — never throws (SH-5).
 *
 * ### AND-22: Offline queue
 * When [context] is supplied (production), every track event is:
 *  1. Enqueued durably in [EventQueue] (file-backed, survives process death).
 *  2. A [EventQueueWorker] is enqueued with WorkManager (network constraint + exponential
 *     backoff) to drain the queue when connectivity is available.
 *
 * `received` and `dismissed` wait a random 0 to 30 s before they are due ([TrackBatcher.spreadDelayMs]) and go in batches
 * with the other delivery events (NSDK-04 AC7); the wait is written into the queue entry, so it survives the app being killed.
 * Device lifecycle events (`permission`, `subscription`, `identity`) take the same queue with an own `event_id` ([trackLifecycle]).
 *
 * ONLY silent events (track*) are queued. Mutation operations (register/identify/unregister/
 * updateMetadata) are NOT queued — they throw on failure per SH-5 contract.
 *
 * When [context] is null (injected in tests), events are sent directly via [transport]
 * (original behaviour — no WorkManager dependency in unit tests).
 *
 * ### influenced_open / app_opened
 * Emitted in AND-17 (#831) via [trackAppOpened]. Posts
 * `{event:"app_opened", notification_id:0, push_token}` — server correlates via push_token
 * within a 30-minute window (#722). Silent, fire-and-forget.
 *
 * @param transport HTTP transport — injected for testability.
 * @param store     [SecureStore] — used to read the last-seen push token.
 * @param scope     [CoroutineScope] used to launch the fire-and-forget POST. Tests inject a
 *                  [kotlinx.coroutines.test.TestScope] so `runTest` drives completion.
 * @param onError   Optional callback invoked with any transport error. Must never throw (D18).
 * @param context   Application context for [EventQueue] and [EventQueueWorker]. When null
 *                  (test-only), events are sent directly via [transport] (no queue, no spread).
 * @param clock     The time in epoch ms; a test replaces it.
 * @param random    The dice of the spread; a test replaces it.
 * @param schedule  Asks for a drain of the queue after a delay in ms (0 = as soon as the network allows); a test replaces it.
 */
internal class EventTracker(
    private val transport: Transport,
    private val store: SecureStore,
    private val scope: CoroutineScope,
    private val onError: ((Throwable) -> Unit)? = null,
    private val context: Context? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: () -> Double = { Random.nextDouble() },
    private val schedule: (Context, Long) -> Unit = { ctx, delayMs -> EventQueueWorker.enqueue(ctx, delayMs) },
) {

    private companion object {
        const val KEY_PUSH_TOKEN = "push_token"
    }

    /** The events handed to [scope] that are not written (or, with no queue, not sent) yet. */
    private val writes: MutableSet<Job> = Collections.newSetFromMap(ConcurrentHashMap<Job, Boolean>())

    /** Returns once every event tracked before this call is in the queue (or, with no queue, was sent). */
    suspend fun awaitWrites() = writes.toList().joinAll()

    /**
     * Counts [write], a job that records an event of the device, among the ones [awaitWrites] waits for: a user switch must see
     * every event asked before it (NPA-58).
     */
    fun noteWrite(write: Job) {
        writes.add(write)
        write.invokeOnCompletion { writes.remove(write) }
    }

    /** Lazily-initialised queue — only when [context] is available (production path). */
    private val queue: EventQueue? by lazy { context?.let { EventQueue(it) } }

    /** Records that the user opened (tapped) a notification. Silent, fire-and-forget. */
    fun trackOpen(notificationId: Long) = track(notificationId = notificationId, event = "opened")

    /**
     * Records that the user tapped an action button on a notification: a `clicked` event that carries the button's [actionId] as
     * `action_id` (PAR-16, PAR-19). The server refuses an event whose `action_id` is empty, longer than 64 characters or holds a
     * control or format character, and then stores nothing, so such an id is left out and the click still counts. A tap on the
     * body of the notification is [trackOpen], never this.
     */
    fun trackClick(notificationId: Long, actionId: String? = null) =
        track(notificationId = notificationId, event = "clicked", actionId = actionId?.takeIf { isValidActionId(it) })

    /** Records a conversion for a notification. The server takes no value (revenue goes through `POST /v1/conversions`). */
    fun trackConverted(notificationId: Long) = track(notificationId = notificationId, event = "converted")

    /**
     * Records that a data-only FCM message was received by the device (AND-16 / #718, D9).
     *
     * **D9 honest limits**: this event fires reliably ONLY when the backend sends a data-only
     * message with `AndroidConfig.priority=HIGH`. Notification-type messages bypass
     * [com.google.firebase.messaging.FirebaseMessagingService.onMessageReceived] entirely when
     * the app is in the background. Additionally, Doze and App-Standby may defer delivery of
     * data messages — "received" may undercount in power-saving modes. Document, don't fake
     * parity. Silent, fire-and-forget.
     */
    fun trackReceived(notificationId: Long) =
        track(notificationId = notificationId, event = "received")

    /**
     * Records that the user dismissed a notification (AND-16 / #740).
     *
     * Fires when the user swipes a notification away or taps "Clear All" in the notification
     * shade. Does NOT fire on tap (the content-intent path handles that). This is the Android
     * platform contract: `deleteIntent` fires on user-initiated dismissal only. Silent,
     * fire-and-forget.
     */
    fun trackDismissed(notificationId: Long) =
        track(notificationId = notificationId, event = "dismissed")

    /**
     * Records an influenced-open (app_opened) event for server-side correlation (AND-17 / #831).
     *
     * Posts `{ "notification_id": 0, "event": "app_opened", "push_token": "<token>" }` to
     * `POST /v1/notifications/track`. The backend (#722) correlates the event against the
     * most recent notification delivered to this device within the last 30 minutes, and
     * inserts an `influenced_open` record if a match is found.
     *
     * **`notification_id: 0` is the sentinel convention** (SH-4 / SDK_NATIVE_CONTRACT.md). The
     * backend branches on `event == "app_opened"` BEFORE validating `notification_id`
     * (`notification_controller.go`) — any value is accepted, but 0 is the standard.
     *
     * The client NEVER computes or sends a window, timestamp, or the actual matched
     * notification_id — correlation is purely server-side. Silent, fire-and-forget.
     */
    fun trackAppOpened() = track(notificationId = 0L, event = "app_opened")

    /**
     * Records a business event of the app ("signed_up", "order.completed"): it drives journeys (triggers, waits, goals) and is
     * never counted on a notification (NSDK-04 AC8). The name must pass [isValidCustomEventName]; an invalid one sends nothing.
     * The event carries a unique `event_id`, so a retry does not count twice (AC9). Silent, fire-and-forget.
     */
    fun trackEvent(name: String) {
        if (!isValidCustomEventName(name)) return
        track(notificationId = 0L, event = name, eventId = newEventId())
    }

    /**
     * Queues a device lifecycle event (`permission`, `subscription`, `identity`) for `POST /v1/devices/lifecycle` with a unique
     * `event_id`, so a retry after a lost answer does not count twice (NSDK-04 AC9). Returns `false` when there is no queue
     * (the unit-test path), and the caller sends the event directly; `true` when the event was queued, or dropped because the
     * device has no push token yet (the server would refuse it). Never throws.
     */
    fun trackLifecycle(kind: String, from: String?, to: String?, externalId: String?): Boolean {
        val q = queue ?: return false
        try {
            val pushToken = store.get(KEY_PUSH_TOKEN) ?: return true
            q.enqueue(
                EventQueue.Entry(
                    notificationId = 0L,
                    event = "lifecycle:$kind",
                    pushToken = pushToken,
                    eventId = newEventId(),
                    path = EspressoApi.LIFECYCLE,
                    kind = kind,
                    from = from ?: "",
                    to = to ?: "",
                    externalId = externalId,
                    createdAt = clock(),
                ),
            )
            context?.let { schedule(it, 0L) }
        } catch (t: Throwable) {
            EspressoLogger.reportError("EventTracker", t, onError)
        }
        return true
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /**
     * Enqueues a track event durably (AND-22) when a [context] is available, or sends
     * it directly via [transport] in the test path (context=null).
     *
     * Never throws — any exception is forwarded to [onError] and swallowed (SH-5 / D18).
     */
    private fun track(notificationId: Long, event: String, eventId: String? = null, actionId: String? = null) {
        // A delivery event names a notification, and the server numbers them from 1: an id of 0 or less can only be refused (G-B4).
        if (event != "app_opened" && event in EventQueue.DELIVERY_EVENTS && notificationId < 1) {
            EspressoLogger.sdkLog(com.espressonotify.android.core.LogLevel.WARN, "EventTracker", "a $event event without a notification id was not tracked")
            return
        }
        val write = scope.launch {
            try {
                val pushToken = store.get(KEY_PUSH_TOKEN) ?: return@launch

                val entry = EventQueue.Entry(
                    notificationId = notificationId,
                    event = event,
                    pushToken = pushToken,
                    eventId = eventId,
                    createdAt = clock(),
                    actionId = actionId,
                )

                val q = queue
                if (q != null) {
                    // AND-22: enqueue durably and schedule a WorkManager drain. A received or dismissed report is not due
                    // until its random spread has passed, so a crowd of devices does not report in the same second.
                    val spread = if (event in TrackBatcher.SPREAD_EVENTS) TrackBatcher.spreadDelayMs(random) else 0L
                    q.enqueue(if (spread > 0) entry.copy(notBefore = entry.createdAt + spread) else entry)
                    context?.let { schedule(it, spread) }
                } else {
                    // Test path: send directly without WorkManager dependency.
                    transport.post(
                        path = EspressoApi.TRACK,
                        bodyJson = entry.requestBody(pushToken),
                        op = "track",
                        throwOnError = false, // SILENT best-effort — SH-5
                    )
                }
            } catch (t: Throwable) {
                EspressoLogger.reportError("EventTracker", t, onError)
            }
        }
        noteWrite(write)
    }
}

/** The shape of a business event name the server accepts (`customEventNamePattern`): 1 to 64 of letters, digits, `_`, `.`, `:`, `-`, starting with a letter or a digit. */
private val CUSTOM_EVENT_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}$")

/**
 * Whether [name] can be a custom event name, the rule of the React Native SDK (`trackEvent`): [CUSTOM_EVENT_NAME] and not one of
 * the six names of the delivery lifecycle (`opened`, `clicked`, `received`, `dismissed`, `converted`, `app_opened`).
 */
internal fun isValidCustomEventName(name: String): Boolean = CUSTOM_EVENT_NAME.matches(name) && name !in EventQueue.DELIVERY_EVENTS

/**
 * The numeric id of the notification that `trackConversion` sends: a positive integer written in digits only (no space, sign,
 * exponent or hexadecimal, which a lenient parser would read as another id), or null.
 */
internal fun conversionNotificationId(value: String): Long? =
    if (Regex("^[0-9]{1,18}$").matches(value)) value.toLong().takeIf { it >= 1 } else null

/**
 * Whether [id] is an `action_id` the server takes (`validActionID`): 1 to 64 characters (code points), none of them a control or
 * format character. A button identifier outside it would make the server refuse the whole event.
 */
internal fun isValidActionId(id: String): Boolean =
    id.isNotEmpty() && id.codePointCount(0, id.length) <= 64 &&
        id.codePoints().noneMatch { Character.getType(it) == Character.CONTROL.toInt() || Character.getType(it) == Character.FORMAT.toInt() }

/** A new id for an event that may be sent again: a random UUID (36 URL-safe characters; the server takes 8 to 64). */
internal fun newEventId(): String = UUID.randomUUID().toString()
