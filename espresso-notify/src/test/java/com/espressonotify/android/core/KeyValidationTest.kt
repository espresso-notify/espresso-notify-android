package com.espressonotify.android.core

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * NPA-11 (Q23): the shared project key rule, driven by the copy of `sdk-parity/fixtures/key-validation.json` that lives
 * in `src/test/resources/parity`. Every row is read; no key is typed here.
 *
 *  - KV-1 every row: refuse throws, warn does not throw and logs one warning, accept neither throws nor warns
 *  - KV-2 the error for a secret key says the key belongs on the server and where to copy the public key
 *
 * feature: registration.initialize
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class KeyValidationTest {

    private data class Row(val key: String, val outcome: String)

    private fun rows(): List<Row> {
        val stream = KeyValidationTest::class.java.classLoader!!.getResourceAsStream("parity/key-validation.json")
            ?: error("parity/key-validation.json is missing from the test resources")
        val list = JSONObject(stream.bufferedReader().use { it.readText() }).getJSONArray("rows")
        return (0 until list.length()).map { list.getJSONObject(it).let { r -> Row(r.getString("key"), r.getString("outcome")) } }
    }

    @Before
    fun clearLog() = ShadowLog.clear()

    @After
    fun clearLogAfter() = ShadowLog.clear()

    private fun warnings(): Int = ShadowLog.getLogs().count { it.type == android.util.Log.WARN }

    @Test
    fun `KV-1 every row of the fixture`() {
        val all = rows()
        assertEquals(setOf("accept", "warn", "refuse"), all.map { it.outcome }.toSet())
        for (row in all) {
            ShadowLog.clear()
            when (row.outcome) {
                "refuse" -> try {
                    EspressoNotify.validateProjectId(row.key, LogLevel.WARN)
                    fail("refuse: expected IllegalArgumentException for '${row.key}'")
                } catch (e: IllegalArgumentException) {
                    assertTrue(e.message?.contains("[espresso-notify]") == true)
                }
                "warn" -> {
                    EspressoNotify.validateProjectId(row.key, LogLevel.WARN)
                    assertEquals("warn: one warning for '${row.key}'", 1, warnings())
                }
                "accept" -> {
                    EspressoNotify.validateProjectId(row.key, LogLevel.WARN)
                    assertEquals("accept: no warning for '${row.key}'", 0, warnings())
                }
                else -> fail("unknown outcome ${row.outcome}")
            }
        }
    }

    @Test
    fun `KV-2 the secret key error says the key belongs on the server and where to copy the public key`() {
        val secret = rows().first { it.outcome == "refuse" && it.key.startsWith("sk_live_") }.key
        var message: String? = null
        try {
            EspressoNotify.validateProjectId(secret, LogLevel.WARN)
        } catch (e: IllegalArgumentException) {
            message = e.message
        }
        val text = message ?: error("a secret key must throw")
        assertTrue(text, text.contains("pk_"))
        assertTrue(text, text.contains("server"))
        assertTrue(text, text.contains("dashboard, under your project, API keys"))
        assertFalse("the message never echoes the key", text.contains(secret))
    }
}
