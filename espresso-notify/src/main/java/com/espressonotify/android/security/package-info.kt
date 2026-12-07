/**
 * Security package — certificate pinning and request signing.
 *
 * [Pinning] (AND-20 / #834): OkHttp CertificatePinner + Network Security Config.
 * Request signing (#813 / AND-23 / #837): ECDSA P-256 header seam (X-KM-Device-Id,
 *   X-KM-Timestamp, X-KM-Nonce, X-KM-Signature, X-KM-Sig-Alg).
 * Device attestation lives in the `attest` package (Play Integrity standard requests, NSDK-07 AC5).
 *
 * Implementation added in AND-20..AND-23 (#834–#838).
 */
package com.espressonotify.android.security
