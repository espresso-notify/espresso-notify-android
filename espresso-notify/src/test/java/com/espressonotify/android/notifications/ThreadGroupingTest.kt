package com.espressonotify.android.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import com.espressonotify.android.testing.ContractFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * NSDK-02 (T92): a push with a `thread_id` is grouped with the other pushes of its thread, and its `badge` becomes the count of
 * the notification (`setNumber`). The push is the generated `fcm_android_native_no_image` fixture (`thread_id`
 * `offers-thread`, `badge` 3); the fixtures the backend sends are the only source of the keys.
 *
 *  TG-1  Two pushes of one thread post one group: both notifications carry the thread's group key and there is one summary of
 *        that group (a group summary, InboxStyle) listing both.
 *  TG-2  Two threads are two groups with a summary each; a push with no `thread_id` stays in the general group and keeps the
 *        general summary.
 *  TG-3  Removing the last notification of a thread removes its summary and leaves the other thread's.
 *  TG-4  A thread with one notification still has its group key (the summary is hidden by the system until a second arrives).
 *  BD-1  `badge` reaches `Notification.number`; no badge, or a value that is not a number of 0 or more, leaves it 0.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ThreadGroupingTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val base = ContractFixtures.fcmData("fcm_android_native_no_image") - "collapse_key" - "category"
    private val thread = base.getValue("thread_id")

    @Before
    fun setUp() {
        ChannelManager.ensure(context)
        manager.cancelAll()
    }

    private fun push(id: Long, vararg overrides: Pair<String, String>, drop: Set<String> = emptySet()): Map<String, String> =
        (base - drop) + ("notificationId" to id.toString()) + ("title" to "Title $id") + ("body" to "Body $id") + overrides.toMap()

    private fun children() = manager.activeNotifications.filter { it.tag != NotificationFactory.SUMMARY_TAG }
    private fun summaries() = manager.activeNotifications.filter { it.tag == NotificationFactory.SUMMARY_TAG }

    @Test
    fun `TG-1 two pushes of one thread post one group with one summary that lists both`() {
        NotificationFactory.post(context, push(1), null)
        NotificationFactory.post(context, push(2), null)

        val group = NotificationFactory.threadGroupKey(thread)
        assertEquals(listOf(group, group), children().map { it.notification.group })
        val summary = summaries().single()
        assertEquals(group, summary.notification.group)
        assertEquals(NotificationFactory.threadSummaryId(thread), summary.id)
        assertTrue("a group summary", summary.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0)
        assertTrue("an InboxStyle", summary.notification.extras.getString(Notification.EXTRA_TEMPLATE)!!.contains("InboxStyle"))
        val lines = summary.notification.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)!!.map { it.toString() }
        assertTrue("lists the first push: $lines", lines.any { it.contains("Title 1") })
        assertTrue("lists the second push: $lines", lines.any { it.contains("Title 2") })
    }

    @Test
    fun `TG-2 two threads are two groups and a push without a thread keeps the general group`() {
        NotificationFactory.post(context, push(1), null)
        NotificationFactory.post(context, push(2, "thread_id" to "other-thread"), null)
        NotificationFactory.post(context, push(3, drop = setOf("thread_id")), null)

        val groups = children().associate { it.notification.extras.getString(Notification.EXTRA_TITLE) to it.notification.group }
        assertEquals(NotificationFactory.threadGroupKey(thread), groups["Title 1"])
        assertEquals(NotificationFactory.threadGroupKey("other-thread"), groups["Title 2"])
        assertEquals(NotificationFactory.GROUP_KEY, groups["Title 3"])
        assertEquals(
            setOf(NotificationFactory.threadSummaryId(thread), NotificationFactory.threadSummaryId("other-thread"), NotificationFactory.SUMMARY_ID),
            summaries().map { it.id }.toSet(),
        )
    }

    @Test
    fun `TG-3 removing the last notification of a thread removes its summary and keeps the other one`() {
        NotificationFactory.post(context, push(1), null)
        NotificationFactory.post(context, push(2, "thread_id" to "other-thread"), null)

        NotificationFactory.cancel(context, 1)
        EspressoDismissReceiver().onReceive(context, Intent().putExtra("notification_id", 1L))

        assertEquals(listOf(NotificationFactory.threadSummaryId("other-thread")), summaries().map { it.id })
        assertEquals(1, children().size)
    }

    @Test
    fun `TG-4 a thread with one notification is already in its group`() {
        NotificationFactory.post(context, push(1), null)

        assertEquals(NotificationFactory.threadGroupKey(thread), children().single().notification.group)
    }

    @Test
    fun `BD-1 badge reaches the number of the notification and a bad one is ignored`() {
        NotificationFactory.post(context, push(1), null)
        assertEquals("the fixture's badge is 3", 3, children().single().notification.number)

        for ((id, badge) in listOf(2L to "0", 3L to "12", 4L to "abc", 5L to "-1", 6L to "3.5", 7L to "", 8L to "99999999999")) {
            NotificationFactory.post(context, push(id, "badge" to badge, "thread_id" to "t$id"), null)
        }
        val numbers = children().associate { it.notification.extras.getString(Notification.EXTRA_TITLE) to it.notification.number }
        assertEquals(0, numbers["Title 2"])
        assertEquals(12, numbers["Title 3"])
        for (title in listOf("Title 4", "Title 5", "Title 6", "Title 7", "Title 8")) assertEquals("$title has no number", 0, numbers[title])

        manager.cancelAll()
        NotificationFactory.post(context, push(9, drop = setOf("badge")), null)
        assertEquals("no badge", 0, children().single().notification.number)
    }
}
