package com.espressonotify.android.sample

import com.espressonotify.android.notifications.NotificationOpenedEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The tap handler of the sample (NSDK-08 AC8) without an emulator: what a tap on the notification and on a button says, and which
 * links lead to a screen. The values are the example values of the SDK contract fixtures.
 */
class SampleTapsTest {

    private val payload = mapOf("notificationId" to "8123", "url" to "espressosample://offers/spring")

    @Test
    fun `a tap on the notification says its id and its link`() {
        val event = NotificationOpenedEvent(8123L, payload, "espressosample://offers/spring", null, null)

        assertEquals("Notification 8123 opened, link espressosample://offers/spring", SampleTaps.describe(event))
    }

    @Test
    fun `a tap on a button says which button`() {
        val event = NotificationOpenedEvent(8123L, payload, null, "view", null)

        assertEquals("Button \"view\" of notification 8123", SampleTaps.describe(event))
    }

    @Test
    fun `a tap that is not verified says so`() {
        val event = NotificationOpenedEvent(8123L, payload, null, null, null, verified = false)

        assertEquals("Notification 8123 opened (not verified: ignored by the SDK)", SampleTaps.describe(event))
    }

    @Test
    fun `an offer link leads to the offer`() {
        assertEquals(SampleTaps.Route.Offer("spring"), SampleTaps.routeOf("espressosample://offers/spring"))
        assertEquals(SampleTaps.Route.Offer("spring"), SampleTaps.routeOf("espressosample://offers/spring/"))
    }

    @Test
    fun `any other link leads nowhere`() {
        assertNull(SampleTaps.routeOf(null))
        assertNull(SampleTaps.routeOf(""))
        assertNull("another scheme", SampleTaps.routeOf("https://offers/spring"))
        assertNull("another host", SampleTaps.routeOf("espressosample://orders/spring"))
        assertNull("no slug", SampleTaps.routeOf("espressosample://offers"))
        assertNull("a path of two parts", SampleTaps.routeOf("espressosample://offers/spring/extra"))
        assertNull("not a URI", SampleTaps.routeOf("espressosample://offers/ spring"))
    }

    @Test
    fun `a link the allow list lets the SDK open is a link the router handles`() {
        for (entry in SampleTaps.DEEP_LINK_ALLOW_LIST) {
            assertEquals(SampleTaps.Route.Offer("spring"), SampleTaps.routeOf("$entry/spring"))
        }
    }
}
