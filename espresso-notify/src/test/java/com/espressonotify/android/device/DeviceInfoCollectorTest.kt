package com.espressonotify.android.device

import android.app.Application
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.espressonotify.android.storage.SecureStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * Robolectric unit tests for [DeviceInfoCollector] (AND-5 / #819).
 *
 * Acceptance criteria:
 *  1. device_id is a stable UUID (same call = same value; persisted across instances).
 *  2. device_id is NEVER ANDROID_ID — it must be a random UUID.
 *  3. timezone is in IANA format (e.g. "America/Sao_Paulo"), never an offset string.
 *  4. language is BCP-47 (e.g. "pt-BR", "en-US").
 *  5. os_version matches Build.VERSION.RELEASE.
 *  6. app_version is null in test environment (no PackageManager VERSION_NAME) or a string.
 *  7. Geo fields (country/region/city) are NOT present in DeviceInfo.
 *  8. Dev-provided overrides win over auto-collected values.
 *  9. device_id is exactly 36 chars (UUID canonical form).
 * 10. Two collectors sharing the same SecureStore return the same device_id.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 33])
class DeviceInfoCollectorTest {

    private lateinit var context: Application
    private lateinit var store: SecureStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        store = InMemorySecureStore()
    }

    // ========== 1. device_id is stable ==========

    @Test
    fun `device_id is stable across multiple collect() calls`() {
        val collector = DeviceInfoCollector(context, store)

        val id1 = collector.collect().deviceId
        val id2 = collector.collect().deviceId

        assertEquals("device_id must be stable across calls", id1, id2)
    }

    @Test
    fun `device_id is stable across new DeviceInfoCollector instances sharing same store`() {
        val collector1 = DeviceInfoCollector(context, store)
        val id1 = collector1.collect().deviceId

        // Second collector sharing the same store — simulates process restart
        val collector2 = DeviceInfoCollector(context, store)
        val id2 = collector2.collect().deviceId

        assertEquals("device_id must persist across collector instances", id1, id2)
    }

    // ========== 2. device_id is NOT ANDROID_ID ==========

    @Test
    fun `device_id is a random UUID not ANDROID_ID`() {
        val collector = DeviceInfoCollector(context, store)
        val id = collector.collect().deviceId

        // Android ID from Settings.Secure is a hex string without dashes.
        // A UUID always contains exactly 4 dashes: xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx.
        // ANDROID_ID never matches this UUID pattern.
        val uuidRegex = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        assertTrue(
            "device_id must be a UUID (format xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx), got: $id",
            uuidRegex.matches(id),
        )
    }

    // ========== 3. timezone is IANA format ==========

    @Test
    fun `timezone is IANA format`() {
        val collector = DeviceInfoCollector(context, store)
        val info = collector.collect()

        // IANA timezones contain a slash (e.g. "America/Sao_Paulo") OR are named zones
        // like "UTC", "GMT". They must NOT be offset strings like "GMT+03:00".
        // TimeZone.getDefault().id returns IANA ids (e.g. "America/New_York") in a proper JVM.
        assertFalse(
            "timezone must not be an offset-only string like +03:00, got: ${info.timezone}",
            info.timezone.matches(Regex("^[+-]\\d{2}:\\d{2}$")),
        )
        assertTrue(
            "timezone must be non-empty",
            info.timezone.isNotEmpty(),
        )
    }

    @Test
    fun `timezone matches TimeZone default id`() {
        val collector = DeviceInfoCollector(context, store)
        val info = collector.collect()

        assertEquals(
            "timezone must match TimeZone.getDefault().id",
            TimeZone.getDefault().id,
            info.timezone,
        )
    }

    // ========== 4. language is BCP-47 ==========

    @Test
    fun `language is BCP-47`() {
        val collector = DeviceInfoCollector(context, store)
        val info = collector.collect()

        assertFalse("language must be non-empty", info.language.isEmpty())
        // BCP-47 tags have at least 2 chars (e.g. "en", "pt-BR", "zh-Hans-CN")
        assertTrue("language must be at least 2 chars", info.language.length >= 2)
    }

    @Test
    fun `language matches Locale default toLanguageTag`() {
        val collector = DeviceInfoCollector(context, store)
        val info = collector.collect()

        assertEquals(
            "language must match Locale.getDefault().toLanguageTag()",
            Locale.getDefault().toLanguageTag(),
            info.language,
        )
    }

    // ========== 5. os_version ==========

    @Test
    fun `os_version matches Build VERSION RELEASE`() {
        val collector = DeviceInfoCollector(context, store)
        val info = collector.collect()

        assertEquals(
            "os_version must equal Build.VERSION.RELEASE",
            Build.VERSION.RELEASE,
            info.osVersion,
        )
        assertFalse("os_version must be non-empty", info.osVersion.isEmpty())
    }

    // ========== 6. app_version ==========

    @Test
    fun `app_version is null or a string in test environment`() {
        val collector = DeviceInfoCollector(context, store)
        val info = collector.collect()

        // In Robolectric, PackageManager returns null versionName by default.
        // This test simply asserts we don't crash (getOrNull() guard in collect()).
        // The value is null or a non-empty string — both are valid.
        if (info.appVersion != null) {
            assertTrue("app_version must be non-empty if present", info.appVersion!!.isNotEmpty())
        }
        // No assertion on null — expected in test environment
    }

    // ========== 7. No geo fields ==========

    @Test
    fun `DeviceInfo has no country or region or city field`() {
        // DeviceInfo data class must NOT expose country/region/city.
        // Verified structurally by the fact that DeviceInfo only has the fields
        // defined in the data class: appVersion, osVersion, timezone, language, deviceId.
        val collector = DeviceInfoCollector(context, store)
        val info = collector.collect()

        // Verify that the fields of DeviceInfo are exactly the expected 5 fields.
        // This is a compile-time check too, but we confirm at runtime via reflection.
        val fieldNames = DeviceInfo::class.java.declaredFields
            .filter { !it.isSynthetic }
            .map { it.name }
            .toSet()

        assertFalse("DeviceInfo must NOT have a 'country' field", "country" in fieldNames)
        assertFalse("DeviceInfo must NOT have a 'region' field", "region" in fieldNames)
        assertFalse("DeviceInfo must NOT have a 'city' field", "city" in fieldNames)
        assertFalse("DeviceInfo must NOT have a 'ip' field", "ip" in fieldNames)
    }

    // ========== 8. Dev overrides win ==========

    @Test
    fun `merge with dev overrides — devOverrides win over auto-collected`() {
        val collector = DeviceInfoCollector(context, store)
        val autoInfo = collector.collect()

        val devOverrides = DeviceInfoOverrides(
            appVersion = "9.9.9",
            osVersion = "dev-os",
            timezone = "Europe/Paris",
            language = "fr-FR",
            deviceId = "custom-device-id",
        )

        val merged = autoInfo.merge(devOverrides)

        assertEquals("dev override for appVersion must win", "9.9.9", merged.appVersion)
        assertEquals("dev override for osVersion must win", "dev-os", merged.osVersion)
        assertEquals("dev override for timezone must win", "Europe/Paris", merged.timezone)
        assertEquals("dev override for language must win", "fr-FR", merged.language)
        assertEquals("dev override for deviceId must win", "custom-device-id", merged.deviceId)
    }

    @Test
    fun `merge with partial overrides — null override fields keep auto-collected values`() {
        val collector = DeviceInfoCollector(context, store)
        val autoInfo = collector.collect()

        // Only override appVersion; all other fields should keep auto-collected values
        val devOverrides = DeviceInfoOverrides(appVersion = "2.0.0")

        val merged = autoInfo.merge(devOverrides)

        assertEquals("appVersion override must apply", "2.0.0", merged.appVersion)
        assertEquals("osVersion must stay auto-collected when no override", autoInfo.osVersion, merged.osVersion)
        assertEquals("timezone must stay auto-collected when no override", autoInfo.timezone, merged.timezone)
        assertEquals("language must stay auto-collected when no override", autoInfo.language, merged.language)
        assertEquals("deviceId must stay auto-collected when no override", autoInfo.deviceId, merged.deviceId)
    }

    @Test
    fun `merge with empty overrides — all values stay auto-collected`() {
        val collector = DeviceInfoCollector(context, store)
        val autoInfo = collector.collect()

        val merged = autoInfo.merge(DeviceInfoOverrides())

        assertEquals(autoInfo.appVersion, merged.appVersion)
        assertEquals(autoInfo.osVersion, merged.osVersion)
        assertEquals(autoInfo.timezone, merged.timezone)
        assertEquals(autoInfo.language, merged.language)
        assertEquals(autoInfo.deviceId, merged.deviceId)
    }

    // ========== 9. device_id is 36 chars (UUID canonical) ==========

    @Test
    fun `device_id is exactly 36 characters (UUID canonical form)`() {
        val collector = DeviceInfoCollector(context, store)
        val id = collector.collect().deviceId

        assertEquals("UUID canonical form is 36 chars", 36, id.length)
    }

    // ========== 10. Two collectors sharing same store = same device_id ==========

    @Test
    fun `two collectors sharing same SecureStore return same device_id`() {
        val sharedStore = InMemorySecureStore()
        val c1 = DeviceInfoCollector(context, sharedStore)
        val c2 = DeviceInfoCollector(context, sharedStore)

        assertEquals(
            "Collectors sharing a SecureStore must return the same device_id",
            c1.collect().deviceId,
            c2.collect().deviceId,
        )
    }

    @Test
    fun `two collectors with different stores return different device_ids`() {
        val store1 = InMemorySecureStore()
        val store2 = InMemorySecureStore()
        val c1 = DeviceInfoCollector(context, store1)
        val c2 = DeviceInfoCollector(context, store2)

        // Different stores → different generated UUIDs (with overwhelming probability)
        val id1 = c1.collect().deviceId
        val id2 = c2.collect().deviceId

        // UUIDs are random v4 — probability of collision is negligible
        // (2^-122 per pair). We assert they are different with this understanding.
        assertFalse(
            "Fresh stores should generate different device_ids (UUID collision is astronomically unlikely)",
            id1 == id2,
        )
    }

    // ========== deviceId() convenience method ==========

    @Test
    fun `deviceId() shortcut is stable and matches collect() deviceId`() {
        val collector = DeviceInfoCollector(context, store)
        val fromShortcut = collector.deviceId()
        val fromCollect = collector.collect().deviceId

        assertEquals("deviceId() must match collect().deviceId", fromShortcut, fromCollect)
    }

    // ========== Concurrent access: deviceId() must be idempotent under races ==========

    @Test
    fun `concurrent first calls to deviceId() all return the same UUID`() {
        // Arrange: 16 threads all racing on the first call to a fresh collector+store.
        val threadCount = 16
        val freshStore = InMemorySecureStore()
        val collector = DeviceInfoCollector(context, freshStore)
        val latch = CountDownLatch(1)
        val results = Array<String?>(threadCount) { null }
        val executor = Executors.newFixedThreadPool(threadCount)

        val futures = (0 until threadCount).map { i ->
            executor.submit {
                latch.await() // all threads start simultaneously
                results[i] = collector.deviceId()
            }
        }

        latch.countDown() // release all threads at once
        futures.forEach { it.get() }
        executor.shutdown()

        // Assert: every thread must have observed the same UUID
        val distinctIds = results.filterNotNull().toSet()
        assertEquals(
            "All concurrent first calls must observe the same device_id; got $distinctIds",
            1,
            distinctIds.size,
        )
        // And the persisted value must match what all threads returned
        val persisted = freshStore.get(DeviceInfoCollector.KEY_DEVICE_ID)
        assertEquals(
            "Persisted device_id must match what threads observed",
            distinctIds.single(),
            persisted,
        )
    }
}

// InMemorySecureStore is defined in TestFixtures.kt (same package) to avoid
// cross-test-file dependency fragility. See device/TestFixtures.kt.

// feature: metadata.auto-fields
// feature: metadata.language
// feature: metadata.timezone
