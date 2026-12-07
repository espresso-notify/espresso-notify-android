package com.espressonotify.android.events

import com.espressonotify.android.storage.AesGcmCipher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.spec.SecretKeySpec

/**
 * Unit tests for [EventQueue] (AND-22 / #836).
 *
 * Acceptance criteria:
 *  EQ-1  enqueue adds an entry; peek returns it.
 *  EQ-2  enqueue with duplicate dedupKey is a no-op (dedup).
 *  EQ-3  enqueue multiple distinct entries; peek returns all in order.
 *  EQ-4  removeAll removes exactly the specified entries.
 *  EQ-5  clear removes all entries.
 *  EQ-6  size() reflects the count accurately.
 *  EQ-7  peek on empty queue returns empty list (no throw).
 *  EQ-8  The unused action and value fields of an earlier build's file are dropped and never sent.
 *  EQ-9  Entries survive across separate EventQueue instances (file persistence).
 *  EQ-10 MAX_SIZE cap: enqueue beyond 500 drops oldest entries.
 *  EQ-10b The 501st event drops exactly the oldest one: the 500 newest stay, in order, and the drop is counted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EventQueueTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    @After
    fun clear() {
        EventQueue(context).clear()
    }

    private fun queue() = EventQueue(context)

    private fun entry(
        notificationId: Long = 42L,
        event: String = "opened",
        pushToken: String = "token-abc",
    ) = EventQueue.Entry(notificationId, event, pushToken)

    // EQ-1: enqueue + peek round-trip
    @Test
    fun `EQ-1 enqueue adds entry and peek returns it`() {
        val q = queue()
        q.enqueue(entry(notificationId = 1L, event = "opened"))
        val entries = q.peek()
        assertEquals("peek must return exactly 1 entry", 1, entries.size)
        assertEquals(1L, entries[0].notificationId)
        assertEquals("opened", entries[0].event)
        assertEquals("token-abc", entries[0].pushToken)
    }

    // EQ-2: duplicate dedupKey is a no-op
    @Test
    fun `EQ-2 enqueue with same dedupKey is a no-op`() {
        val q = queue()
        q.enqueue(entry(notificationId = 10L, event = "opened", pushToken = "tok"))
        q.enqueue(entry(notificationId = 10L, event = "opened", pushToken = "tok")) // duplicate
        assertEquals("duplicate entry must be ignored — queue must have exactly 1 entry", 1, q.size())
    }

    // EQ-3: multiple distinct entries
    @Test
    fun `EQ-3 enqueue multiple distinct entries all appear in peek`() {
        val q = queue()
        q.enqueue(entry(notificationId = 1L, event = "opened"))
        q.enqueue(entry(notificationId = 2L, event = "clicked"))
        q.enqueue(entry(notificationId = 3L, event = "converted"))
        val entries = q.peek()
        assertEquals(3, entries.size)
        assertEquals(1L, entries[0].notificationId)
        assertEquals(2L, entries[1].notificationId)
        assertEquals(3L, entries[2].notificationId)
    }

    // EQ-4: removeAll removes exactly specified entries
    @Test
    fun `EQ-4 removeAll removes only specified entries`() {
        val q = queue()
        q.enqueue(entry(notificationId = 1L, event = "opened", pushToken = "tok"))
        q.enqueue(entry(notificationId = 2L, event = "clicked", pushToken = "tok"))
        q.enqueue(entry(notificationId = 3L, event = "dismissed", pushToken = "tok"))

        // Remove only entry 1 and 3.
        q.removeAll(
            setOf(
                Triple(1L, "opened", "tok"),
                Triple(3L, "dismissed", "tok"),
            ),
        )

        val remaining = q.peek()
        assertEquals("must have exactly 1 remaining entry", 1, remaining.size)
        assertEquals(2L, remaining[0].notificationId)
        assertEquals("clicked", remaining[0].event)
    }

    // EQ-5: clear removes all
    @Test
    fun `EQ-5 clear removes all entries`() {
        val q = queue()
        q.enqueue(entry(notificationId = 1L))
        q.enqueue(entry(notificationId = 2L, event = "clicked"))
        q.clear()
        assertEquals("queue must be empty after clear()", 0, q.size())
    }

    // EQ-6: size() accuracy
    @Test
    fun `EQ-6 size reflects entry count`() {
        val q = queue()
        assertEquals(0, q.size())
        q.enqueue(entry(notificationId = 1L, event = "opened"))
        assertEquals(1, q.size())
        q.enqueue(entry(notificationId = 2L, event = "opened"))
        assertEquals(2, q.size())
    }

    // EQ-7: peek on empty queue
    @Test
    fun `EQ-7 peek on empty queue returns empty list without throwing`() {
        val q = queue()
        val entries = q.peek()
        assertTrue("peek on empty queue must return an empty list", entries.isEmpty())
    }

    // EQ-8: the unused action and value fields are gone (T40, NSDK-10 AC4)
    @Test
    fun `EQ-8 action and value of a file written by an earlier build are dropped and never sent`() {
        val cipher = AesGcmCipher { SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES") }
        File(context.filesDir, "espresso_event_queue.json").writeText(
            """[{"notification_id":77,"event":"clicked","push_token":"tok","action":"buy_now","created_at":1},""" +
                """{"notification_id":88,"event":"converted","push_token":"tok","value":29.99,"created_at":2}]""",
        )
        val q = EventQueue(context, cipher)

        val entries = q.peek()
        assertEquals(2, entries.size)
        assertEquals(77L, entries[0].notificationId)
        assertEquals(88L, entries[1].notificationId)

        val click = entries[0].requestBody("tok")
        assertTrue("the click is sent as clicked", click.contains("\"event\":\"clicked\""))
        assertTrue("no action on the wire", !click.contains("action") && !click.contains("buy_now"))
        val conversion = entries[1].requestBody("tok")
        assertTrue("the conversion is sent as converted", conversion.contains("\"event\":\"converted\""))
        assertTrue("no value on the wire", !conversion.contains("\"value\"") && !conversion.contains("29.99"))
        q.clear()
    }

    // EQ-9: persistence across instances
    @Test
    fun `EQ-9 entries survive across separate EventQueue instances`() {
        queue().enqueue(entry(notificationId = 99L, event = "received", pushToken = "tok-persist"))

        // New instance — reads from the same file.
        val fresh = EventQueue(context)
        val entries = fresh.peek()
        assertEquals("entry must persist in file across EventQueue instances", 1, entries.size)
        assertEquals(99L, entries[0].notificationId)
        assertEquals("received", entries[0].event)
        assertEquals("tok-persist", entries[0].pushToken)
    }

    // EQ-10b (T101, NSDK-04 edge case "the queue holds 500"): the 501st event drops the OLDEST one, by identity, not just the size
    @Test
    fun `EQ-10b the 501st event drops the oldest entry and keeps the 500 newest in order`() {
        val q = queue()
        val before = EventQueue.dropped()
        for (i in 1..500) q.enqueue(EventQueue.Entry(i.toLong(), "opened", "tok"))
        assertEquals("500 events fit", 500, q.size())
        assertEquals("and none was dropped", before, EventQueue.dropped())

        q.enqueue(EventQueue.Entry(501L, "opened", "tok"))

        assertEquals(500, q.size())
        assertEquals("the oldest (1) is the one that left, the newest (501) is in, in order", (2L..501L).toList(), q.peek().map { it.notificationId })
        assertEquals("one event was dropped", before + 1, EventQueue.dropped())

        q.enqueue(EventQueue.Entry(502L, "opened", "tok"))

        assertEquals("then the next oldest (2) leaves", (3L..502L).toList(), q.peek().map { it.notificationId })
        assertEquals(before + 2, EventQueue.dropped())
    }

    // EQ-10: MAX_SIZE cap (test with a smaller threshold by checking cap behaviour at 501 entries)
    @Test
    fun `EQ-10 queue caps at MAX_SIZE and drops oldest entries`() {
        val q = queue()
        // Enqueue 502 distinct entries (different notification_id each time to bypass dedup).
        for (i in 1..502) {
            q.enqueue(
                EventQueue.Entry(
                    notificationId = i.toLong(),
                    event = "opened",
                    pushToken = "tok",
                ),
            )
        }

        val size = q.size()
        assertTrue(
            "Queue size must be capped at MAX_SIZE (500) but was $size",
            size <= 500,
        )
        // The first entries (oldest) should have been dropped; the latest should be present.
        val entries = q.peek()
        val ids = entries.map { it.notificationId }
        assertTrue(
            "Latest entry (id=502) must be in the queue after cap",
            502L in ids,
        )
        assertTrue(
            "Entry 1 (oldest) must have been dropped after cap",
            1L !in ids,
        )
    }
}

// feature: queue.offline
// feature: queue.cap
