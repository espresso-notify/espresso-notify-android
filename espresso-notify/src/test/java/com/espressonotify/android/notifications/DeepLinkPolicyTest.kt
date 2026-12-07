package com.espressonotify.android.notifications

import com.espressonotify.android.notifications.DeepLinkPolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * NSDK-05 AC2: the SDK opens the `url` of a push only when its scheme and host are in the app's allow-list. The policy is
 * pure, so it is tested without Android; the same table is the contract that React Native's `_deepLinkVerdict` follows.
 *
 *  DL-1  A scheme entry allows every link of the scheme, whatever its case.
 *  DL-2  A host entry allows exactly that host (and port); another host, port, scheme or lookalike is not allowed.
 *  DL-3  A scheme with a host entry (`myapp://offers`) allows only that host.
 *  DL-4  Dangerous schemes, spaces, control characters, an overlong link, no scheme, credentials and an empty host are
 *        refused even when the list names them.
 *  DL-5  An empty list, or one with entries of no valid shape, allows nothing.
 */
class DeepLinkPolicyTest {

    private fun verdict(url: String, vararg entries: String) = DeepLinkPolicy.verdict(url, DeepLinkPolicy.parseAllowList(entries.toList()))

    @Test
    fun `DL-1 a scheme entry allows every link of that scheme`() {
        assertEquals(Verdict.OK, verdict("myapp://offers/spring", "myapp://"))
        assertEquals(Verdict.OK, verdict("myapp://anything?x=1", "myapp:"))
        assertEquals(Verdict.OK, verdict("MyApp://Offers", "myapp://"))
        assertEquals(Verdict.NOT_ALLOWED, verdict("otherapp://offers", "myapp://"))
    }

    @Test
    fun `DL-2 a host entry allows exactly that host`() {
        val entry = "https://shop.example.com"
        assertEquals(Verdict.OK, verdict("https://shop.example.com/a?b=1", entry))
        assertEquals(Verdict.OK, verdict("https://SHOP.example.com", entry))
        assertEquals("another port", Verdict.NOT_ALLOWED, verdict("https://shop.example.com:8443/x", entry))
        assertEquals("the port is named", Verdict.OK, verdict("https://shop.example.com:8443/x", "https://shop.example.com:8443"))
        assertEquals("another host", Verdict.NOT_ALLOWED, verdict("https://evil.example.com", entry))
        assertEquals("a lookalike", Verdict.NOT_ALLOWED, verdict("https://shop.example.com.evil.com/", entry))
        assertEquals("another scheme", Verdict.NOT_ALLOWED, verdict("http://shop.example.com", entry))
    }

    @Test
    fun `DL-3 a custom scheme with a host allows only that host`() {
        assertEquals(Verdict.OK, verdict("myapp://offers/1", "myapp://offers"))
        assertEquals(Verdict.NOT_ALLOWED, verdict("myapp://cart", "myapp://offers"))
    }

    @Test
    fun `DL-4 dangerous or malformed links are refused even when the list names them`() {
        val all = arrayOf("javascript:", "data:", "file://", "vbscript:", "blob:", "about:", "intent://", "content://", "https://", "myapp://")
        listOf(
            "javascript:alert(1)", "data:text/html,x", "file:///etc/passwd", "vbscript:x", "blob:abc", "about:blank",
            "intent://scan/#Intent;scheme=zxing;end", "content://com.example/x",
            "myapp://offers/a b", "myapp://offers/\nx", "myapp://offers/\u0007",
            "offers/spring", "", "https://", "https://user:pw@shop.example.com/", "https://shop.example.com@evil.com/",
            "myapp://" + "a".repeat(DeepLinkPolicy.MAX_LENGTH),
        ).forEach { assertEquals("refused: ${it.take(40)}", Verdict.REFUSED, verdict(it, *all)) }
        assertEquals("the longest allowed link", Verdict.OK, verdict("myapp://" + "a".repeat(DeepLinkPolicy.MAX_LENGTH - 8), "myapp://"))
    }

    @Test
    fun `DL-5 an empty list or entries of no valid shape allow nothing`() {
        assertEquals(Verdict.NOT_ALLOWED, verdict("https://shop.example.com"))
        assertEquals(Verdict.NOT_ALLOWED, verdict("myapp://offers", "", "myapp", "https://", "https://a/b", "*", "myapp://a b"))
    }
}

// feature: tracking.deep-links
