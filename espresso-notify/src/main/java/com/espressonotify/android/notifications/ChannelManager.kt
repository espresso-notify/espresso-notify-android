package com.espressonotify.android.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.espressonotify.android.R

/**
 * Creates and manages Android notification channels (AND-11 / #825 — D14).
 *
 * ## D14 — Channel immutability (critical architecture decision)
 *
 * Android API 26+ introduced [NotificationChannel]. Once a channel is created with a given
 * `id`, the `importance`, `sound`, and `vibration` settings are **IMMUTABLE from the app side**
 * — the user controls them after first creation, and the OS ignores any subsequent code changes
 * to these properties for an existing channel id.
 *
 * **Consequence:** changing channel importance or sound requires a NEW channel id (e.g. bump
 * `espresso_default_v1` to `espresso_default_v2`). This is documented as a **version-aware**
 * strategy: the id suffix encodes the config version.
 *
 * **Do NOT delete + recreate** with the same id — this resets user customization without
 * providing the user any visible signal that their preferences were cleared.
 *
 * **Server-driven config CANNOT mutate existing channels** — if the backend sends a new
 * sound or importance, the SDK must mint a new channel id on the next app launch (AND-11 v2
 * strategy, outside AND-11's current scope). For now, `espresso_default_v1` is stable.
 *
 * ## Idempotency
 *
 * [ensure] calls [NotificationManager.createNotificationChannel] which is documented as
 * idempotent by the Android platform — calling it multiple times with the same id is safe
 * and does NOT create duplicate channels. [ensure] can therefore be called on every SDK
 * init, every foreground, etc., without side effects.
 *
 * ## Channel versioning
 *
 * [DEFAULT_CHANNEL_ID] = `"espresso_default_v1"` — the `_v1` suffix is intentional.
 * To ship new importance/sound settings in the future:
 *  1. Bump the suffix (`_v2`, `_v3`, …).
 *  2. Call [ensure] so the new channel is created on first launch.
 *  3. The old channel remains visible in Settings (user sees the upgrade).
 *
 * @see NotificationChannel
 */
internal object ChannelManager {

    /**
     * Current channel config version (AND-31 / #891 — D14).
     *
     * Increment this constant (e.g. "v2", "v3") when any channel attribute that is
     * **immutable after first creation** (importance, sound, vibration pattern) must change.
     * Bumping the version causes [getVersionedChannelId] to mint a new channel id, which means:
     *  - A new channel is created on the next [ensure] call.
     *  - The old channel remains visible in system Settings (users retain their old preferences
     *    on the old channel; the new channel starts with SDK defaults).
     *
     * **Server-driven config CANNOT mutate an existing channel.** If the backend sends a new
     * importance or sound for an already-created channel, the SDK MUST create a NEW channel
     * with an incremented version suffix — never overwrite the existing one.
     * @see getVersionedChannelId
     */
    const val CHANNEL_VERSION = "v1"

    /**
     * Stable, versioned channel id for the default Espresso notification channel.
     *
     * Constructed via [getVersionedChannelId] so the version suffix is always consistent.
     *
     * **NEVER change this constant directly.** To ship new channel attributes:
     *  1. Bump [CHANNEL_VERSION] to the next value ("v2", "v3", …).
     *  2. Update this constant to `getVersionedChannelId("espresso_default", CHANNEL_VERSION)`.
     *  3. Call [ensure] — the new channel is created on first launch.
     */
    const val DEFAULT_CHANNEL_ID = "espresso_default_v1"

    /**
     * Returns a versioned channel id of the form `"<baseName>_<version>"`.
     *
     * Example: `getVersionedChannelId("espresso_default", "v1")` → `"espresso_default_v1"`.
     *
     * Use this helper when creating new channels so the version suffix is always applied
     * consistently. If [version] is omitted the current [CHANNEL_VERSION] is used.
     *
     * @param baseName The base channel name without a version suffix.
     * @param version  The version string to append (default: [CHANNEL_VERSION]).
     * @return         Versioned channel id string.
     */
    fun getVersionedChannelId(baseName: String, version: String = CHANNEL_VERSION): String =
        "${baseName}_${version}"

    /**
     * Ensures the default notification channel exists.
     *
     * Safe to call multiple times — idempotent. A no-op below API 26 (O).
     *
     * ### What this creates
     * One [NotificationChannel] with id [DEFAULT_CHANNEL_ID] and [NotificationManager.IMPORTANCE_HIGH], in no group: the person
     * sees the channel in the settings of the app and no word of the SDK next to it. Its name and description are the string
     * resources `espresso_default_channel_name` and `espresso_default_channel_description`, which the SDK ships in English,
     * Portuguese and Spanish and the app overrides by declaring the same names in its own `strings.xml` files (the default one and one per language). Calling
     * [ensure] again updates the name and the description of a channel that exists (the app changed the language or the text);
     * the importance and the sound stay as the person left them (D14).
     *
     * ### D18 — crash safety
     * Wrapped in try/catch so a misconfigured system service never crashes the SDK caller.
     *
     * @param ctx Any Android context (activity or application context).
     */
    fun ensure(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return  // channels only on API 26+

        try {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return

            // Create the default channel — IMPORTANCE_HIGH enables heads-up / sound / vibration.
            // importance and sound are IMMUTABLE after first creation (D14) — bump to _v2 to change.
            val channel = NotificationChannel(
                DEFAULT_CHANNEL_ID,
                ctx.getString(R.string.espresso_default_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = ctx.getString(R.string.espresso_default_channel_description)
            }
            nm.createNotificationChannel(channel)  // idempotent — safe to call repeatedly
        } catch (_: Throwable) {
            // D18: never crash the SDK caller over channel setup
        }
    }

    /**
     * Creates a notification channel of the app, for pushes that name it with `channel_id` (public API:
     * `EspressoNotify.createChannel`).
     *
     * D14 holds here too: a channel that exists is **never mutated**. When [id] is already a channel of the app the call changes
     * nothing (not the importance, not the name, not the description) and returns `false`, so a second call with other settings
     * leaves the first one as the person left it. To ship other settings, give the channel a new id; [getVersionedChannelId]
     * builds one (`"alerts"` and `"v2"` give `"alerts_v2"`).
     *
     * @param id          The channel id, exactly as a push names it in `channel_id`. Blank is refused.
     * @param name        The name the person sees in the settings of the app. Blank is refused.
     * @param importance  One of the `NotificationManager.IMPORTANCE_*` constants.
     * @param description The text under the name in the settings of the app, or `null`.
     * @return `true` when the channel was created by this call; `false` when it already exists, an argument is refused, the
     *         device is below API 26 (there are no channels) or the system refused.
     */
    fun createChannel(ctx: Context, id: String, name: String, importance: Int, description: String? = null): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        if (id.isBlank() || name.isBlank()) return false
        return try {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
            if (nm.getNotificationChannel(id) != null) return false  // D14: never mutate an existing channel
            val channel = NotificationChannel(id, name, importance).apply {
                if (description != null) this.description = description
            }
            nm.createNotificationChannel(channel)
            true
        } catch (_: Throwable) {
            false  // D18: never crash the SDK caller over channel setup
        }
    }
}
