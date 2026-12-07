package com.espressonotify.android.core

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PAR-24 and PAR-25: the API lock file of the 0.1.0 surface has one conversion call and one erase call. The lock is the file
 * the binary-compatibility validator checks (`apiCheck`), so a test that reads it keeps a removed name from coming back with a
 * regenerated lock.
 *
 * feature: privacy.erase
 * feature: tracking.conversion
 * feature: delivery.silent-push
 * feature: delivery.foreground-presentation
 * feature: delivery.channels
 * feature: tracking.received
 * feature: tracking.dismissed
 *
 *  PF-1  The lock holds `EspressoNotify.trackConversion(String)` and no `trackConverted` on `Devices`.
 *  PF-2  The lock holds `EspressoNotify.forgetDevice` and neither `forgetUser` nor `deleteDevice`.
 *  PF-3  The lock holds `EspressoNotify.onSilentPush`, `SilentPushEvent` and `SilentPushListener`, and not the dispatcher.
 *  PF-4  The lock holds `EspressoForegroundPresentation` and `EspressoConfig.getForegroundPresentation`, and not the policy.
 *  PF-5  The lock holds `EspressoNotify.onForegroundNotification` and `EspressoForegroundNotification`, and not the hook holder.
 *  PF-6  The lock holds `EspressoNotify.createChannel` with its default-argument bridge, and not the channel manager.
 *  PF-7  The lock holds `EspressoNotify.trackReceived(long)` and `EspressoNotify.trackDismissed(long)`, and `Devices` has neither.
 */
class PublicApiFreezeTest {

    private val lock: String = listOf("api/espresso-notify.api", "espresso-notify/api/espresso-notify.api")
        .map { File(it) }.first { it.isFile }.readText()

    @Test
    fun `PF-1 the lock has trackConversion and no trackConverted`() {
        assertTrue("trackConversion(String) is public", lock.contains("public final fun trackConversion (Ljava/lang/String;)V"))
        assertTrue("trackConverted is gone", !lock.contains("trackConverted"))
    }

    @Test
    fun `PF-2 the lock has forgetDevice and neither forgetUser nor deleteDevice`() {
        assertTrue("forgetDevice is public", Regex("""public final fun forgetDevice \(Landroid/content/Context;Ljava/lang/String;Ljava/lang/String;Lkotlin/coroutines/Continuation;\)Ljava/lang/Object;""").containsMatchIn(lock))
        assertTrue("forgetUser is gone", !lock.contains("forgetUser"))
        assertTrue("deleteDevice is gone", !lock.contains("deleteDevice"))
    }

    @Test
    fun `PF-3 the lock has onSilentPush with its event and listener and hides the dispatcher`() {
        assertTrue("onSilentPush is public", lock.contains("public final fun onSilentPush (Lcom/espressonotify/android/notifications/SilentPushListener;)Ljava/lang/AutoCloseable;"))
        assertTrue("SilentPushEvent is public", lock.contains("public final class com/espressonotify/android/notifications/SilentPushEvent {"))
        assertTrue("SilentPushListener is public", lock.contains("public abstract interface class com/espressonotify/android/notifications/SilentPushListener {"))
        assertTrue("the dispatcher is internal", !lock.contains("SilentPushDispatcher"))
    }

    @Test
    fun `PF-4 the lock has the foreground presentation type and the config field and hides the policy`() {
        assertTrue("the type is public", lock.contains("public final class com/espressonotify/android/notifications/EspressoForegroundPresentation {"))
        assertTrue("the config field is public", lock.contains("public final fun getForegroundPresentation ()Lcom/espressonotify/android/notifications/EspressoForegroundPresentation;"))
        assertTrue("the policy is internal", !lock.contains("ForegroundPresentationPolicy") && !lock.contains("ForegroundDecision"))
    }

    @Test
    fun `PF-5 the lock has the foreground hook and its notification type and hides the holder`() {
        assertTrue("onForegroundNotification is public", lock.contains("public final fun onForegroundNotification (Lkotlin/jvm/functions/Function1;)Ljava/lang/AutoCloseable;"))
        assertTrue("the notification type is public", lock.contains("public final class com/espressonotify/android/notifications/EspressoForegroundNotification {"))
        assertTrue("the holder is internal", !lock.contains("ForegroundHook"))
    }

    @Test
    fun `PF-6 the lock has createChannel and hides the channel manager`() {
        assertTrue("createChannel is public", lock.contains("public final fun createChannel (Landroid/content/Context;Ljava/lang/String;Ljava/lang/String;ILjava/lang/String;)Z"))
        assertTrue("the short overload is public", lock.contains("public final fun createChannel (Landroid/content/Context;Ljava/lang/String;Ljava/lang/String;I)Z"))
        assertTrue("the manager is internal", !lock.contains("ChannelManager"))
    }

    @Test
    fun `PF-7 the lock has trackReceived and trackDismissed on EspressoNotify and not on Devices`() {
        assertTrue("trackReceived(long) is public", lock.contains("public final fun trackReceived (J)V"))
        assertTrue("trackDismissed(long) is public", lock.contains("public final fun trackDismissed (J)V"))
        val devices = lock.substringAfter("public abstract interface class com/espressonotify/android/core/Devices {").substringBefore("\n}\n")
        assertTrue("Devices keeps the old surface", !devices.contains("trackReceived") && !devices.contains("trackDismissed"))
    }
}
