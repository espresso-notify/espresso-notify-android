package com.espressonotify.android.attest

/**
 * What the server answered to a device attestation ([com.espressonotify.android.core.EspressoNotify.attest]).
 *
 * @property attested    `true` when the server verified the token and flagged the device as attested.
 * @property environment The environment the server reported for the proof (for Play Integrity the answer carries none), or `null`.
 */
public data class AttestationResult(
    val attested: Boolean,
    val environment: String? = null,
)
