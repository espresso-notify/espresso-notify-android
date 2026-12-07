package com.espressonotify.android.notifications

import androidx.core.app.NotificationCompat
import com.espressonotify.android.device.InMemorySecureStore
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.HttpTransport
import com.espressonotify.android.transport.Transport
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Unit tests for [CategoryManager] (AND-13 / #827).
 *
 * Acceptance criteria:
 *  TC-CAT-1  registerCategories() GETs /v1/notifications/categories.
 *  TC-CAT-2  200 response with array body is cached verbatim in SecureStore under "categories".
 *  TC-CAT-3  registerCategories() never throws on network error (silent best-effort, SH-5).
 *  TC-CAT-4  registerCategories() never throws on non-2xx response.
 *  TC-CAT-5  registerCategories() does not cache on non-2xx response.
 *  TC-CAT-6  applyActions() adds one NotificationCompat.Action per action entry (cap 4).
 *  TC-CAT-7  applyActions() adds NO actions when the categoryIdentifier is not cached.
 *  TC-CAT-8  applyActions() never throrws when the cached JSON is malformed (silent, D18).
 *  TC-CAT-9  applyActions() reuses the cache — no network call is made.
 *  TC-CAT-10 applyActions() action PendingIntents use FLAG_IMMUTABLE for non-input actions.
 *  TC-CAT-11 applyActions() action PendingIntents use FLAG_MUTABLE + RemoteInput for input actions.
 *  TC-CAT-12 applyActions() respects the 4-action cap even if the backend sends more.
 *  TC-CAT-13 getCachedCategory() returns null when nothing has been fetched yet.
 *  TC-CAT-14 Action titles come from the action's "title" field.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class CategoryManagerTest {

    private lateinit var server: MockWebServer
    private lateinit var transport: Transport
    private lateinit var store: InMemorySecureStore
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store = InMemorySecureStore()
        transport = HttpTransport(
            baseUrl = server.url("/").toString().trimEnd('/'),
            projectId = "pk_live_test123",
            client = OkHttpClient.Builder().build(),
        )
        ChannelManager.ensure(context)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val sampleBody = """
        [
          {"identifier":"promo","actions":[
            {"id":"buy","title":"Buy now"},
            {"id":"reply","title":"Reply","input":true}
          ]},
          {"identifier":"alert","actions":[
            {"id":"ack","title":"Acknowledge"}
          ]}
        ]
    """.trimIndent()

    // =========================================================================
    // TC-CAT-1 — GETs the categories path
    // =========================================================================

    @Test
    fun `TC-CAT-1 registerCategories GETs categories path`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        val manager = CategoryManager(transport, store)

        manager.registerCategories()

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals(EspressoApi.CATEGORIES, req.path)
    }

    // =========================================================================
    // TC-CAT-2 — 200 response is cached verbatim
    // =========================================================================

    @Test
    fun `TC-CAT-2 caches raw body verbatim on 200`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sampleBody))
        val manager = CategoryManager(transport, store)

        manager.registerCategories()

        val cached = store.get("categories")
        assertNotNull("categories must be cached", cached)
        // Round-trip through JSONArray to compare structurally (whitespace-insensitive)
        assertEquals(JSONArray(sampleBody).toString(), JSONArray(cached).toString())
    }

    // =========================================================================
    // TC-CAT-3 — never throws on network error
    // =========================================================================

    @Test
    fun `TC-CAT-3 registerCategories never throws on network error`() = runTest {
        server.shutdown() // force connection failure
        val manager = CategoryManager(transport, store)

        val result = runCatching { manager.registerCategories() }
        assertTrue("registerCategories must never throw (SH-5 silent)", result.isSuccess)
    }

    // =========================================================================
    // TC-CAT-4 — never throws on non-2xx
    // =========================================================================

    @Test
    fun `TC-CAT-4 registerCategories never throws on non-2xx`() = runTest {
        server.enqueue(MockResponse().setResponseCode(403))
        val manager = CategoryManager(transport, store)

        val result = runCatching { manager.registerCategories() }
        assertTrue("registerCategories must never throw on non-2xx", result.isSuccess)
    }

    // =========================================================================
    // TC-CAT-5 — does not cache on non-2xx
    // =========================================================================

    @Test
    fun `TC-CAT-5 does not cache on non-2xx response`() = runTest {
        server.enqueue(MockResponse().setResponseCode(403).setBody("forbidden"))
        val manager = CategoryManager(transport, store)

        manager.registerCategories()

        assertFalse("categories must NOT be cached on non-2xx", store.contains("categories"))
    }

    // =========================================================================
    // TC-CAT-6 — applyActions adds one Action per action entry
    // =========================================================================

    @Test
    fun `TC-CAT-6 applyActions adds one Action per action entry`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sampleBody))
        val manager = CategoryManager(transport, store)
        manager.registerCategories()

        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
        manager.applyActions(builder, context, nid = 1L, categoryIdentifier = "alert")

        val notification = builder.build()
        assertEquals("1 action for 'alert' category", 1, notification.actions?.size ?: 0)
        assertEquals("Acknowledge", notification.actions[0].title)
    }

    @Test
    fun `TC-CAT-6b applyActions adds two Actions for promo category`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sampleBody))
        val manager = CategoryManager(transport, store)
        manager.registerCategories()

        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
        manager.applyActions(builder, context, nid = 2L, categoryIdentifier = "promo")

        val notification = builder.build()
        assertEquals("2 actions for 'promo' category", 2, notification.actions?.size ?: 0)
    }

    // =========================================================================
    // TC-CAT-7 — no actions added when categoryIdentifier is unknown
    // =========================================================================

    @Test
    fun `TC-CAT-7 applyActions adds no actions for unknown categoryIdentifier`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sampleBody))
        val manager = CategoryManager(transport, store)
        manager.registerCategories()

        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
        manager.applyActions(builder, context, nid = 3L, categoryIdentifier = "does-not-exist")

        val notification = builder.build()
        assertEquals("No actions for unknown category", 0, notification.actions?.size ?: 0)
    }

    @Test
    fun `TC-CAT-7b applyActions adds no actions when categoryIdentifier is null`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sampleBody))
        val manager = CategoryManager(transport, store)
        manager.registerCategories()

        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
        manager.applyActions(builder, context, nid = 4L, categoryIdentifier = null)

        val notification = builder.build()
        assertEquals("No actions when categoryIdentifier is null", 0, notification.actions?.size ?: 0)
    }

    // =========================================================================
    // TC-CAT-8 — never throws on malformed cached JSON (silent, D18)
    // =========================================================================

    @Test
    fun `TC-CAT-8 applyActions never throws on malformed cached JSON`() {
        store.put("categories", "{not-valid-json")
        val manager = CategoryManager(transport, store)

        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
        val result = runCatching {
            manager.applyActions(builder, context, nid = 5L, categoryIdentifier = "promo")
        }
        assertTrue("applyActions must never throw on malformed JSON", result.isSuccess)
        assertEquals(0, builder.build().actions?.size ?: 0)
    }

    @Test
    fun `TC-CAT-8b applyActions never throws when nothing is cached`() {
        val manager = CategoryManager(transport, store)

        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
        val result = runCatching {
            manager.applyActions(builder, context, nid = 6L, categoryIdentifier = "promo")
        }
        assertTrue("applyActions must never throw when cache is empty", result.isSuccess)
    }

    // =========================================================================
    // TC-CAT-9 — applyActions reuses the cache, no network call
    // =========================================================================

    @Test
    fun `TC-CAT-9 applyActions reuses cache without re-fetching`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sampleBody))
        val manager = CategoryManager(transport, store)
        manager.registerCategories()
        assertEquals(1, server.requestCount)

        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
        manager.applyActions(builder, context, nid = 7L, categoryIdentifier = "promo")
        manager.applyActions(builder, context, nid = 8L, categoryIdentifier = "alert")

        assertEquals("applyActions must not trigger additional HTTP requests", 1, server.requestCount)
    }

    // =========================================================================
    // TC-CAT-10 — non-input action PendingIntents are FLAG_IMMUTABLE
    // =========================================================================

    @Test
    fun `TC-CAT-10 non-input action PendingIntent is immutable`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sampleBody))
        val manager = CategoryManager(transport, store)
        manager.registerCategories()

        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
        manager.applyActions(builder, context, nid = 9L, categoryIdentifier = "alert")

        val notification = builder.build()
        val action = notification.actions[0]
        val shadow = org.robolectric.Shadows.shadowOf(action.actionIntent)
        assertTrue("Non-input action PendingIntent must be FLAG_IMMUTABLE", shadow.isImmutable)
    }

    // =========================================================================
    // TC-CAT-11 — input action has RemoteInput + FLAG_MUTABLE
    // =========================================================================

    @Test
    fun `TC-CAT-11 input action PendingIntent is mutable and carries RemoteInput`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sampleBody))
        val manager = CategoryManager(transport, store)
        manager.registerCategories()

        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
        manager.applyActions(builder, context, nid = 10L, categoryIdentifier = "promo")

        val notification = builder.build()
        val replyAction = notification.actions.first { it.title == "Reply" }
        val shadow = org.robolectric.Shadows.shadowOf(replyAction.actionIntent)
        assertFalse("Reply action PendingIntent must be mutable (FLAG_MUTABLE)", shadow.isImmutable)
        assertNotNull("Reply action must carry RemoteInput", replyAction.remoteInputs)
        assertTrue("Reply action must carry at least one RemoteInput", replyAction.remoteInputs!!.isNotEmpty())
    }

    // =========================================================================
    // TC-CAT-12 — caps at 4 actions even if backend sends more
    // =========================================================================

    @Test
    fun `TC-CAT-12 applyActions caps at 4 actions`() = runTest {
        val manyActions = (1..6).joinToString(",") { """{"id":"a$it","title":"Action $it"}""" }
        val body = """[{"identifier":"many","actions":[$manyActions]}]"""
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
        val manager = CategoryManager(transport, store)
        manager.registerCategories()

        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
        manager.applyActions(builder, context, nid = 11L, categoryIdentifier = "many")

        val notification = builder.build()
        assertEquals("Actions must be capped at 4", 4, notification.actions?.size ?: 0)
    }

    // =========================================================================
    // TC-CAT-13 — getCachedCategory returns null when nothing fetched
    // =========================================================================

    @Test
    fun `TC-CAT-13 getCachedCategory returns null before any fetch`() {
        val manager = CategoryManager(transport, store)
        assertNull(manager.getCachedCategory("promo"))
    }

    // =========================================================================
    // TC-CAT-14 — action titles map from the "title" field
    // =========================================================================

    @Test
    fun `TC-CAT-14 action titles map from title field`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sampleBody))
        val manager = CategoryManager(transport, store)
        manager.registerCategories()

        val builder = NotificationCompat.Builder(context, ChannelManager.DEFAULT_CHANNEL_ID)
        manager.applyActions(builder, context, nid = 12L, categoryIdentifier = "promo")

        val titles = builder.build().actions.map { it.title.toString() }
        assertTrue(titles.contains("Buy now"))
        assertTrue(titles.contains("Reply"))
    }
}

// feature: delivery.action-buttons
