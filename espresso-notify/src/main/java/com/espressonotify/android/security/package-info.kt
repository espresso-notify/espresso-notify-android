/**
 * Security package — certificate pinning and request signing.
 *
 * [Pinning]: OkHttp CertificatePinner + Network Security Config.
 * Request signing: ECDSA P-256 header seam (X-KM-Device-Id,
 *   X-KM-Timestamp, X-KM-Nonce, X-KM-Signature, X-KM-Sig-Alg).
 * Device attestation lives in the `attest` package (Play Integrity standard requests).
 */
package com.espressonotify.android.security
