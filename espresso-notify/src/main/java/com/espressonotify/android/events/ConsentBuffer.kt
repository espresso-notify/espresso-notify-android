package com.espressonotify.android.events

import java.util.concurrent.ConcurrentLinkedDeque

/**
 * The calls made while consent is required and not given, held in memory and replayed in order when it is given (AND-29 / #886).
 * It holds at most [max] of them; a call over the cap is dropped. A user switch deletes the ones that were held when it started
 * (NPA-58): they are the previous user's and are never replayed.
 */
internal class ConsentBuffer(private val max: Int) {

    /** One held call; an object of its own, so two equal calls are told apart. */
    internal class Held(val replay: () -> Unit)

    private val held = ConcurrentLinkedDeque<Held>()

    fun add(call: () -> Unit) {
        if (held.size < max) held.addLast(Held(call))
    }

    /** Takes the oldest held call, or null when there is none. */
    fun poll(): (() -> Unit)? = held.pollFirst()?.replay

    /** The calls held now. */
    fun snapshot(): List<Held> = held.toList()

    /** Deletes the [calls] of an earlier [snapshot]; the ones held since stay. */
    fun remove(calls: List<Held>) {
        held.removeAll(calls.toSet())
    }

    fun clear() = held.clear()
}
