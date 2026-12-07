package com.espressonotify.android.device

import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.EspressoHttpException
import com.espressonotify.android.transport.Transport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The single `DELETE /v1/devices` that `wipeLocalData` makes (NPA-54, AD-298).
 *
 * The request names the device by its old `device_id` only, never by `push_token`: a row the device registered under an earlier
 * token is reached too. The transport signs it with the current key when signing applies, and it carries the identity token the
 * SDK held for the old user (read before the wipe; it lives in memory for this call and is never stored or logged).
 * Nothing is retried: a lost answer needs no recovery step, because the server accepts the next signed register of the kept id and
 * key as a first register.
 */
internal object DeviceErase {

    /** The one warning of an erase the server did not confirm. A fixed text: no id, token or answer is ever in it. */
    const val NOT_CONFIRMED_WARNING =
        "device_erase_not_confirmed: wipeLocalData cleared the phone, but the server did not confirm the erase of the device, " +
            "so it keeps its id. Remove it with your secret key or in the dashboard."

    /**
     * Sends the erase once. Returns `true` when the server confirmed it: 204 (any 2xx), or 404 `not_found` (nothing left to erase).
     * Any other status, a timeout, no network or a request that could not be signed is not confirmed.
     */
    suspend fun send(transport: Transport, deviceId: String, identityToken: String?): Boolean =
        try {
            val body = DeviceIdentityRequests.forgetBody(pushToken = null, deviceId = deviceId, identityToken = identityToken)
            transport.delete(path = EspressoApi.FORGET_DEVICE, bodyJson = body, op = "wipeLocalData", throwOnError = true)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: EspressoHttpException) {
            e.status == 404 && e.code == "not_found"
        } catch (_: Throwable) {
            false
        }
}

/**
 * The erase attempt of `wipeLocalData` that is under way. `register` waits for its answer, so a register called right after the
 * wipe goes out under the id and the key the answer leaves (AD-298). Attempts run one after the other.
 */
internal class DeviceEraseGate {
    private val lock = Any()
    private var last: Job? = null

    /** Queues [operation] on [scope] behind the one before it and returns at once; [settled] waits for it. */
    fun run(scope: CoroutineScope, operation: suspend () -> Unit) {
        synchronized(lock) {
            val previous = last
            last = scope.launch {
                previous?.join()
                operation()
            }
        }
    }

    /** Returns when every attempt queued so far has an answer (at once when none is under way). */
    suspend fun settled() {
        val current = synchronized(lock) { last }
        current?.join()
    }
}
