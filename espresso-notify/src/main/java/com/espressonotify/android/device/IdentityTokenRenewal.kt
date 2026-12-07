package com.espressonotify.android.device

import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.transport.EspressoHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * The identity token and its single renewal (JWT-24, JWT-25, JWT-26, JWT-28, JWT-29).
 *
 * A project that verifies identity wants a signed token (a JWT the app's server mints, `sub` = the external id) with every call
 * that links a device to a user or reads that user's data. A token expires, so the app gives the SDK a provider,
 * `EspressoConfig.identityTokenProvider`, and [run] drives a call like this:
 *
 *  1. send the call with the token the app passed, else the one kept for the user;
 *  2. answered 401 `identity_token_expired` and a provider is configured: ask the provider ONCE (calls of one user that expire
 *     together share that one provider call), keep the new token and send the call again ONCE;
 *  3. no provider, a provider that throws or returns nothing, a second failure, or any other error (another 401, 403, 400,
 *     503): the error of the call reaches the app. The provider is never asked for them, and nothing loops.
 *
 * A call that finds another call of the same user already renewed the token (its own token is older than the kept one) sends
 * the kept token and does not ask the provider again.
 *
 * Where a token lives: in memory per user, and in the secure store for the identified user only (what a token rotation after a
 * restart sends; [create] writes it). It is never written to the offline queue and never logged. [clear] is the logout: it
 * drops every token, and a renewal that ends after it is dropped (the epoch).
 *
 * @param provider  The app's provider, or null when the project does not verify identity.
 * @param stored    The token the secure store keeps for a user (the identified one), or null: the last resort.
 * @param onRenewed Called, outside any lock, with the user and the token the provider just returned.
 */
internal class IdentityTokenRenewal(
    private val provider: (suspend (externalId: String) -> String)? = null,
    private val stored: (String) -> String? = { null },
    private val onRenewed: (String, String) -> Unit = { _, _ -> },
) {

    companion object {
        /**
         * The renewal the running SDK uses: the app's [provider], the token [store] keeps for the identified user as the last
         * resort, and a renewed token written back to [store] while its user is still the identified one (so a renewal that
         * ends after a logout, or after another user identified, writes nothing).
         */
        fun create(provider: (suspend (externalId: String) -> String)?, store: SecureStore): IdentityTokenRenewal =
            IdentityTokenRenewal(
                provider = provider,
                stored = { id -> if (store.get(DeviceIdentityManager.KEY_EXTERNAL_ID) == id) store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN) else null },
                onRenewed = { id, token ->
                    if (store.get(DeviceIdentityManager.KEY_EXTERNAL_ID) == id) store.put(DeviceIdentityManager.KEY_IDENTITY_TOKEN, token)
                },
            )

        /** A 401 whose code says only the time failed (any other 401 is a bad project key). */
        private fun isExpired(error: EspressoHttpException): Boolean = error.status == 401 && error.code == "identity_token_expired"

        /** A token the SDK sends: non-empty, else none (an empty string is no token). */
        private fun usable(value: String?): String? = value?.takeIf { it.isNotEmpty() }
    }

    /** How a provider call ended, for the callers that waited for it. */
    private sealed interface Outcome {
        /** The call finished: [token] is the new token, or null when it failed, returned nothing or a logout came meanwhile. */
        class Finished(val token: String?) : Outcome

        /** The coroutine that made the call was cancelled: a waiting caller makes it again. */
        object Abandoned : Outcome
    }

    private val lock = Any()

    /** The token of each user the app handed over or the provider renewed. */
    private val tokens = HashMap<String, String>()

    /** The provider calls under way, by external id. */
    private val renewals = HashMap<String, CompletableDeferred<Outcome>>()

    /** Changes at every logout, so a renewal that ends after it does not bring a token back. */
    private var epoch = 0

    /**
     * Runs [send] with the token for [externalId]: [token] when the app passed one, else the one kept for the user. The call is
     * repeated once with a renewed token on 401 `identity_token_expired`. A call with no user is never renewed.
     */
    suspend fun <T> run(externalId: String?, token: String?, send: suspend (String?) -> T): T {
        if (externalId.isNullOrEmpty()) return send(usable(token))

        var sent: String? = usable(token)
        synchronized(lock) {
            val given = sent
            if (given != null) tokens[externalId] = given else sent = tokens[externalId]
        }
        if (sent == null) {
            val fromStore = usable(stored(externalId))
            if (fromStore != null) {
                sent = fromStore
                synchronized(lock) { tokens[externalId] = fromStore }
            }
        }

        try {
            return send(sent)
        } catch (original: EspressoHttpException) {
            if (provider == null || !isExpired(original)) throw original
            // Another call of this user may have renewed the token while this one was on its way.
            val kept = synchronized(lock) { tokens[externalId] }
            val fresh = if (kept != null && kept != sent) kept else renew(externalId)
            if (fresh == null) throw original
            return send(fresh)
        }
    }

    /** The token kept for [externalId] (the one that worked on the last call), or null. */
    fun token(externalId: String): String? = synchronized(lock) { tokens[externalId] }

    /**
     * Keeps [token] as the token of [externalId] without a call: an `identify` for the user the device already has is skipped,
     * and the token that came with it must still be the one the next request sends. An empty or missing token changes nothing.
     */
    fun keep(externalId: String, token: String?) {
        val usable = usable(token) ?: return
        synchronized(lock) { tokens[externalId] = usable }
    }

    /** The logout (and a successful erase): no token of any user stays in the SDK. */
    fun clear() {
        synchronized(lock) {
            epoch++
            tokens.clear()
        }
    }

    /** One provider call per user at a time; null when it throws, returns no text, or a logout came meanwhile. */
    private suspend fun renew(externalId: String): String? {
        val provider = provider ?: return null
        while (true) {
            val mine = CompletableDeferred<Outcome>()
            var started = 0
            val running = synchronized(lock) {
                val existing = renewals[externalId]
                if (existing == null) {
                    renewals[externalId] = mine
                    started = epoch
                }
                existing
            }
            if (running != null) {
                when (val outcome = running.await()) {
                    is Outcome.Finished -> return outcome.token
                    Outcome.Abandoned -> continue
                }
            }

            var outcome: Outcome = Outcome.Abandoned
            try {
                val answer = try {
                    provider(externalId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    null
                }
                val kept = synchronized(lock) {
                    val token = usable(answer)
                    if (token != null && started == epoch) {
                        tokens[externalId] = token
                        token
                    } else {
                        null
                    }
                }
                if (kept != null) onRenewed(externalId, kept)
                outcome = Outcome.Finished(kept)
                return kept
            } finally {
                synchronized(lock) { renewals.remove(externalId) }
                mine.complete(outcome)
            }
        }
    }
}
