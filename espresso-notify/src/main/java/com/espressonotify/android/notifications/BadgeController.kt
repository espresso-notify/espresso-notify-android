package com.espressonotify.android.notifications

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.LogLevel
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The launcher badge of the notifications the SDK posted (NPA-06, best effort).
 *
 * Android has no API that sets the number on the app icon. What the SDK can do is set [android.app.Notification.number] on
 * its own notifications, and a launcher that shows a count on the icon (a launcher with notification dots, or one of the
 * OEM launchers that read the number) reads it from there. A launcher that only draws a dot, or none at all, shows no
 * number whatever the SDK does, and one that adds up the notifications ignores the number. That limit is the launcher's,
 * and it is why this is documented as best effort.
 *
 * Only the notifications the SDK posted are touched: they are the ones in the SDK's group (see
 * [NotificationFactory.GROUP_KEY]) and the summaries of its threads. The notifications of the host app never are.
 *
 * Never throws.
 */
internal object BadgeController {

    private const val TAG = "BadgeController"

    private const val PREFS = "espresso_notify_badge"
    private const val KEY_COUNT = "count"
    private const val CEILING = 999_999_999
    private const val MIN_INCREMENT = 1
    private const val MAX_INCREMENT = 99

    private val lock = Any()

    /** The count last set by [setCount] or by a push (0 after [clear]); `0` until one is set. */
    @Volatile
    private var count: Int = 0

    /** Whether [count] was read from the device yet: a push that wakes a new process adds to the count the last one left. */
    private var loaded = false

    private val warnedNegative = AtomicBoolean(false)

    /** The count the app set last, or `0`. */
    fun currentCount(): Int = count

    /**
     * The count a push asks for (NPA-43, Q2): a valid `badge` overwrites the kept count and is returned as it is; a
     * `badge_increment` (1 to 99, as the server accepts) is added to the kept count and the sum is returned; a push with
     * neither, or with an invalid value, returns `null` and leaves the count alone. The count is kept on the device so a
     * push that starts a new process continues from it; the sum is capped at 999999999. Best effort: two pushes handled at
     * the same instant in two processes can read the same value.
     */
    fun onPush(ctx: Context?, data: Map<String, String?>): Int? {
        val set = NotificationStyle.badge(data)
        val step = if (set == null) increment(data) else null
        if (set == null && step == null) return null
        return synchronized(lock) {
            if (!loaded && ctx != null) {
                count = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_COUNT, 0)
                loaded = true
            }
            count = set ?: minOf(count.toLong() + step!!, CEILING.toLong()).toInt()
            persist(ctx, count)
            count
        }
    }

    /** The `badge_increment` of a push, or `null` when it has none or is not a whole number from 1 to 99. */
    private fun increment(data: Map<String, String?>): Int? =
        data["badge_increment"]?.trim()?.takeIf { Regex("^[0-9]{1,3}$").matches(it) }?.toInt()
            ?.takeIf { it in MIN_INCREMENT..MAX_INCREMENT }

    private fun persist(ctx: Context?, value: Int) {
        try {
            ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putInt(KEY_COUNT, value)?.apply()
        } catch (t: Throwable) {
            EspressoLogger.sdkLog(LogLevel.WARN, TAG, "badge count not kept (${EspressoLogger.describe(t)})")
        }
    }

    /**
     * Sets the number of every notification the SDK has in the shade to [requested], silently (no sound, no heads-up). A
     * negative [requested] is ignored and one warning is logged; [ctx] `null` (the SDK is not initialized) only keeps the count.
     * Returns `true` when the count was accepted.
     */
    fun setCount(ctx: Context?, requested: Int): Boolean {
        if (requested < 0) {
            if (warnedNegative.compareAndSet(false, true)) {
                EspressoLogger.sdkLog(LogLevel.WARN, TAG, "badge_negative: setBadgeCount($requested) ignored, the count must be 0 or more")
            }
            return false
        }
        synchronized(lock) {
            count = requested
            loaded = true
            persist(ctx, requested)
        }
        if (ctx != null) repost(ctx, requested)
        return true
    }

    /** Sets the badge to 0. */
    fun clear(ctx: Context?) {
        setCount(ctx, 0)
    }

    /**
     * The app was opened or the user opened a notification of the SDK: clears the badge when
     * [com.espressonotify.android.core.EspressoConfig.clearBadgeOnOpen] is on (the default) and, when
     * `clearNotificationsOnOpen` is on, removes the notifications the SDK posted.
     */
    fun onOpen(ctx: Context?) {
        try {
            val config = EspressoNotify.config ?: return
            if (config.clearBadgeOnOpen) clear(ctx)
            if (config.clearNotificationsOnOpen && ctx != null) removeDelivered(ctx)
        } catch (t: Throwable) {
            EspressoLogger.sdkLog(LogLevel.WARN, TAG, "badge not cleared (${EspressoLogger.describe(t)})")
        }
    }

    /** Forgets the count and the warning (tests, [EspressoNotify.destroy]). */
    internal fun reset() {
        persist(EspressoNotify.applicationContext, 0)
        count = 0
        loaded = false
        warnedNegative.set(false)
    }

    private fun sdkNotifications(ctx: Context) =
        ctx.getSystemService(NotificationManager::class.java)?.activeNotifications
            ?.filter { it.notification.group?.startsWith(NotificationFactory.GROUP_KEY) == true }
            .orEmpty()

    private fun repost(ctx: Context, number: Int) {
        try {
            val nm = NotificationManagerCompat.from(ctx)
            for (sbn in sdkNotifications(ctx)) {
                if (sbn.notification.number == number) continue
                val notification = sbn.notification
                notification.number = number
                // The same notification again, so no sound and no heads-up.
                notification.flags = notification.flags or android.app.Notification.FLAG_ONLY_ALERT_ONCE
                @Suppress("MissingPermission") // POST_NOTIFICATIONS is the app's; a notification the SDK posted was allowed
                nm.notify(sbn.tag, sbn.id, notification)
            }
        } catch (t: Throwable) {
            EspressoLogger.sdkLog(LogLevel.WARN, TAG, "badge not updated (${EspressoLogger.describe(t)})")
        }
    }

    private fun removeDelivered(ctx: Context) {
        val nm = NotificationManagerCompat.from(ctx)
        for (sbn in sdkNotifications(ctx)) nm.cancel(sbn.tag, sbn.id)
    }
}
