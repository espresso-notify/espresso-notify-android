package com.espressonotify.android.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.RequestSigner
import okhttp3.Request
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID

// =============================================================================
// Pure helper functions — internal so tests can call them directly (AND-23 / #837)
// =============================================================================

/**
 * URL-escapes a string using Go's `url.QueryEscape` rules — NOT `java.net.URLEncoder`.
 *
 * Key differences from `java.net.URLEncoder`:
 *  - `~` is left unescaped (RFC 3986 unreserved character); URLEncoder encodes it as `%7E`.
 *  - `*` is percent-encoded as `%2A`; URLEncoder leaves it raw.
 *  - `(` and `)` are percent-encoded; URLEncoder leaves them raw.
 *
 * Unreserved set (pass-through): `A-Z a-z 0-9 - _ . ~`
 * Space → `'+'`
 * Everything else → `%XX` (uppercase hex, per byte of the UTF-8 encoding)
 */
internal fun goQueryEscape(s: String): String {
    if (s.isEmpty()) return s
    val sb = StringBuilder(s.length)
    for (ch in s) {
        when {
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
            ch == '-' || ch == '_' || ch == '.' || ch == '~' -> sb.append(ch)
            ch == ' ' -> sb.append('+')
            else -> {
                // Multi-byte UTF-8 characters are encoded byte-by-byte
                for (b in ch.toString().toByteArray(Charsets.UTF_8)) {
                    sb.append('%')
                    sb.append("%02X".format(b.toInt() and 0xff))
                }
            }
        }
    }
    return sb.toString()
}

/**
 * Builds the sorted query string from a raw URL query component, byte-exact with Go's
 * `url.Values.Encode()` output.
 *
 * Algorithm (mirrors Go `url.ParseQuery` then `url.Values.Encode`):
 *  1. Parse `query` into `key → [value…]` pairs, URL-decoding each (`+` → space, `%XX` → byte).
 *  2. Sort keys bytewise (ASCII code point order, which matches byte order for ASCII keys).
 *  3. For each key, sort values bytewise.
 *  4. Re-encode keys and values with [goQueryEscape].
 *  5. Join as `k=v&k=v2&k2=v3`.
 *
 * Empty input → empty string (never `"?"`).
 */
internal fun buildSortedQuery(query: String): String {
    if (query.isEmpty()) return ""

    val params = linkedMapOf<String, MutableList<String>>()
    for (pair in query.split("&")) {
        if (pair.isEmpty()) continue
        val eq = pair.indexOf('=')
        val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
        val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
        val key = rawQueryDecode(rawKey)
        val value = rawQueryDecode(rawVal)
        params.getOrPut(key) { mutableListOf() }.add(value)
    }

    val sb = StringBuilder()
    for (key in params.keys.sorted()) {
        val encodedKey = goQueryEscape(key)
        for (value in params[key]!!.sorted()) {
            if (sb.isNotEmpty()) sb.append('&')
            sb.append(encodedKey).append('=').append(goQueryEscape(value))
        }
    }
    return sb.toString()
}

/**
 * Returns the lowercase hex SHA-256 digest of [input] (UTF-8 encoded).
 *
 * Empty string → `"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"`
 * (well-known hash of the zero-length byte sequence).
 */
internal fun sha256Hex(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val bytes = digest.digest(input.toByteArray(Charsets.UTF_8))
    return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/**
 * Builds the 7-line canonical request string that the client signs and the server verifies.
 *
 * Line order (joined with `'\n'`, no trailing newline):
 * ```
 * METHOD
 * PATH_VERBATIM      ← case-preserved, no query string
 * SORTED_QUERY       ← output of buildSortedQuery(); empty string if no query params
 * SHA256_HEX(body)   ← lowercase hex; empty body → SHA256("")
 * TS_UNIX_SECONDS    ← decimal, no padding
 * NONCE_UUID         ← lowercase UUID-4 string
 * DEVICE_ID
 * ```
 *
 * Both client and Go backend must produce bit-identical canonical strings for the same
 * inputs. This function is the authoritative client-side definition.
 */
internal fun buildCanonical(
    method: String,
    path: String,
    query: String,
    body: String,
    ts: Long,
    nonce: String,
    deviceId: String,
): String = buildString {
    append(method).append('\n')
    append(path).append('\n')
    append(buildSortedQuery(query)).append('\n')
    append(sha256Hex(body)).append('\n')
    append(ts).append('\n')
    append(nonce).append('\n')
    append(deviceId)
}

/**
 * Converts a DER-encoded ECDSA signature to IEEE P1363 format (`r || s`, 64 bytes for P-256).
 *
 * ### Why this is needed
 * Java's `SHA256withECDSA` produces ASN.1 DER output:
 * `30 <len>  02 <rLen> <r>  02 <sLen> <s>`
 * The Go backend (`SignatureVerificationMiddleware`) uses `ecdsa.VerifyASN1` which accepts
 * ASN.1 DER, **but** our backend implementation was written to expect IEEE P1363 (raw `r||s`).
 * This function converts DER → P1363 so signatures are accepted server-side.
 *
 * ### Algorithm
 * 1. Parse DER: skip `SEQUENCE` tag + length; read two `INTEGER` TLVs for r and s.
 * 2. Strip the possible leading `0x00` byte that DER adds to mark a positive integer
 *    whose high bit is set (e.g. `0x80..0xFF` first byte).
 * 3. Left-pad r and s each to exactly 32 bytes (P-256 scalar size).
 * 4. Concatenate: `r (32 bytes) || s (32 bytes)` = 64 bytes total.
 */
internal fun derToP1363(der: ByteArray): ByteArray {
    var i = 0
    check((der[i++].toInt() and 0xff) == 0x30) { "Expected SEQUENCE tag 0x30 at offset 0" }
    val (_, seqLenBytes) = readDerLen(der, i)
    i += seqLenBytes

    // Read r
    check((der[i++].toInt() and 0xff) == 0x02) { "Expected INTEGER tag 0x02 for r" }
    val (rLen, rLenBytes) = readDerLen(der, i)
    i += rLenBytes
    val rRaw = der.copyOfRange(i, i + rLen)
    i += rLen

    // Read s
    check((der[i++].toInt() and 0xff) == 0x02) { "Expected INTEGER tag 0x02 for s" }
    val (sLen, sLenBytes) = readDerLen(der, i)
    i += sLenBytes
    val sRaw = der.copyOfRange(i, i + sLen)

    // Strip leading zero bytes that DER prepends to encode positive integers with high bit set
    val r = rRaw.dropWhile { it == 0.toByte() }.toByteArray()
    val s = sRaw.dropWhile { it == 0.toByte() }.toByteArray()

    // Left-pad each component to exactly 32 bytes (P-256 scalar length)
    val out = ByteArray(64)
    r.copyInto(out, destinationOffset = 32 - r.size)
    s.copyInto(out, destinationOffset = 64 - s.size)
    return out
}

// =============================================================================
// Private file-level helpers
// =============================================================================

/**
 * Reads a DER-encoded length field at [offset] in [data].
 * Returns `(length, bytesConsumed)`.
 *
 * Short form: one byte, bit 7 clear → length in bits 6..0.
 * Long form:  one byte with bit 7 set, lower 7 bits = number of subsequent length bytes.
 */
private fun readDerLen(data: ByteArray, offset: Int): Pair<Int, Int> {
    val first = data[offset].toInt() and 0xff
    if (first and 0x80 == 0) return first to 1
    val extra = first and 0x7f
    var len = 0
    for (k in 1..extra) len = (len shl 8) or (data[offset + k].toInt() and 0xff)
    return len to (1 + extra)
}

/**
 * URL-decodes a query string component: `'+'` → `' '`, `'%XX'` → byte.
 * Mirrors Go's `url.QueryUnescape` semantics for query parameter parsing.
 */
private fun rawQueryDecode(s: String): String {
    if (s.isEmpty()) return s
    val sb = StringBuilder(s.length)
    var i = 0
    while (i < s.length) {
        when {
            s[i] == '+' -> { sb.append(' '); i++ }
            s[i] == '%' && i + 2 < s.length -> {
                val code = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (code != null) { sb.append(code.toChar()); i += 3 }
                else { sb.append('%'); i++ }
            }
            else -> { sb.append(s[i]); i++ }
        }
    }
    return sb.toString()
}

// =============================================================================
// KeystoreRequestSigner
// =============================================================================

/**
 * A request that needs a signature could not be signed. It is an [java.io.IOException] so the offline queue treats it as a
 * failure that can pass (it keeps the event and tries again later) and never as a refusal of the server. The message names no
 * key, id or request.
 */
internal class SigningUnavailableException(reason: String, cause: Throwable?) :
    java.io.IOException("[espresso-notify] request signing unavailable: $reason", cause)

private const val KEY_ALIAS = "espresso_signing_key"
private const val KEYSTORE_PROVIDER = "AndroidKeyStore"

/**
 * Deletes the signing key of the Android Keystore, so the next signature or `getPublicKeyBase64` makes a new one.
 *
 * Called when the server confirmed the erase of the device (AD-298): it deleted the public key it held for the device id, and a
 * new device starts with a key of its own. Best-effort and never throws: a Keystore that cannot be opened has no key to drop.
 */
internal fun deleteSigningKey() {
    runCatching { KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }.deleteEntry(KEY_ALIAS) }
}

/**
 * [RequestSigner] backed by the Android Keystore — ECDSA P-256 / SHA-256 (AND-23 / #837).
 *
 * ### Key lifecycle
 *  - Alias: `"espresso_signing_key"` in `"AndroidKeyStore"`.
 *  - Algorithm: EC secp256r1, PURPOSE_SIGN, DIGEST_SHA256.
 *  - StrongBox (API 28+) attempted first; on [android.security.keystore.StrongBoxUnavailableException]
 *    falls back to TEE-backed key.
 *  - `setUserAuthenticationRequired` is intentionally **not** set — the SDK must be able to
 *    sign requests in background tasks, Services, and offline scenarios without user presence.
 *  - Idempotent: if a key with [KEY_ALIAS] already exists it is reused; a new one is only
 *    generated when the alias is absent.
 *
 * ### Signing flow
 *  1. Exemption: `/v1/attest/` paths return early without signing. The register is signed: on the first run the key is made
 *     before the request, its public key travels in the body and the server checks that first register against it.
 *  2. Generate timestamp (seconds) and UUID nonce.
 *  3. Build 7-line [buildCanonical] string.
 *  4. Sign with `SHA256withECDSA` (produces DER output).
 *  5. Convert DER → P1363 via [derToP1363] (backend only accepts P1363).
 *  6. Base64-encode (NO_WRAP) and inject five X-KM-* headers.
 *
 * ### SPKI export (for device registration)
 *  [getPublicKeyBase64] returns the X.509 SubjectPublicKeyInfo (SPKI) DER encoding of the
 *  EC public key, base64-encoded without line wraps. The backend stores this and uses it to
 *  verify all subsequent signed requests.
 *
 * ### Fails closed
 *  A request that needs a signature and cannot get one (no key, a failure of the Keystore or of the signature) is **not sent
 *  unsigned**: [sign] throws [SigningUnavailableException], an [java.io.IOException], so the foreground call fails and the
 *  queue keeps the event for a later try. An unsigned request would only be refused by a project that requires signing
 *  (NSDK-04 AC6, NSDK-07 AC1). The register is the one exception: when it cannot be signed it goes unsigned, so a device
 *  with no usable key still registers (React Native does the same).
 *
 * @param store    [SecureStore] — reserved for future per-key metadata; not actively written.
 * @param deviceId The device identifier now, read at each signature: sent in `X-KM-Device-Id` and included in the
 *                 canonical string. It is the id the token was registered with (a signer that kept the id it first read would
 *                 not follow an erase that makes a new one, and the server refuses a signer that is not the token's device).
 * @param privateKeyProvider The signing key. Defaults to the key of the Android Keystore; a unit test, which has no Keystore,
 *                 gives a software key.
 * @param publicKeyProvider The public half of [privateKeyProvider]'s key, for the same tests.
 */
internal class KeystoreRequestSigner(
    @Suppress("UnusedPrivateProperty")
    private val store: SecureStore,
    private val deviceId: () -> String,
    private val privateKeyProvider: (() -> PrivateKey?)? = null,
    private val publicKeyProvider: (() -> PublicKey?)? = null,
) : RequestSigner {

    /** Paths that are never signed: the attestation handshake. */
    private val exemptPrefixes = listOf("/v1/attest/")

    override fun sign(
        method: String,
        path: String,
        query: String,
        body: String,
        builder: Request.Builder,
    ) {
        // Exemption: the server does not verify signatures on these endpoints
        if (exemptPrefixes.any { path.startsWith(it) }) return

        try {
            addSignature(method, path, query, body, builder)
        } catch (e: SigningUnavailableException) {
            // Fail closed, except for the register: with no usable key the device still registers, unsigned.
            if (path != EspressoApi.REGISTER) throw e
            EspressoLogger.sdkLog(LogLevel.WARN, "RequestSigner", "the register could not be signed and goes unsigned (${EspressoLogger.describe(e.cause ?: e)})")
        }
    }

    /** Signs the request and adds the five `X-KM-*` headers; throws [SigningUnavailableException] and adds none when it cannot. */
    private fun addSignature(method: String, path: String, query: String, body: String, builder: Request.Builder) {
        // Fail closed: a request that must be signed is never sent without the signature.
        val privateKey = getOrCreatePrivateKey() ?: throw SigningUnavailableException("the signing key is not available", null)
        try {
            val id = deviceId()
            val ts = System.currentTimeMillis() / 1000
            val nonce = UUID.randomUUID().toString()
            val canonical = buildCanonical(method, path, query, body, ts, nonce, id)

            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initSign(privateKey)
            sig.update(canonical.toByteArray(Charsets.UTF_8))
            val derBytes = sig.sign()
            val p1363 = derToP1363(derBytes)
            val sigBase64 = Base64.encodeToString(p1363, Base64.NO_WRAP)

            builder.header("X-KM-Device-Id", id)
            builder.header("X-KM-Timestamp", ts.toString())
            builder.header("X-KM-Nonce", nonce)
            builder.header("X-KM-Signature", sigBase64)
            builder.header("X-KM-Sig-Alg", "ES256")
        } catch (t: Throwable) {
            throw SigningUnavailableException("the request could not be signed", t)
        }
    }

    /**
     * Returns the base64-encoded SPKI of the signing public key.
     *
     * Generates the key pair if it does not yet exist. The returned value is the X.509
     * SubjectPublicKeyInfo (SPKI) DER encoding base64'd without line wraps — this is what
     * the backend stores in `push_tokens.signing_public_key` and uses for all subsequent
     * signature verifications.
     *
     * @throws IllegalStateException if the Keystore is unavailable or key generation fails.
     */
    fun getPublicKeyBase64(): String {
        publicKeyProvider?.let { provide ->
            val key = checkNotNull(provide()) { "[espresso-notify] signing key unavailable" }
            return Base64.encodeToString(key.encoded, Base64.NO_WRAP)
        }
        ensureKey()
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val cert = ks.getCertificate(KEY_ALIAS)
            ?: throw IllegalStateException("[espresso-notify] signing key unavailable after generation")
        // ECPublicKey.encoded returns X.509 SubjectPublicKeyInfo DER (SPKI) for EC keys
        return Base64.encodeToString(cert.publicKey.encoded, Base64.NO_WRAP)
    }

    // ─── Private key management ─────────────────────────────────────────────────

    private fun getOrCreatePrivateKey(): java.security.PrivateKey? = runCatching {
        privateKeyProvider?.let { return@runCatching it() }
        ensureKey()
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        ks.getKey(KEY_ALIAS, null) as? java.security.PrivateKey
    }.getOrNull()

    /**
     * Idempotent: generates the EC key pair if [KEY_ALIAS] is absent.
     *
     * Attempts StrongBox (hardware security module) on API 28+. On
     * [android.security.keystore.StrongBoxUnavailableException] falls back to TEE-backed generation.
     */
    private fun ensureKey() {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (ks.containsAlias(KEY_ALIAS)) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                @Suppress("NewApi")
                generateKey(buildSpec(strongBox = true))
                return
            } catch (e: Exception) {
                @Suppress("NewApi")
                if (e !is android.security.keystore.StrongBoxUnavailableException) throw e
                // StrongBox not available on this device → fall through to TEE
            }
        }
        generateKey(buildSpec(strongBox = false))
    }

    private fun buildSpec(strongBox: Boolean): KeyGenParameterSpec {
        val builder = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
        if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("NewApi")
            builder.setIsStrongBoxBacked(true)
        }
        return builder.build()
    }

    private fun generateKey(spec: KeyGenParameterSpec) {
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE_PROVIDER)
        kpg.initialize(spec)
        kpg.generateKeyPair()
    }
}
