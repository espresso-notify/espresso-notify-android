package com.espressonotify.android.core

import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.messaging.TokenRotationHandler
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/**
 * AD-191 for the native SDK (NSDK-08 AC10, G-S21): no message the SDK logs carries a push token, an external id, a payload, a
 * key or any text the server or another package wrote. Two checks, as in the React Native SDK:
 *
 *  - a runtime sentinel: the SDK runs its main flows at `VERBOSE` with sentinel values everywhere (token, user, metadata,
 *    server answers that echo them, a malformed pin) and no log line, tag, throwable or console line may contain one;
 *  - a source scan: nothing outside [EspressoLogger] calls `android.util.Log`, prints, or dumps a stack trace.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LogHygieneTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val scope = TestScope(UnconfinedTestDispatcher())
    private lateinit var console: ByteArrayOutputStream
    private lateinit var realErr: PrintStream

    private val token = "tok-SENTINEL-TOKEN-7731"
    private val oldToken = "tok-SENTINEL-OLD-1180"
    private val externalId = "ext-SENTINEL-USER-4412"
    private val metadataValue = "meta-SENTINEL-VALUE-3318"
    private val serverEcho = "echo-SENTINEL-SERVER-2205"
    private val sentinels = listOf("SENTINEL-TOKEN", "SENTINEL-OLD", "SENTINEL-USER", "SENTINEL-VALUE", "SENTINEL-SERVER", "SENTINEL-PIN", "SENTINEL-KEY")

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        ShadowLog.clear()
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { token }
        realErr = System.err
        console = ByteArrayOutputStream()
        System.setErr(PrintStream(console, true))
    }

    @After
    fun tearDown() {
        System.setErr(realErr)
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = com.espressonotify.android.messaging.FirebaseFcmTokenGetter
        server.shutdown()
        ShadowLog.clear()
    }

    private fun answer(status: Int, body: String) = server.enqueue(MockResponse().setResponseCode(status).setBody(body))

    private fun everythingLogged(): List<String> =
        ShadowLog.getLogs().flatMap { entry ->
            val thrown = generateSequence(entry.throwable) { it.cause }.flatMap { t ->
                sequenceOf(t.toString()) + t.stackTrace.asSequence().map { it.toString() }
            }.toList()
            listOf(entry.tag.orEmpty(), entry.msg.orEmpty()) + thrown
        } + console.toString().lines()

    @Test
    fun `no log line of the main flows carries a token, an id, a payload, a key or server text`() = runTest {
        SharedPreferencesSecureStore(context).put("push_token", oldToken)
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_live_hygiene",
                baseUrl = server.url("/").toString().trimEnd('/'),
                logLevel = LogLevel.VERBOSE,
                // OkHttp refuses this host pattern, so pinning falls back to default trust and says so.
                pins = listOf("SENTINEL-PIN-not-a-pin"),
                pinHost = "bad**host-SENTINEL-KEY",
            ),
            scope,
        )

        // register: first an answer that is not JSON and echoes the server's text, then a failure that echoes the token.
        answer(200, "<html>$serverEcho signing_secret=SENTINEL-KEY</html>")
        EspressoNotify.devices.register()
        answer(500, """{"error":"internal","detail":"$serverEcho $token"}""")
        runCatching { EspressoNotify.devices.register() }

        // identify: refused (with the id echoed back), then accepted; metadata with a sentinel value; unregister.
        answer(403, """{"code":"identity_verification_failed","error":"$externalId $serverEcho"}""")
        runCatching { EspressoNotify.devices.identify(externalId, "Ana $serverEcho") }
        server.enqueue(ContractFixtures.response("register_response").toMockResponse())
        server.enqueue(MockResponse().setResponseCode(204))
        EspressoNotify.devices.identify(externalId, "Ana")
        answer(500, serverEcho)
        runCatching { EspressoNotify.devices.updateMetadata(mapOf("plan" to metadataValue)) }
        answer(500, serverEcho)
        runCatching { EspressoNotify.devices.unregister() }

        // tracking, lifecycle and categories against a server that fails.
        repeat(4) { answer(500, "$serverEcho $token") }
        EspressoNotify.devices.trackOpen(1L)
        EspressoNotify.devices.recordLifecycle("identity", externalId, metadataValue)
        EspressoNotify.devices.registerCategories()

        // token rotation with a server that echoes both tokens.
        repeat(4) { answer(500, "$serverEcho $oldToken $token") }
        val transport = HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_hygiene", OkHttpClient())
        TokenRotationHandler(transport, SharedPreferencesSecureStore(context), onError = { }).onNewToken(token)

        // a project key that is not a pk_.
        EspressoNotify.validateProjectId("odd_SENTINEL-KEY_value")

        val lines = everythingLogged()
        assertTrue("the run must have logged something at VERBOSE, or this proves nothing: ${ShadowLog.getLogs().size} lines",
            ShadowLog.getLogs().size >= 5)
        for (line in lines) {
            for (sentinel in sentinels) {
                if (line.contains(sentinel)) fail("a log line carries $sentinel: $line")
            }
        }
    }

    @Test
    fun `nothing outside EspressoLogger calls Log, prints or dumps a stack trace`() {
        val forbidden = Regex("""import android\.util\.Log\b|\bandroid\.util\.Log\b|\bLog\.[vdiwe]\(|\bprintln\(|\bSystem\.(out|err)\b|\bprintStackTrace\(|\bTimber\b""")
        val sources = File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("the sources are found from ${File(".").absolutePath}", sources.size > 40)
        val offenders = sources.filter { it.name != "EspressoLogger.kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                val code = line.trim()
                if (code.startsWith("*") || code.startsWith("//") || code.startsWith("/*")) null
                else if (forbidden.containsMatchIn(line)) "${file.name}:${index + 1}: $code" else null
            }
        }
        assertTrue("log calls outside EspressoLogger:\n" + offenders.joinToString("\n"), offenders.isEmpty())
    }
}
