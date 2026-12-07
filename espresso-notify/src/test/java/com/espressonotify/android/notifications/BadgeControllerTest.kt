// feature: delivery.badge
package com.espressonotify.android.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.PermissionStatus
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.signedFor
import com.espressonotify.android.transport.Transport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The badge API of the Android SDK (NPA-06, Q2 and Q3 decided 2026-12-02):
 *  - `setBadgeCount` re-posts the SDK's notifications with the number, silently, and never touches the host's own;
 *  - a negative count is ignored;
 *  - `clearBadgeOnOpen` (default on) clears at app foreground and at the open of an SDK notification, and the flag turns it off;
 *  - `clearNotificationsOnOpen` (default off) also removes the SDK's notifications and only those.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BadgeControllerTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val testScope = TestScope(UnconfinedTestDispatcher())

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        EspressoNotify.reset()
        BadgeController.reset()
        ChannelManager.ensure(context)
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        server.shutdown()
    }

    private fun init(clearBadgeOnOpen: Boolean = true, clearNotificationsOnOpen: Boolean = false) {
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_badge_test",
                baseUrl = server.url("/").toString().trimEnd('/'),
                clearBadgeOnOpen = clearBadgeOnOpen,
                clearNotificationsOnOpen = clearNotificationsOnOpen,
            ),
            testScope,
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-badge-test")
    }

    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)

    private fun postSdk(id: Long, badge: String? = null) {
        val data = mutableMapOf("notificationId" to id.toString(), "title" to "T$id", "body" to "B$id")
        if (badge != null) data["badge"] = badge
        NotificationFactory.post(context, data, null)
    }

    /** A notification of the host app: no group of the SDK. */
    private fun postHost(id: Int) {
        val n = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("host").setGroup("host.group").build()
        @Suppress("MissingPermission")
        NotificationManagerCompat.from(context).notify("host", id, n)
    }

    private fun sdkNumbers() =
        manager.activeNotifications.filter { it.notification.group?.startsWith(NotificationFactory.GROUP_KEY) == true }.map { it.notification.number }

    private fun hostNotifications() = manager.activeNotifications.filter { it.tag == "host" }

    @Test
    fun `setBadgeCount re-posts the SDK notifications with the number and leaves the host's alone`() {
        init()
        postSdk(1)
        postSdk(2)
        postHost(900)
        assertTrue(sdkNumbers().all { it == 0 })

        EspressoNotify.setBadgeCount(7)

        val numbers = sdkNumbers()
        assertTrue("two notifications and the summary", numbers.size >= 3)
        assertTrue("every SDK notification carries 7: $numbers", numbers.all { it == 7 })
        assertEquals("the host's notification keeps its number", 0, hostNotifications().single().notification.number)
        val reposted = manager.activeNotifications.first { it.tag == "1" }
        assertTrue("the re-post is silent", reposted.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(7, BadgeController.currentCount())
    }

    @Test
    fun `setBadgeCount overrides the number a push brought and clearBadge sets 0`() {
        init()
        postSdk(1, badge = "3")
        assertEquals(3, manager.activeNotifications.first { it.tag == "1" }.notification.number)

        EspressoNotify.setBadgeCount(9)
        assertEquals(9, manager.activeNotifications.first { it.tag == "1" }.notification.number)

        EspressoNotify.clearBadge()
        assertTrue(sdkNumbers().all { it == 0 })
        assertEquals(0, BadgeController.currentCount())
    }

    @Test
    fun `a negative count is ignored`() {
        init()
        postSdk(1)
        EspressoNotify.setBadgeCount(4)

        EspressoNotify.setBadgeCount(-1)
        EspressoNotify.setBadgeCount(-5)

        assertTrue("numbers unchanged: ${sdkNumbers()}", sdkNumbers().all { it == 4 })
        assertEquals(4, BadgeController.currentCount())
    }

    @Test
    fun `the badge calls are safe before initialize`() {
        EspressoNotify.setBadgeCount(3)
        EspressoNotify.clearBadge()
        EspressoNotify.setBadgeCount(-1)
        assertEquals(0, BadgeController.currentCount())
    }

    @Test
    fun `defaults clear the badge on open and keep the notifications on open`() {
        assertEquals(true, EspressoConfig(projectId = "pk_x").clearBadgeOnOpen)
        assertEquals(false, EspressoConfig(projectId = "pk_x").clearNotificationsOnOpen)
    }

    @Test
    fun `the open of a notification clears the badge by default and keeps the notifications`() =
        testScope.runTest {
            init()
            server.enqueue(MockResponse().setResponseCode(204))
            postSdk(5)
            EspressoNotify.setBadgeCount(6)
            assertTrue(sdkNumbers().all { it == 6 })

            NotificationTapHandler.handle(Intent().apply { putExtra("notificationId", 5L) }.signedFor(context, 5L))

            assertTrue("badge cleared: ${sdkNumbers()}", sdkNumbers().all { it == 0 })
            assertTrue("notifications kept", sdkNumbers().isNotEmpty())
        }

    @Test
    fun `the open keeps the badge with clearBadgeOnOpen off`() =
        testScope.runTest {
            init(clearBadgeOnOpen = false)
            server.enqueue(MockResponse().setResponseCode(204))
            postSdk(5)
            EspressoNotify.setBadgeCount(6)

            NotificationTapHandler.handle(Intent().apply { putExtra("notificationId", 5L) }.signedFor(context, 5L))

            assertTrue("badge kept: ${sdkNumbers()}", sdkNumbers().all { it == 6 })
        }

    @Test
    fun `clearNotificationsOnOpen removes the SDK notifications and never the host's`() =
        testScope.runTest {
            init(clearNotificationsOnOpen = true)
            server.enqueue(MockResponse().setResponseCode(204))
            postSdk(5)
            postSdk(6)
            postHost(901)

            NotificationTapHandler.handle(Intent().apply { putExtra("notificationId", 5L) }.signedFor(context, 5L))

            assertTrue("no SDK notification is left: ${sdkNumbers()}", sdkNumbers().isEmpty())
            assertEquals("the host's stays", 1, hostNotifications().size)
        }

    @Test
    fun `an Intent without the SDK's tag does not clear the badge`() =
        testScope.runTest {
            init()
            postSdk(5)
            EspressoNotify.setBadgeCount(6)

            NotificationTapHandler.handle(Intent().apply { putExtra("notificationId", 5L) })

            assertTrue("badge kept: ${sdkNumbers()}", sdkNumbers().all { it == 6 })
        }

    @Test
    fun `the foreground observer calls onForeground first, even without consent`() =
        testScope.runTest {
            var calls = 0
            val store = SharedPreferencesSecureStore(context)
            val observer = EspressoForegroundObserver(
                permissionStatusProvider = { PermissionStatus.GRANTED },
                store = store,
                recorder = LifecycleRecorder(
                    transport = NoTransport,
                    store = store,
                ),
                isConsentGranted = { false },
                coroutineScope = this,
                onForeground = { calls++ },
            )
            observer.onStart()
            assertEquals(1, calls)
        }

    @Test
    fun `app foreground clears the badge through the config`() {
        init()
        postSdk(5)
        EspressoNotify.setBadgeCount(8)

        BadgeController.onOpen(context)

        assertTrue(sdkNumbers().all { it == 0 })
    }
}

/** A transport the foreground test never reaches: without consent the observer sends nothing. */
private object NoTransport : Transport {
    override suspend fun post(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int = throw UnsupportedOperationException()
    override suspend fun put(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int = throw UnsupportedOperationException()
    override suspend fun get(path: String, op: String): Pair<Int, String?> = throw UnsupportedOperationException()
    override suspend fun delete(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int = throw UnsupportedOperationException()
    override suspend fun postForBody(path: String, bodyJson: String, op: String, throwOnError: Boolean): Pair<Int, String?> = throw UnsupportedOperationException()
}
