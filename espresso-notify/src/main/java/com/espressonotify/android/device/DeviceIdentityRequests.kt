package com.espressonotify.android.device

import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.EspressoHttpException
import com.espressonotify.android.transport.Transport
import org.json.JSONObject

/**
 * The erasure request of a device: `DELETE /v1/devices` (GDPR Art.17, LGPD Art.18-VI), NSDK-03 AC8 and NSDK-06 AC3.
 *
 * ### Body
 * The backend reads `push_token`, `device_id` and `identity_token` (`project_token_controller.go`). The push token and the
 * device id are sent when the device has them; the identity token is the signed token of the user behind the device, for a
 * project that verifies identities. It is the one the app gives, else the one the SDK kept for the user; an expired one is
 * renewed once and the request is sent again once.
 *
 * ### A device the server does not know
 * The server answers 404 when nothing matches: the device is already gone from its side (an earlier erase whose answer got
 * lost, a token the server reaped). The user asked for the data to go, so [forget] counts that as done and the caller still
 * clears the local data; any other failure surfaces, because the data may still be on the server.
 */
internal object DeviceIdentityRequests {

    /** The JSON body of the erasure: only the fields the device has. */
    fun forgetBody(pushToken: String?, deviceId: String?, identityToken: String?): String {
        val root = JSONObject()
        if (!pushToken.isNullOrEmpty()) root.put("push_token", pushToken)
        if (!deviceId.isNullOrEmpty()) root.put("device_id", deviceId)
        if (!identityToken.isNullOrEmpty()) root.put("identity_token", identityToken)
        return root.toString()
    }

    /**
     * Asks the server to erase the device of [store] (its token and device id) and returns when the server has, or when it
     * says it does not know the device (404).
     *
     * @param identityToken The token the app gives; else the one kept for the user.
     * @param externalId    The user the token is for; else the identified one. Pass it to renew the token after an app restart
     *                      that left no identified user.
     * @param renewal       Renews an expired token once; the running SDK passes the shared one.
     * @throws EspressoHttpException for any other non-2xx answer (the data may still be on the server).
     */
    suspend fun forget(
        transport: Transport,
        store: SecureStore,
        identityToken: String?,
        externalId: String? = null,
        renewal: IdentityTokenRenewal = IdentityTokenRenewal.create(null, store),
    ) {
        val pushToken = store.get(DeviceRegistrar.KEY_PUSH_TOKEN)
        val deviceId = store.get(DeviceInfoCollector.KEY_DEVICE_ID)
        val user = externalId?.takeIf { it.isNotEmpty() } ?: store.get(DeviceIdentityManager.KEY_EXTERNAL_ID)
        try {
            renewal.run(user, identityToken) { sent ->
                val body = forgetBody(pushToken = pushToken, deviceId = deviceId, identityToken = sent)
                transport.delete(path = EspressoApi.FORGET_DEVICE, bodyJson = body, op = "forgetDevice", throwOnError = true)
            }
        } catch (e: EspressoHttpException) {
            if (e.status != 404) throw e
            EspressoLogger.sdkLog(LogLevel.INFO, "DeviceIdentityRequests", "the server does not know this device, clearing it locally")
        }
    }
}
