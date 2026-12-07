package com.espressonotify.android.transport

import okhttp3.Request

/**
 * Seam for request signing (#813 / AND-23).
 *
 * When `require_signing = true` is set on a project, the backend's
 * `SignatureVerificationMiddleware` (`main.go`) requires all requests
 * (including GET) — except /v1/attest/challenge,verify —
 * to carry HMAC/ECDSA headers (`X-KM-Device-Id`, `X-KM-Timestamp`, `X-KM-Nonce`,
 * `X-KM-Signature`, `X-KM-Sig-Alg`).
 *
 * [HttpTransport] accepts an optional [RequestSigner]. If present, [sign] is called
 * before the OkHttp call so the signer can mutate the [Request.Builder] (add headers).
 * If null, no signing takes place (projects without `require_signing`).
 *
 * Implementation added in AND-23 (#836); this file is the seam placeholder for AND-4.
 */
internal fun interface RequestSigner {
    /**
     * Called before the request is dispatched. Implementations should add the
     * required signing headers to [builder].
     *
     * @param method  HTTP method string (e.g. "POST", "GET", "PUT", "DELETE").
     * @param path    Server-relative path (e.g. "/v1/devices/register").
     * @param query   Query string (empty string if none).
     * @param body    Request body JSON string (empty string for GET/DELETE-no-body).
     * @param builder [Request.Builder] to mutate with signing headers.
     */
    fun sign(
        method: String,
        path: String,
        query: String,
        body: String,
        builder: Request.Builder,
    )
}
