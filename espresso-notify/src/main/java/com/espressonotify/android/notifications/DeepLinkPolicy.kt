package com.espressonotify.android.notifications

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.LogLevel
import java.util.Locale

/**
 * Which links the SDK opens for the app (NSDK-05 AC2). A push carries a `url`, and whoever can send a push can send any url,
 * so the SDK opens one only when the app turned `handleDeepLinks` on and the link is in the app's allow-list. The rules are
 * those of the React Native SDK (`_deepLinkVerdict`, `sdk/src/index.ts`):
 *
 *  - The allow-list holds entries of two shapes: a scheme (`myapp://` or `myapp:`), which allows every link of that scheme,
 *    and a scheme with a host and an optional port (`https://shop.example.com`, `myapp://offers`), which allows the links
 *    to exactly that host. An entry of another shape is ignored. The default is an empty list: nothing opens.
 *  - Never opened, whatever the list says: `javascript`, `data`, `file`, `vbscript`, `blob`, `about`, `intent` and `content`
 *    links, a link of more than 2048 characters or with a space or control character, a link without scheme, and an
 *    `http` or `https` link without host or with credentials in it (`user@host`).
 *  - Only the tap on the notification itself opens a link; an action button never does.
 */
internal object DeepLinkPolicy {

    /** The most characters of a link the SDK opens. */
    const val MAX_LENGTH: Int = 2048

    private val REFUSED_SCHEMES = setOf("javascript", "data", "file", "vbscript", "blob", "about", "intent", "content")

    /** What the policy says about a link. */
    enum class Verdict { OK, REFUSED, NOT_ALLOWED }

    /** An allow-list entry: a scheme, and a host (with its port) when the entry names one. */
    class Entry(val scheme: String, val authority: String?)

    private val SCHEME_ENTRY = Regex("^([A-Za-z][A-Za-z0-9+.-]*):(?://)?$")
    private val AUTHORITY_ENTRY = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://([^/?#@\\s]+)$")
    private val SCHEME_OF_URL = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")
    private val AUTHORITY_OF_URL = Regex("^[A-Za-z][A-Za-z0-9+.-]*://([^/?#]*)")
    private val BAD_CHARACTER = Regex("[\\s\\u0000-\\u001f\\u007f-\\u009f]")

    /** The entries of [list]; an entry of another shape is dropped. */
    fun parseAllowList(list: List<String>): List<Entry> = list.mapNotNull { raw ->
        SCHEME_ENTRY.matchEntire(raw)?.let { Entry(it.groupValues[1].lowercase(Locale.ROOT), null) }
            ?: AUTHORITY_ENTRY.matchEntire(raw)?.let { Entry(it.groupValues[1].lowercase(Locale.ROOT), it.groupValues[2].lowercase(Locale.ROOT)) }
    }

    /** Whether [url] may be opened with [allow]. Pure. */
    fun verdict(url: String, allow: List<Entry>): Verdict {
        if (url.length > MAX_LENGTH || BAD_CHARACTER.containsMatchIn(url)) return Verdict.REFUSED
        val scheme = SCHEME_OF_URL.find(url)?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: return Verdict.REFUSED
        if (scheme in REFUSED_SCHEMES) return Verdict.REFUSED
        val authority = AUTHORITY_OF_URL.find(url)?.groupValues?.get(1)
        if (scheme == "https" || scheme == "http") {
            if (authority.isNullOrEmpty() || authority.contains('@')) return Verdict.REFUSED
        }
        val allowed = allow.any { it.scheme == scheme && (it.authority == null || it.authority == authority?.lowercase(Locale.ROOT)) }
        return if (allowed) Verdict.OK else Verdict.NOT_ALLOWED
    }

    /**
     * The Intent that opens [url]: sent to the host app's own package when that app handles the link (its own scheme or its
     * App Links), so a hostile app that registers the same scheme cannot receive it. A link the host app does not handle
     * (an `https` link for the browser, another app's scheme) goes out unaddressed.
     */
    fun viewIntent(context: Context, url: String): Intent {
        val uri = Uri.parse(url)
        val own = Intent(Intent.ACTION_VIEW, uri).setPackage(context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (own.resolveActivity(context.packageManager) != null) own
        else Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /**
     * Opens the link of a tap when the app asked for it and the policy lets it: `ACTION_VIEW` of the [url], in a new task.
     * Every failure (no app can open it, a refusal) ends here; the link is never written to the log, since it can carry a
     * token.
     */
    fun openIfAllowed(context: Context?, enabled: Boolean, allowList: List<String>, url: String?) {
        if (!enabled || url.isNullOrEmpty() || context == null) return
        val verdict = verdict(url, parseAllowList(allowList))
        if (verdict != Verdict.OK) {
            EspressoLogger.sdkLog(
                LogLevel.WARN,
                "DeepLinkPolicy",
                if (verdict == Verdict.REFUSED) "a notification link was not opened: its scheme is never opened, or it is too long, has spaces or carries credentials"
                else "a notification link was not opened: its scheme or host is not in deepLinkAllowList",
            )
            return
        }
        try {
            context.startActivity(viewIntent(context, url))
        } catch (_: ActivityNotFoundException) {
            EspressoLogger.sdkLog(LogLevel.WARN, "DeepLinkPolicy", "a notification link was not opened: no app can open it")
        } catch (t: Throwable) {
            EspressoLogger.sdkLog(LogLevel.WARN, "DeepLinkPolicy", "a notification link was not opened (${EspressoLogger.describe(t)})")
        }
    }
}
