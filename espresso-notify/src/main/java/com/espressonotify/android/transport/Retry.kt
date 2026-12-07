package com.espressonotify.android.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.random.Random

/**
 * The retry rules of `register` and `identify` (NSDK-03 AC5, G-S6), the ones of the React Native SDK (`sdk/src/retry.ts`).
 *
 * When thousands of devices fail together (the server restarts, a limit trips) and every one retries on the same schedule,
 * the retries arrive together and trip the limit again. Two rules break that:
 *
 *  - a back-off with FULL jitter: the wait before the next try is a random number between 0 and the back-off, not the
 *    back-off itself, so the retries of a crowd spread over the whole window;
 *  - a `Retry-After` is obeyed, and then stretched by a random 0 to 25%, so the devices told "wait 30 s" do not all come back
 *    in the same second.
 *
 * The number of tries is the one of the React Native SDK: six in all (the first call and five retries).
 */

/** How many times in all `register` and `identify` are tried: the first call and five retries. */
internal const val RETRY_ATTEMPTS = 6

/** The back-off window before the second try, in ms; it doubles with each failure up to [RETRY_CAP_MS]. */
internal const val RETRY_BASE_MS = 1_000L

/** The longest back-off window, in ms (5 minutes). */
internal const val RETRY_CAP_MS = 5 * 60 * 1_000L

/** The most a `Retry-After` is stretched: 25% on top of what the server asked. */
internal const val RETRY_AFTER_JITTER = 0.25

/** The longest a `Retry-After` is obeyed, in ms (1 hour). */
internal const val RETRY_AFTER_CAP_MS = 60 * 60 * 1_000L

/**
 * The wait, in ms, before the try that follows failed attempt number [attempt] (1 for the first failure): a random number
 * from 0 up to 1 s doubling with each failure, capped at 5 minutes (full jitter). [random] returns a number in `[0, 1)`.
 */
internal fun fullJitterBackoffMs(attempt: Int, random: () -> Double = { Random.nextDouble() }): Long {
    val exponent = (attempt - 1).coerceIn(0, 30)
    val window = minOf(RETRY_CAP_MS, RETRY_BASE_MS shl exponent)
    return (random() * window).toLong()
}

/**
 * The wait, in ms, that a `Retry-After` of [seconds] asks for: the seconds times 1 plus a random 0 to 0.25, cut at one hour.
 */
internal fun jitterRetryAfterMs(seconds: Long, random: () -> Double = { Random.nextDouble() }): Long {
    val asked = maxOf(0L, seconds) * 1_000.0
    return minOf(RETRY_AFTER_CAP_MS.toDouble(), asked * (1 + RETRY_AFTER_JITTER * random())).toLong()
}

/**
 * Whether trying again can help: the request never got an answer ([IOException]: no network, a timeout, a reset), or the
 * server said 408, 429 or 5xx. Any other 4xx, a validation error and an error of the SDK itself (a failed pin check, a
 * missing token, a cancelled coroutine) are final.
 */
internal fun isRetryable(error: Throwable): Boolean = when (error) {
    is CancellationException -> false
    // The same signed request gets the same refusal (NPA-56).
    is SignatureDeviceMismatchException, is UnknownSigningKeyException -> false
    is EspressoHttpException -> error.status == 408 || error.status == 429 || error.status >= 500
    // The pinning refused the server: another try meets the same certificate.
    is SSLPeerUnverifiedException -> false
    is IOException -> true
    else -> false
}

/**
 * How [withRetry] behaves. [None] is a single try (what the tests that drive the facade with a fake scope use unless they say
 * otherwise); [Default] is the production policy.
 *
 * @property attempts Tries in all, the first included.
 * @property random   The dice, a number in `[0, 1)`.
 * @property sleep    The wait between two tries; a test replaces it to run without waiting.
 */
internal class RetryPolicy(
    val attempts: Int = RETRY_ATTEMPTS,
    val random: () -> Double = { Random.nextDouble() },
    val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    companion object {
        /** Five tries with jittered back-off. */
        val Default: RetryPolicy = RetryPolicy()

        /** A single try. */
        val None: RetryPolicy = RetryPolicy(attempts = 1)
    }
}

/**
 * Runs [block]; when it fails with a retryable error ([isRetryable]) waits and runs it again, up to `policy.attempts` tries.
 * The wait is the `Retry-After` of the server stretched by [jitterRetryAfterMs] when the error carries one, else
 * [fullJitterBackoffMs]. Throws the last error.
 */
internal suspend fun <T> withRetry(policy: RetryPolicy = RetryPolicy.Default, block: suspend () -> T): T {
    var attempt = 1
    while (true) {
        try {
            return block()
        } catch (error: Throwable) {
            if (attempt >= policy.attempts || !isRetryable(error)) throw error
            val asked = (error as? EspressoHttpException)?.retryAfterSeconds
            val wait = if (asked != null && asked >= 0) jitterRetryAfterMs(asked, policy.random) else fullJitterBackoffMs(attempt, policy.random)
            policy.sleep(wait)
            attempt++
        }
    }
}
