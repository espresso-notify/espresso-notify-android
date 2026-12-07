package com.espressonotify.android.notifications

import android.graphics.Bitmap
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/**
 * NSDK-02 AC10 and G-S23 for the image download: at most 4 MB, at most 10 seconds for the whole call, and a picture decoded
 * with `inSampleSize` so that it never costs more memory than a notification can show. Each failure ends in `null`, which the
 * worker turns into a notification without picture (see `RichNotificationWorkerRunTest`).
 *
 *  IL-1  The limits are the specified ones: 4 MB, 10 s call timeout.
 *  IL-2  A `Content-Length` over the limit is refused without reading a byte of the body.
 *  IL-3  A body of unknown length that never ends is read no further than the limit plus one buffer.
 *  IL-4  A picture is sampled down to at most 1024 pixels on its longest edge; a smaller one is left alone.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // a real BitmapFactory: legacy mode decodes any bytes into a fake bitmap
@Config(sdk = [28])
class ImageDownloaderLimitsTest {

    private lateinit var original: OkHttpClient
    private val url = "https://cdn.example.test/offers/spring.png"

    @Before
    fun setUp() {
        original = ImageDownloader.client
    }

    @After
    fun tearDown() {
        ImageDownloader.client = original
    }

    private fun png(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private fun answering(body: ResponseBody): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
    }.build()

    @Test
    fun `IL-1 the limits are 4 MB and a 10 second call`() {
        assertEquals(4 * 1024 * 1024, ImageDownloader.MAX_IMAGE_BYTES)
        assertEquals(10_000, ImageDownloader.newClient().callTimeoutMillis)
    }

    @Test
    fun `IL-2 a declared length over the limit is refused without reading the body`() {
        var bytesRead = false
        val body = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long { bytesRead = true; return -1L }
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        ImageDownloader.client = answering(object : ResponseBody() {
            override fun contentType() = "image/png".toMediaType()
            override fun contentLength() = ImageDownloader.MAX_IMAGE_BYTES + 1L
            override fun source(): BufferedSource = body
        })

        assertNull(ImageDownloader.fetch(url))
        assertFalse("not a byte of the body was read", bytesRead)
    }

    @Test
    fun `IL-3 a body of unknown length that never ends is read only up to the limit`() {
        var produced = 0L
        val endless = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                sink.write(ByteArray(byteCount.toInt()))
                produced += byteCount
                return byteCount
            }
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        ImageDownloader.client = answering(object : ResponseBody() {
            override fun contentType() = "image/png".toMediaType()
            override fun contentLength() = -1L
            override fun source(): BufferedSource = endless
        })

        assertNull(ImageDownloader.fetch(url))
        assertTrue("read $produced bytes of an endless body", produced <= ImageDownloader.MAX_IMAGE_BYTES + 64 * 1024)
    }

    @Test
    fun `IL-4 a large picture is sampled down to 1024 pixels and a small one is left alone`() {
        ImageDownloader.client = answering(png(2200, 1100).toResponseBody("image/png".toMediaType()))
        val large = ImageDownloader.fetch(url)
        assertNotNull(large)
        assertEquals("2200 / 4 = 550", 550, large!!.width)
        assertEquals(275, large.height)

        ImageDownloader.client = answering(png(8, 8).toResponseBody("image/png".toMediaType()))
        val small = ImageDownloader.fetch(url)
        assertEquals(8, small!!.width)
        assertEquals(8, small.height)

        ImageDownloader.client = answering(png(1024, 512).toResponseBody("image/png".toMediaType()))
        assertEquals("1024 is within the limit", 1024, ImageDownloader.fetch(url)!!.width)
    }
}

// feature: delivery.rich-image
