package com.espressonotify.android.messaging

import android.app.Notification
import android.app.NotificationManager
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.notifications.ChannelManager
import com.espressonotify.android.notifications.EspressoForegroundPresentation
import com.espressonotify.android.notifications.ForegroundState
import com.espressonotify.android.notifications.ImageDownloader
import com.espressonotify.android.notifications.NotificationFactory
import com.espressonotify.android.notifications.RichNotificationWorker
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * NPA-02: the foreground presentation applies to every visible push, on the inline path and on the worker path.
 *
 * feature: delivery.foreground-presentation
 *
 *  FD-1  `list=false` in the foreground posts nothing and reports `received` once.
 *  FD-2  `banner=false` in the foreground posts one quiet low-priority notification.
 *  FD-3  `sound=false` posts quiet; `badge=false` leaves the count out; the defaults keep both.
 *  FD-4  In the background the options do not apply: the push shows in full.
 *  FD-5  The worker honors the decision taken on receipt after the app left the foreground.
 *  FD-6  `list=false` with an image enqueues no work and still reports `received` once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ForegroundDeliveryTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var server: MockWebServer
    private lateinit var originalClient: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer().also {
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path == "/v1/devices/register") ContractFixtures.response("register_response").toMockResponse()
                    else MockResponse().setResponseCode(204)
            }
            it.start()
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build(),
        )
        originalClient = ImageDownloader.client
        ImageDownloader.client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                .body(ByteArray(0).toResponseBody()).build()
        }.build()
        ChannelManager.ensure(context)
        manager.cancelAll()
        EspressoNotify.reset()
    }

    @After
    fun tearDown() {
        ForegroundState.override = null
        ImageDownloader.client = originalClient
        EspressoNotify.reset()
        server.shutdown()
    }

    private fun initialize(options: EspressoForegroundPresentation) {
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_foreground",
                baseUrl = server.url("/").toString().trimEnd('/'),
                foregroundPresentation = options,
            ),
            TestScope(UnconfinedTestDispatcher()),
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-foreground")
    }

    private fun deliver(fixture: String) {
        EspressoMessagingDelegate.onMessageReceived(context, ContractFixtures.remoteMessage(fixture))
    }

    private fun receivedCount(): Int {
        var n = 0
        while (true) {
            val request = server.takeRequest(200, TimeUnit.MILLISECONDS) ?: break
            val body = JSONObject(request.body.readUtf8().ifEmpty { "{}" })
            if (request.path == "/v1/notifications/track" && body.optString("event") == "received") n++
        }
        return n
    }

    private fun posted(): List<StatusBarNotification> = manager.activeNotifications.filter { it.tag != NotificationFactory.SUMMARY_TAG }

    private fun assertQuiet(n: Notification) {
        assertEquals(NotificationCompat.PRIORITY_LOW, n.priority)
        assertEquals(Notification.GROUP_ALERT_SUMMARY, n.groupAlertBehavior)
        assertNull(n.sound)
    }

    @Test
    fun `FD-1 list false in the foreground posts nothing and reports received once`() {
        initialize(EspressoForegroundPresentation(list = false))
        ForegroundState.override = { true }

        deliver("fcm_android_native_no_image")

        assertEquals(0, manager.activeNotifications.size)
        assertEquals(1, receivedCount())
    }

    @Test
    fun `FD-2 banner false in the foreground posts one quiet low priority notification`() {
        initialize(EspressoForegroundPresentation(banner = false))
        ForegroundState.override = { true }

        deliver("fcm_android_native_no_image")

        assertQuiet(posted().single().notification)
        assertEquals(1, receivedCount())
    }

    @Test
    fun `FD-3 sound false posts quiet and badge false leaves the count out`() {
        initialize(EspressoForegroundPresentation(sound = false, badge = false))
        ForegroundState.override = { true }

        deliver("fcm_android_native_no_image")

        val n = posted().single().notification
        assertEquals(Notification.GROUP_ALERT_SUMMARY, n.groupAlertBehavior)
        assertEquals(0, n.number)
    }

    @Test
    fun `FD-4 in the background the options do not apply`() {
        initialize(EspressoForegroundPresentation(banner = false, list = false, sound = false, badge = false))
        ForegroundState.override = { false }

        deliver("fcm_android_native_no_image")

        val n = posted().single().notification
        assertNotEquals(NotificationCompat.PRIORITY_LOW, n.priority) // the fixture asks for high priority and keeps it
        assertNotEquals(Notification.GROUP_ALERT_SUMMARY, n.groupAlertBehavior)
        assertEquals(1, receivedCount())
    }

    @Test
    fun `FD-5 the worker honors the decision taken on receipt after the app left the foreground`() {
        initialize(EspressoForegroundPresentation(banner = false))
        ForegroundState.override = { true }

        deliver("fcm_android_native_full")
        ForegroundState.override = { false } // the state changes before the worker runs
        val info = WorkManager.getInstance(context).getWorkInfosByTag(RichNotificationWorker.TAG).get().single()
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(info.id)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!WorkManager.getInstance(context).getWorkInfoById(info.id).get()!!.state.isFinished && System.nanoTime() < deadline) {
            Thread.sleep(25)
        }

        assertEquals(WorkInfo.State.SUCCEEDED, WorkManager.getInstance(context).getWorkInfoById(info.id).get()!!.state)
        assertQuiet(posted().single().notification)
    }

    @Test
    fun `FD-6 list false with an image enqueues no work and reports received once`() {
        initialize(EspressoForegroundPresentation(list = false))
        ForegroundState.override = { true }

        deliver("fcm_android_native_full")

        assertEquals(0, WorkManager.getInstance(context).getWorkInfosByTag(RichNotificationWorker.TAG).get().size)
        assertEquals(1, receivedCount())
    }
}
