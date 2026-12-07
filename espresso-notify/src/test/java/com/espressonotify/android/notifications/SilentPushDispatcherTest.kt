package com.espressonotify.android.notifications

import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.testing.ParityConstants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The silent-push listener API and its short in-memory queue (NPA-01 AC1, AC3, AC4; NPA-45), on a fake clock.
 *
 * feature: delivery.silent-push
 *
 *  SP-1   Two listeners are called once each with the notification id and the data.
 *  SP-2   A listener that throws does not stop the other one.
 *  SP-3   A closed handle is never called again.
 *  SP-4   Three events before any listener reach the first listener in arrival order.
 *  SP-5   The 11th event drops the oldest.
 *  SP-6   An event older than 60 s is never delivered, one just under it is.
 *  SP-7   The same message id twice is delivered once (notification id, else the FCM message id), with and without a listener.
 *  SP-8   A second listener registered later gets nothing from the queue.
 *  SP-9   The cap and the window are the shared constants.
 *  SP-10  The id is forgotten after the window, and still remembered exactly at it.
 */
class SilentPushDispatcherTest {

    private var now = 1_000_000L

    @Before
    fun setUp() {
        SilentPushDispatcher.clear()
        SilentPushDispatcher.clock = { now }
    }

    @After
    fun tearDown() {
        SilentPushDispatcher.clear()
        SilentPushDispatcher.clock = System::currentTimeMillis
    }

    private fun event(id: String?, vararg data: Pair<String, String>) = SilentPushEvent(id, mapOf(*data))

    @Test
    fun `SP-1 two listeners are called once each with the id and the data`() {
        val a = mutableListOf<SilentPushEvent>()
        val b = mutableListOf<SilentPushEvent>()
        EspressoNotify.onSilentPush { a += it }
        EspressoNotify.onSilentPush { b += it }

        SilentPushDispatcher.dispatch(event("42", "k" to "v"))

        assertEquals(1, a.size)
        assertEquals(1, b.size)
        assertEquals("42", a[0].notificationId)
        assertEquals(mapOf("k" to "v"), a[0].data)
    }

    @Test
    fun `SP-2 a throwing listener does not stop the other`() {
        val seen = mutableListOf<String?>()
        EspressoNotify.onSilentPush { throw IllegalStateException("the app's bug") }
        EspressoNotify.onSilentPush { seen += it.notificationId }

        SilentPushDispatcher.dispatch(event("1"))

        assertEquals(listOf<String?>("1"), seen)
    }

    @Test
    fun `SP-3 a closed handle is never called`() {
        val seen = mutableListOf<String?>()
        val handle = EspressoNotify.onSilentPush { seen += it.notificationId }
        SilentPushDispatcher.dispatch(event("1"))
        handle.close()

        SilentPushDispatcher.dispatch(event("2"))

        assertEquals(listOf<String?>("1"), seen)
    }

    @Test
    fun `SP-4 three events before any listener reach the first listener in order`() {
        SilentPushDispatcher.dispatch(event("a"))
        SilentPushDispatcher.dispatch(event("b"))
        SilentPushDispatcher.dispatch(event("c"))
        val seen = mutableListOf<String?>()

        EspressoNotify.onSilentPush { seen += it.notificationId }

        assertEquals(listOf<String?>("a", "b", "c"), seen)
    }

    @Test
    fun `SP-5 the 11th event drops the oldest`() {
        for (i in 1..11) SilentPushDispatcher.dispatch(event("m$i"))
        val seen = mutableListOf<String?>()

        EspressoNotify.onSilentPush { seen += it.notificationId }

        assertEquals((2..11).map { "m$it" }, seen)
    }

    @Test
    fun `SP-6 an event older than the window is never delivered`() {
        SilentPushDispatcher.dispatch(event("old"))
        now += 59_999
        SilentPushDispatcher.dispatch(event("young"))
        now += 2 // old is 60.001 s, young is 2 ms
        val seen = mutableListOf<String?>()

        EspressoNotify.onSilentPush { seen += it.notificationId }

        assertEquals(listOf<String?>("young"), seen)
    }

    @Test
    fun `SP-6b an event exactly at the window is kept and one millisecond older is dropped`() {
        SilentPushDispatcher.dispatch(event("edge"))
        now += SilentPushDispatcher.QUEUE_TTL_MS
        val atEdge = mutableListOf<String?>()
        EspressoNotify.onSilentPush { atEdge += it.notificationId }
        assertEquals(listOf<String?>("edge"), atEdge)

        EspressoNotify.reset()
        SilentPushDispatcher.dispatch(event("late"))
        now += SilentPushDispatcher.QUEUE_TTL_MS + 1
        val past = mutableListOf<String?>()
        EspressoNotify.onSilentPush { past += it.notificationId }
        assertTrue(past.isEmpty())
    }

    @Test
    fun `SP-7 the same message id twice is delivered once`() {
        val seen = mutableListOf<String?>()
        EspressoNotify.onSilentPush { seen += it.notificationId }

        SilentPushDispatcher.dispatch(event("7"))
        SilentPushDispatcher.dispatch(event("7"))
        SilentPushDispatcher.dispatch(event(null), "fcm-1")
        SilentPushDispatcher.dispatch(event(null), "fcm-1")
        SilentPushDispatcher.dispatch(event(null), "fcm-2")

        assertEquals(listOf<String?>("7", null, null), seen)
    }

    @Test
    fun `SP-7b a duplicate that waits in the queue is kept once`() {
        SilentPushDispatcher.dispatch(event("7"))
        SilentPushDispatcher.dispatch(event("7"))
        val seen = mutableListOf<String?>()

        EspressoNotify.onSilentPush { seen += it.notificationId }

        assertEquals(listOf<String?>("7"), seen)
    }

    @Test
    fun `SP-8 a second listener registered later gets nothing from the queue`() {
        SilentPushDispatcher.dispatch(event("a"))
        val first = mutableListOf<String?>()
        val second = mutableListOf<String?>()
        EspressoNotify.onSilentPush { first += it.notificationId }

        EspressoNotify.onSilentPush { second += it.notificationId }

        assertEquals(listOf<String?>("a"), first)
        assertTrue(second.isEmpty())
    }

    @Test
    fun `SP-9 the cap and the window are the shared constants`() {
        assertEquals(ParityConstants.int("silent_push.queue_max"), SilentPushDispatcher.QUEUE_MAX)
        assertEquals(ParityConstants.long("silent_push.queue_ttl_ms"), SilentPushDispatcher.QUEUE_TTL_MS)
    }

    @Test
    fun `SP-10 an id is forgotten after the window`() {
        val seen = mutableListOf<String?>()
        EspressoNotify.onSilentPush { seen += it.notificationId }
        SilentPushDispatcher.dispatch(event("7"))
        now += SilentPushDispatcher.QUEUE_TTL_MS + 1

        SilentPushDispatcher.dispatch(event("7"))

        assertEquals(listOf<String?>("7", "7"), seen)
    }

    @Test
    fun `SP-10b an id seen exactly at the window is still remembered, so it is queued and delivered once`() {
        SilentPushDispatcher.dispatch(event("7"))
        now += SilentPushDispatcher.QUEUE_TTL_MS
        SilentPushDispatcher.dispatch(event("7"))
        val seen = mutableListOf<String?>()

        EspressoNotify.onSilentPush { seen += it.notificationId }

        assertEquals(listOf<String?>("7"), seen)
    }

    @Test
    fun `SP-11 the SDK reset forgets the listeners and the queue`() {
        SilentPushDispatcher.dispatch(event("a"))
        EspressoNotify.reset()
        val seen = mutableListOf<String?>()

        EspressoNotify.onSilentPush { seen += it.notificationId }

        assertTrue(seen.isEmpty())
    }
}
