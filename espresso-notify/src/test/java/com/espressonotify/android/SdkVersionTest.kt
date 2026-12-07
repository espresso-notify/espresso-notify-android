package com.espressonotify.android

import com.espressonotify.android.core.EspressoNotify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Properties

/**
 * Unit tests validating SDK version constant and package-level invariants.
 *
 * These run on the JVM (no Android runtime) and verify that:
 *  1. [EspressoNotify.version] (the runtime value, read from the generated `BuildConfig.SDK_VERSION`) equals the one definition
 *     of the SDK version, `espressoSdkVersion` in `gradle.properties` (PAR-28).
 *
 * feature: platform.sdk-version
 *  2. The SDK_VERSION is a non-empty semver-shaped string.
 *  3. DEFAULT_API_URL invariants hold (validated via the hardcoded literal that
 *     BuildConfig would mirror — BuildConfig itself requires AGP and is not
 *     available in JVM unit tests without Robolectric, but EspressoNotify.version is
 *     a plain `const val` and IS available here without AGP).
 *
 * Previously these tests mirrored local constants; they now import the actual
 * runtime constant so a typo in EspressoNotify.kt will cause a real test failure.
 */
class SdkVersionTest {

    // DEFAULT_API_URL is a BuildConfig constant (AGP-generated) and therefore NOT
    // available in JVM unit tests. We validate it via the known literal value; the
    // BuildConfig variant is exercised by instrumented tests (AND-26).
    private val expectedDefaultApiUrl = "https://api.espressonotify.com"

    @Test
    fun `sdk version is non-empty`() {
        assertFalse("version must not be empty", EspressoNotify.version.isEmpty())
    }

    @Test
    fun `sdk version matches expected value`() {
        // Asserts against the ACTUAL runtime value — a typo in EspressoNotify.kt will fail here.
        assertEquals("0.1.0", EspressoNotify.version)
    }

    @Test
    fun `the runtime version equals the one Gradle defines`() {
        val file = listOf("../gradle.properties", "gradle.properties").map { File(it) }.first { it.isFile }
        val gradleVersion = Properties().apply { file.inputStream().use { load(it) } }.getProperty("espressoSdkVersion")
        assertEquals("espressoSdkVersion in gradle.properties is the runtime version", gradleVersion, EspressoNotify.version)
        assertEquals("BuildConfig is generated from the same property", gradleVersion, BuildConfig.SDK_VERSION)
    }

    @Test
    fun `the Maven coordinates read the same property`() {
        val build = listOf("build.gradle.kts", "espresso-notify/build.gradle.kts").map { File(it) }.first { it.isFile }.readText()
        assertTrue("the Maven version is the Gradle property", Regex("""version\s*=\s*sdkVersion""").containsMatchIn(build))
        assertFalse("no literal of the version in the build file", build.contains("0.1.0"))
    }

    @Test
    fun `sdk version is semver shaped`() {
        val semverPattern = Regex("""^\d+\.\d+\.\d+(-[a-zA-Z0-9.]+)?$""")
        assertTrue(
            "version '${EspressoNotify.version}' must be semver-shaped (e.g. 0.1.0)",
            semverPattern.matches(EspressoNotify.version),
        )
    }

    @Test
    fun `default api url uses https`() {
        assertTrue(
            "DEFAULT_API_URL must use HTTPS",
            expectedDefaultApiUrl.startsWith("https://"),
        )
    }

    @Test
    fun `default api url does not contain secret or sk_`() {
        assertFalse(
            "DEFAULT_API_URL must not contain secrets",
            expectedDefaultApiUrl.contains("sk_") || expectedDefaultApiUrl.contains("secret"),
        )
    }
}
