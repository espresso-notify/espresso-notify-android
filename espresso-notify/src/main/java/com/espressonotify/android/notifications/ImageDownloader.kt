package com.espressonotify.android.notifications

import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.core.EspressoLogger
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Downloads an image from a URL and decodes it as a [Bitmap] (AND-11 / #825, NSDK-02 AC10).
 *
 * Used by [RichNotificationWorker] to fetch the `image` field from FCM data payloads
 * before building a [androidx.core.app.NotificationCompat.BigPictureStyle] notification.
 *
 * ### D9 — Limited execution window
 * `onMessageReceived` has a limited execution window (roughly 10s) — media download is
 * NOT performed inline. [RichNotificationWorker] executes this download inside an expedited
 * [androidx.work.CoroutineWorker] which has a longer lifecycle and retries on failure.
 *
 * ### Error handling
 * Returns `null` on any failure (network error, invalid URL, decode failure, size too large, too slow).
 * Callers are expected to fall back to a text-only notification when this returns `null`.
 * Never throws.
 *
 * ### Resource limits (G-S23)
 *  - The whole call, from the connection to the last byte of the body, takes at most [CALL_TIMEOUT_SECONDS]; a slower
 *    image is dropped, not waited for.
 *  - The body is at most [MAX_IMAGE_BYTES]: a `Content-Length` above it is refused before any byte is read, and a body of an
 *    unknown length is read no further than one byte past the limit.
 *  - The picture is decoded with `inSampleSize` so that its longest edge is at most [MAX_EDGE_PX] pixels: a 4 MB file can
 *    hold a bitmap of hundreds of megabytes, and a notification never shows more than that.
 */
internal object ImageDownloader {

    private const val CONNECT_TIMEOUT_SECONDS = 10L
    private const val READ_TIMEOUT_SECONDS = 30L

    /** The longest the whole download may take (NSDK-02 AC10). */
    internal const val CALL_TIMEOUT_SECONDS = 10L

    /** The largest image body accepted, in bytes (4 MB, NSDK-02 AC10). */
    internal const val MAX_IMAGE_BYTES = 4 * 1024 * 1024

    /** The longest edge, in pixels, of the decoded picture. */
    internal const val MAX_EDGE_PX = 1024

    /** The client of the downloads, built with the limits above. A test builds a client the same way and swaps it in. */
    internal fun newClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /**
     * OkHttpClient used for image downloads — separate from the API transport client. A test replaces it to serve an image
     * without a network.
     */
    @Volatile
    internal var client: OkHttpClient = newClient()

    /**
     * Whether only `https://` URLs are fetched. Always true outside the tests: MockWebServer cannot serve TLS here, and a
     * timeout test needs a server that stalls.
     */
    @Volatile
    internal var requireHttps: Boolean = true

    /**
     * Downloads and decodes the image at [url] as a [Bitmap].
     *
     * @param url HTTP(S) URL of the image.
     * @return Decoded [Bitmap], or `null` on any failure.
     */
    fun fetch(url: String?): Bitmap? {
        if (url.isNullOrBlank()) return null
        // Reject non-HTTPS URLs before making any network call. On API <= 27 the OS permits
        // cleartext HTTP by default; on API 28+ it is blocked at the OS level. Rejecting here
        // makes the behaviour consistent across all API levels and prevents unintended cleartext
        // fetches if a server-side misconfiguration sends an http:// image URL.
        if (requireHttps && !url.startsWith("https://")) return null

        return try {
            val request = Request.Builder().url(url).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    EspressoLogger.sdkLog(LogLevel.WARN, "ImageDownloader", "image not downloaded: HTTP ${response.code}")
                    return null
                }
                val body = response.body ?: return null
                // A declared length over the limit is refused before a byte is read; an undeclared one is read up to one
                // byte past the limit, which is enough to know it is over.
                if (body.contentLength() > MAX_IMAGE_BYTES || body.source().request(MAX_IMAGE_BYTES + 1L)) {
                    EspressoLogger.sdkLog(LogLevel.WARN, "ImageDownloader", "image not shown: larger than the limit")
                    return null
                }
                decode(body.source().readByteArray())
            }
        } catch (t: IOException) {
            EspressoLogger.sdkLog(LogLevel.WARN, "ImageDownloader", "image not downloaded (${EspressoLogger.describe(t)})")
            null
        } catch (t: IllegalArgumentException) {
            // Malformed URL
            EspressoLogger.sdkLog(LogLevel.WARN, "ImageDownloader", "image not downloaded: not a valid URL")
            null
        } catch (t: Throwable) {
            EspressoLogger.sdkLog(LogLevel.WARN, "ImageDownloader", "image not downloaded (${EspressoLogger.describe(t)})")
            null
        }
    }

    /** The picture in [bytes], sampled down to at most [MAX_EDGE_PX] on its longest edge; `null` when it is no picture. */
    private fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_EDGE_PX) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
