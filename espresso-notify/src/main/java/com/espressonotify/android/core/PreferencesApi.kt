package com.espressonotify.android.core

import com.espressonotify.android.device.DeviceRegistrar
import com.espressonotify.android.device.IdentityTokenRenewal
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.Transport
import org.json.JSONArray
import org.json.JSONObject

/**
 * The notification preferences of the user of the device (NSDK-06 AC1, G-S7): which categories the user opted out of.
 *
 * `getPreferences` is `POST /v1/preferences/query` and `setPreferences` is `POST /v1/preferences`, with the two values in the
 * body (never in a URL, which proxies and logs keep). The server answers only for a device that is linked to that user, so the
 * device must have been identified (or registered with a user) first. Both calls are mutation-class (SH-5): they **throw** on any
 * failure, and they send nothing while the SDK is disabled or waits for consent.
 *
 * The rules are those of the React Native SDK (`sdk/src/index.ts`, `getPreferences` and `setPreferences`): up to
 * [MAX_PREFERENCE_ITEMS] preferences per call, each category identifier 1 to [MAX_CATEGORY_IDENTIFIER_BYTES] UTF-8 bytes, anything
 * else throws before the call.
 *
 * @param currentExternalId The external id of the last user linked to the device, used when the caller gives none.
 * @param checkAllowed      Throws when the SDK is disabled or waits for consent; takes the name of the operation.
 * @param identityTokens    Carries the identity token of the user and renews it once when the server says it expired.
 */
internal class PreferencesApi(
    private val transport: Transport,
    private val store: SecureStore,
    private val currentExternalId: () -> String?,
    private val checkAllowed: (String) -> Unit,
    private val identityTokens: IdentityTokenRenewal = IdentityTokenRenewal.create(null, store),
) {

    companion object {
        /** Preferences one `setPreferences` call carries. */
        const val MAX_PREFERENCE_ITEMS = 50

        /** The most UTF-8 bytes of a category identifier. */
        const val MAX_CATEGORY_IDENTIFIER_BYTES = 64
    }

    /** The preferences of the user as category identifier to `opted_out`. @throws on any failure. */
    suspend fun get(externalId: String?, identityToken: String? = null): Map<String, Boolean> {
        checkAllowed("getPreferences")
        val (id, token) = target("getPreferences", externalId)

        val (_, answer) = identityTokens.run(id, identityToken) { sent ->
            val body = JSONObject().put("external_id", id).put("push_token", token).apply { sent?.let { put("identity_token", it) } }.toString()
            transport.postForBody(EspressoApi.PREFERENCES_QUERY, body, op = "getPreferences", throwOnError = true)
        }

        val list = runCatching { JSONArray(answer.orEmpty()) }.getOrNull() ?: return emptyMap()
        val result = LinkedHashMap<String, Boolean>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            result[item.optString("category_identifier")] = item.optBoolean("opted_out", false)
        }
        return result
    }

    /** Writes [preferences] (category identifier to `opted_out`) and returns how many the server updated. @throws on any failure. */
    suspend fun set(preferences: Map<String, Boolean>, externalId: String?, identityToken: String? = null): Int {
        checkAllowed("setPreferences")
        require(preferences.isNotEmpty() && preferences.size <= MAX_PREFERENCE_ITEMS) {
            "[espresso-notify] setPreferences: 'preferences' must have 1 to $MAX_PREFERENCE_ITEMS items."
        }
        for (identifier in preferences.keys) {
            require(identifier.isNotBlank() && identifier.toByteArray(Charsets.UTF_8).size <= MAX_CATEGORY_IDENTIFIER_BYTES) {
                "[espresso-notify] setPreferences: each category identifier must be 1 to $MAX_CATEGORY_IDENTIFIER_BYTES bytes."
            }
        }
        val (id, token) = target("setPreferences", externalId)
        val items = JSONArray().apply {
            preferences.forEach { (identifier, optedOut) ->
                put(JSONObject().put("category_identifier", identifier).put("opted_out", optedOut))
            }
        }

        val (_, answer) = identityTokens.run(id, identityToken) { sent ->
            val body = JSONObject().put("external_id", id).put("push_token", token).put("preferences", items)
                .apply { sent?.let { put("identity_token", it) } }.toString()
            transport.postForBody(EspressoApi.PREFERENCES, body, op = "setPreferences", throwOnError = true)
        }

        return runCatching { JSONObject(answer.orEmpty()).getInt("updated") }.getOrDefault(preferences.size)
    }

    /** The external id and the push token a call is for; throws when either is missing. */
    private fun target(operation: String, externalId: String?): Pair<String, String> {
        val id = externalId?.takeIf { it.isNotEmpty() } ?: currentExternalId()
        check(!id.isNullOrEmpty()) {
            "[espresso-notify] $operation: an external id is required; pass one, or identify the device first with EspressoNotify.devices.identify()."
        }
        val token = store.get(DeviceRegistrar.KEY_PUSH_TOKEN)
        check(!token.isNullOrEmpty()) {
            "[espresso-notify] device not registered — call EspressoNotify.devices.register() before $operation()"
        }
        return id to token
    }
}
