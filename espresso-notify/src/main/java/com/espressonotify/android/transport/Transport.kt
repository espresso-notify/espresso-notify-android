package com.espressonotify.android.transport

/**
 * Abstraction over HTTP communication. Injected into all API callers so tests can
 * swap in a fake / MockWebServer-backed implementation (D11 / AND-4 / AND-24).
 *
 * Method semantics match the SDK's throw-vs-silent contract (SH-5):
 *  - [throwOnError] = true  → mutation endpoint (register/identify/unregister/updateMetadata/forgetDevice)
 *  - [throwOnError] = false → silent best-effort endpoint (track*, session, lifecycle, categories)
 */
internal interface Transport {

    /**
     * Executes an HTTP POST to [path] with [bodyJson] as the request body.
     *
     * @param path         Server-relative path, e.g. "/v1/devices/register". Joined to baseUrl.
     * @param bodyJson     Pre-serialized JSON string to send as the request body.
     * @param op           Short operation name used in the error message, e.g. "register".
     * @param throwOnError When true, throws [EspressoHttpException] on any non-2xx response.
     * @return             HTTP status code.
     * @throws EspressoHttpException if [throwOnError] is true and the response is not successful.
     */
    suspend fun post(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int

    /**
     * Executes an HTTP PUT to [path] with [bodyJson] as the request body.
     *
     * @param throwOnError When true, throws [EspressoHttpException] on any non-2xx response.
     * @return             HTTP status code.
     */
    suspend fun put(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int

    /**
     * Executes an HTTP GET to [path].
     *
     * @return Pair of (statusCode, responseBody). Body is null or empty on 204/error.
     */
    suspend fun get(path: String, op: String): Pair<Int, String?>

    /**
     * Executes an HTTP DELETE to [path] with [bodyJson] as the request body.
     *
     * Used by the GDPR erasure endpoint (DELETE /v1/devices). Per the contract, DELETE
     * takes a JSON body identifying the device. Throws on non-2xx when [throwOnError]=true.
     *
     * @return HTTP status code (typically 204 on success).
     */
    suspend fun delete(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int

    /**
     * Executes an HTTP POST to [path] and returns both the status code and the response body.
     *
     * Used by endpoints that require parsing the response body (e.g. POST /v1/devices/register
     * which may return a `signing_secret` field that must be persisted immediately — AND-6/#820).
     *
     * Semantics:
     *  - If [throwOnError] is true and the response is non-2xx, throws [EspressoHttpException]
     *    with the standard `[espresso-notify] <op> failed: HTTP <code>` format.
     *  - On success, returns `(statusCode, responseBodyString)`. Body is null when empty/absent.
     *
     * @param path         Server-relative path, e.g. "/v1/devices/register".
     * @param bodyJson     Pre-serialized JSON request body.
     * @param op           Operation name for error messages (e.g. "register").
     * @param throwOnError When true, throws on any non-2xx response.
     * @return             Pair of (HTTP status code, response body string or null).
     */
    suspend fun postForBody(
        path: String,
        bodyJson: String,
        op: String,
        throwOnError: Boolean,
    ): Pair<Int, String?>
}
