package com.espressonotify.android.attest

import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Play Integrity **standard** requests for `EspressoNotify.attest()` (NSDK-07 AC5, G-S2).
 *
 * Google asks the app to prepare a token provider once (it takes a moment, so it is kept and reused) and then to request a
 * token per attestation. The token carries the `requestHash` the app gives, which the backend compares with the SHA-256 of the
 * challenge it issued and the device id (NSDK-07 AC3): a token made for another challenge or device is refused.
 *
 * A provider that failed to prepare is not kept, so the next call tries again. A provider that Google reports as expired
 * ([IntegrityFailure.PROVIDER_INVALID]) is prepared again and the token asked once more.
 *
 * @param source             Google Play (a fake in unit tests).
 * @param cloudProjectNumber The Google Cloud project number the app is linked to in the Play Console, or null when the SDK
 *                           has none (the Firebase project number of the app, which is the project the backend decodes with).
 */
internal class PlayIntegrityStandardProvider(
    private val source: IntegrityTokenSource,
    private val cloudProjectNumber: () -> Long?,
) {

    private val lock = Mutex()
    private var prepared: IntegrityTokenSource.TokenProvider? = null

    /**
     * A Play Integrity token whose `requestHash` is [requestHash].
     *
     * @throws AttestationUnavailableException when this device or app cannot get a token now.
     */
    suspend fun token(requestHash: String): String {
        try {
            return provider().token(requestHash)
        } catch (e: IntegrityException) {
            if (e.failure != IntegrityFailure.PROVIDER_INVALID) throw unavailable(e)
        }
        // The provider expired: drop it, prepare again, ask once more.
        lock.withLock { prepared = null }
        try {
            return provider().token(requestHash)
        } catch (e: IntegrityException) {
            throw unavailable(e)
        }
    }

    /**
     * Prepares the token provider if it is not prepared. Nothing is sent to the Espresso Notify API.
     *
     * @throws AttestationUnavailableException when this device or app cannot get a token now.
     */
    suspend fun ensurePrepared() {
        try {
            provider()
        } catch (e: IntegrityException) {
            throw unavailable(e)
        }
    }

    /** Prepares the provider in the background so the first [token] does not wait for it. Never throws; a failure is tried again later. */
    fun warmUp(scope: CoroutineScope) {
        scope.launch {
            try {
                provider()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                EspressoLogger.sdkLog(LogLevel.INFO, "PlayIntegrity", "the token provider could not be prepared yet")
            }
        }
    }

    private suspend fun provider(): IntegrityTokenSource.TokenProvider = lock.withLock {
        prepared?.let { return@withLock it }
        val number = cloudProjectNumber()
            ?: throw AttestationUnavailableException(AttestationUnavailableException.CODE_CLOUD_PROJECT_MISSING, "the app has no Google Cloud project number (set up Firebase in the app)")
        source.prepare(number).also { prepared = it }
    }

    private fun unavailable(e: IntegrityException): AttestationUnavailableException = AttestationUnavailableException(
        code = if (e.failure == IntegrityFailure.CLOUD_PROJECT_INVALID) {
            AttestationUnavailableException.CODE_CLOUD_PROJECT_MISSING
        } else {
            AttestationUnavailableException.CODE_PLAY_INTEGRITY_UNAVAILABLE
        },
        message = "Google Play gave no token (${e.detail})",
        cause = e,
    )
}
