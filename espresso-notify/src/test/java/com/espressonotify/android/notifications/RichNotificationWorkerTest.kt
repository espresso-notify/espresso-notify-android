package com.espressonotify.android.notifications

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Unit tests for [RichNotificationWorker] (AND-11 / #825 — D9 expedited worker).
 *
 * Acceptance criteria:
 *  TC-RNW-1  enqueue() does not throw (WorkManager wired correctly).
 *  TC-RNW-2  enqueue() with bad image URL does not throw (graceful — image fetch is best-effort).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class RichNotificationWorkerTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    // =========================================================================
    // TC-RNW-1 — enqueue() does not throw
    // =========================================================================

    @Test
    fun `TC-RNW-1 enqueue does not throw`() {
        // Initialize WorkManager for Robolectric
        val config = androidx.work.Configuration.Builder()
            .setMinimumLoggingLevel(android.util.Log.DEBUG)
            .build()
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context, config)

        val data = mapOf("notificationId" to "100", "title" to "Rich", "body" to "Body")
        val result = runCatching {
            RichNotificationWorker.enqueue(context, data, "https://example.com/img.jpg")
        }
        assertEquals("enqueue() must not throw", true, result.isSuccess)
    }

    // =========================================================================
    // TC-RNW-2 — enqueue() with bad image URL does not throw
    // =========================================================================

    @Test
    fun `TC-RNW-2 enqueue with unreachable image URL does not throw`() {
        val config = androidx.work.Configuration.Builder()
            .setMinimumLoggingLevel(android.util.Log.DEBUG)
            .build()
        try {
            androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        } catch (_: Exception) {
            // Already initialized in TC-RNW-1
        }

        val data = mapOf("notificationId" to "101", "title" to "Rich", "body" to "Body")
        val result = runCatching {
            RichNotificationWorker.enqueue(context, data, "https://not-a-real-host-xyz.invalid/img.jpg")
        }
        assertEquals("enqueue() with bad URL must not throw", true, result.isSuccess)
    }
}
