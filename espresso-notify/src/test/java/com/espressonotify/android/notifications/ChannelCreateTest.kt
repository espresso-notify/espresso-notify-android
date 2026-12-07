package com.espressonotify.android.notifications

import android.app.NotificationManager
import android.content.Context
import com.espressonotify.android.core.EspressoNotify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * `EspressoNotify.createChannel` (NPA-03, D14): the app creates its own channels and the SDK never mutates one that exists.
 *
 * feature: delivery.channels
 *
 *  CC-1  The first call creates the channel with the id, name, importance and description given.
 *  CC-2  A second call with the same id and other settings changes nothing and returns false.
 *  CC-3  A new id (the versioned one) creates a second channel and leaves the first.
 *  CC-4  A blank id or name creates nothing; a null description leaves the description empty.
 *  CC-5  Below API 26 the call creates nothing and does not throw.
 *  CC-6  The call works before `initialize`, through the public entry point.
 */
@RunWith(RobolectricTestRunner::class)
class ChannelCreateTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)

    @Config(sdk = [26])
    @Test
    fun `CC-1 the first call creates the channel with the settings given`() {
        assertTrue(EspressoNotify.createChannel(context, "alerts", "Alerts", NotificationManager.IMPORTANCE_HIGH, "Order alerts"))

        val channel = manager.getNotificationChannel("alerts")
        assertNotNull(channel)
        assertEquals("Alerts", channel.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals("Order alerts", channel.description)
    }

    @Config(sdk = [28])
    @Test
    fun `CC-2 a second call with other settings leaves the first channel unchanged`() {
        assertTrue(EspressoNotify.createChannel(context, "alerts", "Alerts", NotificationManager.IMPORTANCE_HIGH, "Order alerts"))
        assertFalse(EspressoNotify.createChannel(context, "alerts", "Renamed", NotificationManager.IMPORTANCE_LOW, "Other text"))

        val channel = manager.getNotificationChannel("alerts")
        assertEquals("Alerts", channel.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals("Order alerts", channel.description)
        assertEquals(1, manager.notificationChannels.count { it.id == "alerts" })
    }

    @Config(sdk = [28])
    @Test
    fun `CC-3 a versioned id creates a second channel and leaves the first`() {
        assertTrue(ChannelManager.createChannel(context, "alerts_v1", "Alerts", NotificationManager.IMPORTANCE_LOW))
        val next = ChannelManager.getVersionedChannelId("alerts", "v2")
        assertTrue(ChannelManager.createChannel(context, next, "Alerts", NotificationManager.IMPORTANCE_HIGH))

        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel("alerts_v1").importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel("alerts_v2").importance)
    }

    @Config(sdk = [28])
    @Test
    fun `CC-4 a blank id or name creates nothing and a null description stays empty`() {
        assertFalse(EspressoNotify.createChannel(context, " ", "Name", NotificationManager.IMPORTANCE_DEFAULT))
        assertFalse(EspressoNotify.createChannel(context, "x", "", NotificationManager.IMPORTANCE_DEFAULT))
        assertNull(manager.getNotificationChannel("x"))

        assertTrue(EspressoNotify.createChannel(context, "plain", "Plain", NotificationManager.IMPORTANCE_DEFAULT))
        assertTrue(manager.getNotificationChannel("plain").description.isNullOrEmpty())
    }

    @Config(sdk = [24])
    @Test
    fun `CC-5 below API 26 the call creates nothing and does not throw`() {
        assertFalse(EspressoNotify.createChannel(context, "alerts", "Alerts", NotificationManager.IMPORTANCE_HIGH))
    }

    @Config(sdk = [28])
    @Test
    fun `CC-6 the public entry point works before initialize`() {
        EspressoNotify.reset()
        assertTrue(EspressoNotify.createChannel(context, "early", "Early", NotificationManager.IMPORTANCE_DEFAULT))
        assertNotNull(manager.getNotificationChannel("early"))
    }
}
