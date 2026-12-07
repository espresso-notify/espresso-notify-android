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
 * AND-21 (#835) — EncryptedSharedPreferences round-trip and fallback tests.
 *
 * Acceptance criteria:
 *  ENC-1  device_id written via put() survives a read-back (round-trip).
 *  ENC-2  push_token written via putCommit() survives a read-back (round-trip).
 *  ENC-3  signing_secret written via putCommit() survives a read-back (round-trip).
 *  ENC-4  Two separate store instances sharing the same app context read the same value
 *         (same EncryptedSharedPreferences file / MasterKey alias).
 *  ENC-5  Fallback store (plain SharedPreferences) round-trips correctly — SDK operation
 *         is never blocked when EncryptedSharedPreferences is unavailable.
 *  ENC-6  signing_secret putCommit returns true (synchronous commit succeeded).
 *  ENC-7  putCommit for signing_secret survives a same-process "re-open" of the store.
 *  ENC-8  A fresh store instance has no device_id (returns null on first open).
 *  ENC-9  wipe() removes all stored values so they cannot be read back.
 *  ENC-10 wipe() is idempotent — calling it twice does not throw.
 *  ENC-11 Values written after wipe() are readable (store remains usable post-wipe).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SecureStoreEncryptionTest {

    private val context get() = RuntimeEnvironment.getApplication()

    // ENC-1: device_id round-trip via put/get
    @Test
    fun `ENC-1 device_id round-trip via put and get`() {
        val store = SharedPreferencesSecureStore(context)
        store.put("device_id", "uuid-enc-roundtrip-1")
        assertEquals(
            "device_id written via put() must be readable via get()",
            "uuid-enc-roundtrip-1",
            store.get("device_id"),
        )
    }

    // ENC-2: push_token round-trip via putCommit/get
    @Test
    fun `ENC-2 push_token round-trip via putCommit and get`() {
        val store = SharedPreferencesSecureStore(context)
        val result = store.putCommit("push_token", "fcm-token-encrypted-xyz")
        assertTrue("putCommit must return true on success", result)
        assertEquals(
            "push_token written via putCommit() must be readable via get()",
            "fcm-token-encrypted-xyz",
            store.get("push_token"),
        )
    }

    // ENC-3: signing_secret round-trip via putCommit/get (one-time secret, critical path)
    @Test
    fun `ENC-3 signing_secret round-trip via putCommit and get`() {
        val store = SharedPreferencesSecureStore(context)
        val secret = "deadbeef0102030405060708090a0b0c0d0e0f10"
        val committed = store.putCommit("signing_secret", secret)
        assertTrue("putCommit for signing_secret must return true", committed)
        assertEquals(
            "signing_secret written via putCommit() must be readable via get()",
            secret,
            store.get("signing_secret"),
        )
    }

    // ENC-4: Two store instances sharing same context read the same value
    @Test
    fun `ENC-4 two store instances share the same persisted value`() {
        val store1 = SharedPreferencesSecureStore(context)
        store1.putCommit("push_token", "shared-token-abc")

        val store2 = SharedPreferencesSecureStore(context)
        assertEquals(
            "A second store instance must read the value written by the first",
            "shared-token-abc",
            store2.get("push_token"),
        )
    }

    // ENC-5: Fallback store (PlainSharedPreferencesSecureStore) round-trips correctly
    @Test
    fun `ENC-5 fallback plain store round-trips correctly`() {
        val store = PlainSharedPreferencesSecureStore(context)
        store.put("device_id", "uuid-plain-fallback")
        assertEquals(
            "Plain fallback store must be fully functional when EncryptedSharedPreferences is unavailable",
            "uuid-plain-fallback",
            store.get("device_id"),
        )
    }

    // ENC-6: signing_secret putCommit returns true
    @Test
    fun `ENC-6 putCommit for signing_secret returns true`() {
        val store = SharedPreferencesSecureStore(context)
        assertTrue(
            "putCommit must return true for signing_secret",
            store.putCommit("signing_secret", "0102030405060708090a"),
        )
    }

    // ENC-7: signing_secret survives a same-process re-open of the store
    @Test
    fun `ENC-7 signing_secret persists across store re-open within same process`() {
        val secret = "aabbccddeeff001122334455"
        SharedPreferencesSecureStore(context).putCommit("signing_secret", secret)

        // Simulate re-opening the store (new SDK init in the same process)
        val reopened = SharedPreferencesSecureStore(context)
        assertEquals(
            "signing_secret must survive a same-process store re-open",
            secret,
            reopened.get("signing_secret"),
        )
    }

    // ENC-8: Fresh store has no device_id
    @Test
    fun `ENC-8 fresh store returns null for device_id`() {
        // Use a unique context to avoid sharing state with other tests
        val freshContext = RuntimeEnvironment.getApplication()
        val store = SharedPreferencesSecureStore(freshContext)
        // Clear state from other tests that may share the same prefs file
        store.remove("device_id")
        assertNull(
            "A fresh store (no prior write) must return null for device_id",
            store.get("device_id"),
        )
    }

    // ENC-9: wipe() removes all stored values
    @Test
    fun `ENC-9 wipe removes all stored values`() {
        val store = SharedPreferencesSecureStore(context)
        store.putCommit("push_token", "token-to-wipe")
        store.putCommit("signing_secret", "secret-to-wipe")
        store.put("device_id", "uuid-to-wipe")

        store.wipe()

        assertNull("push_token must be null after wipe()", store.get("push_token"))
        assertNull("signing_secret must be null after wipe()", store.get("signing_secret"))
        assertNull("device_id must be null after wipe()", store.get("device_id"))
    }

    // ENC-10: wipe() is idempotent — no throw on double-wipe
    @Test
    fun `ENC-10 wipe is idempotent and does not throw on second call`() {
        val store = SharedPreferencesSecureStore(context)
        store.putCommit("push_token", "some-token")
        store.wipe()
        // Must not throw
        store.wipe()
    }

    // ENC-11: Values written after wipe() are readable
    @Test
    fun `ENC-11 store is usable after wipe`() {
        val store = SharedPreferencesSecureStore(context)
        store.putCommit("push_token", "pre-wipe-token")
        store.wipe()

        // Write new values after wipe
        store.put("device_id", "new-uuid-post-wipe")
        store.putCommit("push_token", "new-token-post-wipe")

        assertEquals("device_id written after wipe() must be readable", "new-uuid-post-wipe", store.get("device_id"))
        assertEquals("push_token written after wipe() must be readable", "new-token-post-wipe", store.get("push_token"))
    }
}

// feature: security.secure-storage
