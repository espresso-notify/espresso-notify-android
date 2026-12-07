package com.espressonotify.android.device

import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.notifications.LifecycleRecorder
import com.espressonotify.android.transport.RetryPolicy
import com.espressonotify.android.transport.withRetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Implements the full identity state machine for AND-19 (#833):
 *
 * ```
 *  ANONYMOUS  ──────  identify(id)  ──────►  IDENTIFIED(id)
 *      ▲                                      │         │
 *      │                                      │         │  identify(other) succeeds
 *      │   logout(), or a switch that fails   │         └──────►  IDENTIFIED(other)
 *      └──────────────────────────────────────┘
 * ```
 *
 * ### Transitions
 *
 * | From            | Action          | Operations                                                              |
 * |-----------------|-----------------|-------------------------------------------------------------------------|
 * | ANONYMOUS       | identify(id)    | POST identify + recordLifecycle("identity", null, id)                   |
 * | IDENTIFIED(id)  | identify(same)  | no-op (debounce)                                                        |
 * | IDENTIFIED(id1) | identify(id2)   | the switch below                                                        |
 * | IDENTIFIED(id)  | logout()        | POST unregister, clear the user, + recordLifecycle("identity", id, null) |
 *
 * ### Throw vs silent (SH-5)
 * - [identify] and [register] → **THROW** on failure (mutation contract). A failure to send the pending events does not throw,
 *   and the unregister of a failed switch never replaces the error of the call.
 * - [logout] → unregister **THROWS** on backend failure (mutation contract). The subsequent
 *   [LifecycleRecorder.recordLifecycle] call is always **SILENT** (best-effort) — lifecycle
 *   failures are routed to [LifecycleRecorder]'s onError callback, never re-thrown.
 *
 * ### Switching users (NPA-17, NPA-57, NPA-58)
 * A switch is any call that links a user while another one is linked: [identify], and a [register] that carries a user. It is one
 * request when it succeeds (the server moves the token, so no unregister goes first) and it fails closed:
 *
 *  1. An older unlink mark gets its attempt.
 *  2. The writes already asked finish, the pending entries are recorded as the previous user's ([UserEntries.begin]) and every
 *     other send waits.
 *  3. One attempt sends them while the token is still the previous user's; right after it, every one still pending is deleted.
 *     Nothing of the previous user is kept for later.
 *  4. The unlink mark of the push token is written ([UnlinkMark]), before the request goes out and before anything of the
 *     previous user is cleared on the phone.
 *  5. The request, with its retries and the one renewal of the identity token. Success: the new user is stored, the mark ends,
 *     lifecycle from the previous user to the new one.
 *  6. Failure, any error (an argument refused before any request included): the previous user is cleared on the phone like a
 *     logout, one POST /v1/devices/unregister of the token the request used is sent (200 or 404 `token_not_found` ends the mark
 *     and records lifecycle from the previous user to none; anything else leaves the mark), and the error of the call reaches
 *     the app unchanged.
 *
 * A switch refused by consent or by the disabled SDK fails the same way, without the flush and without any request: the unregister
 * waits until the SDK may communicate again.
 *
 * ### The unlink mark
 * While it is set, the SDK sends one unregister per marked token, and never an entry: once per process, when it is initialized and
 * may communicate ([attemptAtStartUp], which any [identify] called meanwhile waits for), and before each [identify]. There is no
 * timer. A user still stored when the mark of its token is found at start is cleared ([signOutInterruptedSwitch]): the process
 * died during a switch.
 *
 * ### Wire-format notes
 * [LifecycleRecorder] is responsible for all serialization — it emits the correct field names:
 *  - `push_token` (snake_case — lifecycle is one of the two snake_case push_token endpoints)
 *  - `kind` (NOT `type` — backend `binding:"required"`)
 *  - `from` / `to` (snake_case)
 *
 * ### AND-19 identity machine vs AND-7 DeviceIdentityManager
 * [DeviceIdentityManager] (AND-7) handles raw identify/unregister/updateMetadata calls
 * and their JSON bodies. [IdentityStateMachine] (AND-19) orchestrates the higher-level
 * state transitions that span multiple calls and record lifecycle events.
 *
 * ### Logout keeps the device
 * A logout clears the external id and nothing else: the device id and the signing key stay, as in the React Native SDK
 * (NSDK-07 AC2). A signed route is refused when the device of the signature is not the device of the token (SEC1-08), so a
 * device id that changed at logout would make every signed call after the next login fail.
 *
 * @param lifecycleRecorder [LifecycleRecorder] for posting identity lifecycle events to
 *                          `/v1/devices/lifecycle`.
 * @param identityManager   The SDK's one [DeviceIdentityManager] (G-S20). The machine keeps no copy of the identity: it
 *                          reads and changes the manager's, so `register()` and the machine always agree, and the
 *                          identity the manager restored from the store at start is the machine's too.
 * @param entries           What is pending of the current user, for a switch.
 * @param retry             How an identify that failed in a way that can pass is tried again. It wraps the request only, so a
 *                          switch fails closed once, after the last try.
 * @param mayCommunicate    Whether the SDK may talk to the server now (consent given or not required, and not disabled).
 */
internal class IdentityStateMachine(
    private val lifecycleRecorder: LifecycleRecorder,
    internal val identityManager: DeviceIdentityManager,
    private val entries: UserEntries = UserEntries.None,
    private val retry: RetryPolicy = RetryPolicy.None,
    private val mayCommunicate: () -> Boolean = { true },
) {

    companion object {
        /** The one warning of an unregister that did not release a token. A fixed text: no id, token or answer is ever in it. */
        const val NOT_UNLINKED_WARNING =
            "unlink_not_confirmed: the server did not confirm that the device left the previous user; the SDK tries again at the " +
                "next start or identify."

        /** Whether the start check of the unlink mark is still to be made: once per process, or again after a refused switch. */
        private val startUpPending = AtomicBoolean(true)

        /** Makes the start check due again: a switch could not send its unregister (and, in a test, a new process). */
        internal fun armStartUp() = startUpPending.set(true)
    }

    /** Called when the machine clears the user on the phone without a logout of the app. */
    var onUserCleared: () -> Unit = {}

    /** One identity change at a time: a switch, an identify, a register with a user, a logout and an unlink attempt. */
    private val mutex = Mutex()

    /** The attempt started by [attemptAtStartUp], which an [identify] waits for. */
    @Volatile
    private var startUp: Job? = null

    private val mark: UnlinkMark get() = identityManager.unlinkMark

    /**
     * The current external ID associated with this device: `null` is ANONYMOUS, a string is IDENTIFIED as that user.
     * It is the manager's, so a restart that restored the user from the store starts the machine as that user.
     */
    val currentExternalId: String?
        get() = identityManager.currentExternalId

    /**
     * Clears a user still stored while the unlink mark names the token of the device (or the device has none): the process died
     * during a switch. A mark that only names an older token leaves the user, who linked the current one since. It sends nothing.
     */
    fun signOutInterruptedSwitch() {
        if (!startUpPending.get() || currentExternalId == null) return
        val marked = mark.tokens()
        if (marked.isEmpty()) return
        val stored = identityManager.storedPushToken()
        if (stored == null || stored in marked) clearUser()
    }

    /**
     * The start check of the unlink mark: the first time the SDK may communicate in a process, one unregister per marked token,
     * on [scope]. It does nothing while the SDK may not communicate, and stays due until it may.
     */
    fun attemptAtStartUp(scope: CoroutineScope) {
        if (!mayCommunicate() || !startUpPending.compareAndSet(true, false) || !mark.isSet) return
        val before = startUp
        startUp = scope.launch {
            before?.join()
            try {
                mutex.withLock { releaseMarked() }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                EspressoLogger.sdkLog(LogLevel.WARN, "Identity", NOT_UNLINKED_WARNING)
            }
        }
    }

    /** Returns when the attempt started by [attemptAtStartUp] has its answer (at once when none was started). */
    suspend fun settleStartUp() {
        startUp?.join()
    }

    /**
     * Identifies the device as [externalId], applying the full state machine.
     *
     * Transitions:
     *  - **ANONYMOUS → IDENTIFIED**: POSTs /v1/devices/identify, then records
     *    lifecycle("identity", null, externalId).
     *  - **IDENTIFIED(same) → no-op**: debounced, no network calls.
     *  - **IDENTIFIED(old) → IDENTIFIED(new)**: the switch of the class documentation.
     *
     * **THROWS on failure** (mutation contract, SH-5). A switch that fails leaves the device ANONYMOUS; any other failure
     * changes nothing and records nothing.
     *
     * @param externalId  The caller's user ID to link to this device.
     * @param name        Optional display name.
     * @param metadata    Optional user metadata. The same user with metadata is sent again (no lifecycle event: the user
     *                    did not change), where the same user without it is a no-op.
     * @param identityToken The signed token that proves the user's identity, for a project that verifies it.
     * @param gate        Throws when the SDK may not make the call (consent, disabled). For a switch it is read after the
     *                    switch is detected, so a refused switch fails closed.
     * @throws IllegalStateException on any non-2xx response from identify.
     */
    suspend fun identify(
        externalId: String,
        name: String? = null,
        metadata: Map<String, Any?>? = null,
        identityToken: String? = null,
        gate: () -> Unit = {},
    ) {
        settleStartUp()
        mutex.withLock {
            val previousExternalId = currentExternalId
            val send: suspend () -> Unit = {
                withRetry(retry) {
                    identityManager.identify(externalId = externalId, name = name, metadata = metadata, identityToken = identityToken)
                }
            }
            if (previousExternalId != null && previousExternalId != externalId) {
                // The identify uses the stored push token.
                switchUser(previousExternalId, externalId, gate, pushToken = { identityManager.storedPushToken() }) { send() }
                return
            }
            gate()
            val sameUser = previousExternalId == externalId
            // Debounce: no-op if already identified as this user and there is nothing new to say about them.
            if (sameUser && metadata == null) {
                // The network call is skipped, the new identity token is not: the next request sends it (PAR-01).
                identityManager.keepToken(externalId, identityToken)
                return
            }
            releaseMarked()
            send()
            // The same user again changed no identity, so there is no transition to record.
            if (!sameUser) record(from = null, to = externalId)
        }
    }

    /**
     * A register of the device. With [externalId] of another user than the one linked it is a switch (the class documentation),
     * the register request in place of the identify; with no user, from anonymous or for the same user it is no switch. A
     * register that links a user ends the unlink mark of its token. **Throws** on failure.
     *
     * @param externalId The user the app passed to register, or null.
     * @param gate       Throws when the SDK may not make the call.
     * @param pushToken  The push token the register sends, or null when there is none.
     * @param send       Sends the register of that token and stores the user it linked.
     */
    suspend fun register(externalId: String?, gate: () -> Unit, pushToken: suspend () -> String?, send: suspend (String) -> Unit) {
        if (externalId == null) {
            gate()
            // A switch or an attempt under way ends first, so this register carries the user it leaves.
            mutex.withLock { }
            registerOnce(null, pushToken, send)
            return
        }
        settleStartUp()
        mutex.withLock {
            val previousExternalId = currentExternalId
            if (previousExternalId != null && previousExternalId != externalId) {
                switchUser(previousExternalId, externalId, gate, pushToken) { token -> send(token ?: noPushToken()) }
            } else {
                gate()
                registerOnce(externalId, pushToken, send)
            }
        }
    }

    private suspend fun registerOnce(externalId: String?, pushToken: suspend () -> String?, send: suspend (String) -> Unit) {
        val token = pushToken() ?: noPushToken()
        val linksAUser = externalId != null || currentExternalId != null
        send(token)
        if (linksAUser) mark.remove(token)
    }

    private fun noPushToken(): Nothing = throw IllegalStateException("[espresso-notify] register failed: no FCM token")

    /**
     * The switch from [previous] to [next] (the class documentation). [pushToken] is the token the request sends (null when there
     * is none) and [link] is the request.
     */
    private suspend fun switchUser(
        previous: String,
        next: String,
        gate: () -> Unit,
        pushToken: suspend () -> String?,
        link: suspend (String?) -> Unit,
    ) {
        releaseMarked()
        val refusal = runCatching { gate() }.exceptionOrNull()
        val pending = entries.begin()
        try {
            if (refusal == null) pending.flush()
            pending.discard()
            val stored = identityManager.storedPushToken()
            // Written ahead: from here on a process that dies finds it.
            stored?.let { mark.add(listOf(it)) }
            if (refusal != null) {
                clearUser()
                armStartUp()
                throw refusal
            }
            var used = stored
            try {
                val sent = pushToken()
                if (sent != null) {
                    mark.add(listOf(sent))
                    used = sent
                }
                link(sent)
            } catch (e: CancellationException) {
                // The app gave up on the call: the mark stays for the next attempt and nobody stays signed in.
                clearUser()
                throw e
            } catch (t: Throwable) {
                failClosed(previous, used)
                throw t
            }
            used?.let { mark.remove(it) }
            record(from = previous, to = next)
        } finally {
            pending.end()
        }
    }

    /** What follows a switch that failed: [previous] leaves the phone, and one unregister takes [token] away from them. */
    private suspend fun failClosed(previous: String, token: String?) {
        clearUser()
        if (token == null) return
        if (!mayCommunicate()) {
            armStartUp()
            return
        }
        if (release(token)) record(from = previous, to = null)
    }

    /** One unregister per marked token, when the SDK may communicate. It sends nothing else. */
    private suspend fun releaseMarked() {
        if (!mayCommunicate()) return
        mark.tokens().forEach { release(it) }
    }

    /** One unregister of [token]; `true` when the server released it, which ends its mark. Never throws but for a cancellation. */
    private suspend fun release(token: String): Boolean =
        try {
            identityManager.unlink(token)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            EspressoLogger.sdkLog(LogLevel.WARN, "Identity", NOT_UNLINKED_WARNING)
            false
        }

    /** The user leaves the phone as at a logout: external id, name and identity token. */
    private fun clearUser() {
        identityManager.forgetLocal()
        onUserCleared()
    }

    /**
     * SILENT best-effort: records the identity transition. Errors are routed to LifecycleRecorder's onError callback, never
     * re-thrown. The external id of a login is included so the backend fires the user.identified webhook (CONTRACT.md:160).
     */
    private suspend fun record(from: String?, to: String?) {
        lifecycleRecorder.recordLifecycle(kind = "identity", from = from, to = to, externalId = to)
    }

    /**
     * Logs out the current user — anonymizes the device token on the backend.
     *
     * This calls POST /v1/devices/unregister (sets `user_id = NULL` on the token row —
     * anonimiza, does NOT delete). After a successful unregister, records a lifecycle event
     * `("identity", oldId, null)`. The device id and the signing key are kept.
     *
     * **unregister THROWS on backend failure** (mutation contract, SH-5). The subsequent
     * lifecycle event is always SILENT (never throws; errors → onError).
     *
     * NOTE: this is NOT GDPR erasure. For right-to-erasure, use `forgetDevice()` (AND-30).
     *
     * @throws IllegalStateException on any non-2xx response from POST /v1/devices/unregister.
     */
    suspend fun logout() {
        mutex.withLock {
            val previousExternalId = currentExternalId

            // THROWS on backend failure (mutation contract).
            identityManager.unregister()

            // The device id and the signing key stay (NSDK-07 AC2): only the user is detached, on the server by the unregister
            // above and here by the manager, which cleared its external id, name and identity token.

            // SILENT best-effort: record the logout transition.
            record(from = previousExternalId, to = null)
        }
    }
}
