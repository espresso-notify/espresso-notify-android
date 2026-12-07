package com.espressonotify.android.notifications

import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.Transport
import org.json.JSONObject

/**
 * Records token lifecycle events to POST /v1/devices/lifecycle (AND-10 / #824, AND-8 / #822).
 *
 * Shared by both [EspressoForegroundObserver] (permission changes) and token rotation
 * ([com.espressonotify.android.messaging.TokenRotationHandler]) so that payload-construction logic
 * is defined in one place. [TokenRotationHandler] accepts a [LifecycleRecorder] via constructor
 * injection (defaulting to a new instance) and delegates its subscription lifecycle calls here.
 *
 * ### Payload field naming (per backend json tags)
 * The lifecycle endpoint (`project_token_controller.go`) uses:
 *  - **snake_case `push_token`** (NOT camelCase `pushToken`) — binding:"required"
 *  - **`kind`** (NOT `type`) — binding:"required"; one of `"permission"`, `"subscription"`, `"identity"`
 *
 * ### Silent best-effort
 * Per SH-5 contract, lifecycle calls are SILENT — errors are forwarded to [onError] but
 * never re-thrown. The caller ([EspressoForegroundObserver]) wraps [recordLifecycle] in
 * its own try/catch for an additional safety layer (D18).
 *
 * @param transport HTTP transport — injected for testability.
 * @param store     SecureStore — used to read the last-seen push token ("push_token" key).
 * @param onError   Optional callback invoked with any transport error. Must never throw (D18).
 * @param queued    Hands the event to the offline queue (NSDK-04 AC9: it then carries an `event_id` and survives a failure);
 *                  returns `true` when it took the event. Without it, or when it returns `false`, the event is posted at once.
 */
internal class LifecycleRecorder(
    private val transport: Transport,
    private val store: SecureStore,
    private val onError: ((Throwable) -> Unit)? = null,
    private val queued: ((kind: String, from: String?, to: String?, externalId: String?) -> Boolean)? = null,
) {

    companion object {
        /** SecureStore key for the last-seen push token. Matches [DeviceRegistrar.KEY_PUSH_TOKEN]. */
        internal const val KEY_PUSH_TOKEN = "push_token"
    }

    /**
     * Posts a lifecycle event to POST /v1/devices/lifecycle.
     *
     * ### Contract (SDK_NATIVE_CONTRACT.md SH-4 §6)
     * ```
     * POST /v1/devices/lifecycle
     * {
     *   "push_token":  "<token>",      // snake_case, binding:"required"
     *   "kind":        "<kind>",       // "permission" | "subscription" | "identity"
     *   "from":        "<oldState>",
     *   "to":          "<newState>",
     *   "external_id": "<userId>"      // optional; for "identity" kind only
     * }
     * ```
     *
     * ### SILENT
     * Any transport error is passed to [onError] and swallowed. This call must never
     * throw or crash the calling thread/coroutine.
     *
     * @param kind       One of `"permission"`, `"subscription"`, `"identity"`.
     * @param from       Previous state (e.g. `"GRANTED"`, old FCM token, old external_id).
     *                   Pass `null` or empty string for the initial registration event.
     * @param to         New state (e.g. `"DENIED"`, new FCM token, new external_id).
     * @param externalId Optional user external_id for `"identity"` kind (CONTRACT.md:160).
     *                   When non-null, included in the payload so the backend can fire the
     *                   `user.identified` webhook event (#722). Omitted for non-identity kinds.
     */
    suspend fun recordLifecycle(kind: String, from: String?, to: String?, externalId: String? = null) {
        // The offline queue takes the event when there is one: it sends it signed, with an event_id, and keeps it on a failure.
        if (queued?.invoke(kind, from, to, externalId) == true) return

        // Reads the last-seen push token. Falls back to "" when not yet registered.
        // Per contract, push_token is binding:"required" — sending "" is safer than omitting the
        // key entirely (which would cause a JSON parse error on the backend). However, the backend
        // validates that push_token is non-empty (project_token_controller.go) and will return
        // HTTP 400 for an empty string. Because lifecycle calls are SILENT (throwOnError=false), this
        // 400 is silently discarded — the event is permanently lost. This is a known edge case that
        // occurs when a permission change fires before the first FCM token arrives.
        val pushToken = store.get(KEY_PUSH_TOKEN) ?: ""

        val body = JSONObject().apply {
            put("push_token", pushToken)          // snake_case binding:"required" :1016
            put("kind", kind)                     // NOT "type" — backend binding requires "kind"
            put("from", from ?: "")               // empty string when no prior state
            put("to", to ?: "")
            // external_id is optional (CONTRACT.md:160) — included only for "identity" kind
            // so the backend can fire the user.identified webhook event (#722).
            if (externalId != null) put("external_id", externalId)
        }.toString()

        // SILENT best-effort — swallow errors so lifecycle failure never blocks the caller
        runCatching {
            transport.post(
                path = EspressoApi.LIFECYCLE,
                bodyJson = body,
                op = "recordLifecycle",
                throwOnError = false,  // lifecycle is always silent
            )
        }.onFailure { t ->
            EspressoLogger.reportError("LifecycleRecorder", t, onError)
        }
    }
}
