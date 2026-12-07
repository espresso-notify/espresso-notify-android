package com.espressonotify.android.device

import com.espressonotify.android.storage.SecureStore
import org.json.JSONArray

/**
 * The unlink mark of a user switch (NPA-57, Q12 as amended by AD-299): the push tokens that may still be linked to the previous
 * user on the server, kept in the [SecureStore] under [SecureStore.KEY_UNLINK_PENDING] and nothing else (no user id).
 *
 * It is written ahead, synchronously, when a switch starts, so a process killed at any point of the switch still finds it. A token
 * leaves it when an unregister of it is answered 200 or 404 `token_not_found`, when a link of that token to a user succeeds, or
 * when the server confirms the erase of the device. An erase of the phone, a logout that fails, consent withdrawal,
 * `disableSDK()` and `destroy()` keep it.
 */
internal class UnlinkMark(private val store: SecureStore) {

    /** The marked push tokens, in the order they were marked; empty while there is no mark. */
    fun tokens(): List<String> = synchronized(lock) { read() }

    val isSet: Boolean get() = tokens().isNotEmpty()

    /** Marks [tokens]; a token already marked is not added twice. */
    fun add(tokens: Collection<String>) {
        synchronized(lock) {
            val current = read()
            val next = (current + tokens.filter { it.isNotEmpty() }).distinct()
            if (next != current) store.putCommit(SecureStore.KEY_UNLINK_PENDING, JSONArray(next).toString())
        }
    }

    /** Ends the mark of [token]; nothing happens for a token that is not marked. */
    fun remove(token: String) {
        synchronized(lock) {
            val current = read()
            if (token !in current) return
            val next = current - token
            if (next.isEmpty()) store.remove(SecureStore.KEY_UNLINK_PENDING) else store.putCommit(SecureStore.KEY_UNLINK_PENDING, JSONArray(next).toString())
        }
    }

    /** Ends the whole mark: the server confirmed the erase of the device. */
    fun clear() {
        synchronized(lock) { store.remove(SecureStore.KEY_UNLINK_PENDING) }
    }

    private fun read(): List<String> {
        val raw = store.get(SecureStore.KEY_UNLINK_PENDING) ?: return emptyList()
        return runCatching {
            val list = JSONArray(raw)
            (0 until list.length()).map { list.getString(it) }.filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
    }

    private companion object {
        /** One lock for every instance: they all read and rewrite the same entry. */
        val lock = Any()
    }
}
