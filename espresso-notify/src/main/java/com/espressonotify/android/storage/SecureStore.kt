package com.espressonotify.android.storage

/**
 * Abstraction over encrypted local key-value storage (AND-5 / AND-21 / #819 / #835).
 *
 * Backed by [androidx.security.crypto.EncryptedSharedPreferences] with an Android Keystore
 * AES256-GCM MasterKey (AND-21 / #835). Graceful fallback to plain [android.content.SharedPreferences]
 * when the Keystore is unavailable (e.g. emulators without hardware security, wiped Keystore).
 * This interface is extracted so that:
 *  1. [com.espressonotify.android.device.DeviceInfoCollector] can store the stable `device_id`
 *     without depending on a concrete storage implementation.
 *  2. Tests can inject an in-memory fake (no Keystore dependency in JVM unit tests).
 *
 * Keys stored here:
 *  - `"device_id"` — stable, non-PII UUID for this install. Never ANDROID_ID or advertising ID.
 *  - `"push_token"` — last-seen FCM push token (AND-6 / #820). Written synchronously via
 *    [putCommit] so a process death cannot lose the value.
 *  - `"signing_secret"` — one-time HMAC key returned by register (AND-6 / #820). Written
 *    synchronously via [putCommit] — the server never re-sends this value.
 *  - `"perm_status"` — last-known permission status string (AND-10 / #824).
 *  - `"categories"` — cached JSON from GET /v1/notifications/categories (AND-13 / #827).
 *
 * All values are strings. Callers that need typed storage encode/decode themselves
 * (e.g. Long.toString() / toLong()).
 *
 * Thread-safety: implementations must be safe for concurrent reads and writes from
 * multiple coroutines / threads.
 */
internal interface SecureStore {

    companion object {
        /**
         * The opt-out of `disableSDK()`: `"true"` while the SDK is switched off, so it stays off after a restart (NSDK-06). It is
         * the one entry an erase ([wipe]) keeps: the user's choice to be left alone is not data about the user.
         */
        const val KEY_SDK_DISABLED = "sdk_disabled"

        /**
         * The unlink mark of a user switch (NPA-57): the push tokens, as a JSON array, that may still be linked to the previous
         * user on the server. It holds no user id. Like the opt-out, an erase ([wipe]) keeps it: only an unregister of the token,
         * a successful link of the token to a user or a confirmed erase of the device ends it.
         */
        const val KEY_UNLINK_PENDING = "unlink_pending"
    }


    /**
     * Returns the stored value for [key], or `null` if absent.
     */
    fun get(key: String): String?

    /**
     * Stores [value] for [key], creating or overwriting.
     *
     * Async (fire-and-forget). Use for non-critical data where a brief delay before
     * disk persistence is acceptable.
     */
    fun put(key: String, value: String)

    /**
     * Stores [value] for [key] **synchronously** (blocks until the write is committed to disk).
     *
     * Must be used for secrets returned exactly once by the server — specifically
     * `signing_secret` (one-time HMAC key) and `push_token` — where a process death between
     * write and async flush would permanently lose the value (AND-20 / spec §2).
     *
     * Returns `true` if the value was written successfully, `false` if the backing store
     * failed. Implementations must never throw.
     */
    fun putCommit(key: String, value: String): Boolean

    /**
     * Removes the entry for [key]. No-op if the key does not exist.
     */
    fun remove(key: String)

    /**
     * Returns `true` if a value is stored for [key].
     */
    fun contains(key: String): Boolean

    /**
     * Erases all stored values and, when possible, deletes the backing store file and any
     * associated Keystore master-key alias so the next open starts with a clean slate. The SDK's store keeps the opt-out
     * ([KEY_SDK_DISABLED]) and the unlink mark ([KEY_UNLINK_PENDING]) through it.
     *
     * Used by `wipeLocalData()` / `destroy()` flows (AND-21 / #835 / #887). Safe to call
     * multiple times (idempotent). Implementations must never throw — errors are swallowed
     * silently (D18).
     *
     * After [wipe], the store must remain usable: subsequent [put] / [putCommit] calls
     * must succeed (the implementation reopens or recreates the backing store as needed).
     */
    fun wipe()
}
