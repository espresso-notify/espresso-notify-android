package com.espressonotify.android.device

import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.Transport
import org.json.JSONObject

// ---------------------------------------------------------------------------
// Response model
// ---------------------------------------------------------------------------

/**
 * Parsed response from POST /v1/devices/register.
 *
 * Per contract (SDK_NATIVE_CONTRACT.md SH-4 §1):
 *  - [success] is always `true` on a 200 response.
 *  - [id] is the internal push token row ID.
 *  - [userId] is the linked user ID (0 when anonymous).
 *  - [signingSecret] is present **only** when `signing_key_type: "hmac"` was sent in the request.
 *    It is a **hex-encoded** HMAC key (lowercase, `hex.EncodeToString`, `project_token_controller.go`)
 *    returned **exactly once** — the backend never returns it again.
 *    [DeviceRegistrar] persists it immediately in [SecureStore] under key [KEY_SIGNING_SECRET].
 *    Store and forward the value opaquely. Future signing components (AND-23) must hex-decode
 *    (NOT base64-decode) when deriving the actual HMAC key bytes.
 */
internal data class RegisterResponse(
    val success: Boolean,
    val id: Long,
    val userId: Long,
    val signingSecret: String?,
)

// ---------------------------------------------------------------------------
// DeviceRegistrar
// ---------------------------------------------------------------------------

/**
 * Implements `register()` — POST /v1/devices/register — for AND-6 (#820).
 *
 * ### Payload field naming (per backend json tags)
 * Register is one of the **four** endpoints that use **camelCase `pushToken`**
 * (backend: `project_token_controller.go`, `binding:"required"`).
 * All other fields use **snake_case**. Sending `push_token` here → HTTP 400.
 *
 * ### Provider
 * `provider` is sent only when non-empty. For Android, the default is `"fcm"`.
 * Omitting provider causes the backend to default to `"expo"`, which is never
 * delivered by `dispatchNativeTokens`. Always pass `"fcm"` for Android (D2).
 *
 * ### signing_secret
 * If the response contains a `signing_secret` field (present only when
 * `signing_key_type: "hmac"` was included in the request), it is persisted
 * immediately under [KEY_SIGNING_SECRET] before this function returns. The
 * backend does not retain the key in retrievable form after initial provisioning.
 *
 * ### Throw vs silent
 * Follows the "THROW on any failure" contract for identity/registration mutations
 * (SH-5). [Transport.postForBody] is called with `throwOnError = true`.
 *
 * @param transport HTTP transport — injected for testability (MockWebServer in tests).
 * @param store     Secure key-value store for persisting [signing_secret] and [push_token].
 */
internal class DeviceRegistrar(
    private val transport: Transport,
    private val store: SecureStore,
    private val sdkMarker: String = SDK_MARKER,
) {

    companion object {
        /** SecureStore key for the HMAC signing secret (returned once at provisioning). */
        internal const val KEY_SIGNING_SECRET = "signing_secret"

        /** SecureStore key for the last-seen FCM push token (needed by identify/unregister). */
        internal const val KEY_PUSH_TOKEN = "push_token"

        /**
         * The `sdk` field of the register body (NSDK-02 AC1). The backend stores it once per token and sends the data-only push
         * to the tokens that carry exactly this value; a token registered without it keeps the notification-block push.
         */
        internal const val SDK_MARKER = "android-native"

        /** The markers of the SDKs that wrap this one, by the name `EspressoConfig.wrapperSdk` takes. */
        internal val WRAPPER_MARKERS: Set<String> = setOf("flutter")

        /**
         * The `sdk` value for the wrapper the config names: the wrapper itself when this SDK knows it, [SDK_MARKER] for `null`
         * and for a name it does not know (the server would refuse that one with 400 `invalid_sdk`).
         */
        internal fun markerFor(wrapper: String?): String = if (wrapper != null && wrapper in WRAPPER_MARKERS) wrapper else SDK_MARKER

        /** The most bytes the server keeps in the metadata object (serialized); the merged object is checked against it. */
        internal const val MAX_METADATA_BYTES = 4096
    }

    /**
     * Registers the device with the Espresso backend.
     *
     * Builds the full JSON payload, POSTs to [EspressoApi.REGISTER] with
     * `throwOnError = true`, parses the 200 response body, and persists
     * [signing_secret] if present.
     *
     * @param pushToken       FCM device token. Sent as camelCase `pushToken` per contract.
     * @param deviceInfo      Auto-collected device metadata ([DeviceInfoCollector.collect]).
     * @param provider        Push provider; defaults to `"fcm"` for Android. Pass empty string
     *                        to omit (back-compat: omitted → `"expo"` default in DB).
     * @param userExternalId  Caller's user ID. When non-null, a nested `user` object is included.
     * @param userName        Display name. Included under `user` only when [userExternalId] is set.
     * @param metadata        The app's own key-value metadata. It is merged over the automatic fields (`locale`, `timezone`,
     *                        `app_version`, `os_version`): an app key wins over an automatic one, a `null` value removes the
     *                        key on the server. The merged object may hold at most 4096 bytes serialized; more throws
     *                        [IllegalArgumentException] before any request. Null sends the automatic fields only.
     * @param signingPublicKey Optional SPKI base64 for ECDSA-P256 signing (#813 / AND-23).
     * @param signingKeyType  `"ecdsa_p256"` or `"hmac"`. Only when [signingPublicKey] is present.
     * @param identityToken   The signed token that proves [userExternalId] belongs to whoever calls (the project's identity
     *                        verification), minted by the app's own backend. Sent as `identity_token` with a user only.
     * @param language       The language the app chose with `setLanguage`, sent as the top-level `language`. It is the only value that
     *                        field ever carries: without a choice the body has no `language` and the server fills it from
     *                        `metadata.locale`, which is the language of the device ([DeviceInfo.language]).
     *
     * @return [RegisterResponse] on success (HTTP 200).
     * @throws IllegalStateException on any non-2xx response
     *         (format: `"[espresso-notify] register failed: HTTP <code>: <text> — <path>"`).
     */
    suspend fun register(
        pushToken: String,
        deviceInfo: DeviceInfo,
        provider: String = "fcm",
        userExternalId: String? = null,
        userName: String? = null,
        metadata: Map<String, Any?>? = null,
        signingPublicKey: String? = null,
        signingKeyType: String? = null,
        identityToken: String? = null,
        language: String? = null,
    ): RegisterResponse {
        val bodyJson = buildRegisterJson(
            pushToken = pushToken,
            deviceInfo = deviceInfo,
            provider = provider,
            userExternalId = userExternalId,
            userName = userName,
            metadata = metadata,
            signingPublicKey = signingPublicKey,
            signingKeyType = signingKeyType,
            identityToken = identityToken,
            language = language,
        )

        // throwOnError = true — register MUST throw on any non-2xx (SH-5 contract).
        // postForBody is used (not post) so we can read signing_secret from the response body.
        // IO dispatch is owned by transport.postForBody — no outer withContext needed here.
        val (_, responseBody) = transport.postForBody(
            path = EspressoApi.REGISTER,
            bodyJson = bodyJson,
            op = "register",
            throwOnError = true,
        )

        // Parse response body. On a 200, body is always present per contract:
        //   {"success": true, "id": <uint>, "user_id": <uint>[, "signing_secret": "<hex string>"]}
        val response = parseRegisterResponse(responseBody)

        // Persist signing_secret SYNCHRONOUSLY — returned exactly once by the server and never
        // again. A process death between write and async flush loses the key permanently.
        // putCommit() blocks until disk commit completes (AND-20 spec §2).
        response.signingSecret?.let { secret ->
            store.putCommit(KEY_SIGNING_SECRET, secret)
        }

        // Persist the push token synchronously — it is the identity anchor for all subsequent
        // API calls (identify/unregister/track) and must survive a process death immediately
        // after registration.
        store.putCommit(KEY_PUSH_TOKEN, pushToken)

        return response
    }

    // ---------------------------------------------------------------------------
    // Private helpers
    // ---------------------------------------------------------------------------

    /**
     * Builds the JSON request body for POST /v1/devices/register.
     *
     * Field naming follows the backend's json tags exactly (verified in
     * `project_token_controller.go`):
     *  - `pushToken` — camelCase (binding:"required")
     *  - `platform`  — always `"android"`
     *  - `sdk`       — `"android-native"`, or the wrapper's marker (see [SDK_MARKER]); the SDK that wraps this one sends its own marker through `EspressoConfig.wrapperSdk`
     *  - `provider`  — only when non-empty (omit → DB defaults to `"expo"`)
     *  - `device_id`, `app_version`, `os_version`, `timezone`, `carrier` (when known) — snake_case
     *  - `device_brand`, `device_model` (when known) — the brand and the model of the device (device-model COLL-04)
     *  - `language`  — only the explicit choice of the app (`setLanguage`); the language of the device goes in `metadata.locale`
     *  - `user`      — nested object with `external_id` and optional `name`
     *  - `metadata`  — nested JSON object: `locale`, `timezone`, `app_version` (when known) and `os_version`, with the app's keys on top (PAR-06)
     *  - `signing_public_key`, `signing_key_type` — only when signing is active (#813)
     */
    private fun buildRegisterJson(
        pushToken: String,
        deviceInfo: DeviceInfo,
        provider: String,
        userExternalId: String?,
        userName: String?,
        metadata: Map<String, Any?>?,
        signingPublicKey: String?,
        signingKeyType: String?,
        identityToken: String?,
        language: String?,
    ): String {
        val root = JSONObject()

        // ⚠️ camelCase — binding:"required" at project_token_controller.go
        root.put("pushToken", pushToken)

        // Required: platform always "android" for this SDK
        root.put("platform", "android")

        // Which SDK registered this token: the backend sends android-native tokens the data-only push (NSDK-02 AC1).
        root.put("sdk", sdkMarker)

        // provider: send only when non-empty (omitting → backend defaults to "expo").
        // Android ALWAYS sends "fcm" so native tokens are dispatched by dispatchNativeTokens.
        if (provider.isNotEmpty()) {
            root.put("provider", provider)
        }

        // Device info fields — always snake_case
        root.put("device_id", deviceInfo.deviceId)
        deviceInfo.appVersion?.let { root.put("app_version", it) }
        root.put("os_version", deviceInfo.osVersion)
        root.put("timezone", deviceInfo.timezone)   // IANA — powers quiet-hours #709
        // Which phone the user has (device-model COLL-04): the brand and the model the device reports.
        // They travel top-level, beside app_version and os_version; a device that reports none sends neither.
        deviceInfo.deviceBrand?.let { root.put("device_brand", it) }
        deviceInfo.deviceModel?.let { root.put("device_model", it) }
        // `language` is the explicit choice of the app and nothing else: the language of the device never fills it (it goes in
        // `metadata.locale` below), so a registration without a choice leaves the server to fill it from that locale.
        if (!language.isNullOrEmpty()) root.put("language", language)   // BCP-47
        deviceInfo.carrier?.let { root.put("carrier", it) }   // mobile operator, when the device reports one

        // User identity (optional) — nested under "user" key.
        // Backend: IdentifyDeviceRequest has `user` as binding:"required",
        // and user.external_id as binding:"required". So if present → must nest.
        if (userExternalId != null) {
            val user = JSONObject()
            user.put("external_id", userExternalId)
            userName?.let { user.put("name", it) }
            root.put("user", user)
            // The token that proves that user's identity, top level like the backend reads it.
            if (!identityToken.isNullOrEmpty()) root.put("identity_token", identityToken)
        }

        // Metadata (PAR-06): the automatic fields, with the app's keys merged on top (an app key wins, as in the other SDKs).
        // The top-level fields above stay. The server keeps at most 4096 bytes, so a merged object over it is refused here.
        val merged = LinkedHashMap<String, Any?>()
        merged["locale"] = deviceInfo.language
        merged["timezone"] = deviceInfo.timezone
        deviceInfo.appVersion?.let { merged["app_version"] = it }
        merged["os_version"] = deviceInfo.osVersion
        if (metadata != null) merged.putAll(metadata)
        val meta = JSONObject()
        for ((k, v) in merged) {
            when (v) {
                null -> meta.put(k, JSONObject.NULL)
                is Boolean -> meta.put(k, v)
                is Int -> meta.put(k, v)
                is Long -> meta.put(k, v)
                is Double -> meta.put(k, v)
                else -> meta.put(k, v.toString())
            }
        }
        val metadataBytes = meta.toString().toByteArray(Charsets.UTF_8).size
        require(metadataBytes <= MAX_METADATA_BYTES) {
            "[espresso-notify] register: the metadata is $metadataBytes bytes serialized; the limit is $MAX_METADATA_BYTES. Nothing was sent."
        }
        root.put("metadata", meta)

        // Signing fields — only when request signing is active (#813 / AND-23)
        if (signingPublicKey != null) {
            root.put("signing_public_key", signingPublicKey)
            // Note: signing_key_type is only emitted when signingPublicKey is present, since
            // the two are always paired in practice. A keyType without a publicKey is not valid.
            signingKeyType?.let { root.put("signing_key_type", it) }
        }

        return root.toString()
    }

    /**
     * Parses the JSON response body from POST /v1/devices/register.
     *
     * Expected shape: `{"success": true, "id": <long>, "user_id": <long>[, "signing_secret": "<str>"]}`
     *
     * Tolerates a missing `signing_secret` field (it is conditional per contract).
     * Returns a [RegisterResponse] with [signingSecret] null when absent.
     */
    private fun parseRegisterResponse(body: String?): RegisterResponse {
        // Body should always be present on 200, but guard against empty/null defensively.
        val json = if (!body.isNullOrBlank()) {
            runCatching { JSONObject(body) }.getOrElse { parseError ->
                // A well-behaved backend will never produce invalid JSON on a 200.
                // SECURITY: do NOT log the raw body — the register response may contain the
                // signing_secret (hex-encoded HMAC key, returned exactly once and never
                // retrievable again per CONTRACT.md). Logging it exposes the key to any app
                // holding READ_LOGS (or adb logcat in debug builds).
                // The throwable is not attached either: an org.json parse error quotes the text it could not read.
                EspressoLogger.sdkLog(LogLevel.ERROR, "DeviceRegistrar", "register response is not JSON (${EspressoLogger.describe(parseError)})")
                JSONObject()
            }
        } else {
            JSONObject()
        }

        val success = json.optBoolean("success", false)
        val id = json.optLong("id", 0L)
        val userId = json.optLong("user_id", 0L)
        val signingSecret = if (json.has("signing_secret")) {
            json.optString("signing_secret").takeIf { it.isNotEmpty() }
        } else {
            null
        }

        return RegisterResponse(
            success = success,
            id = id,
            userId = userId,
            signingSecret = signingSecret,
        )
    }
}
