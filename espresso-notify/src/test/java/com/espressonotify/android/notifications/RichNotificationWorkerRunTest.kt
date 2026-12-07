package com.espressonotify.android.notifications

import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.service.notification.StatusBarNotification
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okhttp3.ResponseBody
import okio.BufferedSource
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/**
 * NSDK-02 AC10, AC11 and T30 for the rich-notification work (G-S14): the work is expedited, and below API 31 WorkManager runs
 * an expedited request as a foreground service, which needs `getForegroundInfo`; without it the work failed on Android 7 to 11
 * and no image push was shown. The push is the generated `fcm_android_native_full` fixture (AD-208); the image is served from
 * memory by the downloader's client.
 *
 *  RW-1  On API 28 the expedited work runs, ends `SUCCEEDED` and posts the notification with the downloaded picture.
 *  RW-2  The same on API 24 and API 30, the two ends of the range that uses a foreground service.
 *  RW-3  `getForegroundInfo` returns a notification of the SDK's own channel, with a stable id, and does not throw.
 *  RW-4  An image over 4 MB (declared by `Content-Length`) is not downloaded; the notification is shown without picture.
 *  RW-5  A reply that is no picture is shown as text only.
 *  RW-6  An image that takes longer than the call timeout is dropped; the notification is shown without picture.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // a real BitmapFactory: legacy mode decodes any bytes into a fake bitmap
@Config(sdk = [28])
class RichNotificationWorkerRunTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val data = ContractFixtures.fcmData("fcm_android_native_full")
    private lateinit var originalClient: OkHttpClient

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build(),
        )
        ChannelManager.ensure(context)
        manager.cancelAll()
        originalClient = ImageDownloader.client
        ImageDownloader.client = serving(data.getValue("image"), png(8, 8))
    }

    @After
    fun tearDown() {
        ImageDownloader.client = originalClient
    }

    private fun png(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private fun serving(url: String, bytes: ByteArray): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val found = chain.request().url.toString() == url
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (found) 200 else 404).message(if (found) "OK" else "Not Found")
                .body((if (found) bytes else ByteArray(0)).toResponseBody("image/png".toMediaType()))
                .build()
        }
        .build()

    private fun posted(): StatusBarNotification = manager.activeNotifications.single { it.tag != NotificationFactory.SUMMARY_TAG }

    /** Enqueues the work for the fixture's push, as the service does, and lets it run. */
    private fun runWork(): WorkInfo.State {
        RichNotificationWorker.enqueue(context, data, data.getValue("image"))
        val info = WorkManager.getInstance(context).getWorkInfosByTag(RichNotificationWorker.TAG).get().single()
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(info.id)
        return awaitEnd(info.id)
    }

    /** A CoroutineWorker runs its `doWork` on Dispatchers.Default, so the end of the work is waited for, up to ten seconds. */
    private fun awaitEnd(id: java.util.UUID): WorkInfo.State {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            val state = WorkManager.getInstance(context).getWorkInfoById(id).get()!!.state
            if (state.isFinished || System.nanoTime() > deadline) return state
            Thread.sleep(25)
        }
    }

    private fun assertShownWithPicture() {
        val notification = posted().notification
        assertEquals(data.getValue("title"), notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("android.app.Notification\$BigPictureStyle", notification.extras.getString(Notification.EXTRA_TEMPLATE))
        assertNotNull(notification.extras.get(Notification.EXTRA_PICTURE))
    }

    @Test
    fun `RW-1 on API 28 the expedited work runs and shows the picture`() {
        assertEquals(WorkInfo.State.SUCCEEDED, runWork())
        assertShownWithPicture()
    }

    @Test
    @Config(sdk = [24])
    fun `RW-2 on API 24 the expedited work runs and shows the picture`() {
        assertEquals(WorkInfo.State.SUCCEEDED, runWork())
        assertShownWithPicture()
    }

    @Test
    @Config(sdk = [30])
    fun `RW-2 on API 30 the expedited work runs and shows the picture`() {
        assertEquals(WorkInfo.State.SUCCEEDED, runWork())
        assertShownWithPicture()
    }

    @Test
    fun `RW-3 getForegroundInfo gives a notification of the SDK channel with a stable id`() = runBlocking {
        val worker = TestListenableWorkerBuilder<RichNotificationWorker>(context)
            .setInputData(androidx.work.Data.Builder().apply { data.forEach { (k, v) -> putString(k, v) } }.build())
            .build()

        val first = worker.getForegroundInfo()
        val second = worker.getForegroundInfo()

        assertEquals(ChannelManager.DEFAULT_CHANNEL_ID, first.notification.channelId)
        assertEquals("the same id every time", first.notificationId, second.notificationId)
        assertNotNull(first.notification.extras.getString(Notification.EXTRA_TITLE))
    }

    /** The extras of the text-only styles say there is no picture. */
    private fun assertShownWithoutPicture() {
        val notification = posted().notification
        assertEquals(data.getValue("title"), notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(data.getValue("body"), notification.extras.getString(Notification.EXTRA_TEXT))
        assertEquals("android.app.Notification\$BigTextStyle", notification.extras.getString(Notification.EXTRA_TEMPLATE))
        assertEquals(null, notification.extras.get(Notification.EXTRA_PICTURE))
    }

    @Test
    fun `RW-4 an image over 4 MB is not downloaded and the notification is shown without it`() {
        val url = data.getValue("image")
        ImageDownloader.client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(object : ResponseBody() {
                    override fun contentType() = "image/png".toMediaType()
                    override fun contentLength() = ImageDownloader.MAX_IMAGE_BYTES + 1L
                    override fun source(): BufferedSource = Buffer().write(png(8, 8))
                })
                .build()
        }.build()

        assertEquals(WorkInfo.State.SUCCEEDED, runWork())
        assertShownWithoutPicture()
        assertEquals(url, data.getValue("image"))
    }

    @Test
    fun `RW-5 a reply that is no picture is shown as text only`() {
        ImageDownloader.client = serving(data.getValue("image"), "<html>not an image</html>".toByteArray())

        assertEquals(WorkInfo.State.SUCCEEDED, runWork())
        assertShownWithoutPicture()
    }

    @Test
    fun `RW-6 an image slower than the call timeout is dropped and the notification is shown without it`() {
        val server = MockWebServer().also { it.start() }
        val savedHttps = ImageDownloader.requireHttps
        try {
            server.enqueue(MockResponse().setBody(Buffer().write(png(8, 8))).setSocketPolicy(SocketPolicy.NO_RESPONSE))
            ImageDownloader.requireHttps = false
            ImageDownloader.client = ImageDownloader.newClient().newBuilder().callTimeout(300, TimeUnit.MILLISECONDS).build()
            val slow = data + ("image" to server.url("/slow.png").toString())

            RichNotificationWorker.enqueue(context, slow, slow.getValue("image"))
            val info = WorkManager.getInstance(context).getWorkInfosByTag(RichNotificationWorker.TAG).get().single()
            WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(info.id)

            assertEquals(WorkInfo.State.SUCCEEDED, awaitEnd(info.id))
            assertShownWithoutPicture()
        } finally {
            ImageDownloader.requireHttps = savedHttps
            server.shutdown()
        }
    }
}

// feature: delivery.rich-image
