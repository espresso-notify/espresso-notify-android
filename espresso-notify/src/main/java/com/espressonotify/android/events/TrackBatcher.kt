package com.espressonotify.android.events

import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.Transport
import com.espressonotify.android.transport.jitterRetryAfterMs
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Sends delivery events in batches (NSDK-04 AC7, G-S4, G-29), the rules of the React Native batcher (`sdk/src/track-batch.ts`).
 *
 * When a campaign reaches a million devices, each of them reports `received` (and later `dismissed`) within seconds of the
 * push, one request each. The server then takes a million requests at the moment the campaign goes out. Two rules flatten
 * that:
 *
 *  - SPREAD: `received` and `dismissed` wait a random 0 to 30 s ([spreadDelayMs]) before they go, so the reports of a crowd
 *    arrive over half a minute. `opened` and `clicked` are what a person just did, so they go at once (together with any
 *    event whose time has come).
 *  - BATCH: what is due goes in as few requests as possible, at most [BATCH_MAX_EVENTS] events each, to
 *    `POST /v1/notifications/track/batch` (one device lookup for up to 20 events).
 *
 * A lone event goes to the single route with the body it always had. If the server has no batch route (404 without a code; a
 * 404 `unknown_device` is the answer of a route that exists) the batcher sends single requests for the rest of the process
 * and loses no event. An event the server could not take for a reason that can pass stays in the queue; one it refused for
 * good is dropped, as a single event is.
 *
 * Android differs from React Native in where the spread is spent: the entry is written to the durable queue at once with a
 * `notBefore` of now plus the spread, so the wait survives the app being killed, where the React Native batcher keeps its
 * pending events in memory.
 */
internal class TrackBatcher(
    private val transport: Transport,
    private val random: () -> Double = { Random.nextDouble() },
) {

    companion object {
        /** The most events one request carries (the server refuses more with 400 `batch_too_large`). */
        const val BATCH_MAX_EVENTS = 20

        /** `received` and `dismissed` wait a random time from 0 up to this (ms). */
        const val SPREAD_WINDOW_MS = 30_000L

        /** The events the batcher takes; every other event (`converted`, `app_opened`, custom ones) goes to the single route. */
        val BATCHED_EVENTS = setOf("opened", "clicked", "received", "dismissed")

        /** The events that wait for their spread. */
        val SPREAD_EVENTS = setOf("received", "dismissed")

        private val batchRoute = AtomicBoolean(true)

        /** Whether the batch route may be used: false for the rest of the process once the server answered it with a bare 404. */
        fun batchRouteAvailable(): Boolean = batchRoute.get()

        /** Forgets that the server had no batch route (a test, or a new session). */
        fun resetBatchRoute() = batchRoute.set(true)

        /** The wait, in ms, before a `received` or `dismissed` report goes: a random 0 up to [SPREAD_WINDOW_MS]. */
        fun spreadDelayMs(random: () -> Double = { Random.nextDouble() }): Long = (random() * SPREAD_WINDOW_MS).toLong()

        /** Whether [entry] is sent through the batch route when it has company. */
        fun isBatchable(entry: EventQueue.Entry): Boolean =
            entry.path == EspressoApi.TRACK && entry.event in BATCHED_EVENTS && entry.eventId == null
    }

    /**
     * Sends [chunk] (batchable entries of one token, at most [BATCH_MAX_EVENTS], more than one) and returns one outcome per
     * entry, in order. [single] sends one entry to the single route; it is used when the server has no batch route.
     * Never throws except for a cancellation.
     */
    suspend fun send(token: String, chunk: List<EventQueue.Entry>, single: suspend (EventQueue.Entry) -> SendOutcome): List<SendOutcome> {
        if (!batchRoute.get()) return chunk.map { single(it) }

        val body = JSONObject().apply {
            put("push_token", token)
            put("events", JSONArray().apply {
                chunk.forEach { entry ->
                    val item = JSONObject().put("notification_id", entry.notificationId).put("event", entry.event)
                    if (entry.event == "clicked") entry.actionId?.let { item.put("action_id", it) }
                    put(item)
                }
            })
        }.toString()

        val answer = try {
            transport.postForBody(EspressoApi.TRACK_BATCH, body, op = "trackBatch", throwOnError = true).second
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return failed(chunk, t, single)
        }
        return rejections(chunk, answer)
    }

    /** The whole request failed: no batch route, a refusal for good, or a failure that can pass. */
    private suspend fun failed(chunk: List<EventQueue.Entry>, error: Throwable, single: suspend (EventQueue.Entry) -> SendOutcome): List<SendOutcome> {
        val outcome = classifySendError(error, random)
        if (outcome is SendOutcome.Refused && outcome.status == 404 && outcome.code != "unknown_device") {
            // The server has no batch route: one request per event for the rest of the process.
            batchRoute.set(false)
            EspressoLogger.sdkLog(LogLevel.INFO, "TrackBatcher", "the server has no batch route, sending events one by one")
            return chunk.map { single(it) }
        }
        return chunk.map { outcome }
    }

    /** The events a batch the server accepted still rejected: kept when the reason can pass, dropped when it cannot. */
    private fun rejections(chunk: List<EventQueue.Entry>, answer: String?): List<SendOutcome> {
        val outcomes = MutableList<SendOutcome>(chunk.size) { SendOutcome.Delivered }
        val results = runCatching { JSONObject(answer.orEmpty()).optJSONArray("results") }.getOrNull() ?: return outcomes
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            if (r.optString("status") != "rejected") continue
            val index = r.optInt("index", -1)
            if (index !in chunk.indices) continue
            val code = r.optString("code").ifEmpty { null }
            outcomes[index] = if (code == "rate_limited" || code == "track_unavailable") {
                val seconds = if (r.has("retry_after")) r.optLong("retry_after", -1) else -1
                SendOutcome.Retry(network = false, retryAfterMs = seconds.takeIf { it >= 0 }?.let { jitterRetryAfterMs(it, random) })
            } else {
                SendOutcome.Refused(200, code)
            }
        }
        return outcomes
    }
}
