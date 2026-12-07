package com.espressonotify.android.notifications

import android.content.Context
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Proves that the Intent of a tap was made by the SDK (security review of T31, confused deputy).
 *
 * The launcher Activity that a notification opens is exported, so any installed app can start it with extras of its own
 * making: a forged `notificationId` would record a fake `opened`, and a forged `url` would make the SDK open a link inside
 * the host app (the app's internal deep links are exactly the ones its allow-list allows). So every Intent the SDK builds for
 * a tap or an action carries a tag, and the SDK acts on a tap (tracks it, opens its link) only when the tag is right.
 *
 * The tag is HMAC-SHA256 over `notificationId + "\n" + url + "\n" + actionId + "\n" + payload` (an empty string for a missing
 * part) with a random 32-byte key made once per install and kept in the SDK's private encrypted storage. `payload` is the
 * whole map of the app's data in the extras (see [PayloadExtras.read]) in a canonical form: the keys sorted, one
 * `key=value` per line, with `\`, a line break and (in keys) `=` escaped so that two different maps never serialize the
 * same. The reply to a text-input action is not covered: Android writes it into the mutable Intent of that action when the
 * user answers, and it is the user's input, not data the server sent. The key is never logged and never leaves the device.
 * The comparison takes the same time whatever the tag.
 *
 * A notification the system draws from a push with a `notification` block (a token registered by the React Native SDK) opens
 * the launcher with an Intent FCM builds, which has no tag: it is never verified. Pushes to native Android tokens are
 * data-only, and the SDK draws those, so they are always verified.
 */
internal object TapSigner {

    /** The extra that carries the tag. */
    const val EXTRA_TAG: String = "espresso_tap_tag"

    private const val KEY_NAME = "tap_key"
    private const val KEY_BYTES = 32
    private val lock = Any()

    /**
     * The tag for a tap on notification [notificationId] with link [url], action [actionId] (null for the notification
     * itself) and the app's data [payload] exactly as the Intent carries it (what [PayloadExtras.read] returns).
     */
    fun tag(context: Context, notificationId: Long, url: String?, actionId: String?, payload: Map<String, String>): String =
        hex(hmac(key(context), notificationId, url, actionId, payload))

    /** True when [tag] is the tag [tag] would return for the same parts. A missing tag never verifies. */
    fun verify(context: Context?, notificationId: Long, url: String?, actionId: String?, payload: Map<String, String>, tag: String?): Boolean {
        if (context == null || tag == null) return false
        val expected = hex(hmac(key(context), notificationId, url, actionId, payload))
        return MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), tag.toByteArray(Charsets.UTF_8))
    }

    /** [payload] as one string: keys sorted, `key=value` per line, `\`, line breaks and (in keys) `=` escaped. */
    fun canonical(payload: Map<String, String>): String =
        payload.toSortedMap().entries.joinToString("\n") { (k, v) -> "${escape(k, true)}=${escape(v, false)}" }

    private fun escape(text: String, key: Boolean): String {
        val out = StringBuilder(text.length)
        for (c in text) {
            when {
                c == '\\' -> out.append("\\\\")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                key && c == '=' -> out.append("\\=")
                else -> out.append(c)
            }
        }
        return out.toString()
    }

    private fun hmac(key: ByteArray, notificationId: Long, url: String?, actionId: String?, payload: Map<String, String>): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal("$notificationId\n${url.orEmpty()}\n${actionId.orEmpty()}\n${canonical(payload)}".toByteArray(Charsets.UTF_8))
    }

    /** The install's key: read from the store, or made and stored the first time. */
    private fun key(context: Context): ByteArray = synchronized(lock) {
        val store = EspressoNotify.internalStore ?: SharedPreferencesSecureStore(context.applicationContext)
        store.get(KEY_NAME)?.let { stored ->
            val bytes = unhex(stored)
            if (bytes != null && bytes.size == KEY_BYTES) return bytes
        }
        val fresh = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
        store.putCommit(KEY_NAME, hex(fresh))
        fresh
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun unhex(text: String): ByteArray? =
        if (text.length % 2 != 0) null
        else runCatching { ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }.getOrNull()
}
