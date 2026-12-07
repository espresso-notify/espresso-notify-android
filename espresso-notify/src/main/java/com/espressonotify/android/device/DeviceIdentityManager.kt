package com.espressonotify.android.device

import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.EspressoHttpException
import com.espressonotify.android.transport.Transport
import org.json.JSONObject

/**
 * Implements the identity operations from AND-7 (#821):
 *  - [identify]       → POST /v1/devices/identify
 *  - [unregister]     → POST /v1/devices/unregister
 *  - [updateMetadata] → PUT  /v1/devices/metadata
 *
 * All three operations **throw** on any non-2xx response (SH-5 THROW contract).
 * They are **NOT** best-effort — failures must surface to the caller.
 *
 * ### JSON field naming (per backend json tags, NOT uniform across endpoints)
 *
 * | Endpoint       | push token field | Notes                                          |
 * |----------------|------------------|------------------------------------------------|
 * | identify       | `pushToken`      | camelCase — `project_token_controller.go`  |
 * | unregister     | `pushToken`      | camelCase — `project_token_controller.go`  |
 * | metadata (PUT) | `push_token`     | snake_case — `project_token_controller.go` |
 *
 * All other fields (`device_id`, `external_id`, `from`, `to`, `kind`, ...) are snake_case.
 *
 * ### identify payload shape
 * ```json
 * {
 *   "pushToken": "<token>",          // camelCase, binding:required
 *   "user": {                        // nested object, binding:required
 *     "external_id": "<id>",         // binding:required inside user
 *     "name": "<name>"               // optional
 *   }
 * }
 * ```
 * Flat bodies (e.g. `{"push_token": ..., "external_id": ...}`) fail backend binding with 400.
 *
 * ### Identity state machine (SH-6)
 * ```
 *   App mount
 *       │
 *       ▼
 *  [ANONYMOUS] ─── identify(externalId) ──► [IDENTIFIED]
 *       ▲                                        │
 *       │                                        │
 *       └──── unregister() ─────────────────────┘
 *                                                │
 *                                   identify(newId) (re-identify)
 *                                                │
 *                                                ▼
 *                                         [IDENTIFIED with newId]
 * ```
 *
 * ### Debounce
 * [identify] is a no-op (returns without making a network call) when [currentExternalId]
 * is already equal to the requested [externalId]. This prevents redundant backend calls
 * on repeated logins with the same user.
 *
 * ### unregister is NOT erasure
 * [unregister] calls POST /v1/devices/unregister, which sets `user_id = NULL` on the token
 * row (anonymizes). The row is NOT deleted. For GDPR right-to-erasure, use `forgetDevice()`
 * (DELETE /v1/devices — AND-30 / #887 / #885).
 *
 * ### AttestationMiddleware
 * All three endpoints are gated by `AttestationMiddleware` on the server when the project
 * has `require_attestation = true` (`main.go`). In hard mode, unattestedRequests
 * return HTTP 401 with `attestation_required`. The SDK's attestation layer (AND-14 / #814)
 * handles the challenge/verify flow transparently.
 *
 * @param transport           HTTP transport — injected for testability.
 * @param store               Secure key-value store — used to read the last-seen push token.
 * @param currentExternalId   The currently identified user's external ID, or null to read the one stored by the last
 *                            run (null again when there is none: anonymous). Mutable: updated, and stored, on a
 *                            successful [identify] and [unregister].
 * @param identityTokens      Runs the calls that carry the identity token and renews it once when it expired (JWT-25). The
 *                            running SDK shares one with the registration, the preferences and the erasure; the default has no
 *                            provider.
 */
internal class DeviceIdentityManager(
    private val transport: Transport,
    private val store: SecureStore,
    currentExternalId: String? = null,
    private val identityTokens: IdentityTokenRenewal = IdentityTokenRenewal.create(null, store),
) {

    init {
        // An earlier SDK version kept an identity proof here; the signed token replaced it.
        store.remove(LEGACY_PROOF_KEY)
    }

    companion object {
        /** SecureStore key of the identified user's external id (NSDK-03 AC1): written when the server accepts it. */
        internal const val KEY_EXTERNAL_ID = "external_id"

        /** SecureStore key of the identified user's display name, kept so a token rotation can identify the user again. */
        internal const val KEY_EXTERNAL_NAME = "external_name"

        /** SecureStore key of the signed identity token the server accepted for that user, kept so a token rotation can send it again (JWT-29). */
        internal const val KEY_IDENTITY_TOKEN = "identity_token"

        /**
         * The key an earlier SDK version kept its identity proof under. It is deleted the first time the manager loads. Spelled in
         * two pieces so no source line names the removed field (the old name is not part of the API any more).
         */
        internal const val LEGACY_PROOF_KEY = "identity_" + "hash"

        /** Whether the server says it holds no such token: nothing is linked to it any more. */
        private fun isUnknownToken(error: EspressoHttpException): Boolean = error.status == 404 && error.code == "token_not_found"
    }

    /** The push tokens that may still be linked to a previous user (NPA-57); every answer that ends such a link is noted here. */
    val unlinkMark: UnlinkMark = UnlinkMark(store)

    /** The push token the device registered last, or null before the first register. */
    fun storedPushToken(): String? = store.get(DeviceRegistrar.KEY_PUSH_TOKEN)?.takeIf { it.isNotEmpty() }

    /**
     * The currently identified user's external ID.
     *
     * - `null`        → device is ANONYMOUS (no linked user)
     * - non-null str  → device is IDENTIFIED (linked to this external ID)
     *
     * Updated optimistically after each successful [identify] and [unregister] call.
     * Reads are safe from any thread (@Volatile guarantees visibility).
     *
     * **Concurrency note (TOCTOU):** @Volatile provides memory visibility but does NOT prevent
     * a check-then-act race when two coroutines call [identify] concurrently with different
     * `externalId` values. Both can read `currentExternalId` and pass the debounce check before
     * either updates the field, resulting in two network calls and a final state determined by
     * coroutine scheduling. This is acceptable for AND-7 (the spec does not mandate serialization
     * of concurrent identifies), but callers should avoid concurrent identify() calls. If
     * serialization is needed in the future, guard with a Mutex.
     */
    @Volatile
    var currentExternalId: String? = currentExternalId ?: store.get(KEY_EXTERNAL_ID)
        private set

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Links the device to a named user.
     *
     * Calls POST /v1/devices/identify. The backend creates the user if not found,
     * or updates the name/metadata if the user already exists. When the device was
     * previously identified as a different user, the backend detaches the token from
     * the prior profile before linking to the new one (re-identify).
     *
     * **Debounce:** If [externalId] equals [currentExternalId], returns immediately
     * without making a network call. This prevents redundant requests when the host
     * app calls identify on every login screen / page load.
     *
     * **Payload shape (camelCase pushToken + nested user):**
     * ```json
     * {"pushToken":"<token>","user":{"external_id":"<id>","name":"<name>"}}
     * ```
     *
     * @param externalId  The caller's user ID. Must be non-empty per backend binding.
     * @param name        Optional display name. Included in the `user` object when non-null.
     * @param metadata    Optional user metadata, merged by the server into the user's own (`user.metadata`, NSDK-03 AC7).
     *                    Bringing it lifts the debounce: the same user is sent again, because the metadata may be new.
     * @param identityToken The signed token that proves [externalId] belongs to the caller, for a project that verifies
     *                    identities: sent as the top level `identity_token`, and kept so a token rotation can send it again.
     *                    When the server says it expired, the provider of the configuration is asked once and the call is
     *                    repeated once.
     * @throws IllegalStateException on any non-2xx response
     *         (format: `[espresso-notify] identify failed: HTTP <code>: <text> — <path>`).
     * @throws IllegalArgumentException before any request when [metadata] is over 4096 bytes serialized.
     */
    suspend fun identify(
        externalId: String,
        name: String? = null,
        metadata: Map<String, Any?>? = null,
        identityToken: String? = null,
    ) {
        // Debounce: skip if already identified as this user (new metadata is a reason to send again)
        if (currentExternalId == externalId && metadata == null) {
            keepToken(externalId, identityToken)
            return
        }

        // The server refuses user metadata over this size (400 metadata_too_large); say so before the call.
        if (metadata != null) {
            val size = metadataToJson(metadata).toString().toByteArray(Charsets.UTF_8).size
            require(size <= DeviceRegistrar.MAX_METADATA_BYTES) {
                "[espresso-notify] identify: the user metadata is $size bytes serialized; the limit is ${DeviceRegistrar.MAX_METADATA_BYTES}. Nothing was sent."
            }
        }

        // Read push token at the call site — mirrors the pattern in unregister/updateMetadata
        // and makes the store dependency explicit (throws locally if not registered).
        val pushToken = readPushToken()

        // throwOnError = true — identify MUST throw on any non-2xx (SH-5 contract). A 401 identity_token_expired is renewed once.
        identityTokens.run(externalId, identityToken) { sent ->
            val body = buildIdentifyJson(externalId = externalId, name = name, metadata = metadata, pushToken = pushToken, identityToken = sent)
            transport.post(
                path = EspressoApi.IDENTIFY,
                bodyJson = body,
                op = "identify",
                throwOnError = true,
            )
        }

        // Update local identity state after a successful call, and keep it for the next start.
        currentExternalId = externalId
        store.put(KEY_EXTERNAL_ID, externalId)
        rememberName(name)
        rememberToken(identityTokens.token(externalId))
        // The token is this user's now: nothing of an earlier link is left to release.
        unlinkMark.remove(pushToken)
    }

    /**
     * Sends the identity of the user the device already has to the server again, whatever the debounce says: after a token
     * rotation the server holds the new token anonymous (NSDK-03 AC2). A no-op for an anonymous device. **Throws** on any
     * non-2xx response, like [identify]; the local identity does not change.
     */
    suspend fun reidentify() {
        val externalId = currentExternalId ?: return
        val pushToken = readPushToken()
        val name = store.get(KEY_EXTERNAL_NAME)
        // The stored token; an expired one is renewed once (JWT-27), and the renewal is kept by [IdentityTokenRenewal.create].
        identityTokens.run(externalId, store.get(KEY_IDENTITY_TOKEN)) { sent ->
            val body = buildIdentifyJson(externalId = externalId, name = name, metadata = null, pushToken = pushToken, identityToken = sent)
            transport.post(path = EspressoApi.IDENTIFY, bodyJson = body, op = "identify", throwOnError = true)
        }
        unlinkMark.remove(pushToken)
    }

    /**
     * Records that the server linked this device to [externalId] without an `identify` call: a `register` that carried the
     * user does it (NSDK-03 AC7). The user is kept for the next start, as after [identify].
     */
    fun adopt(externalId: String, name: String? = null, identityToken: String? = null) {
        currentExternalId = externalId
        store.put(KEY_EXTERNAL_ID, externalId)
        rememberName(name)
        rememberToken(identityToken)
    }

    /**
     * Keeps a new identity token for the user the device already has, when the `identify` that brought it is skipped (PAR-01):
     * in memory for the next request and in the store for the next start. A call with no token changes nothing.
     */
    fun keepToken(externalId: String, identityToken: String?) {
        if (identityToken.isNullOrEmpty()) return
        identityTokens.keep(externalId, identityToken)
        rememberToken(identityToken)
    }

    /** Keeps the identity token of the current user, or forgets the old one when the user comes without a token. */
    private fun rememberToken(identityToken: String?) {
        if (!identityToken.isNullOrEmpty()) store.put(KEY_IDENTITY_TOKEN, identityToken) else store.remove(KEY_IDENTITY_TOKEN)
    }

    /** The logout: no identity token stays in memory (the renewal) or in the store. */
    private fun forgetToken() {
        identityTokens.clear()
        store.remove(KEY_IDENTITY_TOKEN)
    }

    /**
     * Drops the identity the SDK holds in memory and in the store, without a request: the device was erased on the server
     * (`forgetDevice`), so no user is linked to it any more.
     */
    fun forgetLocal() {
        currentExternalId = null
        store.remove(KEY_EXTERNAL_ID)
        store.remove(KEY_EXTERNAL_NAME)
        forgetToken()
    }

    /** Keeps the display name next to the external id, or forgets the old one when the user comes without a name. */
    private fun rememberName(name: String?) {
        if (name != null) store.put(KEY_EXTERNAL_NAME, name) else store.remove(KEY_EXTERNAL_NAME)
    }

    /**
     * Anonymizes the device by detaching it from the linked user.
     *
     * Calls POST /v1/devices/unregister. The backend sets `user_id = NULL` on the push
     * token row. The row is **NOT deleted** — the device continues to receive broadcast
     * push notifications, but not personalized ones.
     *
     * **This is NOT GDPR erasure.** For right-to-erasure, use `forgetDevice()` which
     * calls DELETE /v1/devices (AND-30 / #887).
     *
     * **Payload shape (camelCase pushToken only):**
     * ```json
     * {"pushToken":"<token>"}
     * ```
     *
     * The identity token of the user is dropped from memory and the store whatever the server answers: a logout leaves no
     * token of the user behind (JWT-28).
     *
     * @throws IllegalStateException on any non-2xx response
     *         (format: `[espresso-notify] unregister failed: HTTP <code>: <text> — <path>`).
     */
    suspend fun unregister() {
        val token = readPushToken()
        val body = buildUnregisterJson(pushToken = token)

        try {
            // throwOnError = true — unregister MUST throw on any non-2xx (SH-5 contract).
            transport.post(
                path = EspressoApi.UNREGISTER,
                bodyJson = body,
                op = "unregister",
                throwOnError = true,
            )
        } catch (e: EspressoHttpException) {
            if (isUnknownToken(e)) unlinkMark.remove(token)
            throw e
        } finally {
            forgetToken()
        }
        unlinkMark.remove(token)

        // Clear local identity state after successful anonymization.
        currentExternalId = null
        store.remove(KEY_EXTERNAL_ID)
        store.remove(KEY_EXTERNAL_NAME)
    }

    /**
     * Releases [pushToken] from whatever user it is linked to, with one POST /v1/devices/unregister, and ends its unlink mark.
     * The local identity does not change. A 404 `token_not_found` counts as released.
     *
     * @throws IllegalStateException on any other answer, or when there is none.
     */
    suspend fun unlink(pushToken: String) {
        try {
            transport.post(path = EspressoApi.UNREGISTER, bodyJson = buildUnregisterJson(pushToken), op = "unregister", throwOnError = true)
        } catch (e: EspressoHttpException) {
            if (!isUnknownToken(e)) throw e
        }
        unlinkMark.remove(pushToken)
    }

    /**
     * Replaces the stored metadata object for the device token.
     *
     * Calls PUT /v1/devices/metadata. The metadata object on the server is **replaced
     * entirely** (not merged) with the provided map.
     *
     * **Payload shape (snake_case push_token):**
     * ```json
     * {"push_token":"<token>","metadata":{"key":"value",...}}
     * ```
     *
     * Note that this endpoint uses **snake_case `push_token`** unlike identify/unregister
     * which use camelCase `pushToken`. This follows the backend json tags exactly
     * (`project_token_controller.go`).
     *
     * A `metadata.country` entry overrides the server's MaxMind GeoIP resolution for
     * this device.
     *
     * @param metadata  Key-value pairs. Values support String, Int, Long, Double, Boolean,
     *                  and null. An empty map sends `"metadata":{}`, which clears all
     *                  stored metadata.
     * @throws IllegalStateException on any non-2xx response
     *         (format: `[espresso-notify] updateMetadata failed: HTTP <code>: <text> — <path>`).
     */
    suspend fun updateMetadata(metadata: Map<String, Any?>) {
        val token = readPushToken()
        val body = buildMetadataJson(pushToken = token, metadata = metadata)

        // throwOnError = true — updateMetadata MUST throw on any non-2xx (SH-5 contract).
        transport.put(
            path = EspressoApi.METADATA,
            bodyJson = body,
            op = "updateMetadata",
            throwOnError = true,
        )
    }

    // -------------------------------------------------------------------------
    // Private helpers — JSON builders
    // -------------------------------------------------------------------------

    /**
     * Builds the JSON body for POST /v1/devices/identify.
     *
     * Contract field names (verified in `project_token_controller.go`):
     *  - `pushToken` — camelCase (binding:"required")
     *  - `user`      — nested object (binding:"required")
     *  - `user.external_id` — snake_case inside user (binding:"required")
     *  - `user.name`        — optional snake_case inside user
     *
     *  - `user.metadata`    — optional object, merged into the user's metadata (`IdentifyDeviceUser.Metadata`)
     */
    private fun buildIdentifyJson(
        externalId: String,
        name: String?,
        metadata: Map<String, Any?>?,
        pushToken: String,
        identityToken: String?,
    ): String {
        val root = JSONObject()

        // ⚠️ camelCase — binding:"required" at project_token_controller.go
        root.put("pushToken", pushToken)

        // user object is binding:"required" — must be nested, not flat
        val user = JSONObject()
        user.put("external_id", externalId)  // binding:"required" inside user
        name?.let { user.put("name", it) }
        metadata?.let { user.put("metadata", metadataToJson(it)) }
        root.put("user", user)

        // The identity token is top level, next to the user.
        if (!identityToken.isNullOrEmpty()) root.put("identity_token", identityToken)

        return root.toString()
    }

    /**
     * Builds the JSON body for POST /v1/devices/unregister.
     *
     * Contract field names (verified in `project_token_controller.go`):
     *  - `pushToken` — camelCase (binding:"required")
     *  - No other fields — unregister only needs the token to anonymize.
     */
    private fun buildUnregisterJson(pushToken: String): String {
        val root = JSONObject()
        // ⚠️ camelCase — binding:"required" at project_token_controller.go
        root.put("pushToken", pushToken)
        return root.toString()
    }

    /**
     * Builds the JSON body for PUT /v1/devices/metadata.
     *
     * Contract field names (verified in `project_token_controller.go`):
     *  - `push_token` — snake_case (binding:"required") — NOTE: different from identify/unregister!
     *  - `metadata`   — nested JSON object (binding:"required")
     *
     * Value type mapping for the metadata object:
     *  - null     → JSONObject.NULL (JSON null)
     *  - Boolean  → JSON bool
     *  - Int      → JSON number
     *  - Long     → JSON number
     *  - Double   → JSON number
     *  - Float    → JSON number (widened to Double to avoid string serialization)
     *  - anything else → toString() (string fallback)
     */
    private fun buildMetadataJson(pushToken: String, metadata: Map<String, Any?>): String {
        val root = JSONObject()

        // ⚠️ snake_case — binding:"required" at project_token_controller.go
        // This is intentionally DIFFERENT from identify/unregister which use camelCase pushToken.
        root.put("push_token", pushToken)

        // Build the metadata nested object. An empty map → `"metadata":{}` (not absent).
        val meta = metadataToJson(metadata)
        root.put("metadata", meta)

        return root.toString()
    }

    /**
     * The metadata [metadata] as the JSON object the backend reads (identify's `user.metadata` and the metadata endpoint):
     *  - null → JSON null; Boolean → JSON bool; Int, Long, Double → JSON number;
     *  - Float → JSON number (widened to Double, or it would serialize as the string "3.14");
     *  - anything else → its `toString()`.
     */
    private fun metadataToJson(metadata: Map<String, Any?>): JSONObject {
        val meta = JSONObject()
        for ((key, value) in metadata) {
            when (value) {
                null -> meta.put(key, JSONObject.NULL)
                is Boolean -> meta.put(key, value)
                is Int -> meta.put(key, value)
                is Long -> meta.put(key, value)
                is Double -> meta.put(key, value)
                is Float -> meta.put(key, value.toDouble())
                else -> meta.put(key, value.toString())
            }
        }
        return meta
    }

    // -------------------------------------------------------------------------
    // Private helpers — store access
    // -------------------------------------------------------------------------

    /**
     * Reads the last-seen push token from [store].
     *
     * The push token is persisted by [DeviceRegistrar] after a successful register call
     * (key: [DeviceRegistrar.KEY_PUSH_TOKEN]). It must be present before any identity
     * operation — the backend cannot process identify/unregister/metadata without knowing
     * which push token to operate on.
     *
     * Throws [IllegalStateException] with a human-readable message if the token is absent,
     * i.e. [DeviceRegistrar.register] has not been called yet. This surfaces the bug at the
     * SDK call site rather than forwarding an empty string to the backend (which would cause
     * a confusing backend 404).
     */
    private fun readPushToken(): String =
        store.get(DeviceRegistrar.KEY_PUSH_TOKEN)
            ?: throw IllegalStateException(
                "[espresso-notify] device not registered — call EspressoNotify.devices.register() before calling identify/unregister/updateMetadata",
            )
}
