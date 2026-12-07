package com.espressonotify.android.events

import android.content.Context
import com.espressonotify.android.storage.EventQueueStore
import com.espressonotify.android.storage.KeystoreKeys
import com.espressonotify.android.storage.QueueCipher
import com.espressonotify.android.transport.EspressoApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Durable file-backed queue for silent track events (AND-22 / #836).
 *
 * ## Purpose
 * Stores track events (`opened`, `clicked`, `converted`, `received`, `dismissed`,
 * `app_opened`, and the app's custom events) to internal storage so they survive process
 * death and are retried when the network is available via [EventQueueWorker].
 *
 * ## Dedup
 * A delivery event is deduplicated on `(notification_id, event, push_token)`: inserting a
 * duplicate is a no-op, the server already enforces `ON CONFLICT DO NOTHING` (#836). A custom
 * event carries its own `event_id` (NSDK-04 AC9) and is a different entry every time.
 *
 * ## What an entry holds
 * The push token it was queued with, kept only as a fallback: an entry is sent with the token the
 * device has when it is sent, so an event queued before a token rotation is not lost to the rotation.
 * `created_at` (an entry older than three days is dropped), `attempts` and `not_before` (the backoff
 * or the `Retry-After` of the last failure) let the drain decide what is due.
 *
 * ## File format
 * JSON array of objects: `[{ "notification_id": <long>, "event": "<str>", "push_token": "<str>",
 * "event_id": "<str>?", "created_at": <ms>, "attempts": <int>,
 * "not_before": <ms> }]`. A field a file written by an earlier build lacks takes its default.
 *
 * ## At rest
 * The file is encrypted with an AES-GCM key of the Android Keystore and replaced atomically ([EventQueueStore], NSDK-04 AC11).
 * Where the runtime has no Keystore nothing is written, and the queue lives in memory.
 *
 * ## A user switch
 * While a switch of user is under way ([beginSwitch] to [endSwitch], NPA-58) the entries that were queued when it started are the
 * previous user's, known by an in-memory record only ([Entry.key]; nothing is written to them). A new entry is then never dropped
 * as a duplicate of one of them, [EventQueueDrain] sends nothing but the switch's own pass, and [discard] deletes what is left of
 * them without touching a newer entry with the same dedup key.
 *
 * Thread-safe: one process-wide [ReentrantLock], because the tracker, the worker and the app each build their own [EventQueue].
 *
 * @param context Application context — used to resolve the private files directory.
 * @param cipher  Seals the file. Defaults to the Keystore cipher, or none when the runtime has no Keystore.
 */
internal class EventQueue(context: Context, cipher: QueueCipher? = defaultCipher) {

    companion object {
        /** JSON field names. */
        private const val F_NOTIFICATION_ID = "notification_id"
        private const val F_EVENT = "event"
        private const val F_PUSH_TOKEN = "push_token"
        private const val F_EVENT_ID = "event_id"
        private const val F_ACTION_ID = "action_id"
        private const val F_PATH = "path"
        private const val F_KIND = "kind"
        private const val F_FROM = "from"
        private const val F_TO = "to"
        private const val F_EXTERNAL_ID = "external_id"
        private const val F_CREATED_AT = "created_at"
        private const val F_ATTEMPTS = "attempts"
        private const val F_NOT_BEFORE = "not_before"

        /** Max entries retained in the queue (cap prevents unbounded disk growth). */
        private const val MAX_SIZE = 500

        /** The Keystore cipher, resolved once: a runtime without an Android Keystore has none. */
        private val defaultCipher: QueueCipher? by lazy { KeystoreKeys.queueCipherOrNull() }

        /** One lock for every [EventQueue] of the process: they all read and rewrite the same file. */
        private val processLock = ReentrantLock()

        private val droppedCount = java.util.concurrent.atomic.AtomicInteger(0)

        /** The entries of the previous user while a switch is under way, else null. Guarded by [processLock]. */
        @Volatile
        private var switching: Set<Key>? = null

        /** Forgets a switch that never ended (test isolation). */
        internal fun resetSwitch() {
            switching = null
        }

        /** How many events the queue gave up on since the process started: over the cap, too old, or refused for good. */
        internal fun dropped(): Int = droppedCount.get()

        /** Counts [count] events the queue gave up on. */
        internal fun noteDropped(count: Int) {
            droppedCount.addAndGet(count)
        }

        /** The names of the delivery lifecycle: they need a notification and are not custom events. */
        internal val DELIVERY_EVENTS = setOf("opened", "clicked", "received", "dismissed", "converted", "app_opened")
    }

    /**
     * A single queued track event.
     *
     * @property notificationId Server-assigned notification ID. 0 for `app_opened` sentinel.
     * @property event          Event name: `"opened"`, `"clicked"`, `"converted"`, `"received"`,
     *                          `"dismissed"`, `"app_opened"`.
     * @property pushToken      Last-seen FCM push token (opaque, non-PII device identifier).
     * @property eventId        The id a custom event or a device lifecycle event carries so a retry does not count twice
     *                          (8 to 64 of `[A-Za-z0-9_-]`, NSDK-04 AC9). Null for a delivery event: the server dedups those.
     * @property path           The route the entry is sent to: [EspressoApi.TRACK] or [EspressoApi.LIFECYCLE].
     * @property kind           For a lifecycle entry: `permission`, `subscription` or `identity`.
     * @property from           For a lifecycle entry: the state before.
     * @property to             For a lifecycle entry: the state after.
     * @property externalId     For an `identity` lifecycle entry: the user id.
     * @property createdAt      When the entry was queued (epoch ms); 0 means a file of an earlier build, stamped at the next pass.
     * @property attempts       How many times the entry was sent and failed in a way that can pass.
     * @property notBefore      The entry is not sent before this time (epoch ms): the backoff or `Retry-After` of its last failure.
     * @property actionId       The id of the action button a `clicked` entry stands for, sent as `action_id` (PAR-16); null for every
     *                          other event, and for a click whose id the server would refuse (see [EventTracker.trackClick]).
     */
    internal data class Entry(
        val notificationId: Long,
        val event: String,
        val pushToken: String,
        val eventId: String? = null,
        val path: String = EspressoApi.TRACK,
        val kind: String? = null,
        val from: String? = null,
        val to: String? = null,
        val externalId: String? = null,
        val createdAt: Long = 0L,
        val attempts: Int = 0,
        val notBefore: Long = 0L,
        val actionId: String? = null,
    ) {
        /** Dedup key: server is idempotent on this triple; an entry with an own `event_id` is its own key. */
        val dedupKey: Triple<Long, String, String>
            get() = Triple(notificationId, if (eventId != null) "$path|$event#$eventId" else event, pushToken)

        /** Which queued entry this is: two entries with one dedup key (one queued during a user switch) differ in their time. */
        val key: Key
            get() = Key(dedupKey, createdAt)

        /** The JSON body to send for this entry, with [token] as the device's push token. */
        fun requestBody(token: String): String = JSONObject().apply {
            if (path == EspressoApi.LIFECYCLE) {
                put("push_token", token)
                put("kind", kind ?: "")
                put("from", from ?: "")
                put("to", to ?: "")
                externalId?.let { put("external_id", it) }
            } else {
                // A custom event names no notification; a delivery event must.
                if (event in DELIVERY_EVENTS) put("notification_id", notificationId)
                put("event", event)
                put("push_token", token)
                if (event == "clicked") actionId?.let { put("action_id", it) }
            }
            eventId?.let { put("event_id", it) }
        }.toString()
    }

    /** The identity of a queued entry: its [Entry.dedupKey] and when it was queued. */
    internal data class Key(val dedupKey: Triple<Long, String, String>, val createdAt: Long)

    private val file: File = File(context.applicationContext.filesDir, "espresso_event_queue.json")
    private val store = EventQueueStore(file, cipher)
    private val lock = processLock
    private val clock: () -> Long = System::currentTimeMillis

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Adds [entry] to the queue if no entry with the same [Entry.dedupKey] already exists. During a user switch the entries of
     * the previous user do not count.
     *
     * Silently caps the queue at [MAX_SIZE] entries (oldest are dropped) to prevent
     * unbounded disk growth. Never throws.
     */
    fun enqueue(entry: Entry) {
        runCatching {
            lock.withLock {
                val entries = readEntries().toMutableList()
                val previousUser = switching

                // Dedup: skip if an entry with the same (notification_id, event, push_token) exists. One the previous user left
                // in a switch under way is about to be deleted, so it does not stand for the new one.
                if (entries.any { it.dedupKey == entry.dedupKey && (previousUser == null || it.key !in previousUser) }) return@withLock

                var queued = if (entry.createdAt == 0L) entry.copy(createdAt = clock()) else entry
                // The new entry must not be taken for one of the previous user queued in the same millisecond.
                while (previousUser != null && queued.key in previousUser) queued = queued.copy(createdAt = queued.createdAt + 1)
                entries.add(queued)

                // Cap: if we're over the limit, drop the oldest entries.
                val capped = if (entries.size > MAX_SIZE) {
                    noteDropped(entries.size - MAX_SIZE)
                    entries.drop(entries.size - MAX_SIZE)
                } else {
                    entries
                }

                writeEntries(capped)
            }
        }
    }

    /**
     * Returns all queued entries in insertion order.
     *
     * Never throws — returns an empty list on any I/O or parse error.
     */
    fun peek(): List<Entry> = runCatching {
        lock.withLock { readEntries() }
    }.getOrDefault(emptyList())

    /**
     * Removes all entries matching [dedupKeys] from the queue.
     *
     * Called by [EventQueueWorker] after successfully delivering a batch of events.
     * Never throws.
     */
    fun removeAll(dedupKeys: Set<Triple<Long, String, String>>) {
        runCatching {
            lock.withLock {
                val remaining = readEntries().filterNot { it.dedupKey in dedupKeys }
                writeEntries(remaining)
            }
        }
    }

    /** Removes the queued entries of [keys], and no other entry with the same dedup key. Never throws. */
    fun remove(keys: Set<Key>) {
        runCatching {
            lock.withLock { writeEntries(readEntries().filterNot { it.key in keys }) }
        }
    }

    /**
     * Replaces the queued entries that have the same [Entry.key] as one of [updated] (the drain records the attempts and the
     * not-before time of a failure this way). An entry that is no longer queued is not added back. Never throws.
     */
    fun update(updated: List<Entry>) {
        runCatching {
            lock.withLock {
                val byKey = updated.associateBy { it.key }
                writeEntries(readEntries().map { byKey[it.key] ?: it })
            }
        }
    }

    /** Gives an entry written by an earlier build, which has no creation time, the time [now]. Never throws. */
    fun stampUnstamped(now: Long) {
        runCatching {
            lock.withLock {
                val entries = readEntries()
                if (entries.any { it.createdAt == 0L }) writeEntries(entries.map { if (it.createdAt == 0L) it.copy(createdAt = now) else it })
            }
        }
    }

    /**
     * Starts a user switch: the entries queued now are recorded as the previous user's and returned. [EventQueueDrain.beginSwitch]
     * calls it with no pass running. Never throws.
     */
    fun beginSwitch(now: Long = clock()): Set<Key> = lock.withLock {
        stampUnstamped(now)
        peek().map { it.key }.toSet().also { switching = it }
    }

    /** Whether a user switch is under way. */
    fun switchUnderWay(): Boolean = switching != null

    /** Ends the user switch. */
    fun endSwitch() {
        lock.withLock { switching = null }
    }

    /** Deletes what is still queued of [keys] and counts it as given up on. Never throws. */
    fun discard(keys: Set<Key>) {
        runCatching {
            lock.withLock {
                val entries = readEntries()
                val remaining = entries.filterNot { it.key in keys }
                if (remaining.size == entries.size) return@withLock
                writeEntries(remaining)
                noteDropped(entries.size - remaining.size)
            }
        }
    }

    /**
     * Removes ALL entries from the queue. Used by [EspressoNotify.destroy] to prevent stale
     * retries after SDK teardown.
     *
     * Never throws.
     */
    fun clear() {
        runCatching {
            lock.withLock { store.delete() }
        }
    }

    /** Returns the current number of queued entries. Never throws. */
    fun size(): Int = peek().size

    // -------------------------------------------------------------------------
    // Internal serialisation
    // -------------------------------------------------------------------------

    private fun readEntries(): List<Entry> {
        val text = store.read()?.toString(Charsets.UTF_8)?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        // A file that is not JSON holds nothing the SDK can use: it is read as empty and the next write replaces it.
        val arr = runCatching { JSONArray(text) }.getOrElse { return emptyList() }
        return (0 until arr.length()).mapNotNull { i ->
            runCatching { arr.getJSONObject(i).toEntry() }.getOrNull()
        }
    }

    private fun writeEntries(entries: List<Entry>) {
        val arr = JSONArray()
        entries.forEach { arr.put(it.toJson()) }
        // A failed write keeps the previous queue (EventQueueStore); the entries of this change are then lost, not the old ones.
        store.write(arr.toString().toByteArray(Charsets.UTF_8))
    }

    private fun JSONObject.toEntry(): Entry = Entry(
        notificationId = getLong(F_NOTIFICATION_ID),
        event = getString(F_EVENT),
        pushToken = getString(F_PUSH_TOKEN),
        eventId = optString(F_EVENT_ID).takeIf { it.isNotEmpty() },
        path = optString(F_PATH).takeIf { it.isNotEmpty() } ?: EspressoApi.TRACK,
        kind = optString(F_KIND).takeIf { it.isNotEmpty() },
        from = if (has(F_FROM)) optString(F_FROM) else null,
        to = if (has(F_TO)) optString(F_TO) else null,
        externalId = optString(F_EXTERNAL_ID).takeIf { it.isNotEmpty() },
        createdAt = optLong(F_CREATED_AT, 0L),
        attempts = optInt(F_ATTEMPTS, 0),
        notBefore = optLong(F_NOT_BEFORE, 0L),
        actionId = optString(F_ACTION_ID).takeIf { it.isNotEmpty() },
    )

    private fun Entry.toJson(): JSONObject = JSONObject().apply {
        put(F_NOTIFICATION_ID, notificationId)
        put(F_EVENT, event)
        put(F_PUSH_TOKEN, pushToken)
        eventId?.let { put(F_EVENT_ID, it) }
        actionId?.let { put(F_ACTION_ID, it) }
        if (path != EspressoApi.TRACK) put(F_PATH, path)
        kind?.let { put(F_KIND, it) }
        from?.let { put(F_FROM, it) }
        to?.let { put(F_TO, it) }
        externalId?.let { put(F_EXTERNAL_ID, it) }
        put(F_CREATED_AT, createdAt)
        if (attempts != 0) put(F_ATTEMPTS, attempts)
        if (notBefore != 0L) put(F_NOT_BEFORE, notBefore)
    }
}
