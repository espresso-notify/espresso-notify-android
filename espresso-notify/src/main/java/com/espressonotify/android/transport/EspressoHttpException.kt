package com.espressonotify.android.transport

/**
 * The API answered a request with a status outside 2xx (NSDK-03 AC12). Callers branch on [status] and [code] instead of
 * reading the message.
 *
 * It stays an [IllegalStateException], the type these calls have always thrown, so code that catches that keeps working.
 *
 * @property status          The HTTP status of the answer.
 * @property code            The `code` of the JSON body, else its `error`; null when the body has neither or is not JSON,
 *                           such as `identity_verification_failed`, `unknown_device` or `rate_limited`.
 * @property retryAfterSeconds The seconds the `Retry-After` header asks to wait (a number of seconds, or an HTTP date turned
 *                           into the seconds until it); null when the answer has no usable header.
 * @property path            The request path, without its query string.
 *
 * Two answers have a subclass of their own, so a caller can catch them without reading [code] (NPA-56):
 * [SignatureDeviceMismatchException] for 403 `signature_device_mismatch` and [UnknownSigningKeyException] for 401
 * `unknown_signing_key`. Every other answer, those codes under another status included, is this class.
 */
public open class EspressoHttpException(
    public val status: Int,
    public val code: String?,
    public val retryAfterSeconds: Long?,
    public val path: String,
    message: String = "[espresso-notify] HTTP $status — $path",
) : IllegalStateException(message)

/**
 * The server answered 403 `signature_device_mismatch`: the push token is held by another device id (a reinstall or a restore
 * gave this install a new id for a token the server still ties to the old one), so the request was refused and nothing was
 * written. `register` and every signed call throw it. It is never retried, because the same request gets the same answer; the
 * SDK logs one warning with the code. Remove the old device in the dashboard, or erase it with the secret key
 * (`DELETE /v1/devices`), and the next register is accepted.
 *
 * It is an [EspressoHttpException] with [EspressoHttpException.status] 403 and [EspressoHttpException.code]
 * `signature_device_mismatch`, so a caller that catches that type keeps working. Any other 403 stays the generic type.
 */
public class SignatureDeviceMismatchException internal constructor(
    retryAfterSeconds: Long?,
    path: String,
    message: String = "[espresso-notify] request refused: HTTP 403: $SIGNATURE_DEVICE_MISMATCH_CODE — $path",
) : EspressoHttpException(403, SIGNATURE_DEVICE_MISMATCH_CODE, retryAfterSeconds, path, message)

/**
 * The server answered 401 `unknown_signing_key`: it holds no signing key for the device id of the request (the device was
 * erased on the server, or the key never reached it), so the signed request was refused. It is never retried; the SDK logs one
 * warning with the code.
 *
 * It is an [EspressoHttpException] with [EspressoHttpException.status] 401 and [EspressoHttpException.code]
 * `unknown_signing_key`, so a caller that catches that type keeps working. Any other 401 stays the generic type.
 */
public class UnknownSigningKeyException internal constructor(
    retryAfterSeconds: Long?,
    path: String,
    message: String = "[espresso-notify] request refused: HTTP 401: $UNKNOWN_SIGNING_KEY_CODE — $path",
) : EspressoHttpException(401, UNKNOWN_SIGNING_KEY_CODE, retryAfterSeconds, path, message)

/** The server code of a 403 whose push token another device id holds. */
internal const val SIGNATURE_DEVICE_MISMATCH_CODE = "signature_device_mismatch"

/** The server code of a 401 for a device id with no stored signing key. */
internal const val UNKNOWN_SIGNING_KEY_CODE = "unknown_signing_key"
