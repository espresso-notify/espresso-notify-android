package com.espressonotify.android.notifications

import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Unit tests for channel versioning additions (AND-31 / #891 — D14 reforça AND-11).
 *
 * Acceptance criteria:
 *  CV-1  getVersionedChannelId("espresso_default", "v1") returns "espresso_default_v1"
 *  CV-2  CHANNEL_VERSION constant is non-empty
 *  CV-3  ensure(context) creates a channel whose id contains the current CHANNEL_VERSION
 */
@RunWith(RobolectricTestRunner::class)
class ChannelVersioningTest {

    private val context get() = RuntimeEnvironment.getApplication()

    // =========================================================================
    // CV-1 — getVersionedChannelId produces "<baseName>_<version>"
    // =========================================================================

    @Test
    fun `CV-1 getVersionedChannelId returns baseName underscore version`() {
        val result = ChannelManager.getVersionedChannelId("espresso_default", "v1")
        assertEquals("espresso_default_v1", result)
    }

    // =========================================================================
    // CV-2 — CHANNEL_VERSION constant is non-empty
    // =========================================================================

    @Test
    fun `CV-2 CHANNEL_VERSION is non-empty`() {
        assertFalse("CHANNEL_VERSION must not be blank", ChannelManager.CHANNEL_VERSION.isBlank())
    }

    // =========================================================================
    // CV-3 — ensure() creates versioned channel (id contains CHANNEL_VERSION)
    // =========================================================================

    @Config(sdk = [26])
    @Test
    fun `CV-3 ensure creates channel whose id contains CHANNEL_VERSION`() {
        ChannelManager.ensure(context)

        val nm = context.getSystemService(NotificationManager::class.java)
        assertNotNull("NotificationManager must not be null", nm)

        val channel = nm!!.getNotificationChannel(ChannelManager.DEFAULT_CHANNEL_ID)
        assertNotNull("Default channel must exist after ensure()", channel)
        assert(channel!!.id.contains(ChannelManager.CHANNEL_VERSION)) {
            "Channel id '${channel.id}' must contain CHANNEL_VERSION '${ChannelManager.CHANNEL_VERSION}'"
        }
    }
}
