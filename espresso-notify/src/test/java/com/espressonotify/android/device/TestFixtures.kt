package com.espressonotify.android.device

import com.espressonotify.android.storage.SecureStore
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [SecureStore] implementation for unit tests.
 *
 * Eliminates any dependency on Android Keystore / EncryptedSharedPreferences.
 * Backed by [ConcurrentHashMap] to satisfy the thread-safety contract required by
 * [SecureStore] (concurrent reads and writes from multiple coroutines / threads).
 *
 * Shared between [DeviceInfoCollectorTest] and [DeviceRegistrarTest] so that removing
 * or refactoring either test class does not break the other.
 */
internal class InMemorySecureStore : SecureStore {
    private val map = ConcurrentHashMap<String, String>()

    override fun get(key: String): String? = map[key]

    override fun put(key: String, value: String) {
        map[key] = value
    }

    override fun putCommit(key: String, value: String): Boolean {
        map[key] = value
        return true
    }

    override fun remove(key: String) {
        map.remove(key)
    }

    override fun contains(key: String): Boolean = map.containsKey(key)

    override fun wipe() {
        map.clear()
    }
}
