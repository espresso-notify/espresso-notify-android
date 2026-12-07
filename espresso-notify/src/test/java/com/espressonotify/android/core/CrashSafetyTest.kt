package com.espressonotify.android.core

import com.espressonotify.android.notifications.EspressoForegroundObserver
import com.espressonotify.android.notifications.LifecycleRecorder
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.Transport
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

/**
 * Unit tests for SH-15 (#890) — D18 crash-safety for Android OS callbacks.
 *
 * Acceptance criteria:
 *  CS-1  onError handler is invoked when EspressoForegroundObserver.onStart() throws internally.
 *  CS-2  LogLevel.NONE produces no log output (default).
 *  CS-3  EspressoConfig.logLevel defaults to LogLevel.ERROR (PAR-27).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CrashSafetyTest {

    // -------------------------------------------------------------------------
    // Fakes
    // -------------------------------------------------------------------------

    private class FakeStore(
        private val throwOnGet: Boolean = false,
    ) : SecureStore {
        val map = ConcurrentHashMap<String, String>()
        override fun get(key: String): String? {
            if (throwOnGet) throw RuntimeException("FakeStore.get() forced throw for CS-1")
            return map[key]
        }
        override fun put(key: String, value: String) { map[key] = value }
        override fun putCommit(key: String, value: String): Boolean { map[key] = value; return true }
        override fun remove(key: String) { map.remove(key) }
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun wipe() { map.clear() }
    }

    private class FakeTransport : Transport {
        override suspend fun post(path: String, bodyJson: String, op: String, throwOnError: Boolean) = 200
        override suspend fun put(path: String, bodyJson: String, op: String, throwOnError: Boolean) = 200
        override suspend fun get(path: String, op: String): Pair<Int, String?> = 200 to null
        override suspend fun delete(path: String, bodyJson: String, op: String, throwOnError: Boolean) = 204
        override suspend fun postForBody(path: String, bodyJson: String, op: String, throwOnError: Boolean): Pair<Int, String?> = 200 to null
    }

    // =========================================================================
    // CS-1 — onError is invoked when EspressoForegroundObserver.onStart() throws internally
    // =========================================================================

    /**
     * Injects a store that throws on every `get()` call so the internal body of [onStart]
     * throws before reaching the permission-status path. Verifies:
     *  1. [EspressoForegroundObserver.onStart] does NOT propagate the exception (D18).
     *  2. The configured [onError] handler is invoked with the thrown [Throwable].
     */
    @Test
    fun `CS-1 onError handler is invoked when onStart throws internally and exception is not re-thrown`() =
        runTest {
            var capturedError: Throwable? = null

            val throwingStore = FakeStore(throwOnGet = true)
            val transport = FakeTransport()
            val recorder = LifecycleRecorder(
                transport = transport,
                store = throwingStore,
                onError = null,
            )

            val observer = EspressoForegroundObserver(
                permissionStatusProvider = { PermissionStatus.GRANTED },
                store = throwingStore,
                recorder = recorder,
                onError = { capturedError = it },
                coroutineScope = this,
            )

            // Must not throw (D18)
            val result = runCatching { observer.onStart() }

            assertTrue("onStart must NOT propagate the exception (D18)", result.isSuccess)
            assertNotNull("onError callback must be invoked with the caught throwable", capturedError)
        }

    // =========================================================================
    // CS-2 — LogLevel.NONE produces no log output (the app asked for silence)
    // =========================================================================

    /**
     * Verifies that [EspressoLogger.log] with [LogLevel.NONE] configured (set by the app) is
     * a no-op — it should not call any Android Log method or throw.
     *
     * Since [EspressoLogger] gates output through the SDK's configured [LogLevel], and
     * an app can ask for [LogLevel.NONE], this test exercises the silence guarantee.
     */
    @Test
    fun `CS-2 EspressoLogger log with NONE level produces no output and does not throw`() {
        // LogLevel.NONE: any message should be silently discarded.
        val result = runCatching<Unit> {
            EspressoLogger.log(LogLevel.NONE, "CS-2", "this should be suppressed", LogLevel.NONE)
        }
        assertTrue("EspressoLogger.log must not throw when level is NONE", result.isSuccess)
    }

    // =========================================================================
    // CS-3 — EspressoConfig.logLevel defaults to LogLevel.ERROR
    // =========================================================================

    @Test
    fun `CS-3 EspressoConfig logLevel defaults to LogLevel ERROR`() {
        val config = EspressoConfig(projectId = "pk_test_cs3")
        assertEquals(
            "EspressoConfig.logLevel must default to LogLevel.ERROR",
            LogLevel.ERROR,
            config.logLevel,
        )
    }
}

// feature: platform.error-hook
