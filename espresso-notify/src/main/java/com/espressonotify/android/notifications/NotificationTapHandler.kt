package com.espressonotify.android.notifications

import android.content.Intent
import com.espressonotify.android.core.EspressoNotify

/**
 * Extracts Espresso notification data from an Activity's [Intent] and emits a
 * `trackOpen` event (AND-14 / #828).
 *
 * ## Usage
 *
 * Call [handle] from both cold-start and warm-tap paths:
 *
 * ```kotlin
 * // Cold-start (Activity.onCreate)
 * override fun onCreate(savedInstanceState: Bundle?) {
 *     super.onCreate(savedInstanceState)
 *     val tap = NotificationTapHandler.handle(intent)
 *     tap?.deepLink?.let { navigateTo(it) }
 * }
 *
 * // Warm tap — Activity already in foreground (Activity.onNewIntent)
 * override fun onNewIntent(intent: Intent) {
 *     super.onNewIntent(intent)
 *     val tap = NotificationTapHandler.handle(intent)
 *     tap?.deepLink?.let { navigateTo(it) }
 * }
 * ```
 *
 * ## Intent extras (set by [IntentFactory.content])
 *
 * | Key               | Type   | Description                               |
 * |-------------------|--------|-------------------------------------------|
 * | `notificationId`  | Long or String | Notification ID (camelCase — preferred)   |
 * | `notification_id` | Long or String | Notification ID (snake_case — fallback)   |
 * | `deep_link`       | String | Optional deep-link URL (may be absent)    |
 * | `action_id`       | String | Present only when a foreground action button started the Activity |
 *
 * Both ID keys are always present in intents deposited by [IntentFactory.content] so that
 * any convention used by extraction code works correctly (index.ts:468-470 parity). When
 * both are present, `notificationId` (camelCase) takes precedence.
 *
 * ## Silent best-effort (SH-5 / D18)
 * [handle] never throws. If the SDK is not initialized, [EspressoNotify.devices.trackOpen] is a
 * no-op on [com.espressonotify.android.core.NotInitializedDevices], which never throws either.
 */
public object NotificationTapHandler {

    /** Marks an Intent whose tap was reported, so handing it over again reports nothing. */
    private const val EXTRA_HANDLED = "espresso_tap_handled"

    /**
     * The notification id an Intent carries, whatever its type: a notification the SDK posted puts it as a `Long`, and one
     * the system drew from a push (a legacy push, app in background) puts the key of `data` as a `String`. `notificationId`
     * wins over `notification_id`; a value that is no number, or a negative one, is no id (React Native `_idOfData` parity).
     */
    @Suppress("DEPRECATION") // Bundle.get(key) is the only read that does not care what type the sender used
    private fun idOf(intent: Intent): Long? {
        val extras = intent.extras ?: return null
        for (key in arrayOf("notificationId", "notification_id")) {
            val id = when (val value = extras.get(key)) {
                is Long -> value
                is Number -> value.toLong()
                is String -> value.toLongOrNull()
                else -> null
            }
            if (id != null && id >= 0L) return id
        }
        return null
    }

    /**
     * Reads notification data from [intent] extras, fires `trackOpen` (silent, best-effort),
     * and returns a [NotificationTapResult] with the notification ID and optional deep-link.
     *
     * Returns `null` if neither `"notificationId"` nor `"notification_id"` extras are present
     * (meaning the intent was not deposited by Espresso's [IntentFactory.content] — e.g. a
     * plain launcher tap with no notification payload).
     *
     * @param intent The Activity's current [Intent] — from [android.app.Activity.getIntent]
     *               (cold-start) or from [android.app.Activity.onNewIntent] (warm tap).
     * @return [NotificationTapResult] if this intent carries an Espresso notification ID, or
     *         `null` if the intent has no notification payload.
     */
    public fun handle(intent: Intent?): NotificationTapResult? {
        if (intent == null) return null

        // The same Intent can reach the host twice (the Activity is recreated and getIntent() returns it again): the tap was
        // reported the first time.
        if (intent.getBooleanExtra(EXTRA_HANDLED, false)) return null

        val nid: Long = idOf(intent) ?: return null

        val payload = PayloadExtras.read(intent, nid)
        val deepLink: String? = PayloadExtras.urlOf(payload)
        // An action button that opens the app (`opensAppToForeground`) starts this Activity with the id of the action; the tag
        // covers it, so a plain tap cannot pass for an action and the other way round.
        val actionId: String? = intent.getStringExtra("action_id")

        // The launcher Activity is exported: any app can start it with extras of its own. Only an Intent that carries the
        // SDK's tag (TapSigner) is acted on; any other is reported to the app as unverified and nothing else happens.
        val verified = TapSigner.verify(EspressoNotify.applicationContext, nid, deepLink, actionId, payload, intent.getStringExtra(TapSigner.EXTRA_TAG))

        // Silent best-effort — never throws (SH-5 / D18).
        // NotInitializedDevices.trackOpen is a true no-op, so this is safe before initialize().
        if (verified) {
            // NPA-06: opening a notification of the SDK clears the badge (and, when asked, its other notifications).
            BadgeController.onOpen(EspressoNotify.applicationContext)
            try {
                if (actionId == null) {
                    EspressoNotify.devices.trackOpen(nid)
                } else {
                    // The tap on an action is a `clicked` with the action, not an `opened`; the button does not cancel the
                    // notification by itself, so it is removed here as the receiver does for the other actions.
                    EspressoNotify.devices.trackClick(nid, actionId)
                    EspressoNotify.applicationContext?.let {
                        NotificationFactory.cancel(it, nid)
                        NotificationFactory.cancelSummaryIfGroupEmpty(it)
                    }
                }
            } catch (_: Throwable) {
                // Swallow — D18: callbacks that must never re-throw.
            }
        }
        // Once the SDK could report it, this Intent is spent. Before initialize() the tap is not reported, so it stays open
        // for the call that follows initialize().
        if (EspressoNotify.config != null) intent.putExtra(EXTRA_HANDLED, true)

        // The app's listener (EspressoNotify.onNotificationOpened) and, for a verified tap when the app turned
        // handleDeepLinks on, the link.
        try {
            NotificationOpenDispatcher.dispatch(
                NotificationOpenedEvent(notificationId = nid, payload = payload, url = deepLink, actionId = actionId, replyText = null, verified = verified),
            )
        } catch (_: Throwable) {
            // Swallow — D18: callbacks that must never re-throw.
        }

        return NotificationTapResult(notificationId = nid, deepLink = deepLink, verified = verified, actionId = actionId)
    }
}

/**
 * Immutable result returned by [NotificationTapHandler.handle].
 *
 * Exposes the notification ID and optional deep-link URL extracted from the Activity Intent.
 *
 * @property notificationId The notification ID extracted from the intent extras.
 * @property deepLink       Optional deep-link URL from the `"deep_link"` intent extra.
 *                          `null` when the notification did not carry a deep link.
 * @property actionId       The `identifier` of the action button that opened the app (`opensAppToForeground`), or `null` for a tap
 *                          on the notification itself.
 * @property verified       `false` when the Intent does not carry the SDK's proof that it made the notification (see
 *                          [NotificationOpenedEvent.verified]): nothing was tracked and no link was opened, and the app
 *                          should not trust [deepLink].
 */
public data class NotificationTapResult(
    val notificationId: Long,
    val deepLink: String?,
    val verified: Boolean = true,
    val actionId: String? = null,
)
