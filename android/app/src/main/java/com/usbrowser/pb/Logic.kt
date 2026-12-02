package com.usbrowser.pb

import org.json.JSONArray
import java.net.URLEncoder

/** Pure helpers (no Android APIs) so they run in plain unit tests. */
object Urls {
    const val HOME = "https://www.google.com"

    /** Address bar input -> URL: full URLs as-is, "x.com" gets https://, anything else is a Google search. */
    fun resolve(input: String): String? {
        val t = input.trim()
        if (t.isEmpty()) return null
        return when {
            "://" in t -> t
            '.' in t && ' ' !in t -> "https://$t"
            else -> "https://www.google.com/search?q=" + URLEncoder.encode(t, "UTF-8")
        }
    }

    /** Only these stay in the browser; anything else (tel:, intent:, twitter://…) would open another app. */
    fun isWeb(scheme: String?) = scheme?.lowercase() in setOf("http", "https", "about", "data", "blob", "javascript")

    private val youtube = Regex("""^(https?://)(www\.)?youtube\.com(?=[/:?#]|$)""", RegexOption.IGNORE_CASE)

    /** youtube.com / www.youtube.com -> m.youtube.com (same path and query), else null. */
    fun mobileYouTube(url: String): String? =
        if (youtube.containsMatchIn(url)) youtube.replaceFirst(url, "$1m.youtube.com") else null

    /** "US" -> 🇺🇸 */
    fun flag(country: String) = country.uppercase().filter { it in 'A'..'Z' }
        .map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("")
}

/** Reads the iOS content-blocker list (Sources/blocklist.json) so both apps block the same domains. */
object Blocklist {
    private const val PREFIX = "^[^:]+://+([^:/]+\\.)?"
    private const val SUFFIX = "[:/]"

    class Rules(val domains: Set<String>, val hideSelector: String)

    fun parse(json: String): Rules {
        val arr = JSONArray(json)
        val domains = HashSet<String>()
        var hide = ""
        for (i in 0 until arr.length()) {
            val rule = arr.getJSONObject(i)
            val action = rule.getJSONObject("action")
            when (action.getString("type")) {
                "block" -> {
                    val f = rule.getJSONObject("trigger").getString("url-filter")
                    if (f.startsWith(PREFIX) && f.endsWith(SUFFIX)) {
                        domains += f.removePrefix(PREFIX).removeSuffix(SUFFIX).replace("\\.", ".")
                    }
                }
                "css-display-none" -> hide = action.getString("selector")
            }
        }
        return Rules(domains, hide)
    }

    /** True if host is a listed domain or a subdomain of one. */
    fun blocked(host: String?, domains: Set<String>): Boolean {
        var h = host?.lowercase() ?: return false
        while (true) {
            if (h in domains) return true
            val dot = h.indexOf('.')
            if (dot < 0) return false
            h = h.substring(dot + 1)
        }
    }
}

/** Start-page tiles show a letter, not a favicon: fetching icons would bypass the proxy. */
object Tiles {
    /** "https://m.youtube.com/x" -> "Y" */
    fun letter(url: String): String {
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: url
        val name = host.split('.').firstOrNull { it.isNotEmpty() && it !in setOf("www", "m", "mobile") } ?: host
        return name.firstOrNull()?.uppercase() ?: "?"
    }

    /** Stable per URL, so a tile keeps its color across launches. */
    fun colorIndex(url: String, colors: Int) = url.sumOf { it.code } % colors
}
