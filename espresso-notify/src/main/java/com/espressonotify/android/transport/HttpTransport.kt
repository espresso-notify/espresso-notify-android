package com.espressonotify.android.transport

import com.espressonotify.android.BuildConfig
import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.LogLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * OkHttp-based [Transport] implementation (#818 / AND-4).
 *
 * ### Auth
 * Every request carries `Authorization: Bearer <projectId>` (the canonical form
 * the API accepts). X-Project-Token is the fallback and
 * is intentionally not sent.
 *
 * ### Throw vs silent
 * Controlled per-call via [throwOnError]:
 *  - true  → [EspressoHttpException] on any non-2xx (format: `[espresso-notify] <op> failed: HTTP <code>`)
 *  - false → returns the raw status code; never throws on HTTP errors
 *
 * ### Request signing seam
 * If a [RequestSigner] is supplied, [RequestSigner.sign] is called before the call is
 * dispatched so the signer can inject X-KM-* headers. The signer is invoked on every
 * method including GET — `SignatureVerificationMiddleware` (`main.go`) applies to
 * ALL /v1 requests except /v1/attest/challenge,verify. The register is signed too, with
 * the key its body carries.
 *
 * ### JSON field naming
 * This class sends whatever [bodyJson] string it receives. Callers are responsible for
 * using the correct field names per-endpoint:
 *  - camelCase `pushToken`: register, identify, unregister, session
 *  - snake_case `push_token`: metadata (PUT), lifecycle
 *  All other fields are always snake_case.
 *
 * @param baseUrl   Base URL including scheme + host (no trailing slash), e.g.
 *                  `"https://api.espressonotify.com"`. Defaults to [BuildConfig.DEFAULT_API_URL].
 * @param projectId Public key (`pk_...`). Sent verbatim in `Authorization: Bearer`.
 * @param client    [OkHttpClient] instance — injected so callers can configure TLS pinning (AND-20).
 * @param clientSource Gives the client for each request; the SDK passes the shared pinning client, which is rebuilt when the
 *                  pins change. Without it every request uses [client].
 * @param signer    Optional [RequestSigner] for projects with `require_signing = true` (#813 / AND-23).
 */
internal class HttpTransport(
    private val baseUrl: String,
    private val projectId: String,
    private val client: OkHttpClient,
    private val signer: RequestSigner? = null,
    private val clientSource: (() -> OkHttpClient)? = null,
) : Transport {

    /**
     * The client of this request: the one [clientSource] gives when the transport was built over the shared client (so a
     * pin set installed after `initialize` is used by the next request, NV-38), else the one it was given.
     */
    private fun httpClient(): OkHttpClient = clientSource?.invoke() ?: client

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val userAgent = "espresso-android/${BuildConfig.SDK_VERSION}"
    private val sdkHeader = "android/${EspressoNotify.version}"

    // -------------------------------------------------------------------------
    // Transport implementation
    // -------------------------------------------------------------------------

    override suspend fun post(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(baseUrl + path)
                .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                .header("Authorization", "Bearer $projectId")
                .header("User-Agent", userAgent)
            .header("X-Espresso-SDK", sdkHeader)

            signer?.sign("POST", path, query = "", body = bodyJson, builder = builder)

            executeAndCheck(builder.build(), op, throwOnError)
        }

    override suspend fun put(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(baseUrl + path)
                .put(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                .header("Authorization", "Bearer $projectId")
                .header("User-Agent", userAgent)
            .header("X-Espresso-SDK", sdkHeader)

            signer?.sign("PUT", path, query = "", body = bodyJson, builder = builder)

            executeAndCheck(builder.build(), op, throwOnError)
        }

    override suspend fun get(path: String, op: String): Pair<Int, String?> =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(baseUrl + path)
                .get()
                .header("Authorization", "Bearer $projectId")
                .header("User-Agent", userAgent)
            .header("X-Espresso-SDK", sdkHeader)

            // GET is signed when signing is active — SignatureVerificationMiddleware
            // applies to ALL /v1 routes including GET (main.go).
            signer?.sign("GET", path, query = "", body = "", builder = builder)

            httpClient().newCall(builder.build()).awaitResponse().use { resp ->
                resp.code to resp.body?.string()
            }
        }

    override suspend fun delete(path: String, bodyJson: String, op: String, throwOnError: Boolean): Int =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(baseUrl + path)
                .delete(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                .header("Authorization", "Bearer $projectId")
                .header("User-Agent", userAgent)
            .header("X-Espresso-SDK", sdkHeader)

            signer?.sign("DELETE", path, query = "", body = bodyJson, builder = builder)

            executeAndCheck(builder.build(), op, throwOnError)
        }

    override suspend fun postForBody(
        path: String,
        bodyJson: String,
        op: String,
        throwOnError: Boolean,
    ): Pair<Int, String?> = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(baseUrl + path)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("Authorization", "Bearer $projectId")
            .header("User-Agent", userAgent)
            .header("X-Espresso-SDK", sdkHeader)

        signer?.sign("POST", path, query = "", body = bodyJson, builder = builder)

        httpClient().newCall(builder.build()).awaitResponse().use { resp ->
            if (throwOnError && !resp.isSuccessful) throw httpError(op, resp)
            resp.code to resp.body?.string()
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    /**
     * Executes [request] via OkHttp's async [Call.enqueue] wrapped in a
     * [suspendCancellableCoroutine], then checks the response code.
     *
     * Error format (CONTRACT.md): `[espresso-notify] <op> failed: HTTP <status>: <statusText> — <path>`
     * Example: `[espresso-notify] register failed: HTTP 401: Unauthorized — /v1/devices/register`
     *
     * @throws EspressoHttpException if [throwOnError] is true and the response is non-2xx.
     */
    private suspend fun executeAndCheck(
        request: Request,
        op: String,
        throwOnError: Boolean,
    ): Int = httpClient().newCall(request).awaitResponse().use { resp ->
        if (throwOnError && !resp.isSuccessful) throw httpError(op, resp)
        resp.code
    }

    /**
     * Formats the canonical contract error message.
     *
     * Format (CONTRACT.md): `[espresso-notify] <op> failed: HTTP <code>: <statusText> — <path>`
     * Example: `[espresso-notify] register failed: HTTP 401: Unauthorized — /v1/devices/register`
     *
     * Centralised here so both [executeAndCheck] and [postForBody] produce identical messages.
     */
    private fun buildErrorMessage(op: String, code: Int, statusText: String, path: String): String =
        "[espresso-notify] $op failed: HTTP $code: $statusText — $path"

    /**
     * The typed error of a non-2xx answer: its status, the `code` (else the `error`) of a JSON body, the `Retry-After`
     * seconds and the path without the query string. The message never carries the body.
     *
     * 403 `signature_device_mismatch` and 401 `unknown_signing_key` become their own subclasses (NPA-56) and log one
     * fixed-code warning; every other answer, those codes under another status included, is the generic type.
     */
    private fun httpError(op: String, resp: Response): EspressoHttpException {
        val path = resp.request.url.encodedPath
        val statusText = resp.message.ifEmpty { "Error" }
        val code = readErrorCode(runCatching { resp.peekBody(MAX_ERROR_BODY_BYTES).string() }.getOrDefault(""))
        val retryAfter = parseRetryAfter(resp.header("Retry-After"))
        if (resp.code == 403 && code == SIGNATURE_DEVICE_MISMATCH_CODE) {
            EspressoLogger.sdkLog(LogLevel.WARN, LOG_TAG, SIGNATURE_DEVICE_MISMATCH_WARNING)
            return SignatureDeviceMismatchException(retryAfter, path, buildErrorMessage(op, resp.code, statusText, path))
        }
        if (resp.code == 401 && code == UNKNOWN_SIGNING_KEY_CODE) {
            EspressoLogger.sdkLog(LogLevel.WARN, LOG_TAG, UNKNOWN_SIGNING_KEY_WARNING)
            return UnknownSigningKeyException(retryAfter, path, buildErrorMessage(op, resp.code, statusText, path))
        }
        return EspressoHttpException(
            status = resp.code,
            code = code,
            retryAfterSeconds = retryAfter,
            path = path,
            message = buildErrorMessage(op, resp.code, statusText, path),
        )
    }
}

// -------------------------------------------------------------------------
// OkHttp coroutine extension
// -------------------------------------------------------------------------

/**
 * Suspends until the [Call] completes, bridging OkHttp's [Callback] API into
 * a Kotlin coroutine. Cancellation removes the call from OkHttp's queue/dispatch.
 */
private suspend fun Call.awaitResponse(): Response =
    suspendCancellableCoroutine { cont ->
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                cont.resume(response)
            }

            override fun onFailure(call: Call, e: IOException) {
                cont.resumeWithException(e)
            }
        })

        cont.invokeOnCancellation { cancel() }
    }

private const val LOG_TAG = "Transport"

/** The one line logged for a 403 `signature_device_mismatch`. Fixed text: no path, id, token or key. */
internal const val SIGNATURE_DEVICE_MISMATCH_WARNING =
    "signature_device_mismatch: the server holds this push token for another device id, so the request was refused and is not retried. " +
        "Remove that device in the dashboard or erase it with your secret key."

/** The one line logged for a 401 `unknown_signing_key`. Fixed text: no path, id, token or key. */
internal const val UNKNOWN_SIGNING_KEY_WARNING =
    "unknown_signing_key: the server holds no signing key for this device id, so the request was refused and is not retried."

/** How much of an error body is read to find its `code`. */
private const val MAX_ERROR_BODY_BYTES = 64L * 1024

/** The `code` (else the `error`) of a JSON error body; null when the body is empty, not JSON, or has neither. */
internal fun readErrorCode(bodyText: String): String? = try {
    val body = JSONObject(bodyText)
    body.optString("code").ifEmpty { body.optString("error") }.ifEmpty { null }
} catch (_: Exception) {
    null
}

/**
 * The seconds a `Retry-After` header asks to wait: a number of seconds, or an HTTP date turned into the seconds until it.
 * Null when the header is missing or is neither.
 */
internal fun parseRetryAfter(raw: String?, nowMillis: Long = System.currentTimeMillis()): Long? {
    val value = raw?.trim().orEmpty()
    if (Regex("""\d{1,9}""").matches(value)) return value.toLong()
    if (value.any { it.isLetter() }) {
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        val whenMillis = runCatching { format.parse(value)?.time }.getOrNull() ?: return null
        return maxOf(0L, (whenMillis - nowMillis + 999) / 1000)
    }
    return null
}
