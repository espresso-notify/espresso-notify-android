package com.espressonotify.android.notifications

import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.service.notification.StatusBarNotification
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.messaging.EspressoMessagingService
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * feature: delivery.payload-rendering
 *
 * NSDK-02 AC3, AC4 and the legacy fallback of T27: what the Android SDK shows for the pushes the backend sends. Every push
 * here is a fixture the backend generates (`fcm_android_native_*`, `fcm_legacy_*`, AD-208) delivered to
 * [EspressoMessagingService.onMessageReceived] as a [com.google.firebase.messaging.RemoteMessage], the way the FCM client
 * hands it over; the image is served from memory by the downloader's client.
 *
 *  PR-1  Full data-only push: one notification with the sent title and body, tagged with the collapse key, whose tap carries
 *        the `url`; `received` is reported once.
 *  PR-2  Full data-only push with an image: the work downloads it and the notification is a big picture.
 *  PR-3  Data-only push without image: shown at once, no download is scheduled.
 *  PR-4  Silent data-only push (no title, no body): nothing is posted, nothing is scheduled, no `received`.
 *  PR-4b A data-only push with a body and no title is shown with the body; with a title and no body, with the title; an empty
 *        string counts as missing. Only a push with neither is silent (NSDK-02 AC4, T99).
 *  PR-5  Legacy push (`notification` block, token registered as react-native): title, body and image come from the block.
 *  PR-6  Legacy push without image: shown with the block's text, not blank.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PushPayloadRenderingTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())
    private lateinit var originalClient: OkHttpClient
    private val data = ContractFixtures.fcmData("fcm_android_native_full")

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EspressoNotify.reset()
        EspressoNotify.initialize(
            context,
            EspressoConfig(projectId = "pk_live_payload_rendering", baseUrl = server.url("/").toString().trimEnd('/')),
            scope,
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-payload-rendering")
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build(),
        )
        originalClient = ImageDownloader.client
        ImageDownloader.client = clientServing(data.getValue("image"), pngBytes())
        (context.getSystemService(NotificationManager::class.java)).cancelAll()
    }

    @After
    fun tearDown() {
        ImageDownloader.client = originalClient
        EspressoNotify.reset()
        server.shutdown()
    }

    // ---- helpers -----------------------------------------------------------------------------------------------

    private fun pngBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    /** A client that answers [url] with [bytes] (and anything else with 404) without a network. */
    private fun clientServing(url: String, bytes: ByteArray): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val found = chain.request().url.toString() == url
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (found) 200 else 404).message(if (found) "OK" else "Not Found")
                .body((if (found) bytes else ByteArray(0)).toResponseBody("image/png".toMediaType()))
                .build()
        }
        .build()

    private fun deliverData(data: Map<String, String>) {
        Robolectric.setupService(EspressoMessagingService::class.java).onMessageReceived(ContractFixtures.remoteMessageFromData(data))
    }

    private fun deliver(fixture: String) {
        Robolectric.setupService(EspressoMessagingService::class.java).onMessageReceived(ContractFixtures.remoteMessage(fixture))
    }

    /** Runs the rich-notification work the service scheduled (its only constraint is a network). */
    private fun runScheduledWork(): Int {
        val infos = WorkManager.getInstance(context).getWorkInfosByTag(RichNotificationWorker.TAG).get()
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        infos.forEach { driver.setAllConstraintsMet(it.id) }
        return infos.size
    }

    private fun scheduledWork(): Int = WorkManager.getInstance(context).getWorkInfosByTag(RichNotificationWorker.TAG).get().size

    private fun posted(): List<StatusBarNotification> =
        context.getSystemService(NotificationManager::class.java).activeNotifications.filter { it.tag != NotificationFactory.SUMMARY_TAG }

    private fun receivedEvents(): List<JSONObject> {
        val events = mutableListOf<JSONObject>()
        while (true) {
            val request = server.takeRequest(200, TimeUnit.MILLISECONDS) ?: break
            val body = JSONObject(request.body.readUtf8())
            if (request.path == "/v1/notifications/track" && body.optString("event") == "received") events += body
        }
        return events
    }

    private fun serverAnswers(times: Int) = repeat(times) { server.enqueue(MockResponse().setResponseCode(204)) }

    // ---- tests -------------------------------------------------------------------------------------------------

    @Test
    fun `PR-1 a full data-only push posts one notification with the sent title and body and reports received once`() {
        serverAnswers(3)
        ImageDownloader.client = clientServing("https://nowhere.test/none.png", ByteArray(0)) // the image fails: text only is enough here

        deliver("fcm_android_native_full")
        runScheduledWork()

        val notification = posted().single()
        assertEquals(data.getValue("title"), notification.notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(data.getValue("body"), notification.notification.extras.getString(Notification.EXTRA_TEXT))
        assertEquals("tagged with the collapse key", data.getValue("collapse_key"), notification.tag)
        val tap = shadowOf(notification.notification.contentIntent).savedIntent
        assertEquals("the tap carries the url", data.getValue("url"), tap.getStringExtra("deep_link"))
        assertEquals("the tap carries the id", data.getValue("notificationId").toLong(), tap.getLongExtra("notificationId", -1L))

        val received = receivedEvents()
        assertEquals("received is reported once", 1, received.size)
        assertEquals(data.getValue("notificationId").toLong(), received.single().getLong("notification_id"))
    }

    @Test
    fun `PR-2 a push with an image downloads it and shows a big picture`() {
        serverAnswers(3)

        deliver("fcm_android_native_full")
        assertEquals("the download is scheduled, not done in the callback", 1, scheduledWork())
        assertEquals("nothing is shown before the image is there", 0, posted().size)
        runScheduledWork()

        val notification = posted().single().notification
        assertEquals(data.getValue("title"), notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("android.app.Notification\$BigPictureStyle", notification.extras.getString(Notification.EXTRA_TEMPLATE))
        assertNotNull("the picture is the downloaded one", notification.extras.get(Notification.EXTRA_PICTURE))
    }

    @Test
    fun `PR-3 a push without image is shown at once and schedules no download`() {
        serverAnswers(3)
        val noImage = ContractFixtures.fcmData("fcm_android_native_no_image")

        deliver("fcm_android_native_no_image")

        assertEquals(0, scheduledWork())
        val notification = posted().single().notification
        assertEquals(noImage.getValue("title"), notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(noImage.getValue("body"), notification.extras.getString(Notification.EXTRA_TEXT))
    }

    @Test
    fun `PR-4 a silent push posts nothing, schedules nothing and reports no received`() {
        serverAnswers(3)

        deliver("fcm_android_native_silent")

        assertEquals("no notification", 0, context.getSystemService(NotificationManager::class.java).activeNotifications.size)
        assertEquals("no download", 0, scheduledWork())
        assertEquals("no received event", 0, receivedEvents().size)
        NotificationFactory.post(context, ContractFixtures.fcmData("fcm_android_native_silent"), null)
        assertEquals("the factory refuses it too", 0, context.getSystemService(NotificationManager::class.java).activeNotifications.size)
    }

    @Test
    fun `PR-4b a push with only a body or only a title is shown, and only one with neither is silent`() {
        val base = ContractFixtures.fcmData("fcm_android_native_no_image")
        val withoutTitle = base - "title"
        val withoutBody = base - "body"
        serverAnswers(8)

        deliverData(withoutTitle)
        val bodyOnly = posted().single().notification
        assertEquals("a body-only push shows its body", base.getValue("body"), bodyOnly.extras.getString(Notification.EXTRA_TEXT))
        assertTrue("and no title", bodyOnly.extras.getCharSequence(Notification.EXTRA_TITLE).isNullOrEmpty())
        assertEquals("received is reported for it", 1, receivedEvents().size)
        context.getSystemService(NotificationManager::class.java).cancelAll()

        deliverData(withoutBody)
        val titleOnly = posted().single().notification
        assertEquals("a title-only push shows its title", base.getValue("title"), titleOnly.extras.getString(Notification.EXTRA_TITLE))
        assertTrue("and no text", titleOnly.extras.getCharSequence(Notification.EXTRA_TEXT).isNullOrEmpty())
        assertEquals("received is reported for it", 1, receivedEvents().size)
        context.getSystemService(NotificationManager::class.java).cancelAll()

        deliverData(withoutTitle + ("title" to ""))
        assertEquals("an empty title is a missing title: the body still shows", 1, posted().size)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        receivedEvents()

        deliverData(base - "title" - "body")
        assertEquals("neither title nor body: nothing is posted", 0, posted().size)
        assertEquals("and nothing is reported", 0, receivedEvents().size)
        deliverData(base + ("title" to "") + ("body" to ""))
        assertEquals("two empty strings are neither: silent", 0, posted().size)
    }

    @Test
    fun `PR-5 a legacy push shows the title, body and image of its notification block`() {
        serverAnswers(3)
        val legacy = JSONObject(ContractFixtures.request("fcm_legacy_full")).getJSONObject("message")
        val block = legacy.getJSONObject("notification")
        ImageDownloader.client = clientServing(
            legacy.getJSONObject("android").getJSONObject("notification").getString("image"),
            pngBytes(),
        )

        deliver("fcm_legacy_full")
        assertEquals("the image of the block is downloaded", 1, scheduledWork())
        runScheduledWork()

        val notification = posted().single().notification
        assertEquals(block.getString("title"), notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(block.getString("body"), notification.extras.getString(Notification.EXTRA_TEXT))
        assertEquals("android.app.Notification\$BigPictureStyle", notification.extras.getString(Notification.EXTRA_TEMPLATE))
        assertEquals("received is reported for the legacy push too", 1, receivedEvents().size)
    }

    @Test
    fun `PR-6 a legacy push without image is shown with the text of its block`() {
        serverAnswers(3)
        val block = JSONObject(ContractFixtures.request("fcm_legacy_plain")).getJSONObject("message").getJSONObject("notification")

        deliver("fcm_legacy_plain")

        assertEquals(0, scheduledWork())
        val notification = posted().single().notification
        assertEquals(block.getString("title"), notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(block.getString("body"), notification.extras.getString(Notification.EXTRA_TEXT))
        assertTrue("not a blank notification", notification.extras.getString(Notification.EXTRA_TITLE).orEmpty().isNotEmpty())
    }
}
