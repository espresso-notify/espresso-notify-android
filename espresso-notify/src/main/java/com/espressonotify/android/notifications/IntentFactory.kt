package com.espressonotify.android.notifications

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Creates [PendingIntent]s for notification tap (content) and dismiss (delete) actions,
 * compliant with Android 12+ trampoline ban (AND-12 / #826, D9).
 *
 * ## Android 12+ trampoline ban
 * Starting with Android 12 (API 31), apps cannot start Activities from BroadcastReceivers
 * or Services triggered by a notification tap (content intent). The content intent MUST point
 * directly to an Activity — no intermediary hop through a Receiver or Service.
 *
 * **Content intent → [PendingIntent.getActivity]** (direct, trampoline-safe).
 * **Delete intent → [PendingIntent.getBroadcast]** (dismiss tracking, no Activity launch).
 *
 * ## FLAG_IMMUTABLE (required on API 31+)
 * All PendingIntents created here use [PendingIntent.FLAG_IMMUTABLE] so the system cannot
 * modify their extras after creation. This is mandatory on API 31+ — omitting it throws an
 * [IllegalArgumentException]. The sole exception to this rule is inline-reply actions (AND-13)
 * which require [PendingIntent.FLAG_MUTABLE] so the system can inject the reply text.
 *
 * ## Notification ID extras (both keys — index.ts:468-470)
 * The content intent always carries both `"notification_id"` (snake_case) and
 * `"notificationId"` (camelCase) extras so that any extraction code — regardless of which
 * convention it uses — can read the notification ID from the intent.
 *
 * @see EspressoDismissReceiver
 * @see NotificationFactory
 */
internal object IntentFactory {

    /**
     * Creates the content [PendingIntent] for the notification tap action.
     *
     * Opens the host app's launch Activity **directly** (no trampoline) using
     * [PendingIntent.getActivity] with [Intent.FLAG_ACTIVITY_SINGLE_TOP] so a warm tap
     * routes through `onNewIntent` instead of creating a new Activity instance (AND-14).
     *
     * Extras attached to the saved intent:
     *  - `"notification_id"` — [Long] notification ID (snake_case)
     *  - `"notificationId"` — [Long] notification ID (camelCase, mirroring `index.ts:468-470`)
     *  - `"deep_link"` — [String] deep-link URL when [deepLink] is non-null
     *
     * @param ctx       Application context — used to resolve the launch intent and to scope the
     *                  [PendingIntent].
     * @param nid       Notification ID. Used as both the extra value and the [PendingIntent]
     *                  request code (via [Long.hashCode]) so different notifications get
     *                  distinct [PendingIntent]s and don't clobber each other.
     * @param deepLink  Optional link, included as the `"url"` (and `"deep_link"`) string extras.
     *                  Omitted from the intent (no key) when `null`.
     * @param payload   The `data` of the push; its keys are added as String extras (see [PayloadExtras]).
     * @return          A [PendingIntent] that opens the host app's launch Activity directly,
     *                  with [PendingIntent.FLAG_IMMUTABLE] | [PendingIntent.FLAG_UPDATE_CURRENT].
     */
    fun content(ctx: Context, nid: Long, deepLink: String?, payload: Map<String, String?> = emptyMap()): PendingIntent {
        // Resolve the host app's main launch Activity. getLaunchIntentForPackage() returns
        // the intent that would be launched by the home screen launcher icon.
        val launchIntent = (ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            ?: Intent()).apply {
            // Both key conventions carried so callers can use either form (index.ts:468-470)
            putExtra("notification_id", nid)
            putExtra("notificationId", nid)
            // The payload of the push, as the system itself puts the data of a push it draws: String extras by key
            // (PayloadExtras), so a tap reads the same whoever posted the notification.
            PayloadExtras.put(this, payload)
            // Only include the link when actually provided — keeps extras clean for taps without one. `url` is the key of
            // the push; `deep_link` is kept for hosts that read the older extra.
            deepLink?.let {
                putExtra("url", it)
                putExtra("deep_link", it)
            }
            // Proof that this Intent is the SDK's: the launcher Activity is exported, so anyone can start it with extras.
            // It covers every extra above (the payload as the tap will read it), so none can be changed without breaking it.
            putExtra(TapSigner.EXTRA_TAG, TapSigner.tag(ctx, nid, deepLink, null, PayloadExtras.read(this, nid)))
            // FLAG_ACTIVITY_SINGLE_TOP: warm tap → onNewIntent; no new Activity instance.
            // Required for AND-14 tap tracking de-duplication.
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag()

        // getActivity() — opens Activity DIRECTLY (trampoline ban compliance, Android 12+).
        // requestCode = nid.hashCode() so each notification ID gets its own PendingIntent slot.
        return PendingIntent.getActivity(ctx, nid.hashCode(), launchIntent, flags)
    }

    /**
     * Creates the delete [PendingIntent] for the notification dismiss action.
     *
     * Targets [EspressoDismissReceiver] via [PendingIntent.getBroadcast]. The receiver
     * is safe to use here because dismiss does **not** start an Activity — it only fires an
     * analytics event. The Android 12+ trampoline ban only applies to content intents that
     * try to launch an Activity from a Receiver/Service; dismiss receivers are unaffected.
     *
     * The [PendingIntent] is set as the notification's `deleteIntent` so the system fires it
     * on swipe-to-dismiss and "Clear All" (but NOT on tap — the content intent handles that).
     *
     * Extras attached:
     *  - `"notification_id"` — [Long] notification ID
     *
     * @param ctx  Application context.
     * @param nid  Notification ID, used as the `"notification_id"` extra and request code.
     * @return     A [PendingIntent] targeting [EspressoDismissReceiver] with FLAG_IMMUTABLE.
     */
    fun delete(ctx: Context, nid: Long): PendingIntent {
        val dismissIntent = Intent(ctx, EspressoDismissReceiver::class.java).apply {
            putExtra("notification_id", nid)
        }

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag()

        // getBroadcast() — dismiss goes to a BroadcastReceiver, not an Activity.
        // This is the correct pattern: only Activity-launch paths are banned in 12+.
        return PendingIntent.getBroadcast(ctx, nid.hashCode(), dismissIntent, flags)
    }

    /**
     * Creates the [PendingIntent] for a notification action button (AND-13 / #827).
     *
     * Targets [EspressoActionReceiver] via [PendingIntent.getBroadcast] — same rationale as
     * [delete]: action taps fire analytics ([com.espressonotify.android.events.EventTracker.trackClick])
     * and do **not** launch an Activity directly from this PendingIntent, so the Android 12+
     * trampoline ban (which only restricts Activity-launch paths) does not apply here.
     *
     * ## FLAG_MUTABLE for inline-reply (the sole exception to FLAG_IMMUTABLE)
     * When [hasInput] is `true` (inline-reply action), the returned [PendingIntent] uses
     * [PendingIntent.FLAG_MUTABLE] instead of [PendingIntent.FLAG_IMMUTABLE] — required so the
     * system can inject the [androidx.core.app.RemoteInput] results into the broadcast [Intent]
     * extras before delivering it to [EspressoActionReceiver]. All other (tap-only) actions use
     * [PendingIntent.FLAG_IMMUTABLE], matching [content] and [delete].
     *
     * Extras attached:
     *  - `"notification_id"` — [Long] notification ID
     *  - `"action_id"` — [String] action identifier, used to call
     *    [com.espressonotify.android.events.EventTracker.trackClick] with the tapped action.
     *
     * Request code is derived from `(nid.toString() + actionId).hashCode()` so each
     * (notification, action) pair gets a distinct [PendingIntent] slot — different actions on
     * the same notification never clobber each other.
     *
     * @param ctx       Application context.
     * @param nid       Notification ID, attached as the `"notification_id"` extra.
     * @param actionId  Action identifier (from the cached category definition), attached as
     *                  the `"action_id"` extra.
     * @param hasInput  `true` for inline-reply actions (FLAG_MUTABLE); `false` for plain tap
     *                  actions (FLAG_IMMUTABLE).
     * @param opensApp  `true` for an action the backend marked `opensAppToForeground`: the PendingIntent then opens the app's
     *                  launch Activity directly, with the `action_id` and the tap tag, because Android 12+ does not let a
     *                  receiver start an Activity. The Activity hands the Intent to
     *                  [NotificationTapHandler.handle], which reports `clicked` once. Ignored for an inline-reply action.
     * @return          A [PendingIntent] targeting [EspressoActionReceiver], or the launch Activity when [opensApp].
     */
    fun action(
        ctx: Context,
        nid: Long,
        actionId: String,
        hasInput: Boolean,
        payload: Map<String, String?> = emptyMap(),
        opensApp: Boolean = false,
    ): PendingIntent {
        if (opensApp && !hasInput) return foregroundAction(ctx, nid, actionId, payload)

        val actionIntent = Intent(ctx, EspressoActionReceiver::class.java).apply {
            putExtra("notification_id", nid)
            putExtra("action_id", actionId)
            // The payload travels with the action so the app's listener gets it (NSDK-05 AC1).
            PayloadExtras.put(this, payload)
            val url = PayloadExtras.urlOf(payload)
            url?.let { putExtra("url", it) }
            putExtra(TapSigner.EXTRA_TAG, TapSigner.tag(ctx, nid, url, actionId, PayloadExtras.read(this, nid)))
        }

        // Inline-reply (hasInput) is the sole exception to FLAG_IMMUTABLE — the system must be
        // able to inject RemoteInput results into this PendingIntent's extras (D9 / AND-13).
        val mutabilityFlag = if (hasInput) PendingIntent.FLAG_MUTABLE else immutableFlag()
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or mutabilityFlag

        val requestCode = (nid.toString() + actionId).hashCode()
        return PendingIntent.getBroadcast(ctx, requestCode, actionIntent, flags)
    }

    /**
     * The PendingIntent of an action button that opens the app (`opensAppToForeground`): the launch Activity, started directly
     * (Android 12+ forbids starting an Activity from a receiver or a service), with the extras of an action intent, `action_id`
     * included, and the tag that binds them (the tag covers the action id, so a tap on the notification cannot pass for it).
     * The Activity passes the Intent to [NotificationTapHandler.handle].
     */
    private fun foregroundAction(ctx: Context, nid: Long, actionId: String, payload: Map<String, String?>): PendingIntent {
        val launchIntent = (ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: Intent()).apply {
            putExtra("notification_id", nid)
            putExtra("notificationId", nid)
            putExtra("action_id", actionId)
            PayloadExtras.put(this, payload)
            val url = PayloadExtras.urlOf(payload)
            url?.let { putExtra("url", it) }
            putExtra(TapSigner.EXTRA_TAG, TapSigner.tag(ctx, nid, url, actionId, PayloadExtras.read(this, nid)))
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(ctx, (nid.toString() + actionId).hashCode(), launchIntent, PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag())
    }

    /**
     * Returns [PendingIntent.FLAG_IMMUTABLE].
     *
     * FLAG_IMMUTABLE is mandatory on API 31+ (omitting it throws [IllegalArgumentException]).
     * It is also safe to use on earlier APIs (>= 23) but was not required there.
     * We always add it since minSdk = 24 and it is universally correct for non-reply intents.
     */
    private fun immutableFlag(): Int = PendingIntent.FLAG_IMMUTABLE
}
