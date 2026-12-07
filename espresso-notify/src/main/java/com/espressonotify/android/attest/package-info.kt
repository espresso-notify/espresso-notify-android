/**
 * Device attestation — Play Integrity standard requests for `EspressoNotify.attest()`.
 *
 * [PlayIntegrityStandardProvider] keeps the prepared token provider of Google Play and asks it for a token whose `requestHash`
 * binds the token to the backend challenge and the device id. [AttestationUnavailableException] is the typed error of a device
 * that cannot attest.
 */
package com.espressonotify.android.attest
