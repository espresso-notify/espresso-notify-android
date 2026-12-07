package com.espressonotify.android.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * PAR-27: an app that configures the SDK without a log level gets failures logged and nothing else, on both native SDKs.
 *
 * feature: platform.log-level
 *
 *  LD-1  `EspressoConfig` defaults to `LogLevel.ERROR`, and so does the level `capabilities()` reports.
 *  LD-2  After `initialize` with no log level an error line is written and a warning, info or verbose line is not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LogLevelDefaultTest {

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

    @Test
    fun `LD-1 the config and the reported level default to ERROR`() {
        assertEquals(LogLevel.ERROR, EspressoConfig(projectId = "pk_live_log_default").logLevel)
        assertEquals("ERROR", EspressoNotify.capabilities()["logLevel"])
    }

    @Test
    fun `LD-2 a default config writes error lines only`() {
        EspressoNotify.initialize(RuntimeEnvironment.getApplication(), EspressoConfig(projectId = "pk_live_log_default", autoTrack = false))
        assertEquals("ERROR", EspressoNotify.capabilities()["logLevel"])
        ShadowLog.clear()

        EspressoLogger.sdkLog(LogLevel.VERBOSE, "T", "verbose")
        EspressoLogger.sdkLog(LogLevel.INFO, "T", "info")
        EspressoLogger.sdkLog(LogLevel.WARN, "T", "warn")
        EspressoLogger.sdkLog(LogLevel.ERROR, "T", "error")

        assertEquals(listOf("error"), ShadowLog.getLogs().map { it.msg })
        assertTrue(ShadowLog.getLogs().single().type == android.util.Log.ERROR)
    }
}
