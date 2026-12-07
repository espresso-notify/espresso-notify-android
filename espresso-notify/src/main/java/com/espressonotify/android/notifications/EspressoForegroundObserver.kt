package com.espressonotify.android.notifications

import com.espressonotify.android.core.EspressoLogger
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.espressonotify.android.core.PermissionStatus
import com.espressonotify.android.events.EventTracker
import com.espressonotify.android.storage.SecureStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handles two foreground duties every time the app comes to the foreground:
 *
 * 1. **Permission change detection (AND-10 / #824):** reads the current push permission
 *    status and, if it differs from the last-known value in SecureStore, calls
 *    [LifecycleRecorder.recordLifecycle] with `kind="permission"`.
 *
 * 2. **Influenced-open emission (AND-17 / #831):** fires one `app_opened` sentinel event
 *    per foreground session via [EventTracker.trackAppOpened]. The backend (#722) correlates
 *    this against recent deliveries to the same push token within a 30-minute window.
 *    Debounced to exactly ONE emission per foreground session ([onStop] resets the flag).
 *
 * ### Lifecycle integration
 * Register with [ProcessLifecycleOwner] during SDK init (or App Startup AND-28).
 * [onStart] fires every time any Activity in the app becomes visible (foreground).
 * [onStop] fires when the app leaves the foreground.
 *
 * ```kotlin
 * ProcessLifecycleOwner.get().lifecycle.addObserver(observer)
 * ```
 *
 * Remove via [unregister] or [destroy] when the SDK is torn down.
 *
 * ### Permission dedup guard
 * [onStart] reads the last-known permission status from SecureStore (`"perm_status"` key).
 * A lifecycle event is only posted when the status differs from the last-known value.
 * The new status is always persisted after the check (regardless of whether it changed).
 *
 * **First launch:** when `"perm_status"` is absent (no baseline), the current status is
 * written without firing a lifecycle call. There is no "prior" to diff against.
 *
 * ### app_opened debounce
 * [sentThisSession] is an [AtomicBoolean] that is set to `true` on the first [onStart]
 * of each foreground session and reset to `false` by [onStop]. This ensures exactly one
 * `app_opened` event per foreground visit (per spec D17 / AND-17).
 *
 * ### Silent best-effort (D18 / SH-5)
 * Both [onStart] and [onStop] are wrapped in try/catch. All exceptions are forwarded to
 * [onError] but never re-thrown. A crash in [onStart] would kill the FCM message-handling
 * process and silently break push delivery for the host app.
 *
 * ### Thread model
 * [onStart]/[onStop] are called on the main thread by [ProcessLifecycleOwner]. IO-bound
 * work is dispatched on [coroutineScope] (defaults to IO + SupervisorJob). Tests inject a
 * [kotlinx.coroutines.test.TestScope] so coroutines run synchronously inside [runTest].
 *
 * @param permissionStatusProvider Lambda that returns the current [PermissionStatus].
 *                                  Injected for testability; in production this wraps
 *                                  [PermissionManager.getPermissionStatus].
 * @param store                     SecureStore — reads/writes `"perm_status"`.
 * @param recorder                  [LifecycleRecorder] for posting to /v1/devices/lifecycle.
 * @param eventTracker              [EventTracker] for posting `app_opened` to
 *                                  /v1/notifications/track. Injected for testability;
 *                                  in production, the same [EventTracker] instance wired
 *                                  by [Internals.create] is passed here.
 * @param isConsentGranted          Optional lambda that returns `true` when the SDK may talk to the
 *                                  server: consent is given or not required, and the SDK is not
 *                                  disabled (AND-29 / #886, NSDK-06 AC2). When non-null and returning
 *                                  `false`, [onStart] does nothing: no `app_opened` (not buffered —
 *                                  the consent gate in [DevicesImpl] buffers explicit API calls), no
 *                                  permission lifecycle event and no `perm_status` written. When
 *                                  `null`, gating is disabled (default — backwards compatible).
 * @param onError                   Optional callback invoked with any caught exception. Must
 *                                  never itself throw (D18). Defaults to no-op.
 * @param onForeground              Called first on every foreground, with no consent gate (it sends nothing): the SDK clears the badge
 *                                  of its notifications there when [com.espressonotify.android.core.EspressoConfig.clearBadgeOnOpen] is on.
 * @param coroutineScope            Scope used to launch async background work. Defaults to a
 *                                  private scope with [SupervisorJob] + [Dispatchers.IO].
 *                                  Tests inject a [kotlinx.coroutines.test.TestScope] so that
 *                                  [runTest] drives coroutine execution to completion before
 *                                  assertions run.
 */
internal class EspressoForegroundObserver(
    private val permissionStatusProvider: () -> PermissionStatus,
    private val store: SecureStore,
    private val recorder: LifecycleRecorder,
    private val eventTracker: EventTracker? = null,
    private val isConsentGranted: (() -> Boolean)? = null,
    private val onError: ((Throwable) -> Unit)? = null,
    coroutineScope: CoroutineScope? = null,
    private val onForeground: (() -> Unit)? = null,
) : DefaultLifecycleObserver {

    companion object {
        /** SecureStore key for the persisted last-known permission status. */
        internal const val KEY_PERM_STATUS = "perm_status"
    }

    // Private job used to cancel the scope on destroy().
    // When the caller injects a test scope, we do NOT own its lifecycle — only cancel our own.
    private val ownedJob = SupervisorJob()

    // Production default: IO + supervised cancellation.
    // Tests inject their own scope so runTest can drive coroutine completion.
    private val scope: CoroutineScope = coroutineScope
        ?: CoroutineScope(ownedJob + Dispatchers.IO)

    /**
     * Session-scoped debounce flag for `app_opened`.
     *
     * Set to `true` on first [onStart] of each foreground session (prevents duplicate
     * emissions when [onStart] is called multiple times within a single session, e.g. in
     * tests). Reset to `false` by [onStop] (app goes to background) so the NEXT foreground
     * session fires a fresh `app_opened`.
     */
    private val sentThisSession = AtomicBoolean(false)

    /**
     * Called by [ProcessLifecycleOwner] every time the app foregrounds.
     *
     * Algorithm:
     * 1. If [sentThisSession] is false: fire `app_opened` via [EventTracker.trackAppOpened]
     *    and set the flag (debounce subsequent calls in the same session).
     * 2. Read current permission status from the OS.
     * 3. Read last-known status from SecureStore.
     * 4. If both old AND new exist AND they differ → recordLifecycle("permission", old, new).
     * 5. Always persist the current status (regardless of change).
     *
     * All steps are wrapped in try/catch (D18).
     */
    override fun onStart(owner: LifecycleOwner) {
        onStart()
    }

    /**
     * Called by [ProcessLifecycleOwner] when the app goes to the background.
     *
     * Resets [sentThisSession] so the next [onStart] (next foreground session) fires a
     * fresh `app_opened` event.
     */
    override fun onStop(owner: LifecycleOwner) {
        onStop()
    }

    /**
     * Internal overload used by unit tests (avoids dependency on [LifecycleOwner]).
     *
     * Production code calls [onStart(owner)] via [DefaultLifecycleObserver]; tests call
     * this directly so they don't need to create a [LifecycleOwner] stub.
     */
    internal fun onStart() {
        // NPA-06: the app came to the foreground; clears the badge when the app asked for it. Local only, so it needs no consent.
        try {
            onForeground?.invoke()
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoForegroundObserver", t, onError)
        }
        try {
            // --- AND-17: influenced_open (app_opened) — once per foreground session ---
            // AND-29: skip trackAppOpened when consent is required but not yet given.
            // The call is suppressed here rather than buffered — explicit API calls go through
            // DevicesImpl.gateOrBuffer(); the foreground observer fires a new event per session,
            // so there is no value in buffering a stale "previous session" app_opened.
            val consentAllows = isConsentGranted?.invoke() != false // null → allowed (no gating)
            if (sentThisSession.compareAndSet(false, true)) {
                if (consentAllows) {
                    // Fire-and-forget via EventTracker's scope (already in its own scope.launch).
                    // Use scope.launch here only if eventTracker is non-null and we need async;
                    // EventTracker.trackAppOpened() already dispatches internally on its own scope.
                    try {
                        eventTracker?.trackAppOpened()
                    } catch (t: Throwable) {
                        // D18: never propagate from a lifecycle callback
                        EspressoLogger.reportError("EspressoForegroundObserver", t, onError)
                    }
                }
            }

            // While consent is missing (or the SDK is disabled) nothing is sent and nothing is stored: not even the status
            // the next foreground would compare against (NSDK-06 AC2).
            if (!consentAllows) return

            // --- AND-10: permission change detection ---
            val now = permissionStatusProvider().name.lowercase()   // e.g. "granted", "denied", "undetermined"
            val last = store.get(KEY_PERM_STATUS)

            // Dedup: only fire when both baseline and current exist AND they differ.
            // First launch (last == null): write without firing (no prior baseline).
            if (last != null && last != now) {
                // Launch SILENT best-effort coroutine — errors handled inside LifecycleRecorder.
                // The scope is injected: tests use TestScope (synchronous), production uses IO scope.
                val write = scope.launch {
                    try {
                        recorder.recordLifecycle("permission", from = last, to = now)
                    } catch (t: Throwable) {
                        // D18: recordLifecycle is already silent, but catch here for safety
                        EspressoLogger.reportError("EspressoForegroundObserver", t, onError)
                    }
                }
                eventTracker?.noteWrite(write)
            }

            // Always persist the current status so the NEXT foreground check has a baseline.
            store.put(KEY_PERM_STATUS, now)
        } catch (t: Throwable) {
            // D18: never propagate from a lifecycle callback
            EspressoLogger.reportError("EspressoForegroundObserver", t, onError)
        }
    }

    /**
     * Internal overload used by unit tests (avoids dependency on [LifecycleOwner]).
     */
    internal fun onStop() {
        try {
            sentThisSession.set(false)
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoForegroundObserver", t, onError)
        }
    }

    /**
     * Removes this observer from [ProcessLifecycleOwner] and cancels the internal scope.
     *
     * Call from the SDK's [destroy] / teardown flow (AND-2 / #816).
     */
    fun unregister() {
        try {
            ProcessLifecycleOwner.get().lifecycle.removeObserver(this)
        } catch (_: Throwable) {
            // ignore — observer may not be registered in some test contexts
        }
        ownedJob.cancel()
    }

    /**
     * Convenience alias for [unregister] so SDK teardown code can call `observer.destroy()`
     * mirroring the RN SDK's `destroy()` symbol.
     */
    fun destroy() = unregister()

    /**
     * Registers this observer with [ProcessLifecycleOwner].
     *
     * Called by the SDK's [initialize] path (or App Startup AND-28). Idempotent:
     * calling twice does not register twice (lifecycle API deduplicates by reference).
     *
     * Must be called on the main thread (Lifecycle API requirement).
     */
    fun register() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }
}
