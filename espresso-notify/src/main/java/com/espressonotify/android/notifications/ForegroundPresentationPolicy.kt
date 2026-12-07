package com.espressonotify.android.notifications

import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel

/**
 * How a push is presented while the app is in the foreground ([EspressoConfig.foregroundPresentation]).
 *
 * The default has all four flags on, the same default as the iOS SDK (banner, list, sound and badge).
 *
 * @property banner Show the push as a heads-up banner over the app.
 * @property list   Keep the push in the notification shade.
 * @property sound  Play the sound of the push's channel.
 * @property badge  Let the push count in the launcher badge.
 */
public data class EspressoForegroundPresentation(
    val banner: Boolean = true,
    val list: Boolean = true,
    val sound: Boolean = true,
    val badge: Boolean = true,
)

/**
 * What the app is told about a visible push that arrives while it is in the foreground, to decide how it shows
 * (see `EspressoNotify.onForegroundNotification`).
 *
 * @property notificationId The id of the notification the push names (`notificationId`, else `notification_id`), or `null`.
 * @property title          The title of the push, or `null`.
 * @property body           The body of the push, or `null`.
 * @property data           The `data` of the push, as strings. Keys that belong to FCM or to the SDK (`google.*`, `gcm.*`,
 *                          `espresso_*`, `from`, `collapse_key`) are not in it.
 */
public class EspressoForegroundNotification(
    public val notificationId: String?,
    public val title: String?,
    public val body: String?,
    public val data: Map<String, String>,
)

/**
 * What the SDK does with one push, once the foreground state and the config are known.
 *
 * @property show True when the push is drawn at all (a banner, a list entry or both).
 */
internal data class ForegroundDecision(
    val show: Boolean,
    val banner: Boolean,
    val list: Boolean,
    val sound: Boolean,
    val badge: Boolean,
) {
    /** True when the push is posted at all: Android has no banner without a shade entry, so `list` decides (NPA-02 AC6). */
    val post: Boolean get() = list

    /** True when the notification must not alert: no banner (low priority) or no sound. */
    val quiet: Boolean get() = !banner || !sound

    companion object {
        /** Everything on: how a push shows in the background, and the default when no decision was carried. */
        val FULL = ForegroundDecision(show = true, banner = true, list = true, sound = true, badge = true)

        private const val K_BANNER = "espresso_fg_banner"
        private const val K_LIST = "espresso_fg_list"
        private const val K_SOUND = "espresso_fg_sound"
        private const val K_BADGE = "espresso_fg_badge"

        /** The keys [toMap] writes, so a reader of the push data can leave them out. */
        val KEYS: Set<String> = setOf(K_BANNER, K_LIST, K_SOUND, K_BADGE)

        /** Reads the decision a delegate serialized with [toMap]; [FULL] when it carries none. */
        fun fromMap(map: Map<String, Any?>): ForegroundDecision {
            if (K_BANNER !in map) return FULL
            fun flag(key: String) = map[key]?.toString() != "false"
            val banner = flag(K_BANNER)
            val list = flag(K_LIST)
            return ForegroundDecision(show = banner || list, banner = banner, list = list, sound = flag(K_SOUND), badge = flag(K_BADGE))
        }
    }

    /** The decision as string entries for WorkManager input data: the worker must not read the state again. */
    fun toMap(): Map<String, String> =
        mapOf(K_BANNER to banner.toString(), K_LIST to list.toString(), K_SOUND to sound.toString(), K_BADGE to badge.toString())
}

/** Whether the app process is in the foreground (a started Activity), read from the process lifecycle. */
internal object ForegroundState {
    /** Test seam: when set, replaces the process lifecycle. */
    @Volatile internal var override: (() -> Boolean)? = null

    fun isForeground(): Boolean {
        override?.let { return it() }
        return try {
            androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState
                .isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Decides the presentation of a push from [EspressoConfig.foregroundPresentation]. The options only apply while the app is in
 * the foreground: in the background the system shows the push as it always does, with every part on. With neither banner nor
 * list in the foreground nothing is drawn.
 */
internal object ForegroundPresentationPolicy {

    private val FULL = ForegroundDecision.FULL

    fun decide(config: EspressoConfig, isForeground: Boolean): ForegroundDecision =
        decide(config.foregroundPresentation, isForeground)

    fun decide(options: EspressoForegroundPresentation, isForeground: Boolean): ForegroundDecision {
        if (!isForeground) return FULL
        return ForegroundDecision(
            show = options.banner || options.list,
            banner = options.banner,
            list = options.list,
            sound = options.sound,
            badge = options.badge,
        )
    }
}

/**
 * Holds the app's per-message foreground hook (one at a time: a new one replaces the old; closing the handle removes it).
 *
 * The hook is called synchronously, for each visible push received while the app is in the foreground, before the push is
 * posted. The options it returns replace [EspressoConfig.foregroundPresentation] for that push; `null` suppresses the post
 * (`received` is still reported once). A hook that throws leaves the default in force and logs [ERROR_CODE] once per hook.
 */
internal object ForegroundHook {

    /** The log code of a hook that threw. */
    const val ERROR_CODE: String = "foreground_hook_error"

    private class Entry(val hook: (EspressoForegroundNotification) -> EspressoForegroundPresentation?) {
        @Volatile var logged = false
    }

    @Volatile private var current: Entry? = null

    /** Installs [hook] in place of any other; closing the result removes it, unless a newer hook replaced it. */
    fun register(hook: (EspressoForegroundNotification) -> EspressoForegroundPresentation?): AutoCloseable {
        val entry = Entry(hook)
        current = entry
        return AutoCloseable { synchronized(this) { if (current === entry) current = null } }
    }

    /**
     * The decision for a push in the foreground. [default] applies when no hook is set or the hook throws. [post] false in
     * the result means the hook suppressed the push.
     */
    fun decide(notification: EspressoForegroundNotification, default: EspressoForegroundPresentation): ForegroundDecision {
        val entry = current ?: return ForegroundPresentationPolicy.decide(default, true)
        val options = try {
            entry.hook(notification)
        } catch (t: Throwable) {
            if (!entry.logged) {
                entry.logged = true
                EspressoLogger.sdkLog(LogLevel.WARN, "ForegroundHook", "$ERROR_CODE (${EspressoLogger.describe(t)})")
            }
            default
        }
        if (options == null) return ForegroundDecision(show = false, banner = false, list = false, sound = false, badge = false)
        return ForegroundPresentationPolicy.decide(options, true)
    }

    /** Forgets the hook (the SDK was destroyed). */
    fun clear() {
        current = null
    }
}
