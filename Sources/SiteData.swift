import Foundation
import WebKit

/// Cookies and stored website data (shared by all tabs: WKWebsiteDataStore.default()).
@MainActor
enum SiteData {
    static var store: WKWebsiteDataStore { .default() }

    /// "mobile.x.com" -> "x.com".
    /// shortcut: last two labels, so "bbc.co.uk" becomes "co.uk"; use a public-suffix list if two-part TLDs matter.
    static func site(of host: String) -> String {
        host.lowercased().split(separator: ".").suffix(2).joined(separator: ".")
    }

    /// Whether a cookie/data domain (".x.com", "api.x.com", "x.com") belongs to `site`.
    static func belongs(_ domain: String, to site: String) -> Bool {
        let d = (domain.hasPrefix(".") ? String(domain.dropFirst()) : domain).lowercased()
        return d == site || d.hasSuffix("." + site)
    }

    static func cookies(for site: String) async -> [HTTPCookie] {
        await store.httpCookieStore.allCookies()
            .filter { belongs($0.domain, to: site) }
            .sorted { ($0.domain, $0.name) < ($1.domain, $1.name) }
    }

    static func delete(_ cookie: HTTPCookie) async {
        await store.httpCookieStore.deleteCookie(cookie)
    }

    /// Cookies, local storage, caches… for one site: logs you out of it.
    static func clear(site: String) async {
        let types = WKWebsiteDataStore.allWebsiteDataTypes()
        let records = await store.dataRecords(ofTypes: types).filter { belongs($0.displayName, to: site) }
        await store.removeData(ofTypes: types, for: records)
        for c in await cookies(for: site) { await delete(c) } // records can miss cookies set on sibling subdomains
    }

    /// Everything for every site: logs you out everywhere. History is kept.
    static func clearAll() async {
        await store.removeData(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast)
    }

    /// JSON in the Cookie-Editor / EditThisCookie format, so it can be imported into Chrome and other tools.
    static func exportJSON(_ cookies: [HTTPCookie]) -> String {
        let list: [[String: Any]] = cookies.map { c in
            var o: [String: Any] = [
                "domain": c.domain, "name": c.name, "value": c.value, "path": c.path,
                "hostOnly": !c.domain.hasPrefix("."), "httpOnly": c.isHTTPOnly, "secure": c.isSecure,
                "session": c.isSessionOnly,
                "sameSite": c.sameSitePolicy == .sameSiteStrict ? "strict" : c.sameSitePolicy == .sameSiteLax ? "lax" : "no_restriction",
            ]
            if let exp = c.expiresDate { o["expirationDate"] = exp.timeIntervalSince1970 }
            return o
        }
        let data = (try? JSONSerialization.data(withJSONObject: list, options: [.prettyPrinted, .sortedKeys])) ?? Data("[]".utf8)
        return String(decoding: data, as: UTF8.self)
    }

    struct BadJSON: LocalizedError {
        var errorDescription: String? { "Clipboard doesn't hold cookie JSON (Cookie-Editor / EditThisCookie format)." }
    }

    /// The reverse of exportJSON. Entries without a name/domain, or already expired, are skipped.
    nonisolated static func parseJSON(_ text: String, now: Date = Date()) throws -> [HTTPCookie] {
        guard let list = (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [[String: Any]] else { throw BadJSON() }
        return list.compactMap { o in
            guard let name = o["name"] as? String, !name.isEmpty,
                  let raw = o["domain"] as? String, !raw.isEmpty else { return nil }
            let host = raw.hasPrefix(".") ? String(raw.dropFirst()) : raw
            let hostOnly = o["hostOnly"] as? Bool ?? !raw.hasPrefix(".")
            var p: [HTTPCookiePropertyKey: Any] = [
                .name: name, .value: o["value"] as? String ?? "",
                .domain: hostOnly ? host : "." + host, // leading dot = also sent to subdomains
                .path: (o["path"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "/",
            ]
            if o["secure"] as? Bool == true { p[.secure] = "TRUE" }
            if o["httpOnly"] as? Bool == true { p[HTTPCookiePropertyKey("HttpOnly")] = "TRUE" }
            if o["session"] as? Bool != true, let exp = (o["expirationDate"] as? NSNumber)?.doubleValue {
                guard exp > now.timeIntervalSince1970 else { return nil }
                p[.expires] = Date(timeIntervalSince1970: exp)
            }
            switch (o["sameSite"] as? String)?.lowercased() {
            case "lax": p[.sameSitePolicy] = HTTPCookieStringPolicy.sameSiteLax.rawValue
            case "strict": p[.sameSitePolicy] = HTTPCookieStringPolicy.sameSiteStrict.rawValue
            default: break
            }
            return HTTPCookie(properties: p)
        }
    }

    /// Adds the cookies to the shared store (all tabs). Returns how many were added.
    static func importJSON(_ text: String) async throws -> Int {
        let list = try parseJSON(text)
        for c in list { await store.httpCookieStore.setCookie(c) }
        return list.count
    }
}
