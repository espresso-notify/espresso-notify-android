package com.espressonotify.android.events

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.storage.SecureStore
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * WorkManager [CoroutineWorker] that drains the [EventQueue] (AND-22 / #836, NSDK-04 AC4 to AC6).
 *
 * ## Contract
 * - Requires [NetworkType.CONNECTED]: it does not run offline.
 * - Sends through [EspressoNotify.internalTransport], the transport of the foreground requests: the same pinned client, and
 *   the same signer, so a project that requires request signing gets signed queued requests (G-B4). A worker that built its
 *   own unsigned transport would be refused 401 forever.
 * - Judges every answer with [EventQueueDrain]: a 4xx other than 408 and 429 drops the event, a 408, 429, 5xx or a network
 *   failure keeps it with a backoff, a `Retry-After` holds the queue, an event older than three days is dropped.
 * - When entries remain, it schedules its own next run for the time the soonest is due (not sooner than WorkManager's ten
 *   seconds), so the wait the server asked for is the wait it gets; the run itself returns [Result.success].
 * - Sends nothing while the SDK is not initialized, is disabled, or waits for consent: the entries stay for later.
 * - D18: ALL exceptions are caught; the worker never crashes the host process.
 *
 * ## Dedup
 * [EventQueue.enqueue] already ensures no duplicate delivery event in the queue; the server also enforces idempotency
 * (`ON CONFLICT DO NOTHING`, and the `event_id` of a custom or lifecycle event).
 */
internal class EventQueueWorker(
    ctx: Context,
    params: WorkerParameters,
) : CoroutineWorker(ctx, params) {

    companion object {

        /** WorkManager work name of the drain that runs as soon as the network allows. */
        const val WORK_NAME = "espresso_event_queue_drain"

        /** Tag of every drain request, delayed or not. */
        const val TAG = "espresso_event_queue"

        /**
         * Prefix of the unique work names of the drains that wait for a spread, a backoff or a `Retry-After`: one name per ten
         * seconds of due time, so the events due in the same ten seconds share one run.
         */
        const val WORK_NAME_LATER = "espresso_event_queue_drain_later"

        private const val TOKEN_KEY = "push_token"

        /** The width of the due-time buckets that share one delayed run (ten seconds). */
        private const val BUCKET_MS = 10_000L

        /** WorkManager does not run work sooner than this after a request with a backoff (ten seconds). */
        private const val MIN_RESCHEDULE_MS = 10_000L

        /**
         * Enqueues a one-time drain with the network constraint. With [delayMs] > 0 the work waits that long; a run already
         * waiting for the same ten seconds is kept instead of a second one. Never throws (D18).
         */
        fun enqueue(context: Context, delayMs: Long = 0L) {
            runCatching {
                val builder = OneTimeWorkRequestBuilder<EventQueueWorker>()
                    .addTag(TAG)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, MIN_RESCHEDULE_MS, TimeUnit.MILLISECONDS)
                val manager = WorkManager.getInstance(context)
                if (delayMs > 0) {
                    val bucket = (System.currentTimeMillis() + delayMs) / BUCKET_MS
                    manager.enqueueUniqueWork(
                        "${WORK_NAME_LATER}_$bucket",
                        ExistingWorkPolicy.KEEP,
                        builder.setInitialDelay(delayMs, TimeUnit.MILLISECONDS).build(),
                    )
                } else {
                    manager.enqueue(builder.build())
                }
            }
        }
    }

    override suspend fun doWork(): Result {
        return try {
            // Not initialized (nothing to send with), disabled, or waiting for consent: the entries stay where they are.
            if (!EspressoNotify.internalMayCommunicate()) return Result.success()
            val transport = EspressoNotify.internalTransport ?: return Result.success()
            val store: SecureStore? = EspressoNotify.internalStore

            val result = EventQueueDrain(
                queue = EventQueue(applicationContext),
                transport = transport,
                currentToken = { store?.get(TOKEN_KEY) },
            ).run()

            if (result.kept > 0) {
                val wait = (result.nextDueAt ?: 0L) - System.currentTimeMillis()
                enqueue(applicationContext, delayMs = maxOf(wait, MIN_RESCHEDULE_MS))
            }
            Result.success()
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            // D18: worker must never crash the host process.
            EspressoLogger.sdkLog(LogLevel.WARN, "EventQueueWorker", "queue run failed, will retry (${EspressoLogger.describe(t)})")
            Result.retry()
        }
    }
}
