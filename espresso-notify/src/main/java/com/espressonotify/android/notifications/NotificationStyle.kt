package com.espressonotify.android.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel
import java.util.concurrent.ConcurrentHashMap

/**
 * How an Espresso notification looks and sounds beyond its text (NSDK-02 AC9, G-S11): the small icon and the accent color
 * the app declares, and the channel, sound and priority the push asks for.
 *
 * ### What the app declares (manifest meta-data, the same convention as the FCM client library)
 * ```xml
 * <meta-data android:name="com.espressonotify.android.default_notification_icon" android:resource="@drawable/ic_stat_notify" />
 * <meta-data android:name="com.espressonotify.android.default_notification_color" android:resource="@color/brand" />
 * ```
 * Without the icon the system's overlay icon is used, as before; without the color the notification has none.
 *
 * ### What the push asks for
 *  - `channel_id` (data): that channel, when it exists on the device (API 26+, where posting to a missing channel drops the
 *    notification); else the SDK's default channel.
 *  - `sound` (data): `default`, or the name of a sound the app does not have, plays the default sound; the name of a raw
 *    resource of the app plays that one. A notification sound belongs to the channel from API 26, so this only matters on
 *    API 24 and 25; use `channel_id` with a channel the app created for another sound.
 *  - the FCM priority of the message ([PRIORITY_KEY], put there by [NotificationFactory.displayData]): `high` raises the
 *    notification priority, which only matters on API 24 and 25 as well, where there are no channels.
 *  - `badge` (data): the count, as [NotificationCompat.Builder.setNumber]. Launchers that show a count on the app icon read
 *    it; a value that is not a number of 0 or more is ignored. `badge_increment` (data, 1 to 99) adds to the count the SDK
 *    keeps and the sum is the number ([BadgeController.onPush]).
 */
internal object NotificationStyle {

    /** Manifest meta-data name of the small icon (a drawable resource). */
    const val META_ICON: String = "com.espressonotify.android.default_notification_icon"

    /** Manifest meta-data name of the accent color (a color resource). */
    const val META_COLOR: String = "com.espressonotify.android.default_notification_color"

    /**
     * Key of the FCM message priority (`high` or `normal`) in the map [NotificationFactory.displayData] builds. It begins
     * with `google.`, a prefix FCM reserves, so no key of the customer's data can be the same.
     */
    const val PRIORITY_KEY: String = "google.delivered_priority"

    /** The small icon of every notification the SDK posts: the app's, else the system overlay icon. */
    fun smallIcon(ctx: Context): Int =
        metaDataInt(ctx, META_ICON).takeIf { it != 0 } ?: android.R.drawable.ic_notification_overlay

    /** The accent color the app declared, or `null` when it declared none or the resource is not a color. */
    fun color(ctx: Context): Int? {
        val resource = metaDataInt(ctx, META_COLOR).takeIf { it != 0 } ?: return null
        return try {
            ContextCompat.getColor(ctx, resource)
        } catch (_: Exception) {
            null
        }
    }

    /** The channel to post to: the one the push names when it exists, else [ChannelManager.DEFAULT_CHANNEL_ID]. */
    fun channelId(ctx: Context, data: Map<String, String?>): String {
        val asked = data["channel_id"]?.takeIf { it.isNotEmpty() } ?: return ChannelManager.DEFAULT_CHANNEL_ID
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return ChannelManager.DEFAULT_CHANNEL_ID
        val manager = ctx.getSystemService(NotificationManager::class.java) ?: return ChannelManager.DEFAULT_CHANNEL_ID
        if (manager.getNotificationChannel(asked) != null) return asked
        if (warnedChannels.add(asked)) {
            EspressoLogger.sdkLog(LogLevel.WARN, "NotificationStyle", "$CHANNEL_MISSING_CODE ($asked): posting on the default channel")
        }
        return ChannelManager.DEFAULT_CHANNEL_ID
    }

    /** Forgets the channel ids already warned about (tests). */
    internal fun resetChannelWarnings() {
        warnedChannels.clear()
    }

    /** The log code of a push that names a channel the device does not have. */
    const val CHANNEL_MISSING_CODE: String = "channel_missing"

    /** Channel ids already warned about in this process: a missing id is logged once. */
    private val warnedChannels: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Adds the accent color, the priority, the sound and the badge count that the app and the push ask for to [builder],
     * as far as the foreground [decision] allows (NPA-02): no banner is low priority and silent, no sound is silent, no
     * badge skips the count.
     */
    fun apply(
        builder: NotificationCompat.Builder,
        ctx: Context,
        data: Map<String, String?>,
        decision: ForegroundDecision = ForegroundDecision.FULL,
    ) {
        color(ctx)?.let { builder.setColor(it) }
        if (decision.badge) BadgeController.onPush(ctx, data)?.let { builder.setNumber(it) }
        builder.setPriority(
            when {
                !decision.banner -> NotificationCompat.PRIORITY_LOW // no heads-up: the closest Android has to "no banner"
                data[PRIORITY_KEY] == "high" -> NotificationCompat.PRIORITY_HIGH
                else -> NotificationCompat.PRIORITY_DEFAULT
            },
        )
        if (decision.quiet) {
            builder.setSilent(true) // no sound and no vibration (NPA-02 AC5)
            return
        }
        val asked = data["sound"]
        val custom = sound(ctx, asked)
        when {
            custom != null -> builder.setSound(custom)
            !asked.isNullOrEmpty() -> builder.setDefaults(Notification.DEFAULT_SOUND) // `default`, or a sound the app does not have
        }
    }

    /** The `badge` of a push as the count of the notification, or `null` when it has none or is not a number of 0 or more. */
    fun badge(data: Map<String, String?>): Int? = data["badge"]?.trim()?.takeIf { Regex("^[0-9]{1,9}$").matches(it) }?.toInt()

    /**
     * The sound [name] of a push as a Uri of a raw resource of the app, or `null` for the default sound, for no sound
     * asked, and for a name that is no raw resource of the app.
     */
    private fun sound(ctx: Context, name: String?): Uri? {
        if (name.isNullOrEmpty() || name == "default") return null
        val id = ctx.resources.getIdentifier(name.substringBeforeLast('.'), "raw", ctx.packageName)
        return if (id != 0) Uri.parse("android.resource://${ctx.packageName}/$id") else null
    }

    private fun metaDataInt(ctx: Context, name: String): Int =
        try {
            ctx.packageManager.getApplicationInfo(ctx.packageName, PackageManager.GET_META_DATA).metaData?.getInt(name, 0) ?: 0
        } catch (_: Exception) {
            0
        }
}
