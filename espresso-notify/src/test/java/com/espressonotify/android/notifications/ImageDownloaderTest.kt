package com.espressonotify.android.notifications

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for [ImageDownloader] (AND-11 / #825).
 *
 * Acceptance criteria:
 *  TC-ID-1  fetch() returns null for null URL.
 *  TC-ID-2  fetch() returns null for blank URL.
 *  TC-ID-3  fetch() returns null for http:// URL (cleartext blocked — consistent across API levels).
 *  TC-ID-4  fetch() does not throw for https:// URL that is unreachable (returns null gracefully).
 *  TC-ID-5  fetch() does not throw on any input (crash-safe).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class ImageDownloaderTest {

    // =========================================================================
    // TC-ID-1 — fetch() returns null for null URL
    // =========================================================================

    @Test
    fun `TC-ID-1 fetch returns null for null URL`() {
        val result = ImageDownloader.fetch(null)
        assertNull("fetch(null) must return null", result)
    }

    // =========================================================================
    // TC-ID-2 — fetch() returns null for blank URL
    // =========================================================================

    @Test
    fun `TC-ID-2 fetch returns null for blank URL`() {
        val result = ImageDownloader.fetch("   ")
        assertNull("fetch(blank) must return null", result)
    }

    // =========================================================================
    // TC-ID-3 — fetch() returns null for http:// URL (cleartext guard)
    // Spec: startsWith("https://") guard must be added so http:// is rejected before
    // any network call, making behavior consistent across API 27- and API 28+.
    // =========================================================================

    @Test
    fun `TC-ID-3 fetch returns null for http URL (cleartext not allowed)`() {
        val result = ImageDownloader.fetch("http://example.com/image.jpg")
        assertNull("fetch(http://) must return null — cleartext URLs rejected", result)
    }

    // =========================================================================
    // TC-ID-4 — fetch() returns null for unreachable https:// URL (graceful)
    // =========================================================================

    @Test
    fun `TC-ID-4 fetch returns null for unreachable https URL without throwing`() {
        val result = runCatching {
            ImageDownloader.fetch("https://not-a-real-host-xyz-espresso.invalid/img.jpg")
        }
        assertTrue("fetch() with unreachable URL must not throw", result.isSuccess)
        assertNull("fetch() with unreachable URL must return null", result.getOrNull())
    }

    // =========================================================================
    // TC-ID-5 — fetch() is crash-safe for any input
    // =========================================================================

    @Test
    fun `TC-ID-5 fetch does not throw for malformed URL`() {
        val result = runCatching { ImageDownloader.fetch("not_a_url_at_all:::///") }
        assertTrue("fetch() with malformed URL must not throw", result.isSuccess)
    }
}
