package com.espressonotify.android.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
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
 * Unit tests for [ChannelManager] (AND-11 / #825 — D14).
 *
 * Acceptance criteria:
 *  TC-CM-1  ensure() on API 26+ creates channel with id "espresso_default_v1" (D14 stable id).
 *  TC-CM-2  ensure() on API 26+ creates no ChannelGroup: no word of the SDK shows in the settings of the app (T47, I18N-51).
 *  TC-CM-3  ensure() is idempotent — calling 2x does not create duplicates.
 *  TC-CM-4  Channel importance is IMPORTANCE_HIGH.
 *  TC-CM-5  Channel is in no group.
 *  TC-CM-6  DEFAULT_CHANNEL_ID constant is "espresso_default_v1".
 *  TC-CM-7  ensure() on API < 26 (O) is a no-op — no channel created.
 *  TC-CM-8  Name and description of the channel are the string resources `espresso_default_channel_name` and `_description`.
 *  TC-CM-9  The resources have a Portuguese and a Spanish version, and none of the three says "Espresso".
 */
@RunWith(RobolectricTestRunner::class)
class ChannelManagerTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun getNotificationManager(): NotificationManager =
        context.getSystemService(NotificationManager::class.java)

    // =========================================================================
    // TC-CM-1 — ensure() creates channel with stable versioned id "espresso_default_v1"
    // =========================================================================

    @Config(sdk = [26])
    @Test
    fun `TC-CM-1 ensure creates channel with stable id espresso_default_v1`() {
        ChannelManager.ensure(context)

        val nm = getNotificationManager()
        val channel: NotificationChannel? = nm.getNotificationChannel(ChannelManager.DEFAULT_CHANNEL_ID)
        assertNotNull("Channel espresso_default_v1 must be created", channel)
        assertEquals("Channel id must be espresso_default_v1", ChannelManager.DEFAULT_CHANNEL_ID, channel!!.id)
    }

    // =========================================================================
    // TC-CM-2 — ensure() creates no ChannelGroup
    // =========================================================================

    @Config(sdk = [28])
    @Test
    fun `TC-CM-2 ensure creates no ChannelGroup`() {
        ChannelManager.ensure(context)

        val nm = getNotificationManager()
        assertEquals("The SDK adds no group to the settings of the app", 0, nm.notificationChannelGroups.size)
    }

    // =========================================================================
    // TC-CM-3 — ensure() is idempotent (calling 2x does not throw or duplicate)
    // =========================================================================

    @Config(sdk = [26])
    @Test
    fun `TC-CM-3 ensure is idempotent calling twice does not throw or duplicate`() {
        ChannelManager.ensure(context)
        ChannelManager.ensure(context) // second call — must not throw

        // Only one channel with this ID should exist
        val nm = getNotificationManager()
        val channels = nm.notificationChannels.filter { it.id == ChannelManager.DEFAULT_CHANNEL_ID }
        assertEquals("Only 1 channel with default id after 2x ensure()", 1, channels.size)
    }

    // =========================================================================
    // TC-CM-4 — Channel importance is IMPORTANCE_HIGH
    // =========================================================================

    @Config(sdk = [26])
    @Test
    fun `TC-CM-4 channel importance is IMPORTANCE_HIGH`() {
        ChannelManager.ensure(context)

        val nm = getNotificationManager()
        val channel = nm.getNotificationChannel(ChannelManager.DEFAULT_CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(
            "Channel importance must be IMPORTANCE_HIGH",
            NotificationManager.IMPORTANCE_HIGH,
            channel!!.importance,
        )
    }

    // =========================================================================
    // TC-CM-5 — Channel is in no group
    // =========================================================================

    @Config(sdk = [26])
    @Test
    fun `TC-CM-5 channel is in no group`() {
        ChannelManager.ensure(context)

        val nm = getNotificationManager()
        val channel = nm.getNotificationChannel(ChannelManager.DEFAULT_CHANNEL_ID)
        assertNotNull(channel)
        assertNull("Channel group must be none", channel!!.group)
    }

    // =========================================================================
    // TC-CM-6 — DEFAULT_CHANNEL_ID constant is "espresso_default_v1"
    // =========================================================================

    @Test
    fun `TC-CM-6 DEFAULT_CHANNEL_ID constant is espresso_default_v1`() {
        assertEquals("DEFAULT_CHANNEL_ID must be espresso_default_v1", "espresso_default_v1", ChannelManager.DEFAULT_CHANNEL_ID)
    }

    // =========================================================================
    // TC-CM-7 — ensure() on API < 26 is a no-op
    // =========================================================================

    @Config(sdk = [24])
    @Test
    fun `TC-CM-7 ensure is no-op on API below 26`() {
        // On API 24, Build.VERSION.SDK_INT < Build.VERSION_CODES.O — should return immediately
        // and not crash. NotificationChannels do not exist on API < 26.
        ChannelManager.ensure(context) // must not throw
        // No assertion needed beyond "did not throw"; notificationChannels list doesn't exist pre-26
    }

    // =========================================================================
    // TC-CM-8 — name and description come from the string resources the app can override
    // =========================================================================

    @Config(sdk = [26])
    @Test
    fun `TC-CM-8 name and description are the string resources of the SDK`() {
        ChannelManager.ensure(context)

        val channel = getNotificationManager().getNotificationChannel(ChannelManager.DEFAULT_CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(context.getString(com.espressonotify.android.R.string.espresso_default_channel_name), channel!!.name.toString())
        assertEquals(context.getString(com.espressonotify.android.R.string.espresso_default_channel_description), channel.description)
        assertEquals("Notifications", channel.name.toString())
    }

    @Config(sdk = [26], qualifiers = "pt-rBR")
    @Test
    fun `TC-CM-8 the channel is named in Portuguese on a Portuguese device`() {
        ChannelManager.ensure(context)

        val channel = getNotificationManager().getNotificationChannel(ChannelManager.DEFAULT_CHANNEL_ID)
        assertEquals("Notificações", channel!!.name.toString())
        assertEquals("Mensagens e novidades deste app", channel.description)
    }

    @Config(sdk = [26], qualifiers = "es-rES")
    @Test
    fun `TC-CM-8 the channel is named in Spanish on a Spanish device`() {
        ChannelManager.ensure(context)

        val channel = getNotificationManager().getNotificationChannel(ChannelManager.DEFAULT_CHANNEL_ID)
        assertEquals("Notificaciones", channel!!.name.toString())
        assertEquals("Mensajes y novedades de esta app", channel.description)
    }

    // =========================================================================
    // TC-CM-9 — the resource files: three languages, no word of the SDK
    // =========================================================================

    @Test
    fun `TC-CM-9 the three resource files hold both names and none says Espresso`() {
        val res = listOf("src/main/res", "espresso-notify/src/main/res").map { java.io.File(it) }.first { it.isDirectory }
        for (folder in listOf("values", "values-pt-rBR", "values-es-rES")) {
            val text = java.io.File(res, "$folder/strings.xml").readText()
            assertTrue("$folder has the name", text.contains("name=\"espresso_default_channel_name\""))
            assertTrue("$folder has the description", text.contains("name=\"espresso_default_channel_description\""))
            assertFalse("$folder never shows the word Espresso to the person", Regex(">[^<]*Espresso[^<]*<").containsMatchIn(text))
        }
    }
}

// feature: delivery.channels
