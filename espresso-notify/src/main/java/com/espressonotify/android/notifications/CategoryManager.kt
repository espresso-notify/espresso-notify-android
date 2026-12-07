package com.espressonotify.android.notifications

import com.espressonotify.android.core.EspressoLogger
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.Transport
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fetches, caches, and renders notification categories — GET /v1/notifications/categories
 * (AND-2 / #816 fetch+cache wiring; AND-13 / #827 full [NotificationCompat.Action] rendering).
 *
 * ### Contract (SDK_NATIVE_CONTRACT.md SH-4 §8)
 * Response: HTTP 200, JSON array `[{"identifier": "<slug>", "actions": [...]}]`.
 * `actions` is opaque (`json.RawMessage` server-side) — the *raw* response body is cached
 * verbatim (see [registerCategories]); parsing into [CategoryDef]/[ActionDef] happens lazily
 * in [applyActions]/[getCachedCategory] so a malformed or unexpected `actions` shape never
 * blocks the silent fetch+cache path.
 *
 * **SILENT best-effort** — neither [registerCategories] nor [applyActions] ever throws
 * (SH-5). Transport failures are forwarded to [onError]; parse failures are swallowed.
 *
 * ### Cache
 * The raw response body is persisted under [KEY_CATEGORIES] in [store] so the SDK does
 * not need network access to apply previously-fetched categories (`index.ts:300-308`).
 * Re-fetch happens on next call (e.g. app launch) — there is no TTL/expiry at this layer.
 * [applyActions] / [getCachedCategory] read **only** from this cache — they never trigger a
 * network call themselves.
 *
 * ### Action cap
 * At most [MAX_ACTIONS_PER_CATEGORY] (4) actions are rendered per category, mirroring the
 * backend's own cap (`notification_categories_controller.go`). Extra entries beyond
 * the cap are silently dropped — never an error.
 *
 * ### Action shape
 * Each entry of a category's `actions` array is expected to look like:
 * ```json
 * {"id": "buy", "title": "Buy now"}
 * {"id": "reply", "title": "Reply", "input": true}
 * ```
 * `input: true` renders an inline-reply action ([RemoteInput] + `FLAG_MUTABLE`); its absence
 * (or `false`) renders a plain tap action (`FLAG_IMMUTABLE`). Entries missing `"id"` or
 * `"title"`, or that are not JSON objects, are skipped — never thrown.
 *
 * @param transport HTTP transport — injected for testability. GET is signed transparently
 *                  by [Transport]/[com.espressonotify.android.transport.RequestSigner] when the
 *                  project has `require_signing = true` — this class has no signing logic.
 * @param store     [SecureStore] — used to cache the raw categories JSON.
 * @param onError   Optional callback invoked with any transport error. Must never throw (D18).
 */
internal class CategoryManager(
    private val transport: Transport,
    private val store: SecureStore,
    private val onError: ((Throwable) -> Unit)? = null,
) {

    companion object {
        /** SecureStore key for the cached raw categories JSON array. */
        internal const val KEY_CATEGORIES = "categories"

        /** Cap on actions rendered per category — mirrors the backend's own cap. */
        internal const val MAX_ACTIONS_PER_CATEGORY = 4

        /** [RemoteInput] result key read by [EspressoActionReceiver] for inline-reply actions. */
        internal const val KEY_REPLY = "key_reply"
    }

    /**
     * Fetches GET /v1/notifications/categories and caches the raw response body.
     *
     * Silent best-effort: any exception (network error, non-2xx, null body) is forwarded
     * to [onError] and swallowed — this call never throws and never blocks push delivery.
     */
    suspend fun registerCategories() {
        try {
            val (code, body) = transport.get(EspressoApi.CATEGORIES, op = "registerCategories")
            if (code in 200..299 && !body.isNullOrEmpty()) {
                store.put(KEY_CATEGORIES, body)
            }
        } catch (t: Throwable) {
            EspressoLogger.reportError("CategoryManager", t, onError)
        }
    }

    /**
     * Returns the cached [CategoryDef] for [identifier], or `null` if no categories have been
     * cached yet, the identifier is not present, or the cached JSON cannot be parsed.
     *
     * Reads only from the local cache populated by [registerCategories] — never makes a
     * network call. Never throws (SH-5 / D18) — any parse failure simply yields `null`.
     */
    fun getCachedCategory(identifier: String): CategoryDef? =
        runCatching { parseCategories(store.get(KEY_CATEGORIES)) }
            .getOrNull()
            ?.firstOrNull { it.identifier == identifier }

    /**
     * Adds [NotificationCompat.Action]s to [builder] for the cached category matching
     * [categoryIdentifier], wiring each action's [PendingIntent] via [IntentFactory.action].
     *
     * No-op (adds zero actions) when:
     *  - [categoryIdentifier] is `null`.
     *  - No categories have been cached yet ([registerCategories] never succeeded).
     *  - The cached JSON does not contain a category matching [categoryIdentifier].
     *  - The cached JSON is malformed.
     *
     * At most [MAX_ACTIONS_PER_CATEGORY] actions are added, in cached order. Never throws
     * (SH-5 / D18) — any failure (malformed JSON, missing fields) is swallowed and forwarded
     * to [onError] when available.
     *
     * @param builder            The notification builder to attach actions to.
     * @param ctx                Application context, forwarded to [IntentFactory.action].
     * @param nid                Notification ID, forwarded to [IntentFactory.action] and used
     *                           as the click-tracking notification ID.
     * @param categoryIdentifier The category identifier to look up in the cache (e.g. from the
     *                           FCM payload's `"category"` data key), or `null` for none.
     * @param payload            The `data` of the push, carried by every action so the app's listener gets it on a tap.
     */
    fun applyActions(
        builder: NotificationCompat.Builder,
        ctx: Context,
        nid: Long,
        categoryIdentifier: String?,
        payload: Map<String, String?> = emptyMap(),
    ) {
        if (categoryIdentifier == null) return
        try {
            val category = getCachedCategory(categoryIdentifier) ?: return
            for (action in category.actions.take(MAX_ACTIONS_PER_CATEGORY)) {
                builder.addAction(buildAction(ctx, nid, action, payload))
            }
        } catch (t: Throwable) {
            EspressoLogger.reportError("CategoryManager", t, onError)
        }
    }

    /**
     * Builds a single [NotificationCompat.Action] for [action], wiring its [PendingIntent]
     * via [IntentFactory.action] and attaching a [RemoteInput] when [ActionDef.input] is true.
     */
    private fun buildAction(ctx: Context, nid: Long, action: ActionDef, payload: Map<String, String?>): NotificationCompat.Action {
        val pendingIntent = IntentFactory.action(ctx, nid, action.id, hasInput = action.input, payload = payload, opensApp = action.opensApp)

        val actionBuilder = NotificationCompat.Action.Builder(
            NotificationStyle.smallIcon(ctx),
            action.title,
            pendingIntent,
        )

        if (action.input) {
            actionBuilder.addRemoteInput(
                // Android has one text for the field: the hint of the reply box. It is the definition's placeholder, else the button title.
                // (The definition's submit button title has no place on Android: the system draws the send button.)
                RemoteInput.Builder(KEY_REPLY).setLabel(action.inputPlaceholder.ifEmpty { action.title }).build(),
            )
        }

        return actionBuilder.build()
    }

    /**
     * Parses the raw categories JSON array (as cached by [registerCategories]) into a list of
     * [CategoryDef]. Returns an empty list for `null`/blank input. Entries that are not JSON
     * objects, or that lack `"identifier"`, are skipped.
     */
    private fun parseCategories(raw: String?): List<CategoryDef> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = JSONArray(raw)
        val result = mutableListOf<CategoryDef>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val identifier = obj.optString("identifier", "")
            if (identifier.isEmpty()) continue
            val actions = parseActions(obj.optJSONArray("actions"))
            result += CategoryDef(identifier = identifier, actions = actions)
        }
        return result
    }

    /**
     * Parses a category's `actions` JSON array into a list of [ActionDef]. Returns an empty
     * list for `null` input. Entries that are not JSON objects, or that lack `"id"`/`"title"`,
     * are skipped — never thrown.
     */
    private fun parseActions(raw: JSONArray?): List<ActionDef> {
        if (raw == null) return emptyList()
        val result = mutableListOf<ActionDef>()
        for (i in 0 until raw.length()) {
            val obj = raw.optJSONObject(i) ?: continue
            // The backend sends `identifier` and `buttonTitle` (GET /v1/notifications/categories, the shape the React Native SDK
            // reads); `id` and `title` are the names the first version of this parser used, still accepted.
            val id = obj.optString("identifier", "").ifEmpty { obj.optString("id", "") }
            val title = obj.optString("buttonTitle", "").ifEmpty { obj.optString("title", "") }
            if (id.isEmpty() || title.isEmpty()) continue
            result += ActionDef(
                id = id,
                title = title,
                input = obj.optBoolean("input", false),
                opensApp = obj.optBoolean("opensAppToForeground", false),
                inputPlaceholder = obj.optString("inputPlaceholder", ""),
            )
        }
        return result
    }
}

/**
 * Parsed representation of a single notification category — `{"identifier", "actions"}`.
 *
 * @property identifier Category slug (lowercase, no spaces — backend-enforced).
 * @property actions    Up to [CategoryManager.MAX_ACTIONS_PER_CATEGORY] parsed actions.
 */
internal data class CategoryDef(
    val identifier: String,
    val actions: List<ActionDef>,
)

/**
 * Parsed representation of a single category action — `{"id", "title", "input"?}`.
 *
 * @property id    Action identifier, forwarded as `action_id` to
 *                 [com.espressonotify.android.events.EventTracker.trackClick] on tap.
 * @property title Button label shown in the notification.
 * @property input `true` for an inline-reply action ([RemoteInput] + `FLAG_MUTABLE`);
 *                 `false` (default) for a plain tap action (`FLAG_IMMUTABLE`).
 * @property opensApp `true` when the backend says `opensAppToForeground`: the button opens the app through an Activity
 *                 PendingIntent (Android 12+ forbids starting an Activity from a receiver). An inline-reply action stays a
 *                 broadcast whatever this says, because the reply is delivered to a receiver.
 * @property inputPlaceholder the hint of the reply field of an input action (`inputPlaceholder`); empty when the definition has none.
 */
internal data class ActionDef(
    val id: String,
    val title: String,
    val input: Boolean = false,
    val opensApp: Boolean = false,
    val inputPlaceholder: String = "",
)
