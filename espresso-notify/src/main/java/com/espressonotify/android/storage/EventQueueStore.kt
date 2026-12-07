package com.espressonotify.android.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Seals and opens the bytes of the offline queue (NSDK-04 AC11, G-36, G-S4).
 */
internal interface QueueCipher {
    /** The sealed form of [plain]; it holds everything [decrypt] needs but the key. */
    fun encrypt(plain: ByteArray): ByteArray

    /** The bytes [encrypt] sealed. @throws GeneralSecurityException for bytes this key did not seal (a wrong key, a damaged file). */
    fun decrypt(sealed: ByteArray): ByteArray
}

/**
 * AES-256-GCM with the key [key] gives: a random 12-byte IV per message, a 128-bit tag, and the layout
 * `IV length (1 byte) | IV | ciphertext + tag`. The key comes from [keyProvider] at each call, so a key that lives in the
 * Android Keystore never leaves it (see [KeystoreKeys]); a unit test passes a software key.
 */
internal class AesGcmCipher(private val keyProvider: () -> SecretKey) : QueueCipher {

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
        val iv = cipher.iv
        val body = cipher.doFinal(plain)
        return byteArrayOf(iv.size.toByte()) + iv + body
    }

    override fun decrypt(sealed: ByteArray): ByteArray {
        if (sealed.isEmpty()) throw GeneralSecurityException("empty")
        val ivLength = sealed[0].toInt() and 0xff
        if (ivLength !in 12..16 || sealed.size < 1 + ivLength + TAG_BYTES) throw GeneralSecurityException("not a sealed queue")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(TAG_BITS, sealed, 1, ivLength))
        return cipher.doFinal(sealed, 1 + ivLength, sealed.size - 1 - ivLength)
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        const val TAG_BYTES = 16
    }
}

/** The AES key of the queue, held by the Android Keystore under [ALIAS] (it cannot be exported, and no backup carries it). */
internal object KeystoreKeys {
    const val ALIAS = "espresso_notify_queue_key"
    private const val PROVIDER = "AndroidKeyStore"

    /** The queue cipher backed by the Keystore, or null when this runtime has no Android Keystore (a unit test, a broken device). */
    fun queueCipherOrNull(): QueueCipher? = try {
        KeyStore.getInstance(PROVIDER).load(null)
        AesGcmCipher(::queueKey)
    } catch (_: Exception) {
        null
    }

    /** The key, created on first use. */
    private fun queueKey(): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }
}

/**
 * The file of the offline queue, sealed and written atomically (NSDK-04 AC11).
 *
 *  - **Encrypted at rest.** The bytes on disk are `ESQ1 | [AesGcmCipher] output`; no token, user id or event name is readable
 *    from the file. The key lives in the Android Keystore, so a copy of the file restored by a backup on another device cannot
 *    be opened: it is read as empty and removed.
 *  - **Atomic.** A write goes to `<file>.tmp`, is synced to disk, and replaces the file with a rename. A crash, a full disk or a
 *    failing cipher at any point leaves the old file whole; a leftover temp file is never read.
 *  - **Migrating.** A file an earlier build wrote (a plain JSON array) is read, and sealed at once.
 *  - **Never plain.** Without a [cipher] (the runtime has no Android Keystore) nothing is written to disk: the queue lives in
 *    the memory of the process, shared by every [EventQueueStore] of the same file, and a restart loses it.
 *
 * Not thread-safe by itself; [com.espressonotify.android.events.EventQueue] serializes the calls.
 *
 * @param beforeRename A seam for tests: runs after the temp file is written and synced, before the rename that publishes it.
 */
internal class EventQueueStore(
    private val file: File,
    private val cipher: QueueCipher?,
    private val beforeRename: () -> Unit = {},
) {

    private val tmp = File(file.parentFile, file.name + ".tmp")

    /** The plain bytes of the queue, or null when there is none (nothing stored, a file that cannot be opened). Never throws. */
    fun read(): ByteArray? {
        if (cipher == null) return memory[file.absolutePath]
        return try {
            if (!file.exists()) return null
            val bytes = file.readBytes()
            when {
                bytes.size > MAGIC.size && bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC) ->
                    cipher.decrypt(bytes.copyOfRange(MAGIC.size, bytes.size))
                looksLikePlainJson(bytes) -> {
                    // A queue written by an earlier build: keep it, and seal it now.
                    write(bytes)
                    bytes
                }
                else -> throw GeneralSecurityException("unknown format")
            }
        } catch (t: Throwable) {
            // A file of another device's key, a damaged file: nothing in it can be used, and it must not block the queue.
            EspressoLogger.sdkLog(LogLevel.WARN, "EventQueueStore", "the stored queue could not be opened and was discarded (${EspressoLogger.describe(t)})")
            delete()
            null
        }
    }

    /** Stores [plain]. Returns false, with the previous content intact, when it could not be written. Never throws. */
    fun write(plain: ByteArray): Boolean {
        if (cipher == null) {
            memory[file.absolutePath] = plain
            return true
        }
        return try {
            val sealed = MAGIC + cipher.encrypt(plain)
            FileOutputStream(tmp).use { out ->
                out.write(sealed)
                out.fd.sync()
            }
            beforeRename()
            if (!tmp.renameTo(file)) throw IOException("rename failed")
            true
        } catch (t: Throwable) {
            tmp.delete()
            EspressoLogger.sdkLog(LogLevel.WARN, "EventQueueStore", "the queue could not be written, the previous one is kept (${EspressoLogger.describe(t)})")
            false
        }
    }

    /** Removes the queue: the file, a leftover temp file, and the memory copy. Never throws. */
    fun delete() {
        runCatching {
            memory.remove(file.absolutePath)
            tmp.delete()
            file.delete()
        }
    }

    private fun looksLikePlainJson(bytes: ByteArray): Boolean = bytes.firstOrNull { !it.toInt().toChar().isWhitespace() }?.toInt()?.toChar() == '['

    private companion object {
        val MAGIC = byteArrayOf('E'.code.toByte(), 'S'.code.toByte(), 'Q'.code.toByte(), '1'.code.toByte())

        /** The queues of the runtimes that cannot encrypt, by file path: held in memory, never written. */
        val memory = ConcurrentHashMap<String, ByteArray>()
    }
}
