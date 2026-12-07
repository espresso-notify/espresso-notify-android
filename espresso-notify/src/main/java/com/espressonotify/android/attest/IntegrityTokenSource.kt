package com.espressonotify.android.attest

/**
 * The seam between [PlayIntegrityStandardProvider] and Google Play (a unit test has no Play services, so it gives a fake):
 * [prepare] warms a token provider for a Google Cloud project, and the provider turns a `requestHash` into a token.
 */
internal interface IntegrityTokenSource {

    /** Prepares a token provider for [cloudProjectNumber]. @throws IntegrityException when Google Play refuses. */
    suspend fun prepare(cloudProjectNumber: Long): TokenProvider

    /** A prepared provider of Play Integrity standard tokens. */
    interface TokenProvider {
        /** A token whose `requestHash` is [requestHash]. @throws IntegrityException when Google Play refuses. */
        suspend fun token(requestHash: String): String
    }
}

/** Why Google Play gave no token. */
internal enum class IntegrityFailure {
    /** The device cannot give a token now: no Play Store or services, too old, no network, throttled. */
    UNAVAILABLE,

    /** Google refused the Google Cloud project number. */
    CLOUD_PROJECT_INVALID,

    /** The prepared provider expired or was invalidated: prepare again and ask once more. */
    PROVIDER_INVALID,
}

/** A refusal of Google Play; [detail] is the numeric error code, never a token. */
internal class IntegrityException(val failure: IntegrityFailure, val detail: String, cause: Throwable? = null) :
    Exception("play integrity: ${failure.name.lowercase()} ($detail)", cause)
