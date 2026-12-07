package com.espressonotify.android.messaging

/**
 * Resolves the notification ID from FCM message data payloads.
 *
 * The backend may send the notification ID under either of two keys
 * (as the React Native SDK reads them):
 *  - `"notificationId"` — primary key (camelCase)
 *  - `"notification_id"` — fallback key (snake_case)
 *
 * The primary key is checked first; the fallback is used only if the primary is absent.
 * If neither key is present, or if the value cannot be parsed as a [Long], `null` is returned.
 *
 * ### Why two keys?
 * The backend may evolve the field naming over time and some payloads (e.g. from the RN SDK
 * dispatch path) may use the underscore form. Supporting both prevents silent tracking gaps.
 *
 * ### Usage
 * ```kotlin
 * val nid = NotificationIdResolver.resolve(remoteMessage.data)
 * nid?.let { trackReceived(it) }
 * ```
 */
internal object NotificationIdResolver {

    /**
     * Extracts the notification ID from the message data map.
     *
     * @param data The `RemoteMessage.data` map (or any string-to-string map in tests).
     * @return The notification ID as a [Long], or `null` if absent or not parseable.
     */
    fun resolve(data: Map<String, String?>): Long? =
        (data["notificationId"] ?: data["notification_id"])
            ?.toLongOrNull()
}
