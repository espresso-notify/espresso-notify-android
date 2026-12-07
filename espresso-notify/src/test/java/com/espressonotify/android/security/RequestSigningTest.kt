package com.espressonotify.android.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for the pure crypto / canonical helpers used by [KeystoreRequestSigner]
 * (AND-23 / #837).
 *
 * All helpers under test are pure JVM — no Android Keystore access, no Robolectric required.
 * The functions are marked `internal` in `KeystoreRequestSigner.kt` so this same-module test
 * can reach them directly.
 *
 * RS-1   derToP1363_knownVector               — known DER → 64-byte P1363 r||s
 * RS-2   goQueryEscape_space                  — ' ' → '+'
 * RS-3   goQueryEscape_tilde_unescaped        — '~' stays '~'
 * RS-4   goQueryEscape_star_escaped           — '*' → '%2A' (differs from java.net.URLEncoder)
 * RS-5   buildSortedQuery_multipleKeys_byteOrder — keys sorted by ASCII/byte value
 * RS-6   buildSortedQuery_empty               — "" → ""
 * RS-7   sha256Hex_emptyBody                  — SHA256("") NIST constant
 * RS-8   sha256Hex_knownInput                 — SHA256("abc") NIST FIPS 180-4 test vector
 * RS-9   buildCanonical_includes7Lines        — exactly 7 newline-separated fields
 * RS-10  pathNotLowercased                    — canonical preserves path casing verbatim
 */
class RequestSigningTest {

    // ─── RS-1: DER → P1363 (IEEE P1363) conversion ─────────────────────────────

    /**
     * Constructs a known DER-encoded ECDSA signature with 32-byte r and s (first bytes < 0x80
     * so DER does not prepend a leading 0x00 padding byte) and verifies the P1363 output is
     * exactly 64 bytes with the correct r and s halves.
     *
     * DER layout: `30 44  02 20 <r32>  02 20 <s32>`
     */
    @Test
    fun `RS-1 derToP1363 known vector produces 64 bytes with correct r and s`() {
        val r = ByteArray(32) { (it + 1).toByte() }   // 0x01 … 0x20
        val s = ByteArray(32) { (it + 33).toByte() }  // 0x21 … 0x40

        // Build DER: 30 44 | 02 20 <r> | 02 20 <s>
        val der = byteArrayOf(0x30, 0x44, 0x02, 0x20) + r + byteArrayOf(0x02, 0x20) + s

        val p1363 = derToP1363(der)

        assertEquals("P1363 must be exactly 64 bytes", 64, p1363.size)
        assertArrayEquals("First 32 bytes must equal r", r, p1363.copyOfRange(0, 32))
        assertArrayEquals("Last 32 bytes must equal s", s, p1363.copyOfRange(32, 64))
    }

    /**
     * Verifies that a DER signature where both r and s have a leading 0x00 padding byte
     * (high-bit set in the raw value) is correctly stripped to 32-byte P1363 components.
     *
     * DER layout: `30 46  02 21 00 <r31>  02 21 00 <s31>`
     */
    @Test
    fun `RS-1b derToP1363 strips leading zero bytes from DER r and s`() {
        // r and s values with high bit set → DER prepends 0x00
        val rVal = ByteArray(31) { (it + 1).toByte() }.also { it[0] = 0xFF.toByte() }
        val sVal = ByteArray(31) { (it + 1).toByte() }.also { it[0] = 0x80.toByte() }

        // DER: 02 21 00 <rVal>  (33 bytes per INTEGER)
        // SEQUENCE total: 2*33 = 66 bytes → 30 42
        // Each INTEGER TLV: 02 20 00 <31bytes> = 35 bytes; two INTEGERs = 70 bytes.
        // SEQUENCE: 30 46 <70 bytes>
        val der = byteArrayOf(0x30, 0x46) +
            byteArrayOf(0x02, 0x20, 0x00) + rVal +
            byteArrayOf(0x02, 0x20, 0x00) + sVal

        val p1363 = derToP1363(der)

        assertEquals("P1363 must be 64 bytes even with DER leading-zero padding", 64, p1363.size)
        // After stripping the leading 0x00, rVal (31 bytes) should be left-padded to 32 bytes
        val expectedR = ByteArray(32).also { rVal.copyInto(it, 1) }
        val expectedS = ByteArray(32).also { sVal.copyInto(it, 1) }
        assertArrayEquals("First 32 bytes must match r after stripping leading zero", expectedR, p1363.copyOfRange(0, 32))
        assertArrayEquals("Last 32 bytes must match s after stripping leading zero", expectedS, p1363.copyOfRange(32, 64))
    }

    // ─── RS-2: goQueryEscape — space → '+' ──────────────────────────────────────

    @Test
    fun `RS-2 goQueryEscape encodes space as plus sign`() {
        assertEquals("+", goQueryEscape(" "))
        assertEquals("hello+world", goQueryEscape("hello world"))
    }

    // ─── RS-3: goQueryEscape — tilde is unreserved ──────────────────────────────

    @Test
    fun `RS-3 goQueryEscape leaves tilde unescaped`() {
        // '~' is in the RFC 3986 unreserved set; Go url.QueryEscape does not encode it.
        // java.net.URLEncoder encodes it as %7E — this test guards against that regression.
        assertEquals("~", goQueryEscape("~"))
        assertEquals("a~b", goQueryEscape("a~b"))
    }

    // ─── RS-4: goQueryEscape — star is percent-encoded ──────────────────────────

    @Test
    fun `RS-4 goQueryEscape encodes asterisk as %2A`() {
        // '*' must be encoded. java.net.URLEncoder leaves '*' raw — this is the key divergence
        // that requires the custom goQueryEscape implementation.
        assertEquals("%2A", goQueryEscape("*"))
        assertEquals("a%2Ab", goQueryEscape("a*b"))
    }

    // ─── RS-5: buildSortedQuery — keys sorted in bytewise order ─────────────────

    @Test
    fun `RS-5 buildSortedQuery sorts multiple keys in bytewise ASCII order`() {
        // Bytewise order: 'Z' (0x5A) < 'a' (0x61) < 'b' (0x62)
        // This differs from locale-insensitive alphabetical order where 'Z' > 'z'.
        val input = "b=beta&a=alpha&Z=zulu"
        val result = buildSortedQuery(input)
        assertEquals("Z=zulu&a=alpha&b=beta", result)
    }

    @Test
    fun `RS-5b buildSortedQuery sorts multiple values for the same key`() {
        val input = "k=c&k=a&k=b"
        val result = buildSortedQuery(input)
        assertEquals("k=a&k=b&k=c", result)
    }

    // ─── RS-6: buildSortedQuery — empty string ───────────────────────────────────

    @Test
    fun `RS-6 buildSortedQuery with empty input returns empty string`() {
        assertEquals("", buildSortedQuery(""))
    }

    // ─── RS-7: SHA-256 of empty string ──────────────────────────────────────────

    @Test
    fun `RS-7 sha256Hex of empty string returns NIST well-known constant`() {
        // SHA-256("") = e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
        // This is the hash of the zero-length byte sequence, used for GET requests
        // and any POST with an empty body.
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256Hex(""),
        )
    }

    // ─── RS-8: SHA-256 of "abc" (NIST FIPS 180-4 test vector) ───────────────────

    @Test
    fun `RS-8 sha256Hex of abc returns correct SHA-256 digest`() {
        // SHA-256("abc") verified via Python3 hashlib.sha256(b"abc").hexdigest()
        // and cross-checked against the second NIST FIPS 180-4 example B.2 vector
        // (the "abcdbcd..." vector which Python also matches correctly).
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc"),
        )
    }

    // ─── RS-9: buildCanonical — exactly 7 newline-separated fields ───────────────

    @Test
    fun `RS-9 buildCanonical produces exactly 7 newline-separated fields`() {
        val canonical = buildCanonical(
            method = "POST",
            path = "/v1/devices/identify",
            query = "",
            body = """{"external_id":"user-1"}""",
            ts = 1700000000L,
            nonce = "a1b2c3d4-e5f6-7890-abcd-ef1234567890",
            deviceId = "device-uuid-abcdef",
        )
        val parts = canonical.split("\n")
        assertEquals("Canonical string must have exactly 7 fields separated by newlines", 7, parts.size)
    }

    @Test
    fun `RS-9b buildCanonical fields are in the correct order`() {
        val ts = 1700000000L
        val nonce = "00000000-1111-2222-3333-444444444444"
        val deviceId = "my-device-id"
        val body = """{"foo":"bar"}"""

        val canonical = buildCanonical(
            method = "DELETE",
            path = "/v1/devices",
            query = "a=1&b=2",
            body = body,
            ts = ts,
            nonce = nonce,
            deviceId = deviceId,
        )
        val parts = canonical.split("\n")

        assertEquals("Field 0 (method)", "DELETE", parts[0])
        assertEquals("Field 1 (path)", "/v1/devices", parts[1])
        assertEquals("Field 2 (sorted query)", "a=1&b=2", parts[2])
        assertEquals("Field 3 (body hash)", sha256Hex(body), parts[3])
        assertEquals("Field 4 (timestamp)", ts.toString(), parts[4])
        assertEquals("Field 5 (nonce)", nonce, parts[5])
        assertEquals("Field 6 (device_id)", deviceId, parts[6])
    }

    // ─── RS-10: path case preservation ──────────────────────────────────────────

    @Test
    fun `RS-10 buildCanonical preserves path case verbatim`() {
        // The server uses raw URL.Path (not lowercased). The canonical string must
        // preserve the path exactly — even mixed-case paths must not be lowercased.
        val canonical = buildCanonical(
            method = "GET",
            path = "/V1/Devices/Register",  // deliberately mixed case
            query = "",
            body = "",
            ts = 1_700_000_000L,
            nonce = "00000000-0000-0000-0000-000000000000",
            deviceId = "test-device",
        )
        val parts = canonical.split("\n")
        assertEquals("Path must be preserved verbatim (case-sensitive)", "/V1/Devices/Register", parts[1])
    }
}

// feature: security.request-signing
