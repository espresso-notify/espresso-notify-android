package com.espressonotify.android.storage

import android.content.Context
import android.content.SharedPreferences

/**
 * AND-21 (#835) — EncryptedSharedPreferences-backed [SecureStore].
 *
 * Opens an [androidx.security.crypto.EncryptedSharedPreferences] file backed by an Android
 * Keystore AES256-GCM MasterKey. If the Keystore is unavailable (e.g. emulators without
 * hardware security, devices with a wiped Keystore) it falls back to a plain private
 * SharedPreferences file so SDK operation is never blocked (graceful degradation per D18).
 *
 * ### Encrypted keys stored
 * | Key                | Written by         | Sync?  | Sensitivity         |
 * |--------------------|--------------------|--------|---------------------|
 * | `"device_id"`      | DeviceInfoCollector| async  | non-PII UUID        |
 * | `"push_token"`     | DeviceRegistrar    | commit | FCM token           |
 * | `"signing_secret"` | DeviceRegistrar    | commit | one-time HMAC key   |
 * | `"perm_status"`    | ForegroundObserver | async  | non-PII flag        |
 * | `"categories"`     | CategoryManager    | async  | cached public JSON  |
 *
 * ### Synchronous commit for secrets (AND-21 spec §2)
 * [putCommit] uses [SharedPreferences.Editor.commit] (blocking) rather than
 * [SharedPreferences.Editor.apply] (async). This guarantees that `signing_secret`
 * (returned exactly once by the server) and `push_token` survive a process death between
 * write and async flush. [put] continues to use `apply` for non-critical values.
 *
 * ### Wipe (AND-21 / #887)
 * [wipe] deletes the SharedPreferences file (not just clears keys) so the master-key
 * keyset stored inside the file is also removed. Callers that also need to delete the
 * Keystore signing-key alias (AND-23 / #837) must call into the signing module separately.
 * After [wipe] the store reopens lazily on the next operation. It keeps two entries: the opt-out of `disableSDK()` and the
 * unlink mark of a user switch.
 *
 * ### Thread-safety
 * [SharedPreferences] reads/writes are thread-safe by the Android framework contract.
 *
 * @param context Application context — used only to open the private preferences file.
 */
internal class SharedPreferencesSecureStore(private val context: Context) : SecureStore {

    private companion object {
        const val PREFS_NAME = "espresso_notify_secure_store"
        const val PREFS_NAME_FALLBACK = "espresso_notify_secure_store_plain"
        const val MASTER_KEY_ALIAS = "espresso_notify_master_key"
    }

    /**
     * Lazily-opened preferences. Mutable so [wipe] can null it out, forcing the next
     * operation to reopen/recreate the backing store.
     */
    @Volatile
    private var _prefs: SharedPreferences? = null

    private val prefs: SharedPreferences
        get() = _prefs ?: openPreferences(context.applicationContext).also { _prefs = it }

    /**
     * Opens EncryptedSharedPreferences backed by an Android Keystore AES256-GCM MasterKey.
     * Falls back to plain SharedPreferences if the Keystore is unavailable.
     */
    private fun openPreferences(appContext: Context): SharedPreferences {
        return try {
            val masterKey = androidx.security.crypto.MasterKey.Builder(appContext, MASTER_KEY_ALIAS)
                .setKeyScheme(androidx.security.crypto.MasterKey.KeyScheme.AES256_GCM)
                .build()
            androidx.security.crypto.EncryptedSharedPreferences.create(
                appContext,
                PREFS_NAME,
                masterKey,
                androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (_: Throwable) {
            // Graceful fallback: Keystore unavailable (e.g. hardware security module wiped,
            // emulator without Keystore support). Plain SharedPreferences keep SDK functional.
            appContext.getSharedPreferences(PREFS_NAME_FALLBACK, Context.MODE_PRIVATE)
        }
    }

    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    /**
     * Synchronous (blocking) write — used for `signing_secret` and `push_token` which are
     * returned exactly once by the server and must not be lost on process death.
     */
    override fun putCommit(key: String, value: String): Boolean {
        return try {
            prefs.edit().putString(key, value).commit()
        } catch (_: Throwable) {
            false
        }
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun contains(key: String): Boolean = prefs.contains(key)

    /**
     * Erases all stored values by deleting the SharedPreferences file.
     *
     * Deleting the file (rather than calling [SharedPreferences.Editor.clear]) ensures the
     * encrypted keyset stored inside the EncryptedSharedPreferences XML is also removed,
     * preventing a corrupted or orphaned keyset from blocking future opens.
     *
     * After this call the store reopens lazily on the next [get]/[put]/[putCommit] call.
     * Safe to call multiple times (idempotent). Never throws (D18).
     *
     * The opt-out of `disableSDK()` ([SecureStore.KEY_SDK_DISABLED]) survives the erase: it is written again into the new store.
     * So does the unlink mark of a user switch ([SecureStore.KEY_UNLINK_PENDING]), which only the server's answer ends (NPA-57).
     */
    override fun wipe() {
        val optedOut = runCatching { prefs.getString(SecureStore.KEY_SDK_DISABLED, null) == "true" }.getOrDefault(false)
        val unlinkPending = runCatching { prefs.getString(SecureStore.KEY_UNLINK_PENDING, null) }.getOrNull()
        runCatching {
            // Clear in-memory state first so any existing SharedPreferences reference (e.g.
            // Robolectric's cached in-memory shadow) sees the cleared values immediately —
            // deleteSharedPreferences only removes the backing file.
            _prefs?.edit()?.clear()?.commit()
            _prefs = null
            context.applicationContext.deleteSharedPreferences(PREFS_NAME)
            context.applicationContext.deleteSharedPreferences(PREFS_NAME_FALLBACK)
        }
        if (optedOut) putCommit(SecureStore.KEY_SDK_DISABLED, "true")
        if (unlinkPending != null) putCommit(SecureStore.KEY_UNLINK_PENDING, unlinkPending)
    }
}

// ---------------------------------------------------------------------------
// PlainSharedPreferencesSecureStore — fallback / test helper
// ---------------------------------------------------------------------------

/**
 * Plain [SharedPreferences]-backed [SecureStore] — the same storage class used as the
 * graceful fallback when EncryptedSharedPreferences is unavailable (AND-21 / #835).
 *
 * Exposed as a package-visible concrete type so AND-21 tests can exercise the plain-
 * SharedPreferences code path directly without needing to simulate a Keystore failure.
 *
 * Not for production use outside of the fallback path inside [SharedPreferencesSecureStore].
 */
internal class PlainSharedPreferencesSecureStore(private val context: Context) : SecureStore {

    private companion object {
        const val PREFS_NAME = "espresso_notify_secure_store_plain_test"
    }

    @Volatile
    private var _prefs: SharedPreferences? = null

    private val prefs: SharedPreferences
        get() = _prefs ?: context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .also { _prefs = it }

    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun putCommit(key: String, value: String): Boolean =
        runCatching { prefs.edit().putString(key, value).commit() }.getOrDefault(false)

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun contains(key: String): Boolean = prefs.contains(key)

    override fun wipe() {
        runCatching {
            // Clear in-memory state before deleting the file — see SharedPreferencesSecureStore.wipe().
            _prefs?.edit()?.clear()?.commit()
            _prefs = null
            context.applicationContext.deleteSharedPreferences(PREFS_NAME)
        }
    }
}
