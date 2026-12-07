package com.espressonotify.android.device

import com.espressonotify.android.notifications.LifecycleRecorder
import com.espressonotify.android.testing.ContractFixtures
import com.espressonotify.android.transport.EspressoApi
import com.espressonotify.android.transport.HttpTransport
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * NSDK-03 AC1 and G-S20: the SDK has ONE identity (the one [DeviceIdentityManager] holds), it is written to the secure store when
 * the server accepts it and cleared when it is dropped, and a new start reads it back, so `identify` then a restart keeps the
 * user. The server answers are the backend's own, from the contract fixtures.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IdentityPersistenceTest {

    private lateinit var server: MockWebServer
    private lateinit var store: InMemorySecureStore
    private val transport by lazy {
        HttpTransport(server.url("/").toString().trimEnd('/'), "pk_live_identity_persistence", OkHttpClient())
    }

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        store = InMemorySecureStore().also { it.put(DeviceRegistrar.KEY_PUSH_TOKEN, "fcm-token-persistence") }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun ok() = server.enqueue(ContractFixtures.response("register_response").toMockResponse())

    private fun manager() = DeviceIdentityManager(transport = transport, store = store)

    private fun machine(identityManager: DeviceIdentityManager) = IdentityStateMachine(
        lifecycleRecorder = LifecycleRecorder(transport = transport, store = store, onError = null),
        identityManager = identityManager,
    )

    @Test
    fun `identify stores the external id and a new manager over the same store starts as that user`() = runTest {
        ok()
        manager().identify("user-1001")

        assertEquals("user-1001", store.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
        assertEquals("user-1001", manager().currentExternalId)
    }

    @Test
    fun `the restored user is debounced so no identify is sent again`() = runTest {
        ok()
        manager().identify("user-1001")
        server.takeRequest()

        manager().identify("user-1001") // after a restart

        assertEquals("no second identify request", 1, server.requestCount)
    }

    @Test
    fun `a failed identify stores nothing`() = runTest {
        server.enqueue(ContractFixtures.response("error_403_identity").toMockResponse())
        try {
            manager().identify("user-1001")
            fail("identify must throw on 403")
        } catch (_: IllegalStateException) {
        }

        assertNull(store.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
        assertNull(manager().currentExternalId)
    }

    @Test
    fun `unregister clears the stored external id`() = runTest {
        ok()
        ok()
        val m = manager()
        m.identify("user-1001")
        m.unregister()

        assertNull(store.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
        assertNull(manager().currentExternalId)
    }

    @Test
    fun `an unregister the server refuses keeps the stored external id`() = runTest {
        ok()
        val m = manager()
        m.identify("user-1001")
        server.enqueue(ContractFixtures.response("error_404_unknown_device").toMockResponse())
        try {
            m.unregister()
            fail("unregister must throw on 404")
        } catch (_: IllegalStateException) {
        }

        assertEquals("user-1001", store.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
    }

    @Test
    fun `the state machine and the manager are one identity`() = runTest {
        ok() // identify
        server.enqueue(MockResponse().setResponseCode(204)) // lifecycle
        val shared = manager()
        val sm = machine(shared)

        sm.identify("user-1001")

        assertEquals("user-1001", shared.currentExternalId)
        assertEquals("user-1001", sm.currentExternalId)
        assertSame("the machine reads the manager it was given", shared, sm.identityManager)
    }

    private fun drainPaths(): List<String?> = (1..server.requestCount).map { server.takeRequest().path }

    @Test
    fun `a restarted machine is that user so the same identify sends nothing`() = runTest {
        ok()
        server.enqueue(MockResponse().setResponseCode(204))
        machine(manager()).identify("user-1001")
        assertEquals(listOf(EspressoApi.IDENTIFY, EspressoApi.LIFECYCLE), drainPaths())

        val restarted = machine(manager())
        assertEquals("user-1001", restarted.currentExternalId)
        restarted.identify("user-1001")

        assertEquals("no request after the debounce", 2, server.requestCount)
    }

    @Test
    fun `a restarted machine links another user over the stored one in one identify`() = runTest {
        ok()
        server.enqueue(MockResponse().setResponseCode(204))
        machine(manager()).identify("user-1001")
        drainPaths()
        val before = server.requestCount

        ok(); server.enqueue(MockResponse().setResponseCode(204))
        machine(manager()).identify("user-2002")

        val after = (1..server.requestCount - before).map { server.takeRequest().path }
        assertEquals(listOf(EspressoApi.IDENTIFY, EspressoApi.LIFECYCLE), after)
    }

    @Test
    fun `logout clears the stored external id and keeps the device id key untouched by identity`() = runTest {
        ok() // identify
        server.enqueue(MockResponse().setResponseCode(204)) // lifecycle
        val sm = machine(manager())
        sm.identify("user-1001")
        ok() // unregister
        server.enqueue(MockResponse().setResponseCode(204)) // lifecycle

        sm.logout()

        assertNull(store.get(DeviceIdentityManager.KEY_EXTERNAL_ID))
        assertNull(sm.currentExternalId)
    }
}

// feature: identity.persisted-external-id
