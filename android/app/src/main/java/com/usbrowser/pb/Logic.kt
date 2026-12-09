package com.usbrowser.pb

import org.json.JSONArray
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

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

/** Cookie-Editor / EditThisCookie JSON (same format the iOS app exports) -> what CookieManager.setCookie takes. */
object CookieImport {
    class Entry(val url: String, val header: String)

    /** Throws on input that isn't a JSON array. Entries without a name/domain, or already expired, are skipped. */
    fun parse(json: String, nowSeconds: Double = System.currentTimeMillis() / 1000.0): List<Entry> {
        val arr = JSONArray(json.trim())
        val out = mutableListOf<Entry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name")
            val raw = o.optString("domain")
            if (name.isEmpty() || raw.isEmpty()) continue
            val host = raw.removePrefix(".")
            val hostOnly = if (o.has("hostOnly")) o.optBoolean("hostOnly") else !raw.startsWith(".")
            val path = o.optString("path").ifEmpty { "/" }
            val secure = o.optBoolean("secure")
            val h = StringBuilder("$name=${o.optString("value")}; Path=$path")
            if (!hostOnly) h.append("; Domain=.$host") // no Domain attribute = only that exact host
            if (!o.optBoolean("session") && o.has("expirationDate")) {
                val exp = o.optDouble("expirationDate")
                if (exp.isNaN() || exp <= nowSeconds) continue
                h.append("; Expires=").append(DateTimeFormatter.RFC_1123_DATE_TIME.format(
                    Instant.ofEpochSecond(exp.toLong()).atZone(ZoneOffset.UTC)))
            }
            if (secure) h.append("; Secure")
            if (o.optBoolean("httpOnly")) h.append("; HttpOnly")
            when (o.optString("sameSite").lowercase()) {
                "lax" -> h.append("; SameSite=Lax")
                "strict" -> h.append("; SameSite=Strict")
                "no_restriction", "none" -> if (secure) h.append("; SameSite=None") // None without Secure is rejected
            }
            out += Entry("${if (secure) "https" else "http"}://$host$path", h.toString())
        }
        return out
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
