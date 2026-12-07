package com.espressonotify.android.notifications

import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.core.EspressoLogger
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters

/**
 * Expedited [CoroutineWorker] that downloads a rich push image and posts the notification
 * (AND-11 / #825 — D9).
 *
 * ## Why a worker? (D9 — limited onMessageReceived window)
 *
 * Firebase's [com.google.firebase.messaging.FirebaseMessagingService.onMessageReceived] has a
 * roughly 10-second execution window before the process may be killed by the OS. Downloading
 * an image inline would frequently exceed this window for large images or slow networks,
 * resulting in a dropped notification.
 *
 * This worker runs as an **expedited** [CoroutineWorker] so it:
 *  1. Starts immediately (high priority, bypasses normal scheduling delay).
 *  2. Runs in a separate process lifecycle independent of the FCM callback window.
 *  3. Retries automatically if the device is not connected when the work is enqueued.
 *
 * ## Expedited policy
 *
 * [OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST] is used so that if the system denies
 * expedited quota, the work degrades gracefully to a normal (non-expedited) request rather
 * than being dropped. The notification may appear slightly later, but it will still appear.
 *
 * ## Network constraint
 *
 * [NetworkType.CONNECTED] ensures the worker waits for connectivity before attempting to
 * download the image. Without connectivity the work is deferred until the device reconnects.
 *
 * ## Input data keys
 *  - All entries of the FCM `data` map, plus `"image"` with the image URL.
 *
 * ## D18 — crash safety
 *
 * [doWork] catches all exceptions and returns [Result.success] in all cases (the notification
 * is either displayed or silently dropped — never causes a crash). A failure here would appear
 * as a dropped notification, which is preferable to a crash in the host app.
 *
 * @see NotificationFactory
 * @see ImageDownloader
 * @see ChannelManager
 */
internal class RichNotificationWorker(
    private val ctx: Context,
    params: WorkerParameters,
) : CoroutineWorker(ctx, params) {

    companion object {
        /** Key for the image URL stored in [Data]. */
        private const val KEY_IMAGE = "image"

        /**
         * Id of the notification that shows while the work runs as a foreground service (API 24 to 30). One id for every
         * run, so concurrent works replace each other's instead of piling up.
         */
        internal const val FOREGROUND_NOTIFICATION_ID = 0x45534E46

        /** Tag of every rich-notification request, so the work can be found (and cancelled) as a group. */
        internal const val TAG = "espresso-rich-notification"

        /**
         * Enqueues a [RichNotificationWorker] to download the image at [imageUrl] and post
         * the notification described by [data].
         *
         * The request is expedited with [NetworkType.CONNECTED] constraint and exponential
         * backoff so it degrades gracefully on poor connectivity.
         *
         * @param ctx      Application context.
         * @param data     FCM message data map (string-to-string). All entries are forwarded
         *                 to the worker as input data.
         * @param imageUrl URL of the image to download. Stored under [KEY_IMAGE].
         */
        fun enqueue(
            ctx: Context,
            data: Map<String, String?>,
            imageUrl: String,
            decision: ForegroundDecision = ForegroundDecision.FULL,
        ) {
            val inputData = Data.Builder()
                .apply {
                    // Forward all data map entries to the worker
                    data.forEach { (k, v) -> if (v != null) putString(k, v) }
                    putString(KEY_IMAGE, imageUrl)
                    // The decision travels with the work: the app may leave the foreground before the worker runs, and the push
                    // must show as it was decided on receipt (NPA-02 AC5).
                    decision.toMap().forEach { (k, v) -> putString(k, v) }
                }
                .build()

            val request = OneTimeWorkRequestBuilder<RichNotificationWorker>()
                .setInputData(inputData)
                .addTag(TAG)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()

            WorkManager.getInstance(ctx).enqueue(request)
        }
    }

    /**
     * What WorkManager shows while an expedited request runs as a foreground service, which it does below API 31 (Android 7
     * to 11, API 24 to 30). Without it WorkManager fails the work with "Expedited WorkRequests require a ListenableWorker to
     * provide an implementation for getForegroundInfoAsync()" and the image push is never shown (G-S14, NSDK-02 AC11).
     *
     * The notification is the SDK's own channel, quiet and ongoing, with the text of the push it is working on; the system
     * removes it when the work ends. From API 31 on the system runs the work as an expedited job and does not ask for it.
     */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        ChannelManager.ensure(ctx)
        val notification = NotificationCompat.Builder(ctx, ChannelManager.DEFAULT_CHANNEL_ID)
            .setSmallIcon(NotificationStyle.smallIcon(ctx))
            .setContentTitle(inputData.getString("title") ?: ctx.applicationInfo.loadLabel(ctx.packageManager))
            .setContentText(inputData.getString("body"))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
        return ForegroundInfo(FOREGROUND_NOTIFICATION_ID, notification)
    }

    /**
     * Downloads the image and posts the notification.
     *
     * Returns [Result.success] regardless of outcome to prevent retry loops for permanent
     * failures (e.g. 404 image). A failed image download results in a text-only notification
     * (bitmap = null passed to [NotificationFactory.post]).
     */
    override suspend fun doWork(): Result {
        return try {
            // Ensure channels exist before posting
            ChannelManager.ensure(ctx)

            // Reconstruct the data map from input
            val dataMap: Map<String, String?> = inputData.keyValueMap
                .filterKeys { it != KEY_IMAGE && it !in ForegroundDecision.KEYS }
                .mapValues { it.value?.toString() }

            // Download image — null on any failure (graceful fallback)
            val imageUrl = inputData.getString(KEY_IMAGE)
            val bitmap = runCatching { ImageDownloader.fetch(imageUrl) }.getOrNull()

            NotificationFactory.post(ctx, dataMap, bitmap, ForegroundDecision.fromMap(inputData.keyValueMap))
            Result.success()
        } catch (t: Throwable) {
            // D18: worker must never propagate — return success so WorkManager doesn't retry
            EspressoLogger.sdkLog(LogLevel.ERROR, "RichNotificationWorker", "rich notification not shown (${EspressoLogger.describe(t)})")
            Result.success()
        }
    }
}
