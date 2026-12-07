package com.espressonotify.android.notifications

import com.espressonotify.android.core.EspressoConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The foreground presentation options and the policy that reads them (NPA-02).
 *
 * feature: delivery.foreground-presentation
 *
 *  FP-1  The default has banner, list, sound and badge on, in the type and in the config.
 *  FP-2  Every one of the 16 flag combinations in the foreground yields its own flags, and shows the push exactly when banner or list is on.
 *  FP-3  In the background every combination yields a full presentation.
 *  FP-4  The config overload reads `EspressoConfig.foregroundPresentation`.
 */
class ForegroundPresentationPolicyTest {

    private val bools = listOf(true, false)

    private fun combos(): List<EspressoForegroundPresentation> =
        bools.flatMap { b -> bools.flatMap { l -> bools.flatMap { s -> bools.map { g -> EspressoForegroundPresentation(b, l, s, g) } } } }

    @Test
    fun `FP-1 the default has all four flags on`() {
        val d = EspressoForegroundPresentation()
        assertTrue(d.banner && d.list && d.sound && d.badge)
        assertEquals(d, EspressoConfig(projectId = "pk_test").foregroundPresentation)
    }

    @Test
    fun `FP-2 each flag combination in the foreground yields its flags`() {
        val all = combos()
        assertEquals(16, all.size)
        for (o in all) {
            val r = ForegroundPresentationPolicy.decide(o, isForeground = true)
            assertEquals(o.banner, r.banner)
            assertEquals(o.list, r.list)
            assertEquals(o.sound, r.sound)
            assertEquals(o.badge, r.badge)
            assertEquals("show for $o", o.banner || o.list, r.show)
        }
    }

    @Test
    fun `FP-2b neither banner nor list suppresses the push in the foreground`() {
        val r = ForegroundPresentationPolicy.decide(EspressoForegroundPresentation(banner = false, list = false), true)
        assertFalse(r.show)
    }

    @Test
    fun `FP-3 in the background every combination is shown in full`() {
        for (o in combos()) {
            val r = ForegroundPresentationPolicy.decide(o, isForeground = false)
            assertTrue("full for $o", r.show && r.banner && r.list && r.sound && r.badge)
        }
    }

    @Test
    fun `FP-4 the config overload reads the config`() {
        val cfg = EspressoConfig(projectId = "pk_test", foregroundPresentation = EspressoForegroundPresentation(banner = false, sound = false))
        val fg = ForegroundPresentationPolicy.decide(cfg, isForeground = true)
        assertTrue(fg.show && fg.list && !fg.banner && !fg.sound && fg.badge)
        assertTrue(ForegroundPresentationPolicy.decide(cfg, isForeground = false).banner)
    }
}
