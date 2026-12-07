package com.espressonotify.android.sample

import com.espressonotify.android.notifications.NotificationOpenedEvent
import java.net.URI

/**
 * What the sample does with a tap and with a link, kept free of Android classes so a plain JVM test covers it.
 *
 * A tap reaches the app in two ways: [com.espressonotify.android.core.EspressoNotify.onNotificationOpened] tells it what was
 * tapped (the notification or one of its buttons, the payload and the link), and with `handleDeepLinks` the SDK then starts the
 * link of the push (`espressosample://offers/spring`) if the allow list lets it through; the Activity receives that link.
 */
object SampleTaps {

    /** The links the SDK may open from a push: the scheme and host of the sample's own screens (SDK allow list format). */
    val DEEP_LINK_ALLOW_LIST = listOf("espressosample://offers")

    /** The screens a link can lead to. */
    sealed interface Route {
        /** The offer with the given slug (`espressosample://offers/<slug>`). */
        data class Offer(val slug: String) : Route
    }

    /** A line for the screen that says what a tap was; the SDK has already tracked the open or the click. */
    fun describe(event: NotificationOpenedEvent): String {
        val what = event.actionId?.let { "Button \"$it\" of notification ${event.notificationId}" }
            ?: "Notification ${event.notificationId} opened"
        val trust = if (event.verified) "" else " (not verified: ignored by the SDK)"
        val link = event.url?.let { ", link $it" }.orEmpty()
        return what + link + trust
    }

    /** The screen [link] leads to, or null for a link the sample does not handle. Only `espressosample://offers/<slug>` is one. */
    fun routeOf(link: String?): Route? {
        if (link.isNullOrEmpty()) return null
        val uri = try { URI(link) } catch (e: java.net.URISyntaxException) { return null }
        if (uri.scheme != "espressosample" || uri.host != "offers") return null
        val slug = uri.path.orEmpty().trim('/')
        return if (slug.isNotEmpty() && '/' !in slug) Route.Offer(slug) else null
    }
}
