package com.espressonotify.android.notifications

import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.core.EspressoLogger
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.messaging.NotificationIdResolver
import com.google.firebase.messaging.RemoteMessage

/**
 * Builds and posts Android notifications for Espresso push payloads (AND-11 / #825,
 * AND-12 / #826, AND-32 / #892).
 *
 * ### Styles
 *  - **[NotificationCompat.BigPictureStyle]** — used when a [Bitmap] is provided (rich push).
 *    The bitmap comes from [ImageDownloader] via [RichNotificationWorker].
 *  - **[NotificationCompat.BigTextStyle]** — used when no bitmap is provided (text-only push).
 *
 * ### Grouping & summary (AND-32 / #892, D16)
 * When multiple Espresso notifications are delivered, they are grouped in the notification shade:
 *  - Each individual notification calls `.setGroup(GROUP_KEY)`.
 *  - A summary notification ([NotificationCompat.InboxStyle]) is posted with
 *    `.setGroupSummary(true)` using the fixed [SUMMARY_TAG] tag so it is updated-in-place on
 *    each delivery rather than stacking.
 *  - This causes Android to collapse the group automatically once two or more notifications are
 *    present, showing the InboxStyle summary in the collapsed view.
 *
 * ### Collapse key / tag-replace dedup (D16)
 * The notification tag used for replacement is resolved as follows:
 *  1. If the FCM data payload contains `"collapse_key"`, that value is used as the tag.
 *     This mirrors FCM's collapse-key semantics: a new delivery with the same collapse_key
 *     replaces the previous one rather than stacking.
 *  2. Otherwise, `String(notificationId)` is used (same behaviour as before AND-32).
 *
 * ### Threads (`thread_id`)
 * A push with a `thread_id` belongs to the group of that thread ([threadGroupKey]) and not to the general group above, and
 * after each one the summary of that thread is posted ([threadSummaryId], under the same [SUMMARY_TAG] as the general summary
 * with an id of its own). When two or more notifications share the thread the shade shows one expandable entry for them;
 * one notification alone is shown as it is, as with the general group (the system hides a summary that has one child). Pushes
 * without a `thread_id` keep the general group and its summary.
 *
 * ### Badge
 * The `badge` of a push becomes [NotificationCompat.Builder.setNumber] (see [NotificationStyle.apply]), which launchers that
 * show a count on the app icon read. Android has no standard cross-OEM API for a launcher badge count beyond it; OEM-specific
 * integrations (Samsung `ShortcutBadger`, MIUI, Huawei) are out of scope for this SDK.
 *
 * ### Android 12+ trampoline ban (AND-12 / #826)
 * Content intents open the host app's launch Activity **directly** via
 * [IntentFactory.content] ([PendingIntent.getActivity]). No BroadcastReceiver/Service
 * intermediary is used — the Android 12+ trampoline ban forbids that path.
 * Delete intents target [EspressoDismissReceiver] via [IntentFactory.delete]
 * ([PendingIntent.getBroadcast]) — dismiss tracking doesn't start an Activity so it is
 * unaffected by the ban.
 * All PendingIntents use [PendingIntent.FLAG_IMMUTABLE] (mandatory on API 31+).
 *
 * ### D18 — crash safety
 * All logic is wrapped in try/catch. A crash inside [post] would prevent the notification
 * from being displayed but must NOT propagate to [EspressoMessagingService.onMessageReceived]
 * or [RichNotificationWorker.doWork], which have their own crash-safety requirements.
 *
 * ### Payload keys
 * The data-only push the backend sends to `android-native` tokens (NSDK-02) carries, all strings and each only when set:
 *  - `"notificationId"` or `"notification_id"` — resolved via [NotificationIdResolver].
 *  - `"title"` — notification title.
 *  - `"body"` — notification body.
 *  - `"subtitle"` — the sub text of the notification ([NotificationCompat.Builder.setSubText]); the backend sends it only when the push has a subtitle.
 *  - `"image"` — image URL; the downloaded picture arrives as the `bitmap` argument of [post].
 *  - `"url"` — the link of the tap (React Native parity); `"deep_link"` is still read when `"url"` is absent.
 *  - `"collapse_key"` — optional FCM collapse key used as the notification tag for replacement.
 *  - `"category"` — the category whose action buttons are added.
 *
 * A push with neither title nor body posts nothing: it is a silent push ([isSilent]). Other missing keys produce
 * empty/default values (no crash).
 *
 * ### The notification block (tokens registered before the app moved to this SDK)
 * A token keeps the `sdk` it was first registered with, so a device that came from the React Native SDK still receives the
 * push with a `notification` block and the title and body outside `data`. [displayData] reads those from the
 * [RemoteMessage.getNotification] block when `data` has none, so such a push is shown with its text and not blank.
 *
 * ### Category actions (AND-13 / #827)
 * When the data payload includes a `"category"` key (mirroring the RN/iOS `category` data
 * key convention — `PushNotificationIOS` `details["category"]`), [post] looks up the matching
 * cached category via [com.espressonotify.android.core.EspressoNotify.internalCategoryManager] and adds
 * its [NotificationCompat.Action]s. No-op when the SDK is not initialized, no `"category"` key
 * is present, or no category is cached for that identifier — never throws (silent, D18).
 *
 * @see ChannelManager
 * @see IntentFactory
 * @see EspressoDismissReceiver
 * @see EspressoActionReceiver
 * @see CategoryManager
 * @see RichNotificationWorker
 * @see ImageDownloader
 */
internal object NotificationFactory {

    /**
     * Shared group key used by all Espresso notifications (AND-32 / #892, D16).
     *
     * Setting the same group key on every individual notification and the summary causes the
     * Android shade to collapse them as a group. This is the standard Android notification
     * grouping mechanism — see [NotificationCompat.Builder.setGroup].
     */
    const val GROUP_KEY: String = "com.espresso.notify.GROUP"

    /**
     * Fixed tag used for the InboxStyle group summary notification (AND-32 / #892).
     *
     * Posting the summary with this constant tag ensures it is updated-in-place (tag-replace
     * dedup) rather than creating a new summary entry on every push delivery.
     */
    const val SUMMARY_TAG: String = "com.espresso.notify.SUMMARY"

    /**
     * Numeric ID for the group summary notification.
     *
     * The value 0 is intentional: the summary notification carries no meaningful notification ID
     * from the backend — it is a synthetic entry that the SDK maintains purely for grouping
     * display. Using 0 is safe because it is posted under the distinct [SUMMARY_TAG] tag, which
     * guarantees uniqueness in the shade's `(tag, id)` namespace.
     *
     * Package-internal so that [EspressoDismissReceiver] and [EspressoActionReceiver] can cancel
     * the summary via [cancelSummaryIfGroupEmpty] (AND-32 / #892 phantom-summary fix).
     */
    internal const val SUMMARY_ID: Int = 0

    /** The most lines a thread summary lists. */
    private const val MAX_SUMMARY_LINES = 5

    /**
     * The map [post] and the rich-notification worker display, from the [message] FCM delivered.
     *
     *  - The `data` of the message is the base (the data-only push of NSDK-02 is only that).
     *  - `collapse_key` is a reserved word of the FCM client: [RemoteMessage.getData] never returns it, so the collapse key
     *    the backend also sets on the message (`android.collapse_key`) is read from [RemoteMessage.getCollapseKey].
     *  - The FCM priority of the message goes in under [NotificationStyle.PRIORITY_KEY].
     *  - When `data` has no `title`, `body` or `image` and the message still carries the `notification` block (a push sent to
     *    a token registered by the React Native SDK), those three are taken from the block.
     */
    fun displayData(message: RemoteMessage): Map<String, String> {
        val content = HashMap<String, String>(message.data)
        if (content["collapse_key"].isNullOrEmpty()) {
            message.collapseKey?.takeIf { it.isNotEmpty() }?.let { content["collapse_key"] = it }
        }
        // The FCM priority decides the priority of the notification on API 24 and 25 (NotificationStyle).
        when (message.priority) {
            RemoteMessage.PRIORITY_HIGH -> content[NotificationStyle.PRIORITY_KEY] = "high"
            RemoteMessage.PRIORITY_NORMAL -> content[NotificationStyle.PRIORITY_KEY] = "normal"
        }
        message.notification?.let { legacy ->
            if (content["title"].isNullOrEmpty()) legacy.title?.takeIf { it.isNotEmpty() }?.let { content["title"] = it }
            if (content["body"].isNullOrEmpty()) legacy.body?.takeIf { it.isNotEmpty() }?.let { content["body"] = it }
            if (content["image"].isNullOrEmpty()) legacy.imageUrl?.toString()?.takeIf { it.isNotEmpty() }?.let { content["image"] = it }
        }
        return content
    }

    /**
     * The `Int` id the system knows a notification by, from its [notificationId]: the hash of the whole `Long`
     * ([Long.hashCode], high and low half combined). `toInt()` cut the id to its low 32 bits, so ids that differ only above
     * them replaced each other under the same tag (G-N7). Everything that posts or cancels a notification of the SDK uses
     * this one function.
     */
    fun systemId(notificationId: Long): Int = notificationId.hashCode()

    /** True when [data] has neither a title nor a body: nothing to show, so the push is silent (NSDK-02 AC4). */
    fun isSilent(data: Map<String, String?>): Boolean =
        data["title"].isNullOrEmpty() && data["body"].isNullOrEmpty()

    /**
     * Builds and posts a notification from [data] (FCM message data map).
     *
     * If [bitmap] is non-null, uses [NotificationCompat.BigPictureStyle]; otherwise uses
     * [NotificationCompat.BigTextStyle]. Both styles fall back gracefully to the compact
     * form when the notification shade is not expanded.
     *
     * ### Tag resolution (AND-32 / #892, D16)
     * The notification tag is resolved as follows:
     *  1. `data["collapse_key"]` — when present, used verbatim as the tag. Subsequent messages
     *     with the same collapse_key replace the existing notification.
     *  2. `String(notificationId)` — fallback when no collapse_key is present.
     *
     * ### Group & summary (AND-32 / #892, D16)
     * Each individual notification sets `.setGroup(GROUP_KEY)`. After posting the individual
     * notification, a summary ([NotificationCompat.InboxStyle]) is posted (or updated) using the
     * fixed [SUMMARY_TAG]. Both the individual and summary are posted under [GROUP_KEY].
     *
     * Content and delete intents are wired via [IntentFactory] (AND-12):
     *  - `contentIntent` → [IntentFactory.content]: opens the launch Activity directly.
     *  - `deleteIntent`  → [IntentFactory.delete]: fires [EspressoDismissReceiver] on dismiss.
     *
     * @param ctx     Application context.
     * @param data    FCM message data map (string-to-string).
     * @param bitmap  Optional image for rich notifications. `null` → text-only notification.
     */
    fun post(ctx: Context, data: Map<String, String?>, bitmap: Bitmap?, decision: ForegroundDecision = ForegroundDecision.FULL) {
        try {
            // The foreground presentation took the list away: nothing is drawn (NPA-02 AC6).
            if (!decision.post) return

            // Neither title nor body: a silent push, there is nothing to show (NSDK-02 AC4, G-S15).
            if (isSilent(data)) return

            val title = data["title"].orEmpty()
            val body = data["body"].orEmpty()
            val subtitle = data["subtitle"]?.takeIf { it.isNotEmpty() }
            val notificationId: Long = NotificationIdResolver.resolve(data) ?: 0L

            // AND-32 / #892 (D16): collapse_key → tag for FCM-style replacement; fallback to nid.
            val tag: String = data["collapse_key"]?.takeIf { it.isNotEmpty() }
                ?: notificationId.toString()

            // The link of the tap: `url`, as in the React Native SDK; `deep_link` only as a fallback for older payloads.
            val deepLink: String? = (data["url"]?.takeIf { it.isNotEmpty() } ?: data["deep_link"]?.takeIf { it.isNotEmpty() })

            // AND-12 / #826: content intent opens Activity directly (trampoline ban).
            val contentIntent = IntentFactory.content(ctx, notificationId, deepLink, data)
            // AND-12 / #826: delete intent fires EspressoDismissReceiver on swipe/clear.
            val deleteIntent = IntentFactory.delete(ctx, notificationId)

            // A push with a thread_id is grouped with the others of its thread; the rest share the general group.
            val threadId = data["thread_id"]?.takeIf { it.isNotEmpty() }
            val groupKey = if (threadId != null) threadGroupKey(threadId) else GROUP_KEY

            val channelId = NotificationStyle.channelId(ctx, data)
            val builder = NotificationCompat.Builder(ctx, channelId)
                .setSmallIcon(NotificationStyle.smallIcon(ctx))
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .setContentIntent(contentIntent)   // AND-12: tap → Activity (no trampoline)
                .setDeleteIntent(deleteIntent)     // AND-12: dismiss → EspressoDismissReceiver
                .setGroup(groupKey)                // AND-32 / #892 (D16): the thread's group, else the Espresso group
            // NPA-07: the subtitle of the push is the sub text of the notification (the line next to the app name).
            if (subtitle != null) builder.setSubText(subtitle)
            // NSDK-02 AC9: the accent color of the app, and the sound and priority of the push.
            NotificationStyle.apply(builder, ctx, data, decision)

            // AND-13 / #827: render cached category actions, when a category is specified
            // and the SDK is initialized. Silent no-op otherwise (never throws).
            EspressoNotify.internalCategoryManager?.applyActions(
                builder = builder,
                ctx = ctx,
                nid = notificationId,
                categoryIdentifier = data["category"],
                payload = data,
            )

            if (bitmap != null) {
                // BigPictureStyle — shows the bitmap in the expanded notification
                val style = NotificationCompat.BigPictureStyle()
                    .bigPicture(bitmap)
                    .setBigContentTitle(title)
                    .setSummaryText(body)
                builder.setStyle(style)
                    .setLargeIcon(bitmap)
            } else if (body.isNotEmpty()) {
                // BigTextStyle — expands to show the full body text
                val style = NotificationCompat.BigTextStyle()
                    .bigText(body)
                    .setBigContentTitle(title)
                builder.setStyle(style)
            }

            // Use NotificationManagerCompat so areNotificationsEnabled() is consulted before
            // posting on API < 33 — matches PermissionManager semantics (raw NotificationManager
            // would silently drop the notification without surfacing the disabled state).
            val nm = NotificationManagerCompat.from(ctx)

            // Post the individual notification.
            // notify(tag, id, notification) — tag ensures same-ID notifications replace each other.
            @Suppress("MissingPermission") // POST_NOTIFICATIONS permission is managed by PermissionManager
            nm.notify(tag, systemId(notificationId), builder.build())

            // AND-32 / #892 (D16): post / update the InboxStyle group summary notification.
            // The summary is always updated after each individual delivery so the shade shows
            // the correct collapsed group count. It is posted under the fixed SUMMARY_TAG so
            // it replaces itself in-place on every push.
            if (threadId != null) {
                postThreadSummary(ctx, nm, threadId, channelId, tag, notificationId, title, body, decision)
            } else {
                postGroupSummary(ctx, nm, title, body, decision)
            }
        } catch (t: Throwable) {
            // D18: never propagate from notification display
            EspressoLogger.sdkLog(LogLevel.ERROR, "NotificationFactory", "notification not posted (${EspressoLogger.describe(t)})")
        }
    }

    /** The group key of the notifications of thread [threadId]. */
    fun threadGroupKey(threadId: String): String = "$GROUP_KEY.thread.$threadId"

    /** The id of the summary of thread [threadId], under [SUMMARY_TAG]: never [SUMMARY_ID], which is the general summary's. */
    fun threadSummaryId(threadId: String): Int = "thread:$threadId".hashCode().let { if (it == SUMMARY_ID) 1 else it }

    /** True for the tag of the general summary and of the summaries of the threads. */
    internal fun isSummaryTag(tag: String?): Boolean = tag == SUMMARY_TAG

    /**
     * Removes the notification [notificationId] from the shade, under the tag it was posted with: the collapse key of the
     * push when it had one, else the id (see [post]). An action button's receiver and the Activity of a foreground action do not
     * know that tag, so it is read from the active notification that carries the id; when none is active the id's own tag is
     * tried, which does nothing if the notification is already gone. Never throws.
     */
    fun cancel(ctx: Context, notificationId: Long) {
        try {
            val id = systemId(notificationId)
            val manager = NotificationManagerCompat.from(ctx)
            val posted = ctx.getSystemService(NotificationManager::class.java)?.activeNotifications
                ?.filter { it.id == id && !isSummaryTag(it.tag) }.orEmpty()
            if (posted.isEmpty()) manager.cancel(notificationId.toString(), id) else posted.forEach { manager.cancel(it.tag, it.id) }
        } catch (t: Throwable) {
            EspressoLogger.sdkLog(LogLevel.WARN, "NotificationFactory", "notification not cancelled (${EspressoLogger.describe(t)})")
        }
    }

    /**
     * Posts (or replaces) the summary of thread [threadId]: the notification just posted (`tag`, `notificationId`) and the
     * active ones of the same group. The active list is read right after `notify`, which the system may not have applied yet,
     * so the notification just posted is left out of the list and added on its own.
     */
    private fun postThreadSummary(
        ctx: Context,
        nm: NotificationManagerCompat,
        threadId: String,
        channelId: String,
        tag: String,
        notificationId: Long,
        title: String,
        body: String,
        decision: ForegroundDecision,
    ) {
        val group = threadGroupKey(threadId)
        val id = systemId(notificationId)
        val others = ctx.getSystemService(NotificationManager::class.java)?.activeNotifications
            ?.filter { it.notification.group == group && !isSummaryTag(it.tag) && !(it.tag == tag && it.id == id) }.orEmpty()

        val inbox = NotificationCompat.InboxStyle().setBigContentTitle(title).setSummaryText("${others.size + 1}")
        (others.map { it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE) to it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT) }
            .takeLast(MAX_SUMMARY_LINES - 1) + (title to body)).forEach { (lineTitle, lineText) -> inbox.addLine("$lineTitle: $lineText") }

        val summary = NotificationCompat.Builder(ctx, channelId)
            .setSmallIcon(NotificationStyle.smallIcon(ctx))
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setGroup(group)
            .setGroupSummary(true)
            .setStyle(inbox)
        NotificationStyle.color(ctx)?.let { summary.setColor(it) }
        if (decision.quiet) summary.setSilent(true)

        @Suppress("MissingPermission") // POST_NOTIFICATIONS permission is managed by PermissionManager
        nm.notify(SUMMARY_TAG, threadSummaryId(threadId), summary.build())
    }

    /**
     * Posts (or replaces) the InboxStyle group summary notification (AND-32 / #892, D16).
     *
     * The summary is posted under the fixed [SUMMARY_TAG] / [SUMMARY_ID] pair and carries
     * `.setGroupSummary(true)` so that Android treats it as the collapsed representation of the
     * [GROUP_KEY] group. Uses [NotificationCompat.InboxStyle] as the style.
     *
     * Called internally from [post] after every individual notification delivery. Must never
     * throw — caller is already inside a try/catch, but keeping this defensive too for clarity.
     *
     * @param ctx   Application context.
     * @param nm    [NotificationManagerCompat] instance from the calling [post] scope.
     * @param title Title of the most recently received notification, shown in the summary line.
     * @param body  Body of the most recently received notification.
     */
    private fun postGroupSummary(
        ctx: Context,
        nm: NotificationManagerCompat,
        title: String,
        body: String,
        decision: ForegroundDecision,
    ) {
        val inboxStyle = NotificationCompat.InboxStyle()
            .addLine("$title: $body")
            .setBigContentTitle(title)

        val summaryBuilder = NotificationCompat.Builder(ctx, ChannelManager.DEFAULT_CHANNEL_ID)
            .setSmallIcon(NotificationStyle.smallIcon(ctx))
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY)
            .setGroupSummary(true)
            .setStyle(inboxStyle)
        NotificationStyle.color(ctx)?.let { summaryBuilder.setColor(it) }
        if (decision.quiet) summaryBuilder.setSilent(true)

        @Suppress("MissingPermission") // POST_NOTIFICATIONS permission is managed by PermissionManager
        nm.notify(SUMMARY_TAG, SUMMARY_ID, summaryBuilder.build())
    }

    /**
     * Cancels the group summary notification ([SUMMARY_TAG] / [SUMMARY_ID]) if no individual
     * Espresso notifications remain in the notification shade (AND-32 / #892 phantom-summary fix).
     *
     * Called by [EspressoDismissReceiver] and [EspressoActionReceiver] after each notification
     * is removed from the shade. Android fires `deleteIntent` (or the receiver processes the
     * action) only after the individual notification has already been removed, so by the time
     * this function runs the dismissed/actioned notification is no longer active.
     *
     * ### Logic
     * An "individual" Espresso notification is any active notification that is not a summary. For each summary (the general one
     * and those of the threads), if no individual notification of its group remains, the summary is a phantom entry — cancel it
     * so the shade is clean.
     *
     * ### D18 — crash safety
     * The function never throws. Any [Throwable] is silently swallowed; this runs inside the
     * already-try/catch-wrapped bodies of [EspressoDismissReceiver] and [EspressoActionReceiver].
     *
     * @param ctx Application context used to obtain [NotificationManager].
     */
    internal fun cancelSummaryIfGroupEmpty(ctx: Context) {
        try {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            val active = nm.activeNotifications
            // The general summary and the summary of each thread are phantoms when no individual notification of their group
            // remains.
            for (summary in active.filter { isSummaryTag(it.tag) }) {
                val group = summary.notification.group
                val hasIndividual = active.any { !isSummaryTag(it.tag) && it.notification.group == group }
                if (!hasIndividual) NotificationManagerCompat.from(ctx).cancel(summary.tag, summary.id)
            }
        } catch (t: Throwable) {
            // D18: never propagate; caller is already in a try/catch.
            EspressoLogger.sdkLog(LogLevel.WARN, "NotificationFactory", "group summary not updated (${EspressoLogger.describe(t)})")
        }
    }
}
