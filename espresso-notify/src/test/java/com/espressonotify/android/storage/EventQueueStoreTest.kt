package com.espressonotify.android.storage

import com.espressonotify.android.events.EventQueue
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import javax.crypto.spec.SecretKeySpec

/**
 * NSDK-04 AC11 (G-36, G-S4): the persisted queue is encrypted at rest and written atomically. A unit test has no Android
 * Keystore, so the file is sealed with the same [AesGcmCipher] the Keystore key feeds, given a software key.
 *
 *  ES-1  The file is not plain JSON and holds none of the event's text (token, user id, event name).
 *  ES-2  The queue reads back through another instance with the same key, and a different key reads nothing and removes the file.
 *  ES-3  A write that fails after the temp file is written leaves the previous queue byte for byte, and no temp file.
 *  ES-4  A cipher that fails on a write keeps the previous queue.
 *  ES-5  A temp file a crash left behind is never read, and the next write replaces it.
 *  ES-6  A plain queue of an earlier build is read without losing an entry and sealed at once.
 *  ES-7  Without a cipher nothing is written to disk, and the queue still works in memory; clear empties it.
 *  ES-8  clear removes the file and a leftover temp file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EventQueueStoreTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val file get() = File(context.filesDir, "espresso_event_queue.json")
    private val tmp get() = File(context.filesDir, "espresso_event_queue.json.tmp")
    private val keyA = AesGcmCipher { SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES") }
    private val keyB = AesGcmCipher { SecretKeySpec(ByteArray(32) { (it + 101).toByte() }, "AES") }

    private val sentinelToken = "SENTINEL-FCM-TOKEN-do-not-leak-0123456789"
    private val sentinelUser = "sentinel-user-ana@example.com"

    private fun entry(id: Long, event: String = "opened") =
        EventQueue.Entry(id, event, sentinelToken, createdAt = 1_700_000_000_000L)

    @Before
    fun setUp() {
        EventQueue(context, keyA).clear()
        EventQueue(context, null).clear()
    }

    @After
    fun tearDown() {
        EventQueue(context, keyA).clear()
        EventQueue(context, null).clear()
    }

    @Test
    fun `ES-1 the file on disk is not plain JSON and holds none of the event text`() {
        val queue = EventQueue(context, keyA)
        queue.enqueue(entry(8123))
        queue.enqueue(
            EventQueue.Entry(0, "lifecycle:identity", sentinelToken, eventId = "0a1b2c3d-0000-4000-8000-0000000000aa",
                path = "/v1/devices/lifecycle", kind = "identity", from = "", to = sentinelUser, externalId = sentinelUser, createdAt = 1L),
        )

        val raw = file.readBytes()
        val text = String(raw, Charsets.ISO_8859_1)

        assertTrue("the file exists", raw.isNotEmpty())
        assertFalse("the first byte is not a JSON array", text.trimStart().startsWith("["))
        assertTrue("it does not parse as JSON", runCatching { JSONArray(text) }.isFailure)
        for (secret in listOf(sentinelToken, sentinelUser, "opened", "notification_id", "identity", "push_token")) {
            assertFalse("the file must not contain \"$secret\"", text.contains(secret))
        }
    }

    @Test
    fun `ES-2 another instance with the same key reads the queue and a different key reads nothing`() {
        EventQueue(context, keyA).enqueue(entry(1))
        EventQueue(context, keyA).enqueue(entry(2))

        assertEquals(listOf(1L, 2L), EventQueue(context, keyA).peek().map { it.notificationId })
        assertEquals(sentinelToken, EventQueue(context, keyA).peek().first().pushToken)

        // a file restored by a backup on a device whose Keystore holds another key
        assertTrue(EventQueue(context, keyB).peek().isEmpty())
        assertFalse("the unreadable file is removed", file.exists())
    }

    @Test
    fun `ES-3 a failure after the temp file is written keeps the previous queue byte for byte`() {
        val good = EventQueueStore(file, keyA)
        assertTrue(good.write("""[{"notification_id":1,"event":"opened","push_token":"t"}]""".toByteArray()))
        val before = file.readBytes()

        val interrupted = EventQueueStore(file, keyA, beforeRename = { throw IOException("killed before the rename") })
        assertFalse(interrupted.write("""[{"notification_id":2,"event":"opened","push_token":"t"}]""".toByteArray()))

        assertArrayEquals("the file is the old one", before, file.readBytes())
        assertFalse("no temp file is left", tmp.exists())
        assertEquals("""[{"notification_id":1,"event":"opened","push_token":"t"}]""", String(good.read()!!))
    }

    @Test
    fun `ES-4 a cipher that fails on a write keeps the previous queue`() {
        val queue = EventQueue(context, keyA)
        queue.enqueue(entry(1))
        val failing = object : QueueCipher {
            override fun encrypt(plain: ByteArray): ByteArray = throw java.security.GeneralSecurityException("keystore busy")
            override fun decrypt(sealed: ByteArray): ByteArray = keyA.decrypt(sealed)
        }

        EventQueue(context, failing).enqueue(entry(2))

        assertEquals(listOf(1L), EventQueue(context, keyA).peek().map { it.notificationId })
    }

    @Test
    fun `ES-5 a temp file left by a crash is never read and the next write replaces it`() {
        EventQueue(context, keyA).enqueue(entry(1))
        tmp.writeBytes(byteArrayOf(1, 2, 3, 4, 5)) // half of a write that never reached the rename

        assertEquals(listOf(1L), EventQueue(context, keyA).peek().map { it.notificationId })

        EventQueue(context, keyA).enqueue(entry(2))
        assertEquals(listOf(1L, 2L), EventQueue(context, keyA).peek().map { it.notificationId })
        assertFalse("the write consumed the temp file", tmp.exists())
    }

    @Test
    fun `ES-6 a plain queue of an earlier build is read whole and sealed at once`() {
        file.writeText(
            """[{"notification_id":5,"event":"opened","push_token":"$sentinelToken"},{"notification_id":6,"event":"clicked","push_token":"$sentinelToken","action":"buy"}]""",
        )

        val entries = EventQueue(context, keyA).peek()

        assertEquals(listOf(5L, 6L), entries.map { it.notificationId })
        assertTrue("the click is read as clicked and its old action is not sent", entries[1].requestBody("tok").let { it.contains("\"event\":\"clicked\"") && !it.contains("action") && !it.contains("buy") })
        val onDisk = String(file.readBytes(), Charsets.ISO_8859_1)
        assertFalse("the file no longer holds the token in clear", onDisk.contains(sentinelToken))
        assertEquals("and reads back", listOf(5L, 6L), EventQueue(context, keyA).peek().map { it.notificationId })
    }

    @Test
    fun `ES-7 without a cipher nothing is written to disk and the queue works in memory`() {
        val queue = EventQueue(context, null)
        queue.enqueue(entry(1))
        queue.enqueue(entry(2))

        assertFalse("no file", file.exists())
        assertFalse("no temp file", tmp.exists())
        assertEquals(listOf(1L, 2L), EventQueue(context, null).peek().map { it.notificationId })

        queue.clear()
        assertEquals(0, EventQueue(context, null).size())
    }

    @Test
    fun `ES-8 clear removes the file and a leftover temp file`() {
        val queue = EventQueue(context, keyA)
        queue.enqueue(entry(1))
        tmp.writeBytes(byteArrayOf(9))

        queue.clear()

        assertFalse(file.exists())
        assertFalse(tmp.exists())
        assertNull(EventQueueStore(file, keyA).read())
    }
}
