package ai.strawberry.browse

import ai.strawberry.R
import android.content.Context
import android.webkit.WebResourceResponse
import android.webkit.WebView
import java.io.ByteArrayInputStream
import org.json.JSONObject

/**
 * Lightweight embedded-browser ad filter: blocks requests to known ad/tracker hosts and hides
 * remaining ad containers with CSS after page load. Applies to both agent fetches and the
 * visible assistant/manual browser.
 */
class AdBlocker(private val blockedHosts: Set<String>) {

    fun isBlocked(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase() ?: return false
        var candidate = host
        while (candidate.isNotEmpty()) {
            if (candidate in blockedHosts) return true
            val dot = candidate.indexOf('.')
            if (dot < 0) break
            candidate = candidate.substring(dot + 1)
        }
        return false
    }

    fun blockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        204,
        "No Content",
        emptyMap(),
        ByteArrayInputStream(ByteArray(0)),
    )

    fun injectCosmeticStyle(view: WebView) {
        view.evaluateJavascript(COSMETIC_SCRIPT, null)
    }

    companion object {
        /** Conservative selectors so ordinary page content is not hidden by a broad class match. */
        const val COSMETIC_CSS =
            "ins.adsbygoogle, .adsbygoogle, [id^=\"google_ads\"], [id^=\"ad-slot\"], " +
                "[id^=\"ad_unit\"], [data-ad-slot], [data-ad-client], " +
                "iframe[src*=\"doubleclick.net\"], iframe[src*=\"googlesyndication.com\"], " +
                "iframe[src*=\"adservice.google.com\"], .ad-banner, .ad-container, " +
                ".ad-slot, .ads-container, [aria-label=\"Advertisement\"], [aria-label=\"Ads\"] " +
                "{ display: none !important; visibility: hidden !important; height: 0 !important; }"

        val COSMETIC_SCRIPT: String =
            "(function(){if(document.getElementById('strawberry-adblock-style'))return;" +
                "var s=document.createElement('style');s.id='strawberry-adblock-style';" +
                "s.textContent=${JSONObject.quote(COSMETIC_CSS)};" +
                "(document.head||document.documentElement).appendChild(s);})()"

        fun fromContext(context: Context): AdBlocker {
            val hosts = runCatching {
                context.resources.openRawResource(R.raw.adblock_hosts).bufferedReader().useLines { lines ->
                    lines.map { it.trim().lowercase() }
                        .filter { it.isNotEmpty() && !it.startsWith("#") }
                        .toSet()
                }
            }.getOrDefault(emptySet())
            return AdBlocker(hosts)
        }
    }
}
