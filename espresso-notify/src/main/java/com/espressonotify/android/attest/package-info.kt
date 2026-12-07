/**
 * Device attestation — Play Integrity standard requests for `EspressoNotify.attest()` (NSDK-07 AC5).
 *
 * [PlayIntegrityStandardProvider] keeps the prepared token provider of Google Play and asks it for a token whose `requestHash`
 * binds the token to the backend challenge and the device id. [AttestationUnavailableException] is the typed error of a device
 * that cannot attest (NSDK-07 AC6).
 */
package com.espressonotify.android.attest
