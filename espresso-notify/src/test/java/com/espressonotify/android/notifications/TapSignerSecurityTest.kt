package com.espressonotify.android.notifications

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.os.Bundle
import androidx.core.app.RemoteInput
import android.net.Uri
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.testing.signedFor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * Security review of T31: the launcher Activity a notification opens is exported, so any app can start it with extras of its
 * own. The SDK acts on a tap (tracks it, opens its link) only when the Intent carries the tag it put there (`TapSigner`,
 * HMAC-SHA256 over the id, the link and the action, with a per-install key). The ids and links are the generated fixtures
 * (AD-208); `handleDeepLinks` is on and the link is allowed in every test, so a link that stays closed is closed by the proof,
 * not by the allow-list.
 *
 *  TS-1  A forged Intent (the extras of a real push, no tag) tracks nothing, opens nothing, and reaches the listener with
 *        `verified = false` and its url.
 *  TS-2  A wrong tag does the same.
 *  TS-3  A tag made for another url (the url was tampered) does the same; so does a tampered id.
 *  TS-4  The Intent of a notification the SDK posted is verified: `opened` is tracked once, the link opens, `verified = true`.
 *  TS-5  An action Intent carries a tag over its action: it verifies, a tampered action does not (no `clicked`), and the
 *        tag of the notification cannot be replayed as the tag of an action.
 *  TS-6  The key is made once and is the same after a restart of the SDK; another install (empty storage) has another key.
 *  TS-7  A verified link the host app handles is sent to the host app's own package; one it does not handle goes out unaddressed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TapSignerSecurityTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var server: MockWebServer
    private val data = ContractFixtures.fcmData("fcm_android_native_no_image")
    private val id = data.getValue("notificationId").toLong()
    private val url = data.getValue("url")
    private val events = mutableListOf<NotificationOpenedEvent>()

    @Before
    fun setUp() {
        server = MockWebServer().also {
            it.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path == "/v1/notifications/categories") ContractFixtures.response("categories_response").toMockResponse()
                    else MockResponse().setResponseCode(204)
            }
            it.start()
        }
        ChannelManager.ensure(context)
        manager.cancelAll()
        start()
        EspressoNotify.onNotificationOpened { events += it }
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        server.shutdown()
    }

    private fun start() {
        EspressoNotify.reset()
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_tap_signer",
                baseUrl = server.url("/").toString().trimEnd('/'),
                handleDeepLinks = true,
                deepLinkAllowList = listOf("myapp://", "https://shop.example.com"),
            ),
            TestScope(UnconfinedTestDispatcher()),
        )
        SharedPreferencesSecureStore(context).put("push_token", "fcm-token-tap-signer")
    }

    /** What another app can send: the extras of a real push, in an Intent of its own making. */
    private fun forged(): Intent {
        val intent = Intent()
        data.forEach { (k, v) -> intent.putExtra(k, v) }
        return intent
    }

    private fun sdkTapIntent(): Intent {
        NotificationFactory.post(context, data, null)
        val posted = manager.activeNotifications.single { it.tag != NotificationFactory.SUMMARY_TAG }
        return Intent(shadowOf(posted.notification.contentIntent).savedIntent) // the system delivers a copy
    }

    private fun tracked(): List<JSONObject> {
        val found = mutableListOf<JSONObject>()
        while (true) {
            val request = server.takeRequest(200, TimeUnit.MILLISECONDS) ?: break
            if (request.path == "/v1/notifications/track") found += JSONObject(request.body.readUtf8())
        }
        return found
    }

    private fun assertRefused(result: NotificationTapResult?) {
        assertNotNull("the host still gets the tap to decide", result)
        assertFalse(result!!.verified)
        assertEquals(url, result.deepLink)
        assertEquals("nothing is tracked", 0, tracked().size)
        assertNull("no link is opened", shadowOf(context).nextStartedActivity)
        assertEquals(1, events.size)
        assertFalse(events.single().verified)
        assertEquals("the url stays available to the host", url, events.single().url)
    }

    @Test
    fun `TS-1 a forged Intent with no tag tracks nothing and opens nothing`() {
        assertRefused(NotificationTapHandler.handle(forged()))
    }

    @Test
    fun `TS-2 a wrong tag is refused`() {
        assertRefused(NotificationTapHandler.handle(forged().putExtra(TapSigner.EXTRA_TAG, "0".repeat(64))))
    }

    @Test
    fun `TS-3 a tag made for another url or another id is refused`() {
        val otherUrl = "myapp://transfer?to=attacker"
        val realTag = TapSigner.tag(context, id, otherUrl, null, data + ("url" to otherUrl))
        assertRefused(NotificationTapHandler.handle(forged().putExtra(TapSigner.EXTRA_TAG, realTag)))

        events.clear()
        val tamperedId = sdkTapIntent().putExtra("notificationId", id + 1)
        val result = NotificationTapHandler.handle(tamperedId)
        assertFalse(result!!.verified)
        assertEquals(0, tracked().size)
        assertNull(shadowOf(context).nextStartedActivity)
    }

    @Test
    fun `TS-3b a url swapped in the Intent of a real notification is refused`() {
        val swapped = sdkTapIntent().putExtra("url", "myapp://transfer?to=attacker").putExtra("deep_link", "myapp://transfer?to=attacker")

        val result = NotificationTapHandler.handle(swapped)

        assertFalse(result!!.verified)
        assertEquals(0, tracked().size)
        assertNull(shadowOf(context).nextStartedActivity)
    }

    @Test
    fun `TS-4 the Intent of a notification the SDK posted is verified, tracked once and opens its link`() {
        val result = NotificationTapHandler.handle(sdkTapIntent())

        assertTrue(result!!.verified)
        assertTrue(events.single().verified)
        assertEquals(1, tracked().count { it.optString("event") == "opened" && it.getLong("notification_id") == id })
        assertEquals(url, shadowOf(context).nextStartedActivity.dataString)
    }

    @Test
    fun `TS-5 an action Intent is tagged over its action`() = runTest {
        SharedPreferencesSecureStore(context).remove("categories")
        EspressoNotify.devices.registerCategories()
        NotificationFactory.post(context, data, null)
        val posted = manager.activeNotifications.single { it.tag != NotificationFactory.SUMMARY_TAG }.notification
        val actionIntent = shadowOf(posted.actions.first().actionIntent).savedIntent
        val actionId = actionIntent.getStringExtra("action_id")!!
        val contentTag = shadowOf(posted.contentIntent).savedIntent.getStringExtra(TapSigner.EXTRA_TAG)!!

        val payload = PayloadExtras.read(actionIntent, id)
        assertTrue(TapSigner.verify(context, id, url, actionId, payload, actionIntent.getStringExtra(TapSigner.EXTRA_TAG)))
        assertFalse("the tag of the notification is not the tag of an action", TapSigner.verify(context, id, url, actionId, payload, contentTag))

        tracked() // the categories request
        EspressoActionReceiver().onReceive(context, Intent(actionIntent).putExtra("action_id", "dismiss"))
        assertEquals("a tampered action tracks nothing", 0, tracked().count { it.optString("event") == "clicked" })
        assertFalse(events.single().verified)

        events.clear()
        EspressoActionReceiver().onReceive(context, actionIntent)
        assertEquals(1, tracked().count { it.optString("event") == "clicked" })
        assertTrue(events.single().verified)
    }

    @Test
    fun `TS-6 the key is made once, survives a restart and differs between installs`() {
        val first = TapSigner.tag(context, id, url, null, data)
        assertEquals(first, TapSigner.tag(context, id, url, null, data))

        start() // the process restarts: the SDK is initialized again over the same storage
        assertEquals("same key after a restart", first, TapSigner.tag(context, id, url, null, data))
        assertEquals(64, SharedPreferencesSecureStore(context).get("tap_key")!!.length)

        SharedPreferencesSecureStore(context).remove("tap_key") // a new install has an empty storage
        assertNotEquals("another install, another key", first, TapSigner.tag(context, id, url, null, data))
    }

    @Test
    fun `TS-7 a link the host app handles goes to its own package and another goes out unaddressed`() {
        val own = Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(context.packageName)
        shadowOf(context.packageManager).addResolveInfoForIntent(
            own,
            ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = context.packageName; name = "com.example.DeepLinkActivity" } },
        )

        NotificationTapHandler.handle(sdkTapIntent())
        assertEquals("the app's own scheme is sent to the app", context.packageName, shadowOf(context).nextStartedActivity.`package`)

        manager.cancelAll()
        events.clear()
        val web = "https://shop.example.com/offers"
        NotificationFactory.post(context, data + ("url" to web), null)
        val tap = Intent(shadowOf(manager.activeNotifications.single { it.tag != NotificationFactory.SUMMARY_TAG }.notification.contentIntent).savedIntent)
        NotificationTapHandler.handle(tap)
        val started = shadowOf(context).nextStartedActivity
        assertEquals(web, started.dataString)
        assertNull("the browser link is not addressed to the app", started.`package`)
    }

    // ---- the whole payload is bound to the tag --------------------------------------------------------------

    private fun assertUnverified(intent: Intent) {
        val result = NotificationTapHandler.handle(intent)
        assertFalse("not verified", result!!.verified)
        assertEquals("nothing is tracked", 0, tracked().size)
        assertNull("no link is opened", shadowOf(context).nextStartedActivity)
    }

    @Test
    fun `TS-8 a changed payload value is not verified`() {
        assertUnverified(sdkTapIntent().putExtra("screen", "admin"))
    }

    @Test
    fun `TS-9 an added payload key is not verified`() {
        assertUnverified(sdkTapIntent().putExtra("role", "admin"))
    }

    @Test
    fun `TS-10 a removed payload key is not verified`() {
        val intent = sdkTapIntent()
        assertTrue(intent.hasExtra("screen"))
        intent.removeExtra("screen")

        assertUnverified(intent)
    }

    @Test
    fun `TS-11 the reply text is outside the tag so changing it still verifies`() = runTest {
        val replyIntent = IntentFactory.action(context, id, "reply", hasInput = true, payload = data).let { shadowOf(it).savedIntent }
        fun answer(text: String): Intent = Intent(replyIntent).also {
            RemoteInput.addResultsToIntent(
                arrayOf(RemoteInput.Builder(CategoryManager.KEY_REPLY).build()),
                it,
                Bundle().apply { putCharSequence(CategoryManager.KEY_REPLY, text) },
            )
        }

        EspressoActionReceiver().onReceive(context, answer("On my way"))
        EspressoActionReceiver().onReceive(context, answer("Something else entirely"))

        assertEquals(listOf("On my way", "Something else entirely"), events.map { it.replyText })
        assertTrue("both answers verify: the tag never covers the reply", events.all { it.verified })
        assertEquals(2, tracked().count { it.optString("event") == "clicked" })
    }

    @Test
    fun `TS-12 only the reply action is mutable`() {
        fun flags(pending: android.app.PendingIntent) = shadowOf(pending).flags
        val immutable = android.app.PendingIntent.FLAG_IMMUTABLE
        val mutable = android.app.PendingIntent.FLAG_MUTABLE

        assertTrue("content", flags(IntentFactory.content(context, id, url, data)) and immutable != 0)
        assertTrue("delete", flags(IntentFactory.delete(context, id)) and immutable != 0)
        assertTrue("action without input", flags(IntentFactory.action(context, id, "view", hasInput = false, payload = data)) and immutable != 0)
        val reply = flags(IntentFactory.action(context, id, "reply", hasInput = true, payload = data))
        assertTrue("action with input is mutable", reply and mutable != 0)
        assertEquals("and not immutable", 0, reply and immutable)
    }

    @Test
    fun `TS-13 two different payloads never serialize the same`() {
        val a = TapSigner.canonical(mapOf("a" to "1\nb=2"))
        val b = TapSigner.canonical(mapOf("a" to "1", "b" to "2"))
        val c = TapSigner.canonical(mapOf("a=b" to "c"))
        val d = TapSigner.canonical(mapOf("a" to "b=c"))
        val e = TapSigner.canonical(mapOf("a" to "x\\"))
        val f = TapSigner.canonical(mapOf("a" to "x", "" to ""))

        assertEquals(6, setOf(a, b, c, d, e, f).size)
        assertEquals("keys are sorted", TapSigner.canonical(mapOf("b" to "2", "a" to "1")), TapSigner.canonical(mapOf("a" to "1", "b" to "2")))
    }
}
