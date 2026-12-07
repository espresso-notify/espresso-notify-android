package com.espressonotify.android.events

import android.content.Context
import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel
import com.espressonotify.android.device.UserEntries
import com.espressonotify.android.transport.Transport
import kotlinx.coroutines.CancellationException

/**
 * The pending entries of the user the device has, as the running SDK holds them: the durable [EventQueue] and the calls of the
 * [ConsentBuffer] (NPA-58). Android queues events only: metadata is sent when the app sets it and is never queued.
 *
 * A switch waits for the writes already asked and for a running [EventQueueDrain], records the entries in memory (nothing is
 * written to them), and holds every drain until it ends. Its one flush sends only those entries.
 *
 * @param awaitWrites Returns once every event tracked before the call is written ([EventTracker.awaitWrites]).
 * @param resume      Asks for a drain after a switch, for the entries created while it was under way.
 */
internal class QueuedUserEntries(
    private val context: Context,
    private val transport: Transport,
    private val currentToken: () -> String?,
    private val awaitWrites: suspend () -> Unit,
    private val consentBuffer: ConsentBuffer,
    private val resume: () -> Unit,
) : UserEntries {

    override suspend fun begin(): UserEntries.Switching {
        awaitWrites()
        val queue = EventQueue(context)
        val queued = EventQueueDrain.beginSwitch(queue)
        val held = consentBuffer.snapshot()
        return object : UserEntries.Switching {
            override suspend fun flush() {
                try {
                    EventQueueDrain(queue, transport, currentToken).run(force = true, only = queued)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    // Best effort: an event that cannot go must not keep the next user from signing in.
                    EspressoLogger.sdkLog(LogLevel.WARN, "Identity", "the pending events could not be sent before the switch (${EspressoLogger.describe(t)})")
                }
            }

            override fun discard() {
                queue.discard(queued)
                consentBuffer.remove(held)
            }

            override fun end() {
                queue.endSwitch()
                resume()
            }
        }
    }
}
