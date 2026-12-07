package com.espressonotify.android.core

import com.espressonotify.android.attest.AttestationResult
import com.espressonotify.android.attest.PlayIntegrityStandardProvider
import com.espressonotify.android.device.DeviceRegistrar
import com.espressonotify.android.security.sha256Hex
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.Transport
import org.json.JSONObject

/**
 * `EspressoNotify.attest()` (NSDK-07 AC5): proves to the backend that this is the genuine app on a genuine device.
 *
 *  1. The token provider of Google Play is prepared (nothing is sent to the API yet, so a device that cannot attest fails here
 *     with [com.espressonotify.android.attest.AttestationUnavailableException], NSDK-07 AC6).
 *  2. `POST /v1/attest/challenge` with the `device_id` in the body issues a single-use challenge bound to this device.
 *  3. Play Integrity gives a standard token whose `requestHash` is the lowercase hex SHA-256 of the challenge, a line feed and
 *     the device id (the contract fixture `attest_play_integrity_request_hash` fixes it).
 *  4. `POST /v1/attest/verify` with `provider: "play-integrity-standard"` flags the device attested. The project's
 *     `attestation_mode` then decides what a device that failed meets: `soft` accepts its identity calls and flags them,
 *     `hard` refuses them.
 *
 * Both routes are exempt from request signing. The call **throws** on every failure like the other mutation-class calls
 * (typed [com.espressonotify.android.transport.EspressoHttpException] for an answer of the server), and sends nothing while the
 * SDK is disabled or waits for consent. The device must be registered first: the backend flags the signing key the register
 * created and answers 409 `device_not_registered` otherwise.
 *
 * @param deviceId     The device id now, the one the token was registered with.
 * @param checkAllowed Throws when the SDK is disabled or waits for consent; takes the name of the operation.
 */
internal class AttestationApi(
    private val transport: Transport,
    private val store: SecureStore,
    private val provider: PlayIntegrityStandardProvider,
    private val deviceId: () -> String,
    private val checkAllowed: (String) -> Unit,
) {

    /** @return what the server answered to the verification. @throws on any failure. */
    suspend fun attest(): AttestationResult {
        checkAllowed("attest")
        check(!store.get(DeviceRegistrar.KEY_PUSH_TOKEN).isNullOrEmpty()) {
            "[espresso-notify] device not registered — call EspressoNotify.devices.register() before attest()"
        }

        provider.ensurePrepared()

        val id = deviceId()
        val challengeBody = JSONObject().put("device_id", id).toString()
        val (_, answer) = transport.postForBody(EspressoApi.ATTEST_CHALLENGE, challengeBody, op = "attest", throwOnError = true)
        val challenge = runCatching { JSONObject(answer.orEmpty()).getString("challenge") }.getOrNull()
        check(!challenge.isNullOrEmpty()) { "[espresso-notify] attest: the server gave no challenge" }

        val token = provider.token(requestHash(challenge, id))

        val body = JSONObject()
            .put("device_id", id)
            .put("provider", PROVIDER)
            .put("challenge", challenge)
            .put("attestation", token)
            .toString()
        val (_, verified) = transport.postForBody(EspressoApi.ATTEST_VERIFY, body, op = "attest", throwOnError = true)
        val json = runCatching { JSONObject(verified.orEmpty()) }.getOrNull()
        return AttestationResult(
            attested = json?.optBoolean("attested", true) ?: true,
            environment = json?.optString("environment")?.takeIf { it.isNotEmpty() },
        )
    }

    internal companion object {
        /** The `provider` the backend knows the Play Integrity standard request by. */
        const val PROVIDER = "play-integrity-standard"

        /** The `requestHash` of a standard request: lowercase hex SHA-256 over the UTF-8 bytes of challenge, a line feed, device id. */
        fun requestHash(challenge: String, deviceId: String): String = sha256Hex("$challenge\n$deviceId")
    }
}
