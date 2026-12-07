package com.espressonotify.android.transport

import com.espressonotify.android.testing.ParityConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * NSDK-03 AC5 (G-S6): `register` and `identify` retry a network error, a 5xx, a 408 and a 429 with exponential back-off and
 * jitter, honoring `Retry-After`, up to 6 attempts (the first call and five retries, as
 * `sdk/src/retry.ts`); any other failure is final. The rules are those of `sdk/src/retry.ts`.
 *
 * feature: queue.retry
 *
 *  RT-1  408, 429 and every 5xx are retryable.
 *  RT-2  Every other 4xx is final.
 *  RT-3  A network failure is retryable; a failed pin check, an SDK error and a cancellation are not.
 *  RT-4  A call that keeps failing is tried 6 times in all and the last error is thrown.
 *  RT-5  A final error is thrown at the first try, with no wait.
 *  RT-6  The wait is a random number between 0 and a window that doubles from 1 s: attempt 1 to 5 wait up to 1, 2, 4, 8, 16 s.
 *  RT-7  The back-off window stops growing at 5 minutes.
 *  RT-8  A Retry-After wins over the back-off and is stretched by a random 0 to 25%.
 *  RT-9  A Retry-After is cut at one hour.
 *  RT-10 A call that succeeds after failures returns its value.
 */
class RetryTest {

    private fun http(status: Int, retryAfter: Long? = null) = EspressoHttpException(status, null, retryAfter, "/v1/devices/register")

    private class Clock {
        val waits = mutableListOf<Long>()
        val sleep: suspend (Long) -> Unit = { waits.add(it) }
    }

    /** Runs a block that fails with [failure] for [failures] tries, then returns "done". Returns the number of tries made. */
    private suspend fun triesUntil(failures: Int, failure: Throwable, policy: RetryPolicy): Pair<Int, Result<String>> {
        var tries = 0
        val result = runCatching {
            withRetry(policy) {
                tries++
                if (tries <= failures) throw failure
                "done"
            }
        }
        return tries to result
    }

    @Test
    fun `RT-1 408, 429 and every 5xx are retryable`() {
        for (status in listOf(408, 429, 500, 501, 502, 503, 504, 599)) {
            assertTrue("HTTP $status must be retryable", isRetryable(http(status)))
        }
    }

    @Test
    fun `RT-2 every other 4xx is final`() {
        for (status in listOf(400, 401, 402, 403, 404, 405, 409, 410, 413, 422, 451)) {
            assertFalse("HTTP $status must be final", isRetryable(http(status)))
        }
    }

    @Test
    fun `RT-3 a network failure is retryable but a failed pin check, an SDK error and a cancellation are not`() {
        assertTrue(isRetryable(IOException("reset")))
        assertTrue(isRetryable(SocketTimeoutException("timeout")))
        assertTrue(isRetryable(UnknownHostException("no dns")))
        assertTrue(isRetryable(ConnectException("refused")))
        assertFalse("a pin mismatch meets the same certificate again", isRetryable(SSLPeerUnverifiedException("pin")))
        assertFalse(isRetryable(IllegalStateException("[espresso-notify] register failed: no FCM token")))
        assertFalse(isRetryable(IllegalArgumentException("bad")))
        assertFalse(isRetryable(CancellationException("cancelled")))
    }

    @Test
    fun `RT-4 a call that keeps failing is tried 6 times and the last error is thrown`() = runTest {
        val clock = Clock()
        val last = http(503)

        val (tries, result) = triesUntil(failures = 99, failure = last, policy = RetryPolicy(sleep = clock.sleep))

        // sdk-parity T48: the number of tries is read from the shared constants (retry.attempts is 6), not a literal.
        val attempts = ParityConstants.int("retry.attempts")
        assertEquals("tries in all", attempts, tries)
        assertEquals("waits between the tries", attempts - 1, clock.waits.size)
        assertTrue(result.exceptionOrNull() === last)
    }

    @Test
    fun `RT-5 a final error is thrown at the first try with no wait`() = runTest {
        val clock = Clock()

        val (tries, result) = triesUntil(failures = 99, failure = http(403), policy = RetryPolicy(sleep = clock.sleep))

        assertEquals(1, tries)
        assertTrue(clock.waits.isEmpty())
        assertEquals(403, (result.exceptionOrNull() as EspressoHttpException).status)
    }

    @Test
    fun `RT-6 the wait is random up to a window that doubles from one second`() = runTest {
        val top = Clock()
        triesUntil(failures = 99, failure = http(500), policy = RetryPolicy(random = { 0.999999 }, sleep = top.sleep))
        // The windows are 1, 2, 4, 8 and 16 seconds; a die at the top of its range waits just under the window.
        assertEquals(listOf(999L, 1999L, 3999L, 7999L, 15999L), top.waits)

        val bottom = Clock()
        triesUntil(failures = 99, failure = http(500), policy = RetryPolicy(random = { 0.0 }, sleep = bottom.sleep))
        assertEquals("full jitter: the wait can be zero", listOf(0L, 0L, 0L, 0L, 0L), bottom.waits)

        val middle = Clock()
        triesUntil(failures = 99, failure = IOException("down"), policy = RetryPolicy(random = { 0.5 }, sleep = middle.sleep))
        assertEquals(listOf(500L, 1000L, 2000L, 4000L, 8000L), middle.waits)
    }

    @Test
    fun `RT-7 the back-off window stops growing at five minutes`() {
        assertEquals(299_999L, fullJitterBackoffMs(attempt = 12, random = { 0.999999 }))
        assertEquals(299_999L, fullJitterBackoffMs(attempt = 60, random = { 0.999999 }))
    }

    @Test
    fun `RT-8 a Retry-After wins over the back-off and is stretched by up to 25 percent`() = runTest {
        val low = Clock()
        triesUntil(failures = 99, failure = http(429, retryAfter = 30), policy = RetryPolicy(random = { 0.0 }, sleep = low.sleep))
        assertEquals("the server asked 30 s: no back-off window of 1 s applies", listOf(30_000L, 30_000L, 30_000L, 30_000L, 30_000L), low.waits)

        val high = Clock()
        triesUntil(failures = 99, failure = http(503, retryAfter = 30), policy = RetryPolicy(random = { 1.0 }, sleep = high.sleep))
        assertEquals(listOf(37_500L, 37_500L, 37_500L, 37_500L, 37_500L), high.waits)
    }

    @Test
    fun `RT-9 a Retry-After is cut at one hour`() {
        assertEquals(3_600_000L, jitterRetryAfterMs(seconds = 86_400, random = { 0.0 }))
        assertEquals(3_600_000L, jitterRetryAfterMs(seconds = 3_600, random = { 1.0 }))
    }

    @Test
    fun `RT-10 a call that succeeds after failures returns its value`() = runTest {
        val clock = Clock()

        val (tries, result) = triesUntil(failures = 2, failure = http(503), policy = RetryPolicy(sleep = clock.sleep))

        assertEquals(3, tries)
        assertEquals("done", result.getOrNull())
        assertEquals(2, clock.waits.size)
    }
}
