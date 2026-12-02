import Foundation

struct Bookmark: Codable, Identifiable, Hashable {
    var id = UUID()
    var title: String
    var url: String

    /// Tile letter: "m.youtube.com" -> "Y". Letters instead of favicons: fetching icons would bypass the proxy.
    var letter: String {
        let host = URL(string: url)?.host() ?? url
        let name = host.split(separator: ".").first { !["www", "m", "mobile"].contains($0) } ?? Substring(host)
        return name.first.map { String($0).uppercased() } ?? "?"
    }

    /// Stable per URL (unlike hashValue, which changes every launch).
    var colorIndex: Int { url.unicodeScalars.reduce(0) { $0 + Int($1.value) } }
}

/// Bookmarks shown on the start page, kept only on this device (Application Support/bookmarks.json).
@MainActor
final class BookmarkStore: ObservableObject {
    @Published private(set) var items: [Bookmark] = []
    private let file = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("bookmarks.json")

    init() {
        if let data = try? Data(contentsOf: file), let list = try? JSONDecoder().decode([Bookmark].self, from: data) {
            items = list
        } else { // first launch: a few starters
            items = [
                Bookmark(title: "YouTube", url: "https://m.youtube.com"),
                Bookmark(title: "X", url: "https://x.com"),
                Bookmark(title: "Google", url: "https://www.google.com"),
            ]
        }
    }

    func contains(_ url: URL?) -> Bool { url.map { u in items.contains { $0.url == u.absoluteString } } ?? false }

    /// Adds the page, or removes it if it's already bookmarked.
    func toggle(url: URL?, title: String) {
        guard let url, ["http", "https"].contains(url.scheme?.lowercased() ?? "") else { return }
        if contains(url) {
            items.removeAll { $0.url == url.absoluteString }
        } else {
            items.append(Bookmark(title: title.isEmpty ? (url.host() ?? url.absoluteString) : title, url: url.absoluteString))
        }
        save()
    }

    func delete(_ b: Bookmark) { items.removeAll { $0.id == b.id }; save() }

    private func save() {
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? JSONEncoder().encode(items).write(to: file, options: .atomic)
    }
}
