package com.espressonotify.android.events

import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.EspressoHttpException
import com.espressonotify.android.transport.Transport
import com.espressonotify.android.transport.jitterRetryAfterMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.random.Random

/** An event is not worth sending after this long (3 days, NSDK-04 AC5). */
internal const val QUEUE_MAX_AGE_MS = 3L * 24 * 60 * 60 * 1_000

/**
 * An `app_opened` event not sent within 30 minutes is dropped (NSDK-04 AC12, React Native parity): the server matches it with
 * the notifications of the 30 minutes before it, so a late copy would match the wrong attribution window.
 */
internal const val QUEUE_APP_OPENED_MAX_AGE_MS = 30L * 60 * 1_000

/** How long an entry of this [event] is worth sending: [QUEUE_APP_OPENED_MAX_AGE_MS] for `app_opened`, else [QUEUE_MAX_AGE_MS]. */
internal fun queueMaxAgeMs(event: String): Long = if (event == "app_opened") QUEUE_APP_OPENED_MAX_AGE_MS else QUEUE_MAX_AGE_MS

/** The wait after a first failure of an entry, in ms; it doubles with each failure up to [QUEUE_BACKOFF_CAP_MS]. */
internal const val QUEUE_BACKOFF_BASE_MS = 5_000L

/** The longest wait after a failure of an entry (15 minutes). */
internal const val QUEUE_BACKOFF_CAP_MS = 15L * 60 * 1_000

/** A pass over the queue stops after this many failures in a row: the network or the server is down. */
internal const val QUEUE_PASS_FAILURE_LIMIT = 3

/**
 * A lifecycle event can reach the server before the register of its token (a token rotation): the answer is 404. That
 * refusal can pass, so the event is tried this many times in all before it counts as refused (RN: `QUEUE_TOKEN_RACE_ATTEMPTS`,
 * which is 4 there; the design for the native SDKs says 3).
 */
internal const val QUEUE_TOKEN_RACE_ATTEMPTS = 3

/** How the queue judges one send. */
internal sealed interface SendOutcome {
    /** The server took the event. */
    object Delivered : SendOutcome

    /** The failure can pass: no network (`network`), a 408, a 429 or a 5xx; `retryAfterMs` is what the server asked for. */
    class Retry(val network: Boolean, val retryAfterMs: Long? = null, val race: Boolean = false) : SendOutcome

    /** The server refused the event for good (a 4xx other than 408 and 429): sending it again cannot fix it. */
    class Refused(val status: Int, val code: String?) : SendOutcome

    /** An error of the SDK itself (a failed pin check, a missing project key): the event is not sent and is dropped. */
    object SdkError : SendOutcome
}

/** The code a lifecycle 404 carries when its token is not registered yet. */
private val TOKEN_RACE_CODES = setOf("unknown_device", "token_not_found")

/**
 * How the queue judges the failure [error] of a send (`_classifySendError` of the React Native SDK): 408, 429 and 5xx can
 * pass, with the `Retry-After` of the answer stretched by a random 0 to 25%; any other status is final; a failure with no
 * answer is the network; a failed pin check or another error of the SDK is the SDK's own.
 */
internal fun classifySendError(error: Throwable, random: () -> Double = { Random.nextDouble() }): SendOutcome = when (error) {
    is EspressoHttpException -> {
        val status = error.status
        if (status == 408 || status == 429 || status >= 500) {
            SendOutcome.Retry(network = false, retryAfterMs = error.retryAfterSeconds?.takeIf { it >= 0 }?.let { jitterRetryAfterMs(it, random) })
        } else {
            SendOutcome.Refused(status, error.code)
        }
    }
    is SSLPeerUnverifiedException -> SendOutcome.SdkError
    is IOException -> SendOutcome.Retry(network = true)
    else -> SendOutcome.SdkError
}

/**
 * [classifySendError] for the route of the event: a 404 on a lifecycle event is a race with the register of its token, so it
 * is kept for a few more tries ([QUEUE_TOKEN_RACE_ATTEMPTS] in all, `attempt` is the number of this one, starting at 1).
 */
internal fun classifyForPath(path: String, error: Throwable, attempt: Int, random: () -> Double = { Random.nextDouble() }): SendOutcome {
    val outcome = classifySendError(error, random)
    if (
        outcome is SendOutcome.Refused && outcome.status == 404 && outcome.code in TOKEN_RACE_CODES &&
        path == EspressoApi.LIFECYCLE && attempt < QUEUE_TOKEN_RACE_ATTEMPTS
    ) {
        return SendOutcome.Retry(network = false, race = true)
    }
    return outcome
}

/** The wait before attempt number `attempts` + 1: 5 s doubling to 15 min, jittered to between half and all of it. */
internal fun queueBackoffMs(attempts: Int, random: () -> Double = { Random.nextDouble() }): Long {
    val full = minOf(QUEUE_BACKOFF_CAP_MS, QUEUE_BACKOFF_BASE_MS shl (attempts - 1).coerceIn(0, 20))
    return Math.round(full * (0.5 + 0.5 * random()))
}

/** What a pass over the queue did. */
internal class DrainResult(
    /** Entries the server took. */
    val delivered: Int,
    /** Entries given up on: past the age limit, refused for good, or lost to an SDK error. */
    val dropped: Int,
    /** Entries still queued after the pass. */
    val kept: Int,
    /** The soonest time (epoch ms) a kept entry is due, or null when nothing is queued. */
    val nextDueAt: Long?,
)

/**
 * One pass over the [EventQueue] (NSDK-04 AC4 to AC6, G-B4): it sends the entries that are due through [transport], which is
 * the transport of the foreground requests (so a project that requires signing gets signed queued requests), and judges each
 * answer with the rules of the React Native queue:
 *
 *  - 2xx: the entry leaves the queue.
 *  - 4xx other than 408 and 429: the entry is dropped and counted; sending it again cannot fix it. The exception is a 404 on a
 *    lifecycle event (a race with the register of its token), which is kept until the [QUEUE_TOKEN_RACE_ATTEMPTS]th try.
 *  - 408, 429, 5xx and no network: the entry stays, with `attempts` + 1 and a `notBefore` of the backoff. A `Retry-After`
 *    holds the whole queue until then, and the pass stops.
 *  - An entry older than three days is dropped before anything is sent; an `app_opened` entry, after 30 minutes.
 *
 * Delivery events that are due together (`opened`, `clicked`, `received`, `dismissed`) go through [TrackBatcher].
 *
 * A pass stops at the first network failure, at a `Retry-After`, and after [QUEUE_PASS_FAILURE_LIMIT] failures in a row.
 * Two passes never run at the same time in a process. While a user switch is under way (NPA-58) only the switch's own pass over
 * the entries of the previous user sends; every other pass sends nothing.
 *
 * @param currentToken The device's push token now; an entry is sent with it, so an event queued before a rotation is not lost.
 * @param clock        The time, in epoch ms.
 * @param random       The dice for the jitter.
 */
internal class EventQueueDrain(
    private val queue: EventQueue,
    private val transport: Transport,
    private val currentToken: () -> String?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: () -> Double = { Random.nextDouble() },
) {

    private val batcher = TrackBatcher(transport, random)

    /**
     * Runs one pass. [force] sends every entry now, whatever its `notBefore` (the app asked for `flush()`). [only] is the pass of
     * a user switch: it looks at those entries and no other, and it is the one pass that sends while the switch is under way.
     * Never throws except for a cancellation.
     */
    suspend fun run(force: Boolean = false, only: Set<EventQueue.Key>? = null): DrainResult = lock.withLock {
        // A user switch is under way: nothing goes until it ends, so an entry made meanwhile goes under the user it leaves.
        if (only == null && queue.switchUnderWay()) {
            val waiting = queue.peek()
            return@withLock DrainResult(0, 0, waiting.size, waiting.minOfOrNull { it.notBefore })
        }
        val now = clock()
        var dropped = 0
        var delivered = 0

        // Entries written by an earlier build have no creation time: they are stamped now and age from here.
        queue.stampUnstamped(now)
        val queued = queue.peek().let { all -> if (only == null) all else all.filter { it.key in only } }
        val expired = queued.filter { now - it.createdAt > queueMaxAgeMs(it.event) }
        if (expired.isNotEmpty()) {
            queue.remove(expired.map { it.key }.toSet())
            dropped += expired.size
            EspressoLogger.sdkLog(LogLevel.WARN, "EventQueue", "${expired.size} queued event(s) past their age limit were dropped")
        }
        val fresh = queued - expired.toSet()

        val token = currentToken()
        var failures = 0
        var pausedUntil = 0L
        val due = fresh.filter { force || it.notBefore <= now }
        for (unit in units(due, token)) {
            val sendToken = token ?: unit.first().pushToken
            // Delivery events that are due together go in one request; anything else, and a lone event, goes to the single route.
            val outcomes = if (unit.size == 1) listOf(send(unit[0], sendToken)) else batcher.send(sendToken, unit) { send(it, sendToken) }

            var unitFailed = false
            var stop = false
            unit.zip(outcomes).forEach { (entry, outcome) ->
                when (outcome) {
                    is SendOutcome.Delivered -> {
                        queue.remove(setOf(entry.key))
                        delivered++
                    }
                    is SendOutcome.Refused -> {
                        queue.remove(setOf(entry.key))
                        dropped++
                        EspressoLogger.sdkLog(LogLevel.WARN, "EventQueue", "a queued event was dropped: the server refused it (HTTP ${outcome.status}${safeCode(outcome.code)})")
                    }
                    is SendOutcome.SdkError -> {
                        queue.remove(setOf(entry.key))
                        dropped++
                        EspressoLogger.sdkLog(LogLevel.WARN, "EventQueue", "a queued event was dropped: the SDK could not send it")
                    }
                    is SendOutcome.Retry -> {
                        val attempts = entry.attempts + 1
                        var next = now + queueBackoffMs(attempts, random)
                        if (outcome.retryAfterMs != null) {
                            pausedUntil = maxOf(pausedUntil, now + outcome.retryAfterMs)
                            next = maxOf(next, pausedUntil)
                        }
                        queue.update(listOf(entry.copy(attempts = attempts, notBefore = next)))
                        // A race with the register of the token says nothing about the network: the pass goes on.
                        if (!outcome.race) {
                            unitFailed = true
                            if (outcome.retryAfterMs != null || outcome.network) stop = true
                        }
                    }
                }
            }
            if (unitFailed) failures++ else failures = 0
            if (stop || failures >= QUEUE_PASS_FAILURE_LIMIT) break
        }
        if (dropped > 0) EventQueue.noteDropped(dropped)

        // A Retry-After holds every entry until it ends, not only the one that was refused.
        if (pausedUntil > 0) {
            queue.update(queue.peek().filter { it.notBefore < pausedUntil }.map { it.copy(notBefore = pausedUntil) })
        }
        val left = queue.peek()
        DrainResult(delivered, dropped, left.size, left.minOfOrNull { it.notBefore })
    }

    /**
     * The sends of a pass: the batchable delivery events that are due, in runs of at most [TrackBatcher.BATCH_MAX_EVENTS] per
     * token, and every other entry on its own.
     */
    private fun units(due: List<EventQueue.Entry>, token: String?): List<List<EventQueue.Entry>> {
        val units = mutableListOf<List<EventQueue.Entry>>()
        val open = LinkedHashMap<String, MutableList<EventQueue.Entry>>()
        for (entry in due) {
            if (!TrackBatcher.isBatchable(entry)) {
                units += listOf(entry)
                continue
            }
            val chunk = open.getOrPut(token ?: entry.pushToken) { mutableListOf() }
            chunk += entry
            if (chunk.size == TrackBatcher.BATCH_MAX_EVENTS) {
                units += chunk.toList()
                open.remove(token ?: entry.pushToken)
            }
        }
        units += open.values.map { it.toList() }
        return units
    }

    /** Sends [entry] with [token]; judges the answer. Never throws except for a cancellation. */
    private suspend fun send(entry: EventQueue.Entry, token: String): SendOutcome = try {
        transport.post(entry.path, entry.requestBody(token), op = "queue", throwOnError = true)
        SendOutcome.Delivered
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        classifyForPath(entry.path, t, entry.attempts + 1, random)
    }

    private fun safeCode(code: String?): String = if (code != null && Regex("[a-z0-9_]{1,64}").matches(code)) " $code" else ""

    companion object {
        /** One pass at a time in a process: two workers, or a worker and a `flush()`, would send the same entry twice. */
        private val lock = Mutex()

        /** Starts a user switch once a running pass has ended; returns the entries of the previous user ([EventQueue.beginSwitch]). */
        suspend fun beginSwitch(queue: EventQueue): Set<EventQueue.Key> = lock.withLock { queue.beginSwitch() }
    }
}

/**
 * Asks for an immediate drain of the queue when the app starts and each time it comes to the foreground (NSDK-04 AC3; regaining
 * the network is already the network constraint of the work request). It schedules nothing while the queue is empty, the SDK is
 * disabled or consent is missing, and it never throws (it runs in a lifecycle callback).
 *
 * It is separate from the foreground observer of `autoTrack` because replaying the queue must not depend on that option.
 *
 * @param mayCommunicate Whether the SDK may talk to the server now (consent given or not required, and not disabled).
 * @param hasQueued      Whether the queue holds an entry; the default reads the queue.
 * @param schedule       Asks for a drain after a delay in ms (0 = as soon as the network allows); a test replaces it.
 * @param scope          Where the queue is read, off the main thread.
 * @param clock          The time in ms. A request within [COALESCE_MS] of the one before is the same moment (the start of the
 *                       SDK and the first foreground of the app come together) and schedules nothing more.
 */
internal class QueueDrainTrigger(
    private val context: Context,
    private val scope: CoroutineScope,
    private val mayCommunicate: () -> Boolean,
    private val hasQueued: () -> Boolean = { EventQueue(context).size() > 0 },
    private val schedule: (Context, Long) -> Unit = { ctx, delayMs -> EventQueueWorker.enqueue(ctx, delayMs) },
    private val clock: () -> Long = System::currentTimeMillis,
) : DefaultLifecycleObserver {

    private val lastScheduledAt = java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE)

    /** Schedules a drain now if there is something to send and the SDK may send it. */
    fun drainNow() {
        scope.launch {
            try {
                if (mayCommunicate() && hasQueued()) {
                    val at = clock()
                    val last = lastScheduledAt.get()
                    if (last == Long.MIN_VALUE || at - last >= COALESCE_MS) {
                        lastScheduledAt.set(at)
                        schedule(context, 0L)
                    }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                EspressoLogger.sdkLog(LogLevel.WARN, "EventQueue", "the drain at start could not be scheduled (${EspressoLogger.describe(t)})")
            }
        }
    }

    override fun onStart(owner: LifecycleOwner) = drainNow()

    companion object {
        /** Requests for a drain this close together are one. */
        const val COALESCE_MS = 2_000L
    }

    /** Listens to the foreground of the app. Must run on the main thread. */
    fun register() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    /** Stops listening. Never throws. */
    fun unregister() {
        try {
            ProcessLifecycleOwner.get().lifecycle.removeObserver(this)
        } catch (_: Throwable) {
            // not registered in some test contexts
        }
    }
}
