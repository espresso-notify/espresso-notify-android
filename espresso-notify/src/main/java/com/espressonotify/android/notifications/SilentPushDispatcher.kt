package com.espressonotify.android.notifications

import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.LogLevel

/**
 * What the app is told when a silent push arrives: a data-only push with neither title nor body (the SDK posts no notification
 * for it and reports no `received`).
 *
 * @property notificationId The id of the notification the push names (`notificationId`, else `notification_id`), or `null`.
 * @property data           The `data` of the push, as strings. Keys that belong to FCM or to the SDK (`google.*`, `gcm.*`,
 *                          `espresso_*`, `from`, `collapse_key`) are not in it.
 */
public class SilentPushEvent(
    public val notificationId: String?,
    public val data: Map<String, String>,
)

/** Receives [SilentPushEvent]s; see [EspressoNotify.onSilentPush]. */
public fun interface SilentPushListener {
    /** Called on the thread that handled the push (the FCM service thread, about 20 s of work are allowed there). */
    public fun onSilentPush(event: SilentPushEvent)
}

/**
 * Delivers [SilentPushEvent]s to the listeners of the app.
 *
 *  - While no listener is registered (the push woke the process before the app registered one) the events wait in memory: at
 *    most [QUEUE_MAX] of them, each for at most [QUEUE_TTL_MS]. Past the cap the oldest is dropped; an expired one is never
 *    delivered. The first listener that registers gets them once, in arrival order; a listener registered later gets none.
 *  - A message id is delivered once over the same window (the notification id, else the FCM message id).
 *  - Nothing is written to disk. Delivery is best effort: a process killed before a listener registers loses its queue.
 *  - A listener that throws does not stop the others; the fixed code `silent_listener_error` is logged.
 */
internal object SilentPushDispatcher {

    /** The most silent pushes kept while no listener is registered (`silent_push.queue_max`). */
    const val QUEUE_MAX: Int = 10

    /** How long a silent push waits for the first listener, and how long its id is remembered (`silent_push.queue_ttl_ms`). */
    const val QUEUE_TTL_MS: Long = 60_000L

    /** The most ids remembered at once, so a flood inside the window cannot grow the set without bound. */
    private const val SEEN_MAX: Int = 256

    /** The log code of a listener that threw. */
    const val LISTENER_ERROR_CODE: String = "silent_listener_error"

    /** The clock of the queue; tests replace it. */
    @Volatile
    internal var clock: () -> Long = System::currentTimeMillis

    private class Queued(val event: SilentPushEvent, val at: Long)

    private val lock = Any()
    private val listeners = ArrayList<SilentPushListener>()
    private val queue = ArrayDeque<Queued>()
    private val seen = LinkedHashMap<String, Long>()

    /** Adds [listener]; closing the result removes it. The first listener gets the events that waited for one. */
    fun register(listener: SilentPushListener): AutoCloseable {
        val waiting: List<SilentPushEvent>
        synchronized(lock) {
            val now = clock()
            val first = listeners.isEmpty()
            listeners.add(listener)
            dropExpired(now)
            waiting = if (first) queue.map { it.event } else emptyList()
            queue.clear()
        }
        waiting.forEach { call(listener, it) }
        return AutoCloseable { synchronized(lock) { listeners.remove(listener) } }
    }

    /**
     * Hands [event] to the listeners, or keeps it for the first one. [messageId] is the FCM message id, used for the
     * de-duplication when the push names no notification id. An id already seen inside the window is dropped.
     */
    fun dispatch(event: SilentPushEvent, messageId: String? = null) {
        val current: List<SilentPushListener>
        synchronized(lock) {
            val now = clock()
            dropExpired(now)
            val id = event.notificationId?.takeIf { it.isNotEmpty() } ?: messageId?.takeIf { it.isNotEmpty() }
            if (id != null) {
                if (seen.containsKey(id)) return
                seen[id] = now
                while (seen.size > SEEN_MAX) seen.remove(seen.keys.first())
            }
            current = listeners.toList()
            if (current.isEmpty()) {
                queue.addLast(Queued(event, now))
                while (queue.size > QUEUE_MAX) queue.removeFirst()
            }
        }
        current.forEach { call(it, event) }
    }

    /** Forgets the listeners, the waiting events and the seen ids (the SDK was destroyed). */
    fun clear() {
        synchronized(lock) {
            listeners.clear()
            queue.clear()
            seen.clear()
        }
    }

    /** Drops the events and the ids older than the window; the caller holds [lock]. */
    private fun dropExpired(now: Long) {
        while (queue.isNotEmpty() && now - queue.first().at > QUEUE_TTL_MS) queue.removeFirst()
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value > QUEUE_TTL_MS) it.remove() else break
        }
    }

    private fun call(listener: SilentPushListener, event: SilentPushEvent) {
        try {
            listener.onSilentPush(event)
        } catch (t: Throwable) {
            EspressoLogger.sdkLog(LogLevel.WARN, "SilentPushDispatcher", "$LISTENER_ERROR_CODE (${EspressoLogger.describe(t)})")
        }
    }
}
