package com.espressonotify.android.transport

/**
 * Canonical route map for all /v1/... endpoints consumed by the SDK.
 *
 * Matches the routes of the public API reference.
 *
 * ⚠️  JSON field naming is NOT uniform across endpoints — it is per-endpoint:
 *  - camelCase `pushToken`: register, identify, unregister, session
 *  - snake_case `push_token`: metadata (PUT), lifecycle
 *  All other fields are always snake_case.
 *
 * Callers must serialize the correct key per endpoint (see AND-6 / AND-7).
 *
 * Do NOT use [TRACK_WEB] — it is a public endpoint for web push service workers,
 * has no project token, and must never be called from native SDKs.
 */
internal object EspressoApi {

    // ------------------------------------------------------------------
    // Device endpoints
    // ------------------------------------------------------------------

    /** POST — bootstrap; upserts the push token row. Not attestation-gated. */
    const val REGISTER = "/v1/devices/register"

    /** POST — links the device to a named user. Attestation-gated. */
    const val IDENTIFY = "/v1/devices/identify"

    /** POST — anonymizes the device (sets user_id = NULL). Attestation-gated. */
    const val UNREGISTER = "/v1/devices/unregister"

    /** PUT — replaces stored device metadata. Attestation-gated. */
    const val METADATA = "/v1/devices/metadata"

    /** POST — records a token lifecycle change. Silent best-effort. */
    const val LIFECYCLE = "/v1/devices/lifecycle"

    /**
     * DELETE — GDPR Art.17 right-to-erasure. Hard-deletes push token row(s).
     * Throws on any non-2xx (erasure failures must surface to the caller).
     * Attestation-gated and NOT exempt from SignatureVerificationMiddleware.
     */
    const val FORGET_DEVICE = "/v1/devices"

    // ------------------------------------------------------------------
    // Notification endpoints
    // ------------------------------------------------------------------

    /** POST — records a notification event (204 on success). Silent best-effort. */
    const val TRACK = "/v1/notifications/track"

    /** POST — records up to 20 delivery events of one device in one request (answers 200 with a result per event). */
    const val TRACK_BATCH = "/v1/notifications/track/batch"

    /** POST — reads the notification preferences (category opt-outs) of the user of the device. The body names the user and the token. */
    const val PREFERENCES_QUERY = "/v1/preferences/query"

    /** POST — writes the notification preferences of the user of the device (up to 50 per call). */
    const val PREFERENCES = "/v1/preferences"

    /** GET — fetches notification categories for interactive action registration. Silent best-effort. */
    const val CATEGORIES = "/v1/notifications/categories"

    // ------------------------------------------------------------------
    // Forbidden / managed internally — not called from SDK business logic
    // ------------------------------------------------------------------

    // FORBIDDEN: /v1/notifications/track-web is a public endpoint for Web Push
    // service workers (no project token). It must never be called from native SDKs.

    /** POST — issues a single-use challenge for `EspressoNotify.attest()`. Exempt from request signing. */
    const val ATTEST_CHALLENGE = "/v1/attest/challenge"

    /** POST — verifies a Play Integrity standard token against the challenge. Exempt from request signing. */
    const val ATTEST_VERIFY = "/v1/attest/verify"
}
