package com.espressonotify.android.security

import okhttp3.CertificatePinner
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Unit tests for [EspressoPinning] (AND-20 / #834).
 *
 * Acceptance criteria:
 *  1. Non-empty pins → configure installs a pinner; hasPinning() == true
 *  2. Empty pins    → configure does not throw; hasPinning() == false (default-trust)
 *  3. Malformed pin → configure() does NOT throw; falls back to default-trust
 *  4. enableEspressoPinning / disablePinning never throw regardless of args
 *  5. After disablePinning() → hasPinning() == false
 *  6. Pin with "sha256/" prefix → normalised (no double prefix) without crash
 *  7. Multiple configure() calls → new OkHttpClient each time (assertNotSame)
 *  8. hasPinning() reflects state correctly
 *  9. CertificatePinner is structurally wired when pins are non-empty; absent when disabled
 * 10. current() always returns a non-null OkHttpClient
 */
class EspressoPinningTest {

    @Before
    fun setUp() {
        // Reset to default-trust state before each test
        EspressoPinning.disablePinning()
    }

    @After
    fun tearDown() {
        EspressoPinning.disablePinning()
    }

    // ========== 1. Non-empty pins → pinner installed, hasPinning=true ==========

    @Test
    fun `configure with non-empty pins updates the client and sets hasPinning`() {
        val before = EspressoPinning.current()
        EspressoPinning.configure(
            pins = listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
            host = "api.espressonotify.com",
        )
        val after = EspressoPinning.current()
        assertNotSame("configure() must rebuild the OkHttpClient", before, after)
        assertTrue("hasPinning must be true after configure with pins", EspressoPinning.hasPinning())
    }

    // ========== 2. Empty pins → default-trust, no throw ==========

    @Test
    fun `configure with empty pins does not throw and uses default trust`() {
        try {
            EspressoPinning.configure(pins = emptyList(), host = "api.espressonotify.com")
        } catch (t: Throwable) {
            fail("configure() must not throw for empty pins — got ${t::class.simpleName}: ${t.message}")
        }
        assertFalse("hasPinning must be false for empty pin list", EspressoPinning.hasPinning())
    }

    // ========== 3. Malformed pin → no throw, fallback to default-trust ==========

    @Test
    fun `configure with malformed pin does not throw`() {
        try {
            EspressoPinning.configure(
                pins = listOf("not-valid-base64!!"),
                host = "api.espressonotify.com",
            )
        } catch (t: Throwable) {
            fail("configure() must NEVER throw even for malformed pins — got ${t::class.simpleName}: ${t.message}")
        }
    }

    @Test
    fun `configure with malformed pin gives non-null client`() {
        EspressoPinning.configure(
            pins = listOf("!!!invalid!!!"),
            host = "api.espressonotify.com",
        )
        assertNotNull("current() must be non-null even after malformed pins", EspressoPinning.current())
    }

    // ========== 4. enableEspressoPinning / disablePinning never throw ==========

    @Test
    fun `enableEspressoPinning never throws`() {
        try {
            EspressoPinning.enableEspressoPinning(
                pins = listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
                host = "api.espressonotify.com",
            )
        } catch (t: Throwable) {
            fail("enableEspressoPinning must NEVER throw — got ${t::class.simpleName}: ${t.message}")
        }
    }

    @Test
    fun `enableEspressoPinning with empty list never throws`() {
        try {
            EspressoPinning.enableEspressoPinning(pins = emptyList(), host = "api.espressonotify.com")
        } catch (t: Throwable) {
            fail("enableEspressoPinning with empty list must NEVER throw — got ${t::class.simpleName}: ${t.message}")
        }
    }

    @Test
    fun `disablePinning never throws and is idempotent`() {
        try {
            EspressoPinning.disablePinning()
            EspressoPinning.disablePinning()
        } catch (t: Throwable) {
            fail("disablePinning must NEVER throw — got ${t::class.simpleName}: ${t.message}")
        }
    }

    @Test
    fun `enableEspressoPinning with malformed pins never throws`() {
        try {
            EspressoPinning.enableEspressoPinning(
                pins = listOf("!!!invalid!!!"),
                host = "host.example.com",
            )
        } catch (t: Throwable) {
            fail("enableEspressoPinning must NEVER throw for malformed pins — got ${t::class.simpleName}: ${t.message}")
        }
    }

    // ========== 5. After disablePinning → hasPinning false ==========

    @Test
    fun `disablePinning clears pinning state`() {
        EspressoPinning.enableEspressoPinning(
            pins = listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
            host = "api.espressonotify.com",
        )
        assertTrue("should have pinning after enable", EspressoPinning.hasPinning())
        EspressoPinning.disablePinning()
        assertFalse("hasPinning must be false after disablePinning", EspressoPinning.hasPinning())
    }

    // ========== 6. sha256/ prefix normalisation ==========

    @Test
    fun `pin with sha256 prefix is normalised without crash`() {
        try {
            EspressoPinning.configure(
                pins = listOf("sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
                host = "api.espressonotify.com",
            )
        } catch (t: Throwable) {
            fail("sha256/-prefixed pin must NOT crash configure() — got ${t::class.simpleName}: ${t.message}")
        }
        assertTrue("hasPinning must be true after configure with sha256/-prefixed pin", EspressoPinning.hasPinning())
    }

    // ========== 7. Repeated configure → new client each time ==========

    @Test
    fun `repeated configure calls produce new client instances`() {
        EspressoPinning.configure(
            pins = listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
            host = "api.espressonotify.com",
        )
        val first = EspressoPinning.current()

        EspressoPinning.configure(
            pins = listOf("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="),
            host = "api.espressonotify.com",
        )
        val second = EspressoPinning.current()

        assertNotSame("Each configure() call must produce a new OkHttpClient", first, second)
    }

    // ========== 8. hasPinning reflects state ==========

    @Test
    fun `hasPinning is false initially after disablePinning`() {
        EspressoPinning.disablePinning()
        assertFalse(EspressoPinning.hasPinning())
    }

    @Test
    fun `hasPinning is true after enableEspressoPinning with valid pins`() {
        EspressoPinning.enableEspressoPinning(
            pins = listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
            host = "api.espressonotify.com",
        )
        assertTrue(EspressoPinning.hasPinning())
    }

    @Test
    fun `hasPinning is false after enableEspressoPinning with empty list`() {
        EspressoPinning.enableEspressoPinning(pins = emptyList(), host = "api.espressonotify.com")
        assertFalse(EspressoPinning.hasPinning())
    }

    // ========== 9. CertificatePinner structurally wired / absent ==========
    //
    // OkHttp's SSLPeerUnverifiedException fires at TLS handshake time — cannot reproduce
    // that without a real TLS server (okhttp-tls not on classpath). Instead we verify the
    // structural contract: a non-empty pin set installs a non-default CertificatePinner on
    // the shared client; disablePinning reverts it to the default empty pinner. This is the
    // unit-level proxy for "wrong pin → SSLPeerUnverifiedException on real call".

    @Test
    fun `non-empty pin set produces client with non-default CertificatePinner`() {
        val pin = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val host = "api.espressonotify.com"

        EspressoPinning.configure(pins = listOf(pin), host = host)
        val pinnedClient = EspressoPinning.current()

        val defaultPinnerStr = OkHttpClient().certificatePinner.toString()
        val actualPinnerStr = pinnedClient.certificatePinner.toString()

        assertFalse(
            "Pinned client must NOT have the default (empty) CertificatePinner but got: $actualPinnerStr",
            actualPinnerStr == defaultPinnerStr,
        )
    }

    @Test
    fun `disablePinning reverts client to default CertificatePinner`() {
        EspressoPinning.configure(
            pins = listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
            host = "api.espressonotify.com",
        )
        EspressoPinning.disablePinning()

        val afterDisable = EspressoPinning.current()
        val defaultPinnerStr = OkHttpClient().certificatePinner.toString()
        val actualPinnerStr = afterDisable.certificatePinner.toString()

        assertEquals(
            "After disablePinning, client must have the default (empty) CertificatePinner",
            defaultPinnerStr,
            actualPinnerStr,
        )
    }

    @Test
    fun `CertificatePinner builder with wrong pin configured — direct OkHttp contract test`() {
        // Verify that OkHttp accepts the sha256/-prefixed pin at configuration time
        // (it validates format; malformed inputs might throw here, but valid base64 is accepted).
        val pin = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val pinner = CertificatePinner.Builder().add("api.espressonotify.com", pin).build()
        val client = OkHttpClient.Builder().certificatePinner(pinner).build()

        // A connection to a real TLS server with this wrong pin would throw
        // SSLPeerUnverifiedException during the handshake. We can only confirm here that the
        // client was built correctly and the pinner is not the default one.
        val defaultPinnerStr = OkHttpClient().certificatePinner.toString()
        assertFalse(
            "Client with explicit CertificatePinner must differ from default",
            client.certificatePinner.toString() == defaultPinnerStr,
        )
    }

    // ========== 10. current() always returns non-null ==========

    @Test
    fun `current returns non-null client in all states`() {
        assertNotNull("current() before configure", EspressoPinning.current())

        EspressoPinning.enableEspressoPinning(
            pins = listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
            host = "api.espressonotify.com",
        )
        assertNotNull("current() after enable", EspressoPinning.current())

        EspressoPinning.disablePinning()
        assertNotNull("current() after disable", EspressoPinning.current())
    }

    // ========== configure == enableEspressoPinning aliases ==========

    @Test
    fun `configure and enableEspressoPinning both set hasPinning true for non-empty pins`() {
        EspressoPinning.configure(
            pins = listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
            host = "api.espressonotify.com",
        )
        assertTrue("configure with pins -> hasPinning", EspressoPinning.hasPinning())

        EspressoPinning.disablePinning()

        EspressoPinning.enableEspressoPinning(
            pins = listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
            host = "api.espressonotify.com",
        )
        assertTrue("enableEspressoPinning with pins -> hasPinning", EspressoPinning.hasPinning())
    }

    // ========== 11. Real TLS pin enforcement (MockWebServer + self-signed cert) ==========
    //
    // Acceptance criterion of the SDK security spec:
    //   "Teste MockWebServer + cert self-signed: pin correto → 200; pin errado → SSLPeerUnverifiedException."
    //
    // Implementation notes:
    //  - PKCS12 keystore with a self-signed RSA cert for CN=localhost (generated once, embedded).
    //  - MockWebServer.useHttps() exposes a real TLS endpoint on localhost.
    //  - A trust-all X509TrustManager is used so the self-signed cert passes chain validation.
    //    CertificatePinner is then the sole gate: it checks SPKI-SHA256 after the handshake.
    //  - Correct pin (CORRECT_SPKI_PIN) → no SSLPeerUnverifiedException → OkHttp delivers 200.
    //  - Wrong pin → SSLPeerUnverifiedException thrown during the call.
    //
    // The PKCS12 and pin were generated via:
    //   keytool -genkeypair -alias test -keyalg RSA -keysize 2048 -validity 3650 \
    //     -keystore test-pinning.p12 -storetype PKCS12 -storepass changeit -dname "CN=localhost"
    //   keytool -exportcert ... | openssl x509 -pubkey | openssl pkey -pubin -outform DER \
    //     | openssl dgst -sha256 -binary | base64

    companion object {
        /**
         * SPKI SHA-256 pin for the embedded self-signed test certificate.
         * Re-generate with keytool + openssl if PKCS12_B64 is ever replaced.
         */
        private const val CORRECT_SPKI_PIN = "C1EFyWGrmJab1UgY23Ph8dx2LaZ438NxsAg4e1WAFtc="

        /**
         * A wrong pin (all-A base64) that will never match any real certificate.
         */
        private const val WRONG_SPKI_PIN = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

        /**
         * PKCS12 keystore (self-signed RSA 2048 cert, CN=localhost, valid 10 years).
         * Password: "changeit". Alias: "test".
         */
        @Suppress("MaxLineLength")
        private const val PKCS12_B64 =
            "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"

        /** Returns an [SSLContext] backed by the embedded self-signed keystore (server-side). */
        private fun serverSslContext(): SSLContext {
            val ks = KeyStore.getInstance("PKCS12")
            ks.load(Base64.getDecoder().decode(PKCS12_B64).inputStream(), "changeit".toCharArray())
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, "changeit".toCharArray())
            return SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, null)
            }
        }

        /**
         * Returns an [X509TrustManager] that trusts only the embedded self-signed test cert.
         *
         * Using a proper trust store (instead of a no-op trust-all) is necessary because
         * some JVM SSL providers (e.g. Conscrypt, used by Robolectric) do not populate
         * SSLSession.peerCertificates when the TrustManager's checkServerTrusted() is a
         * no-op — causing OkHttp's CertificatePinner to see an empty peer certificate chain.
         * A real TrustManagerFactory backed by the server's certificate ensures the TLS
         * handshake records the peer chain, so CertificatePinner can compare pins.
         */
        private fun selfSignedTrustManager(): X509TrustManager {
            val ks = KeyStore.getInstance("PKCS12")
            ks.load(Base64.getDecoder().decode(PKCS12_B64).inputStream(), "changeit".toCharArray())
            // Build a trust store containing only the self-signed cert (not the private key)
            val trustStore = KeyStore.getInstance(KeyStore.getDefaultType())
            trustStore.load(null, null)
            val cert = ks.getCertificate("test") as X509Certificate
            trustStore.setCertificateEntry("test", cert)
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(trustStore)
            return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        }

        /** An [SSLContext] that trusts the embedded self-signed cert — for the OkHttp client. */
        private fun selfSignedClientSslContext(): SSLContext {
            val tm = selfSignedTrustManager()
            return SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), null) }
        }
    }

    /**
     * TLS-11: Correct pin → connection succeeds (200).
     *
     * Spec: "pin correto → 200" (SDK_NATIVE_SECURITY.md:87, SDK_NATIVE_ANDROID_IMPLEMENTATION.md:1012).
     *
     * Uses MockWebServer over real TLS with a self-signed cert. An OkHttp client is
     * configured with a TrustManager that explicitly trusts the embedded self-signed cert
     * (so the TLS handshake records the peer certificate chain), plus the correct
     * SPKI-SHA256 CertificatePinner. The request must complete successfully with HTTP 200.
     *
     * Note: A no-op trust-all TrustManager cannot be used here because some JVM TLS
     * providers (including Conscrypt used by Robolectric) will not populate
     * SSLSession.peerCertificates when the TrustManager performs no real validation,
     * causing OkHttp's CertificatePinner to see an empty chain and reject the connection.
     */
    @Test
    fun `TLS-11 correct pin allows connection — real TLS handshake via MockWebServer`() {
        val server = MockWebServer()
        val serverSsl = serverSslContext()
        server.useHttps(serverSsl.socketFactory, false)
        server.start(InetAddress.getByName("localhost"), 0)

        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))

            val tm = selfSignedTrustManager()
            val clientSsl = selfSignedClientSslContext()
            val pinner = CertificatePinner.Builder()
                .add("localhost", "sha256/$CORRECT_SPKI_PIN")
                .build()

            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientSsl.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .certificatePinner(pinner)
                .build()

            val request = Request.Builder()
                .url(server.url("/v1/test"))
                .build()

            val response = client.newCall(request).execute()
            val code = response.use { it.code }

            assertEquals(
                "Correct pin must allow TLS connection — expected 200 but got $code",
                200,
                code,
            )
        } finally {
            server.shutdown()
        }
    }

    /**
     * TLS-12: Wrong pin → SSLPeerUnverifiedException.
     *
     * Spec: "pin errado → SSLPeerUnverifiedException" (SDK_NATIVE_SECURITY.md:87, SDK_NATIVE_ANDROID_IMPLEMENTATION.md:1012).
     *
     * Same setup as TLS-11, but the CertificatePinner is configured with a wrong
     * (all-zeros-base64) pin that will never match the server's SPKI. OkHttp must throw
     * [javax.net.ssl.SSLPeerUnverifiedException] during the TLS handshake.
     */
    @Test
    fun `TLS-12 wrong pin rejects connection with SSLPeerUnverifiedException — real TLS handshake via MockWebServer`() {
        val server = MockWebServer()
        val serverSsl = serverSslContext()
        server.useHttps(serverSsl.socketFactory, false)
        server.start(InetAddress.getByName("localhost"), 0)

        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("should not reach"))

            val tm = selfSignedTrustManager()
            val clientSsl = selfSignedClientSslContext()
            val pinner = CertificatePinner.Builder()
                .add("localhost", "sha256/$WRONG_SPKI_PIN")
                .build()

            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientSsl.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .certificatePinner(pinner)
                .build()

            val request = Request.Builder()
                .url(server.url("/v1/test"))
                .build()

            try {
                client.newCall(request).execute().close()
                fail(
                    "Expected SSLPeerUnverifiedException when pin does not match the server cert, " +
                        "but the request succeeded. This means CertificatePinner is not being enforced.",
                )
            } catch (e: javax.net.ssl.SSLPeerUnverifiedException) {
                // Expected: OkHttp's CertificatePinner threw because the server's SPKI
                // did not match the configured (wrong) pin. Contract satisfied.
                assertTrue(
                    "SSLPeerUnverifiedException must mention Certificate pinning but got: ${e.message}",
                    e.message?.contains("Certificate pinning failure") == true ||
                        e.message?.contains("pin") == true ||
                        e.message?.contains("sha256") == true,
                )
            } catch (e: java.io.IOException) {
                // Some JVM/OkHttp combinations wrap SSLPeerUnverifiedException in IOException.
                // Verify the cause is pin-related.
                val sslEx = generateSequence(e.cause) { it.cause }
                    .firstOrNull { it is javax.net.ssl.SSLPeerUnverifiedException }
                assertNotNull(
                    "Expected SSLPeerUnverifiedException (possibly wrapped in IOException) " +
                        "but got ${e::class.simpleName}: ${e.message}",
                    sslEx,
                )
            }
        } finally {
            server.shutdown()
        }
    }
}

/**
 * T67 / NPA-18: `includeSubdomains` pins the host and its subdomains, and the `requirePinning` guard accepts a subdomain only
 * when it is on.
 */
class EspressoPinningSubdomainTest {
    private val pin = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    private val host = "api.example.com"

    @After
    fun tearDown() {
        EspressoPinning.disablePinning()
    }

    private fun pinned(h: String): Boolean =
        EspressoPinning.current().certificatePinner.findMatchingPins(h).isNotEmpty()

    @Test
    fun `a subdomain is pinned when includeSubdomains is on`() {
        EspressoPinning.configure(listOf(pin), host, includeSubdomains = true)
        assertTrue(EspressoPinning.hasPinning())
        assertTrue("the host itself stays pinned", pinned(host))
        assertTrue(pinned("eu.$host"))
        assertTrue("any depth", pinned("a.b.$host"))
    }

    @Test
    fun `a subdomain is not pinned when includeSubdomains is off`() {
        EspressoPinning.configure(listOf(pin), host)
        assertTrue(pinned(host))
        assertFalse(pinned("eu.$host"))
    }

    @Test
    fun `a foreign host is never pinned`() {
        EspressoPinning.configure(listOf(pin), host, includeSubdomains = true)
        assertFalse(pinned("other.com"))
        assertFalse("a lookalike suffix is not a subdomain", pinned("evilapi.example.com"))
        assertFalse(pinned("api.example.com.evil.com"))
    }

    /** Sends a request for [hostName] through [guard]; every name resolves to the local mock server, which answers 200. */
    private fun refused(guard: PinningGuard, hostName: String): Boolean {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200))
        server.start()
        return try {
            val client = OkHttpClient.Builder()
                .dns(object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress()) })
                .addInterceptor(guard)
                .build()
            val request = Request.Builder().url("http://$hostName:${server.port}/v1/x").build()
            try {
                client.newCall(request).execute().close()
                false
            } catch (e: PinningNotActiveException) {
                true
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `the guard accepts a subdomain only with includeSubdomains`() {
        assertFalse(refused(PinningGuard({ true }, host, includeSubdomains = true), "eu.$host"))
        assertTrue(refused(PinningGuard({ true }, host, includeSubdomains = false), "eu.$host"))
        assertFalse(refused(PinningGuard({ true }, host, includeSubdomains = false), "$host"))
    }

    @Test
    fun `the guard refuses a foreign host and a lookalike suffix`() {
        assertTrue(refused(PinningGuard({ true }, host, includeSubdomains = true), "other.com"))
        assertTrue(refused(PinningGuard({ true }, host, includeSubdomains = true), "evilapi.example.com"))
        assertTrue(refused(PinningGuard({ true }, host, includeSubdomains = true), "api.example.com.evil.com"))
    }
}

// feature: security.pinning
