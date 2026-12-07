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
import org.junit.Assert.assertTrue
import org.robolectric.shadows.ShadowLog
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.notifications.EspressoForegroundNotification
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * NPA-44: the per-message foreground hook (`EspressoNotify.onForegroundNotification`).
 *
 * feature: delivery.foreground-presentation
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ForegroundHookTest {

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
        hooks.forEach { it.close() }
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
                logLevel = LogLevel.WARN,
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

    private val hooks = mutableListOf<AutoCloseable>()

    private fun hook(h: (EspressoForegroundNotification) -> EspressoForegroundPresentation?): AutoCloseable =
        EspressoNotify.onForegroundNotification(h).also { hooks += it }

    @Test
    fun `FH-1 the hook output wins over the default`() {
        initialize(EspressoForegroundPresentation())
        ForegroundState.override = { true }
        var seen: EspressoForegroundNotification? = null
        hook { seen = it; EspressoForegroundPresentation(banner = false) }

        deliver("fcm_android_native_no_image")

        assertQuiet(posted().single().notification)
        assertEquals(1, receivedCount())
        assertTrue(seen!!.notificationId != null)
        assertTrue(seen!!.data.keys.none { it.startsWith("google.") || it.startsWith("espresso_") })
    }

    @Test
    fun `FH-2 null posts nothing and reports received once`() {
        initialize(EspressoForegroundPresentation())
        ForegroundState.override = { true }
        hook { null }

        deliver("fcm_android_native_no_image")
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(1, receivedCount())

        deliver("fcm_android_native_full")
        assertEquals(0, WorkManager.getInstance(context).getWorkInfosByTag(RichNotificationWorker.TAG).get().size)
    }

    @Test
    fun `FH-3 a throwing hook uses the default and logs one warning`() {
        initialize(EspressoForegroundPresentation(sound = false))
        ForegroundState.override = { true }
        hook { throw IllegalStateException("boom") }
        ShadowLog.clear()

        deliver("fcm_android_native_no_image")

        val n = posted().single().notification
        assertEquals(Notification.GROUP_ALERT_SUMMARY, n.groupAlertBehavior) // the default (sound off) applied
        assertEquals(1, ShadowLog.getLogs().count { it.msg.contains("foreground_hook_error") })
    }

    @Test
    fun `FH-4 a closed handle restores the default and a new hook replaces the old`() {
        initialize(EspressoForegroundPresentation())
        ForegroundState.override = { true }
        val first = hook { null }
        hook { EspressoForegroundPresentation(banner = false) }
        first.close() // the first was already replaced: closing it does not remove the second
        deliver("fcm_android_native_no_image")
        assertQuiet(posted().single().notification)

        hooks.forEach { it.close() }
        manager.cancelAll()
        deliver("fcm_android_native_no_image")
        assertNotEquals(NotificationCompat.PRIORITY_LOW, posted().single().notification.priority)
    }

    @Test
    fun `FH-5 the worker receives the hook decision taken at receive time`() {
        initialize(EspressoForegroundPresentation())
        ForegroundState.override = { true }
        val h = hook { EspressoForegroundPresentation(banner = false) }

        deliver("fcm_android_native_full")
        h.close() // the hook is gone and the app left the foreground before the worker runs
        ForegroundState.override = { false }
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
    fun `FH-6 in the background the hook is not called`() {
        initialize(EspressoForegroundPresentation())
        ForegroundState.override = { false }
        var called = false
        hook { called = true; null }

        deliver("fcm_android_native_no_image")

        assertEquals(false, called)
        assertEquals(1, posted().size)
    }
}
