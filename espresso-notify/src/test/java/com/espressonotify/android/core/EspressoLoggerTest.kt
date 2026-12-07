package com.espressonotify.android.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * NSDK-08 AC10 (G-S21): the SDK logger honors `logLevel`. `NONE` writes nothing; every other level writes the messages at its own
 * severity and below (ERROR < WARN < INFO < VERBOSE).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EspressoLoggerTest {

    @Before
    fun setUp() {
        ShadowLog.clear()
        EspressoNotify.reset()
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        ShadowLog.clear()
    }

    private fun emitted(configured: LogLevel): Set<LogLevel> {
        ShadowLog.clear()
        for (level in listOf(LogLevel.ERROR, LogLevel.WARN, LogLevel.INFO, LogLevel.VERBOSE)) {
            EspressoLogger.log(level, "EspressoTest", "message at ${level.name}", configured)
        }
        return ShadowLog.getLogs().map { entry ->
            LogLevel.valueOf(entry.msg.removePrefix("message at "))
        }.toSet()
    }

    @Test
    fun `NONE writes nothing`() {
        assertEquals(emptySet<LogLevel>(), emitted(LogLevel.NONE))
    }

    @Test
    fun `each level writes its own severity and the ones below it`() {
        assertEquals(setOf(LogLevel.ERROR), emitted(LogLevel.ERROR))
        assertEquals(setOf(LogLevel.ERROR, LogLevel.WARN), emitted(LogLevel.WARN))
        assertEquals(setOf(LogLevel.ERROR, LogLevel.WARN, LogLevel.INFO), emitted(LogLevel.INFO))
        assertEquals(setOf(LogLevel.ERROR, LogLevel.WARN, LogLevel.INFO, LogLevel.VERBOSE), emitted(LogLevel.VERBOSE))
    }

    @Test
    fun `the Android priority of a line is the one of its level`() {
        ShadowLog.clear()
        EspressoLogger.log(LogLevel.ERROR, "T", "e", LogLevel.VERBOSE)
        EspressoLogger.log(LogLevel.WARN, "T", "w", LogLevel.VERBOSE)
        EspressoLogger.log(LogLevel.INFO, "T", "i", LogLevel.VERBOSE)
        EspressoLogger.log(LogLevel.VERBOSE, "T", "v", LogLevel.VERBOSE)
        assertEquals(
            listOf(android.util.Log.ERROR, android.util.Log.WARN, android.util.Log.INFO, android.util.Log.VERBOSE),
            ShadowLog.getLogs().map { it.type },
        )
    }

    @Test
    fun `sdkLog follows the level of the initialized config and is silent before initialize`() {
        ShadowLog.clear()
        EspressoLogger.sdkLog(LogLevel.ERROR, "T", "before initialize")
        assertTrue(ShadowLog.getLogs().isEmpty())

        EspressoNotify.initialize(
            org.robolectric.RuntimeEnvironment.getApplication(),
            EspressoConfig(projectId = "pk_live_logger", logLevel = LogLevel.WARN, autoTrack = false),
        )
        ShadowLog.clear()
        EspressoLogger.sdkLog(LogLevel.WARN, "T", "kept")
        EspressoLogger.sdkLog(LogLevel.INFO, "T", "dropped")
        assertEquals(listOf("kept"), ShadowLog.getLogs().map { it.msg })
    }

    @Test
    fun `a message about an error names its class and never its text`() {
        class SecretCarrier(text: String) : RuntimeException(text)
        val described = EspressoLogger.describe(SecretCarrier("push-token-SENTINEL-1 external-id-SENTINEL-2"))
        assertTrue(described, described.contains("SecretCarrier"))
        assertTrue(described, !described.contains("SENTINEL"))
    }

    @Test
    fun `reportError logs at ERROR with the class only and still calls the host callback once`() {
        val received = mutableListOf<Throwable>()
        val failure = IllegalStateException("token-SENTINEL-3")

        EspressoNotify.initialize(
            org.robolectric.RuntimeEnvironment.getApplication(),
            EspressoConfig(projectId = "pk_live_logger", logLevel = LogLevel.ERROR, autoTrack = false),
        )
        ShadowLog.clear()
        EspressoLogger.reportError("EspressoTest", failure) { received.add(it) }

        assertEquals(listOf(failure), received)
        val lines = ShadowLog.getLogs()
        assertEquals(1, lines.size)
        assertEquals(android.util.Log.ERROR, lines[0].type)
        assertTrue(lines[0].msg, lines[0].msg.contains("IllegalStateException") && !lines[0].msg.contains("SENTINEL"))
        assertEquals("the throwable itself is not attached: its stack can quote a body", null, lines[0].throwable)
    }
}

// feature: platform.log-level
