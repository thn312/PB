package com.usbrowser.pb

import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** App state: proxies, tabs, scripts. Everything here runs on the main thread unless noted. */
class Browser(val activity: MainActivity) {
    val prefs = Prefs(activity)
    val history = HistoryStore(activity)
    val bookmarks = BookmarkStore(activity)
    val scope = MainScope()

    var tabs by mutableStateOf(listOf<Tab>())
        private set
    var current by mutableStateOf<Tab?>(null)
    var status by mutableStateOf("Not connected")
        private set
    var connecting by mutableStateOf(false)
        private set
    var proxies by mutableStateOf(prefs.proxies())
        private set
    var activeId by mutableStateOf(prefs.activeId)
        private set
    /** No proxy: real IP and real location. Only on because the user picked it; a dead proxy never falls back to it. */
    var direct by mutableStateOf(prefs.direct)
        private set
    var adblock by mutableStateOf(prefs.adblock)
        private set
    /** Off by default: links stay in PB instead of opening other apps, which would bypass the proxy. */
    var allowApps by mutableStateOf(prefs.allowApps)
        private set

    /** Proxy the tabs are using right now (null = direct or not connected). Read by Tab for proxy auth. */
    @Volatile var connectedProxy: ProxyEntry? = null
        private set
    /** For suggestions: same route as the tabs. */
    var client: OkHttpClient? = null
        private set
    /** Read from WebView's network thread. */
    @Volatile var blockDomains: Set<String> = emptySet()
        private set
    private var hideSelector = ""
    private var spoofJs = ""
    private var youtubeJs = ""
    private var attempt = 0

    val activeProxy get() = proxies.firstOrNull { it.id == activeId } ?: proxies.firstOrNull()

    fun use(p: ProxyEntry) {
        activeId = p.id; prefs.activeId = p.id
        switchDirect(false)
    }

    fun useDirect() = switchDirect(true)

    private fun switchDirect(on: Boolean) {
        direct = on; prefs.direct = on
        scope.launch { connect() }
    }

    fun saveProxy(p: ProxyEntry) {
        val i = proxies.indexOfFirst { it.id == p.id }
        proxies = if (i >= 0) proxies.toMutableList().also { it[i] = p } else proxies + p
        prefs.saveProxies(proxies)
        if (!direct && p.id == activeProxy?.id) use(p) // edited the one in use (or the first one): reconnect
    }

    fun deleteProxy(p: ProxyEntry) {
        val wasActive = p.id == activeProxy?.id
        proxies = proxies.filter { it.id != p.id }
        prefs.saveProxies(proxies)
        if (!direct && wasActive) {
            activeId = proxies.firstOrNull()?.id; prefs.activeId = activeId
            scope.launch { connect() }
        }
    }

    fun changeAdblock(on: Boolean) {
        adblock = on; prefs.adblock = on
        tabs.forEach { it.installScripts(scripts()) }
        current?.webView?.reload()
    }

    fun changeAllowApps(on: Boolean) { allowApps = on; prefs.allowApps = on }

    /** Fail closed: no tab exists until the proxy is verified, so the real IP is never used by accident. */
    suspend fun connect() {
        val mine = ++attempt // a newer switch wins; an older check that finishes late is dropped
        tabs.forEach { it.destroy() }
        tabs = emptyList(); current = null; client = null; connectedProxy = null
        val p = if (direct) null else activeProxy
        if (!direct && (p == null || !p.valid)) { status = "No proxy set"; return }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            status = "Please update \"Android System WebView\" from the Play Store"
            return
        }
        connecting = true
        status = if (p == null) "Connecting…" else "Checking ${p.label}…"
        try {
            val c = Net.client(p)
            val (geo, yt) = withContext(Dispatchers.IO) {
                (if (p != null) Net.geo(c) else null) to Net.youtubeScript(c, activity)
            }
            if (blockDomains.isEmpty()) loadBlocklist()
            if (mine != attempt) return
            setWebViewProxy(p) // before any tab exists
            if (mine != attempt) return
            spoofJs = geo?.let { spoof(it) } ?: "" // direct: real IP, so keep the real location/timezone too
            youtubeJs = yt
            client = c
            connectedProxy = p
            status = if (geo != null && p != null) "${Urls.flag(geo.country)} ${geo.city}, ${geo.region} · ${geo.ip} · ${p.label}"
                     else "⚠️ Direct · real IP (no proxy)"
            newTab()
        } catch (e: Exception) {
            if (mine == attempt) status = "Proxy error${p?.let { " (${it.label})" } ?: ""}: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            if (mine == attempt) connecting = false
        }
    }

    private suspend fun loadBlocklist() {
        val rules = withContext(Dispatchers.IO) {
            runCatching { Blocklist.parse(Net.asset(activity, "blocklist.json")) }.getOrNull()
        } ?: return // a broken blocklist must not stop browsing
        blockDomains = rules.domains
        hideSelector = rules.hideSelector
    }

    /** WebView's proxy is app-wide. HTTP only: Android WebView can't do SOCKS5 with a password. */
    private suspend fun setWebViewProxy(p: ProxyEntry?) = suspendCancellableCoroutine { cont ->
        val run = Executor { it.run() }
        val done = Runnable { if (cont.isActive) cont.resume(Unit) }
        if (p == null) ProxyController.getInstance().clearProxyOverride(run, done)
        else ProxyController.getInstance().setProxyOverride(
            ProxyConfig.Builder().addProxyRule("http://${p.host}:${p.port}").build(), run, done)
    }

    private fun spoof(g: Geo): String {
        // JSON-encode values from the network so they can't inject JS; wrapped so `C` never collides with page globals.
        val cfg = JSONObject().put("lat", g.lat).put("lon", g.lon).put("tz", g.tz)
        return "(C => {\n${Net.asset(activity, "spoof.js")}\n})($cfg);"
    }

    /** Scripts every page gets at document start, in order. */
    fun scripts(): List<String> = buildList {
        if (spoofJs.isNotEmpty()) add(spoofJs)
        add("(P => {\n$youtubeJs\n})({\"adblock\": $adblock});")
        if (adblock && hideSelector.isNotEmpty()) {
            val css = JSONObject.quote("$hideSelector{display:none!important}")
            add("(() => { const s = document.createElement('style'); s.textContent = $css; document.documentElement.appendChild(s); })();")
        }
    }

    /** No url: the start page (bookmarks). Pop-ups pass home = false and get the page WebView loads into them. */
    fun newTab(url: String = "", home: Boolean = url.isEmpty()): Tab {
        val t = Tab(this, activity)
        t.installScripts(scripts())
        tabs = tabs + t
        current = t
        if (url.isNotEmpty()) t.go(url) else t.home = home
        return t
    }

    fun close(t: Tab) {
        t.destroy()
        tabs = tabs - t
        if (current == t) current = tabs.lastOrNull()
        if (tabs.isEmpty()) newTab()
    }

    /** Cookie-Editor JSON from the clipboard into WebView's cookie store (all tabs). Returns a message for the user. */
    fun importCookies(json: String): String {
        val list = try { CookieImport.parse(json) } catch (e: Exception) {
            return "Clipboard doesn't hold cookie JSON (Cookie-Editor / EditThisCookie format)."
        }
        if (list.isEmpty()) return "No valid cookies in the clipboard."
        val cm = CookieManager.getInstance()
        list.forEach { cm.setCookie(it.url, it.header) }
        cm.flush()
        current?.webView?.reload()
        return "Imported ${list.size} cookies."
    }

    /**
     * Downloads through the same proxy as the tabs (Android's DownloadManager would use the real IP),
     * with the page's cookies, into Downloads.
     * shortcut: blob:/data: links (files the page builds in JS) aren't supported; add a JS bridge if a site needs them.
     */
    fun download(url: String, userAgent: String, contentDisposition: String?, mime: String?, referer: String) {
        val c = client
        if (c == null || !url.startsWith("http")) { toast("Can't download this file"); return }
        val name = URLUtil.guessFileName(url, contentDisposition, mime)
        toast("Downloading $name…")
        scope.launch {
            val msg = withContext(Dispatchers.IO) {
                try {
                    val req = Request.Builder().url(url).header("User-Agent", userAgent).header("Referer", referer)
                        .apply { CookieManager.getInstance().getCookie(url)?.let { header("Cookie", it) } }.build()
                    c.newBuilder().readTimeout(60, TimeUnit.SECONDS).build().newCall(req).execute().use { r ->
                        if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                        val body = r.body ?: throw IOException("Empty response")
                        saveToDownloads(name, mime ?: body.contentType()?.toString()) { out -> body.byteStream().copyTo(out) }
                    }
                    "Saved $name to Downloads"
                } catch (e: Exception) {
                    "Download failed: ${e.message ?: e.javaClass.simpleName}"
                }
            }
            toast(msg)
        }
    }

    private fun saveToDownloads(name: String, mime: String?, write: (OutputStream) -> Unit) {
        if (Build.VERSION.SDK_INT >= 29) {
            val res = activity.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                if (mime != null) put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = res.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Can't create file")
            try {
                res.openOutputStream(uri)?.use(write) ?: throw IOException("Can't write file")
                res.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                res.delete(uri, null, null) // no half-written file left behind
                throw e
            }
        } else {
            // shortcut: Android 8–9 saves into the app's own Downloads folder (no storage permission needed).
            val dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: throw IOException("No storage")
            File(dir, name).outputStream().use(write)
        }
    }

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()

    /** The OS pauses page video when the app leaves the screen; youtube.js undoes that for YouTube. */
    fun setBackground(on: Boolean) = tabs.forEach { it.webView.evaluateJavascript("window.__pbBg && __pbBg($on)", null) }

    fun destroy() {
        tabs.forEach { it.destroy() }
        scope.cancel()
    }
}
