@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.espressonotify.android.core

import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.espressonotify.android.events.EventQueue
import com.espressonotify.android.messaging.FcmTokenDeleter
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.messaging.FirebaseFcmTokenDeleter
import com.espressonotify.android.messaging.FirebaseFcmTokenGetter
import com.espressonotify.android.security.buildCanonical
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.testing.ContractFixtures
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * NPA-54 (AD-298, spec criteria 15 and 16): `wipeLocalData` clears the user data at once and makes ONE attempt to erase the device
 * on the server; `forgetDevice` keeps its single erase and drops the device the same way when it is confirmed.
 *
 * The SDK runs as an app wires it (`initialize` with `signingEnabled`, the real KeystoreRequestSigner and HttpTransport) over a
 * software key, because a unit test has no Android Keystore. The key alias is the [Keys] object: a key "made" and "dropped" are
 * counted, so a test can tell the key the wipe kept from the one a new device makes.
 *
 *  WE-1  The erase carries the identity token held before the wipe (in memory), is signed with the current key, names the old
 *        device id in the header and the body, has no `push_token`, and nothing about it is written to the store.
 *  WE-2  The same with the token only in the store (the app restarted).
 *  WE-3  204 and 404 `not_found`: nothing is left, the FCM token is deleted once, the key is dropped, the next register is a new
 *        device (new id, new key).
 *  WE-4  403 `identity_verification_failed`, 401 `attestation_required`, 401 `unknown_signing_key`, 500, a timeout and no network:
 *        only the device id and the push token stay (and the key), one warning, no throw, no second erase at the next initialize
 *        or before the next register, and that register goes out under the old id.
 *  WE-5  A register called right after the wipe goes out after the erase answer.
 *  WE-6  `forgetDevice` sends exactly one erase; after its 204 (and its 404) nothing is left, the FCM token is deleted once and the
 *        next register is a new device with a new key.
 *  WE-7  A wipe before `initialize` has no transport: it sends nothing and takes the device id and the key with it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WipeEraseTest {

    /** A software P-256 key per "alias": [drop] is the deletion of the alias, the next ask makes a new key. */
    private class Keys {
        private var pair: KeyPair? = null
        val made = AtomicInteger(0)
        val dropped = AtomicInteger(0)

        @Synchronized
        private fun pair(): KeyPair = pair ?: KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair().also { pair = it; made.incrementAndGet() }

        fun public(): PublicKey = pair().public
        fun private(): PrivateKey = pair().private

        @Synchronized
        fun drop() {
            pair = null
            dropped.incrementAndGet()
        }
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private var keys = Keys()
    private val testScope = TestScope(UnconfinedTestDispatcher())
    private val seen = ConcurrentLinkedQueue<RecordedRequest>()
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val tokenDeletions = AtomicInteger(0)
    private val prefsNames = listOf("espresso_notify_secure_store", "espresso_notify_secure_store_plain")

    private val pushToken = "SENTINEL-FCM-TOKEN-wipe-0123456789abcdef"
    private val userId = "sentinel-user-ana-wipe"
    private val proof = "eyJhbGciOiJFUzI1NiIsImtpZCI6ImswMSJ9.eyJzdWIiOiJ1c2VyLTEwMDEifQ.d2lwZVRva2Vu"
    private val oldId = "sentinel-device-id-wipe-0001"

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build(),
        )
        server = newServer()
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FcmTokenGetter { pushToken }
        EspressoNotify.fcmTokenDeleter = FcmTokenDeleter { tokenDeletions.incrementAndGet() }
        EventQueue(context).clear()
        SharedPreferencesSecureStore(context).wipe()
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        EspressoNotify.reset()
        EspressoNotify.fcmTokenGetter = FirebaseFcmTokenGetter
        EspressoNotify.fcmTokenDeleter = FirebaseFcmTokenDeleter
        EventQueue(context).clear()
        server.shutdown()
    }

    private fun newServer(port: Int = 0): MockWebServer = MockWebServer().also {
        it.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen.add(request)
                if (request.method == "DELETE") return answers.poll() ?: MockResponse().setResponseCode(204)
                return if (request.path == "/v1/devices/register") ContractFixtures.response("register_response").toMockResponse()
                else MockResponse().setResponseCode(204)
            }
        }
        it.start(port)
    }

    /** A launch of the app over the storage the last one left. */
    private fun launch() {
        EspressoNotify.reset()
        EspressoNotify.testSigningKey = keys::private
        EspressoNotify.testSigningPublicKey = keys::public
        EspressoNotify.testDeleteSigningKey = keys::drop
        EspressoNotify.initialize(
            context,
            EspressoConfig(
                projectId = "pk_test_wipe", baseUrl = server.url("/").toString().trimEnd('/'),
                signingEnabled = true, autoTrack = false, logLevel = LogLevel.VERBOSE,
            ),
            testScope,
        )
    }

    /** The device as a user left it: registered under [oldId] with a user and an identity token, signed with the first key. */
    private suspend fun fillTheDevice() {
        launch()
        SharedPreferencesSecureStore(context).put("device_id", oldId)
        EspressoNotify.devices.register(DeviceUser(userId, "Ana", proof))
        assertEquals("the first key was made", 1, keys.made.get())
        seen.clear()
    }

    private fun erases() = seen.filter { it.method == "DELETE" }
    private fun registers() = seen.filter { it.path == "/v1/devices/register" }
    private fun body(request: RecordedRequest) = JSONObject(request.body.clone().readUtf8())
    private fun storeKeys(): Set<String> = prefsNames.flatMap { context.getSharedPreferences(it, 0).all.keys }.toSet()
    private fun storeValue(key: String): String? = prefsNames.firstNotNullOfOrNull { context.getSharedPreferences(it, 0).getString(key, null) }
    private fun warnings() = ShadowLog.getLogs().count { it.msg.contains("device_erase_not_confirmed") }
    private fun dataDir(): File = context.filesDir.parentFile!!

    private fun filesHolding(vararg secrets: String): List<String> = dataDir().walkTopDown().filter { it.isFile }.flatMap { file ->
        val text = String(file.readBytes(), Charsets.ISO_8859_1)
        secrets.filter { text.contains(it) }.map { "${file.relativeTo(dataDir())} holds $it" }
    }.toList()

    /** Confirmed: nothing of the device is left on the phone, the key is dropped, the FCM token deleted once. */
    private fun assertNothingLeft() {
        assertEquals("store: ${storeKeys()}", emptySet<String>(), storeKeys())
        assertEquals(emptyList<String>(), context.filesDir.list()?.filter { it.startsWith("espresso_event_queue") })
        assertEquals(emptyList<String>(), filesHolding(proof, userId, oldId, pushToken))
        assertEquals("the key alias is dropped", 1, keys.dropped.get())
        assertEquals("the FCM token is deleted once", 1, tokenDeletions.get())
    }

    /** Not confirmed: the device id and the push token stay (with the key), and nothing else. */
    private fun assertOnlyTheDeviceKept() {
        assertEquals("store: ${storeKeys()}", setOf("device_id", "push_token"), storeKeys())
        assertEquals(oldId, storeValue("device_id"))
        assertEquals(pushToken, storeValue("push_token"))
        assertEquals("the key alias stays", 0, keys.dropped.get())
        assertEquals("the FCM token is not deleted", 0, tokenDeletions.get())
        assertEquals("the identity token is on no file", emptyList<String>(), filesHolding(proof, userId))
    }

    private fun assertSignedWithTheCurrentKey(request: RecordedRequest, publicKey: PublicKey, deviceId: String) {
        assertEquals(deviceId, request.getHeader("X-KM-Device-Id"))
        assertEquals("ES256", request.getHeader("X-KM-Sig-Alg"))
        val bytes = request.body.clone().readUtf8()
        val canonical = buildCanonical(
            request.method!!, request.path!!, "", bytes, request.getHeader("X-KM-Timestamp")!!.toLong(),
            request.getHeader("X-KM-Nonce")!!, deviceId,
        )
        val signature = Signature.getInstance("SHA256withECDSAinP1363Format")
        signature.initVerify(publicKey)
        signature.update(canonical.toByteArray(Charsets.UTF_8))
        assertTrue("the signature verifies with the key the device holds", signature.verify(Base64.getDecoder().decode(request.getHeader("X-KM-Signature")!!)))
    }

    private fun assertTheEraseRequest(request: RecordedRequest, publicKey: PublicKey) {
        assertEquals("DELETE", request.method)
        assertEquals("/v1/devices", request.path)
        assertSignedWithTheCurrentKey(request, publicKey, oldId)
        val json = body(request)
        assertEquals(oldId, json.getString("device_id"))
        assertEquals("the identity token held before the wipe", proof, json.getString("identity_token"))
        assertTrue("no push_token: a row under an earlier token is reached too", !json.has("push_token") && !json.has("pushToken"))
        assertEquals(setOf("device_id", "identity_token"), json.keys().asSequence().toSet())
    }

    @Test
    fun `WE-1 the erase carries the identity token held in memory, signed with the current key, by device id only`() = testScope.runTest {
        fillTheDevice()
        val publicKey = keys.public()
        answers.add(MockResponse().setResponseCode(500))

        EspressoNotify.wipeLocalData(context)
        EspressoNotify.settleDeviceErase()

        assertEquals(1, erases().size)
        assertTheEraseRequest(erases().single(), publicKey)
        // the attempt is not stored: only the device id and the push token are on the device
        assertOnlyTheDeviceKept()
        assertNull(storeValue("identity_token"))
    }

    @Test
    fun `WE-2 the erase carries the identity token of the store when the app restarted`() = testScope.runTest {
        fillTheDevice()
        val publicKey = keys.public()
        launch() // a restart: the identity token is in the store, not in memory
        seen.clear()
        answers.add(MockResponse().setResponseCode(500))

        EspressoNotify.wipeLocalData(context)
        EspressoNotify.settleDeviceErase()

        assertTheEraseRequest(erases().single(), publicKey)
        assertOnlyTheDeviceKept()
    }

    @Test
    fun `WE-3a an erase answered 204 leaves nothing and the next register is a new device with a new key`() = testScope.runTest {
        fillTheDevice()
        val publicKey = keys.public()

        EspressoNotify.wipeLocalData(context)
        EspressoNotify.settleDeviceErase()

        assertEquals(1, erases().size)
        assertTheEraseRequest(erases().single(), publicKey)
        assertNothingLeft()
        assertTheNextRegisterIsANewDevice(publicKey)
    }

    @Test
    fun `WE-3b an erase answered 404 not_found counts as confirmed`() = testScope.runTest {
        fillTheDevice()
        val publicKey = keys.public()
        answers.add(MockResponse().setResponseCode(404).setBody("""{"error":"Not found.","code":"not_found"}"""))

        EspressoNotify.wipeLocalData(context)
        EspressoNotify.settleDeviceErase()

        assertEquals(1, erases().size)
        assertNothingLeft()
        assertTheNextRegisterIsANewDevice(publicKey)
    }

    @Test
    fun `WE-3c a 404 with another code is not confirmed`() = testScope.runTest {
        fillTheDevice()
        answers.add(MockResponse().setResponseCode(404).setBody("""{"error":"x","code":"route_missing"}"""))

        EspressoNotify.wipeLocalData(context)
        EspressoNotify.settleDeviceErase()

        assertOnlyTheDeviceKept()
        assertEquals(1, warnings())
    }

    private suspend fun assertTheNextRegisterIsANewDevice(oldPublicKey: PublicKey) {
        seen.clear()
        EspressoNotify.devices.register()
        val register = registers().single()
        val json = body(register)
        assertNotEquals("a new device id", oldId, json.getString("device_id"))
        assertTrue(json.getString("device_id").isNotEmpty())
        assertEquals("a new key was made", 2, keys.made.get())
        assertNotEquals("the public key is a new one", Base64.getEncoder().encodeToString(oldPublicKey.encoded), json.getString("signing_public_key"))
        assertEquals(json.getString("device_id"), register.getHeader("X-KM-Device-Id"))
    }

    private fun notConfirmed(answer: MockResponse?) = testScope.runTest(timeout = 90.seconds) {
        fillTheDevice()
        val publicKey = keys.public()
        val port = server.port
        // No network: nobody listens when the erase goes out; the server is back for the register that follows.
        if (answer == null) server.shutdown() else answers.add(answer)

        EspressoNotify.wipeLocalData(context) // never throws
        EspressoNotify.settleDeviceErase()

        if (answer != null) assertEquals("one erase", 1, erases().size)
        assertOnlyTheDeviceKept()
        assertEquals("one warning", 1, warnings())
        assertEquals("the fixed text, with no id or token", 0, ShadowLog.getLogs().count { it.msg.contains(oldId) || it.msg.contains(pushToken) || it.msg.contains(proof) })

        // nothing is retried: not at the next initialize, not before the next register
        if (answer == null) server = newServer(port)
        launch()
        EspressoNotify.settleDeviceErase()
        seen.clear()
        EspressoNotify.devices.register()
        assertEquals("no second erase", 0, erases().size)
        val register = registers().single()
        assertEquals("the register goes out under the old id", oldId, body(register).getString("device_id"))
        assertSignedWithTheCurrentKey(register, publicKey, oldId)
        assertEquals("the key is the one of before", 1, keys.made.get())
        assertEquals(1, warnings())
    }

    @Test
    fun `WE-4a 403 identity_verification_failed keeps the device`() =
        notConfirmed(MockResponse().setResponseCode(403).setBody("""{"error":"x","code":"identity_verification_failed"}"""))

    @Test
    fun `WE-4b 401 attestation_required keeps the device`() =
        notConfirmed(MockResponse().setResponseCode(401).setBody("""{"error":"x","code":"attestation_required"}"""))

    @Test
    fun `WE-4c 401 unknown_signing_key keeps the device`() =
        notConfirmed(MockResponse().setResponseCode(401).setBody("""{"error":"x","code":"unknown_signing_key"}"""))

    @Test
    fun `WE-4d 500 keeps the device`() = notConfirmed(MockResponse().setResponseCode(500))

    @Test
    fun `WE-4e a timeout keeps the device`() = notConfirmed(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

    @Test
    fun `WE-4f no network keeps the device`() = notConfirmed(null)

    @Test
    fun `WE-5 a register called right after the wipe goes out after the erase answer`() = testScope.runTest {
        fillTheDevice()
        answers.add(MockResponse().setResponseCode(204).setHeadersDelay(400, java.util.concurrent.TimeUnit.MILLISECONDS))

        EspressoNotify.wipeLocalData(context)
        EspressoNotify.devices.register()

        val order = seen.map { it.method + " " + it.path }
        assertEquals(listOf("DELETE /v1/devices", "POST /v1/devices/register"), order)
        assertNotEquals("the register is the new device the confirmed erase started", oldId, body(registers().single()).getString("device_id"))
    }

    @Test
    fun `WE-5b with no wipe under way a register waits for nothing`() = testScope.runTest {
        fillTheDevice()

        EspressoNotify.devices.register()

        assertEquals(listOf("POST /v1/devices/register"), seen.map { it.method + " " + it.path })
        assertEquals(oldId, body(registers().single()).getString("device_id"))
    }

    private fun forget(answer: MockResponse?) = testScope.runTest {
        fillTheDevice()
        val publicKey = keys.public()
        if (answer != null) answers.add(answer)

        EspressoNotify.forgetDevice(context, identityToken = proof)

        assertEquals("exactly one erase", 1, erases().size)
        val json = body(erases().single())
        assertEquals(oldId, json.getString("device_id"))
        assertEquals(pushToken, json.getString("push_token"))
        assertNothingLeft()
        assertTheNextRegisterIsANewDevice(publicKey)
        assertEquals("no erase after it", 0, erases().size)
    }

    @Test
    fun `WE-6a forgetDevice after its 204 drops the key, the id and the token and the next register is a new device`() = forget(null)

    @Test
    fun `WE-6b forgetDevice after its 404 drops them the same way`() = forget(ContractFixtures.response("error_404_unknown_device").toMockResponse())

    @Test
    fun `WE-6c forgetDevice that fails throws, keeps everything and drops nothing`() = testScope.runTest {
        fillTheDevice()
        answers.add(MockResponse().setResponseCode(500))

        try {
            EspressoNotify.forgetDevice(context, identityToken = proof)
            org.junit.Assert.fail("a failed erase must throw")
        } catch (e: com.espressonotify.android.transport.EspressoHttpException) {
            assertEquals(500, e.status)
        }

        assertEquals(1, erases().size)
        assertEquals(0, keys.dropped.get())
        assertEquals(0, tokenDeletions.get())
        assertEquals(oldId, storeValue("device_id"))
        assertNotNull(storeValue("push_token"))
    }

    @Test
    fun `WE-7 a wipe before initialize has no transport, so the device id goes with the key`() = testScope.runTest {
        SharedPreferencesSecureStore(context).put("device_id", oldId)
        SharedPreferencesSecureStore(context).putCommit("push_token", pushToken)
        EspressoNotify.testDeleteSigningKey = keys::drop

        EspressoNotify.wipeLocalData(context)

        assertEquals("nothing is sent", 0, seen.size)
        assertEquals(emptySet<String>(), storeKeys())
        assertEquals("the key goes with the id", 1, keys.dropped.get())
    }
}

// feature: privacy.wipe-local-data
// feature: privacy.erase
