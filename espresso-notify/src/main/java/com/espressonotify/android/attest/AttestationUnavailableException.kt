package com.espressonotify.android.attest

/**
 * This device cannot attest now (NSDK-07 AC6): Google Play gave no Play Integrity token, or the SDK has no Google Cloud
 * project to ask it for. The request that follows is judged by the project's `attestation_mode`: `soft` accepts it and flags it
 * as unattested, `hard` refuses it. Thrown by `EspressoNotify.attest()` before anything is sent to the Espresso Notify API.
 *
 * @property code Why: [CODE_PLAY_INTEGRITY_UNAVAILABLE] (no Play Store or Play services, too old, no network, throttled or
 *                refused by Google) or [CODE_CLOUD_PROJECT_MISSING] (no Google Cloud project number: Firebase is not set up in
 *                the app, or Google refused the number). The message names no key or token.
 */
public class AttestationUnavailableException(
    public val code: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException("[espresso-notify] attestation unavailable ($code): $message", cause) {

    /** The values of [code]. */
    public companion object {
        /** Google Play cannot give a Play Integrity token on this device now. */
        public const val CODE_PLAY_INTEGRITY_UNAVAILABLE: String = "play_integrity_unavailable"

        /** The SDK has no valid Google Cloud project number to prepare the token provider with. */
        public const val CODE_CLOUD_PROJECT_MISSING: String = "cloud_project_missing"
    }
}
