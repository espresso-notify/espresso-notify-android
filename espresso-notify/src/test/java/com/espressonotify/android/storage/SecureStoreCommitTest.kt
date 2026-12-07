package com.espressonotify.android.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Tests for [SharedPreferencesSecureStore.putCommit] (AND-21 / AND-20 spec §2).
 *
 * Acceptance criteria:
 *  SC-1  putCommit stores a value that can be read back via get().
 *  SC-2  putCommit returns true on success.
 *  SC-3  put() (async) stores a value readable via get().
 *  SC-4  putCommit overwrites a value written by put().
 *  SC-5  put() overwrites a value written by putCommit().
 *  SC-6  remove() removes values written by putCommit().
 *  SC-7  contains() returns true after putCommit().
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SecureStoreCommitTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private fun store(): SharedPreferencesSecureStore = SharedPreferencesSecureStore(context)

    // SC-1: putCommit stores a readable value
    @Test
    fun `SC-1 putCommit stores value readable by get`() {
        val s = store()
        s.putCommit("signing_secret", "hex_secret_value_abc123")
        assertEquals(
            "putCommit value must be readable via get()",
            "hex_secret_value_abc123",
            s.get("signing_secret"),
        )
    }

    // SC-2: putCommit returns true on success
    @Test
    fun `SC-2 putCommit returns true`() {
        val s = store()
        val result = s.putCommit("push_token", "fcm-token-abc")
        assertTrue("putCommit must return true on success", result)
    }

    // SC-3: async put() stores a readable value
    @Test
    fun `SC-3 async put stores value readable by get`() {
        val s = store()
        s.put("device_id", "uuid-1234")
        assertEquals("async put value must be readable via get()", "uuid-1234", s.get("device_id"))
    }

    // SC-4: putCommit overwrites value written by put()
    @Test
    fun `SC-4 putCommit overwrites value written by async put`() {
        val s = store()
        s.put("push_token", "old-token")
        s.putCommit("push_token", "new-token")
        assertEquals(
            "putCommit must overwrite the value written by async put()",
            "new-token",
            s.get("push_token"),
        )
    }

    // SC-5: async put() overwrites value written by putCommit()
    @Test
    fun `SC-5 async put overwrites value written by putCommit`() {
        val s = store()
        s.putCommit("push_token", "committed-token")
        s.put("push_token", "async-token")
        assertEquals(
            "async put() must overwrite the value written by putCommit()",
            "async-token",
            s.get("push_token"),
        )
    }

    // SC-6: remove() removes values written by putCommit()
    @Test
    fun `SC-6 remove removes value written by putCommit`() {
        val s = store()
        s.putCommit("signing_secret", "some-secret")
        s.remove("signing_secret")
        assertNull(
            "remove() must clear value written by putCommit()",
            s.get("signing_secret"),
        )
    }

    // SC-7: contains() returns true after putCommit()
    @Test
    fun `SC-7 contains returns true after putCommit`() {
        val s = store()
        s.putCommit("signing_secret", "secret-val")
        assertTrue(
            "contains() must be true after putCommit()",
            s.contains("signing_secret"),
        )
    }
}
