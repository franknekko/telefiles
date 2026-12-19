import Foundation
import AppKit
import NaturalLanguage

/// One searchable message (file, post or note) from any folder.
struct SearchEntry: Codable {
    let chat: Int64
    let msg: Int64
    let title: String
    let text: String
    let date: Double
    let file: Bool
    var album: Int64 = 0
}

/// A line in the search suggestions.
struct Suggestion: Identifiable {
    let id: String
    let title: String
    let subtitle: String
    let symbol: String
    let chat: Int64
    let msg: Int64?      // nil = a folder
}

/// Local copy of everything searchable, kept in a JSON file and updated live, so searching needs no network round trips.
final class SearchIndex {
    private(set) var entries: [String: SearchEntry] = [:]
    private var folded: [String: String] = [:]
    var indexedUpTo: [Int64: Int64] = [:]       // chat -> newest message id seen
    private var saveTask: Task<Void, Never>?

    private struct Disk: Codable { var entries: [SearchEntry]; var upTo: [String: Int64] }

    private static var file: URL {
        let d = CacheSettings.directory.appendingPathComponent("search", isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d.appendingPathComponent("index.json")
    }

    init() {
        if let data = try? Data(contentsOf: Self.file), let d = try? JSONDecoder().decode(Disk.self, from: data) {
            for e in d.entries { put(e) }
            indexedUpTo = Dictionary(uniqueKeysWithValues: d.upTo.compactMap { k, v in Int64(k).map { ($0, v) } })
        }
    }

    static func fold(_ s: String) -> String {
        s.folding(options: [.caseInsensitive, .diacriticInsensitive, .widthInsensitive], locale: Locale(identifier: "de_DE"))
            .replacingOccurrences(of: "ß", with: "ss")
    }

    private func key(_ chat: Int64, _ msg: Int64) -> String { "\(chat)-\(msg)" }

    func put(_ e: SearchEntry) {
        let k = key(e.chat, e.msg)
        entries[k] = e
        folded[k] = Self.fold(e.title + " " + e.text)
    }

    func remove(chat: Int64, msgs: [Int64]) { for m in msgs { let k = key(chat, m); entries[k] = nil; folded[k] = nil } }
    /// Adds entries from a shared snapshot (existing ones are kept) and moves the "read up to" marks forward.
    func merge(entries list: [SearchEntry], upTo: [Int64: Int64]) {
        for e in list where entries[key(e.chat, e.msg)] == nil { put(e) }
        for (c, m) in upTo { indexedUpTo[c] = max(indexedUpTo[c] ?? 0, m) }
    }
    func removeChat(_ chat: Int64) { for k in entries.keys where k.hasPrefix("\(chat)-") { entries[k] = nil; folded[k] = nil }; indexedUpTo[chat] = nil }

    func scheduleSave() {
        saveTask?.cancel()
        saveTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            guard !Task.isCancelled, let self else { return }
            let d = Disk(entries: Array(self.entries.values), upTo: Dictionary(uniqueKeysWithValues: self.indexedUpTo.map { (String($0.key), $0.value) }))
            if let data = try? JSONEncoder().encode(d) { try? data.write(to: Self.file) }
        }
    }

    /// Words of the query must all be found (prefix of a word counts more than "somewhere inside"); one typo is allowed in longer words.
    func search(_ query: String, folderPathOf: (Int64) -> String, limit: Int) -> [(SearchEntry, Double)] {
        let tokens = Self.fold(query).split(whereSeparator: { !$0.isLetter && !$0.isNumber }).map(String.init).filter { !$0.isEmpty }
        guard !tokens.isEmpty else { return [] }
        var out: [(SearchEntry, Double)] = []
        for (k, e) in entries {
            guard let hay = folded[k] else { continue }
            let titleF = Self.fold(e.title)
            var score = 0.0
            var ok = true
            let words = hay.split(whereSeparator: { !$0.isLetter && !$0.isNumber }).map(String.init)
            for t in tokens {
                if titleF.hasPrefix(t) { score += 6 }
                else if words.contains(where: { $0.hasPrefix(t) }) { score += 4 }
                else if hay.contains(t) { score += 2 }
                else if t.count >= 4, words.contains(where: { Self.within(1, $0, t) || ($0.count > t.count && Self.within(1, String($0.prefix(t.count)), t)) }) { score += 1 }
                else { ok = false; break }
            }
            guard ok else { continue }
            if titleF.contains(tokens.joined(separator: " ")) { score += 5 }
            out.append((e, score + (e.date / 1e11)))   // newer first among equals
        }
        return Array(out.sorted { $0.1 > $1.1 }.prefix(limit))
    }

    // MARK: Meaning-based search (on device, Apple NaturalLanguage word vectors for German and English)

    private lazy var embeddings: [NLEmbedding] = [NLEmbedding.wordEmbedding(for: .german), NLEmbedding.wordEmbedding(for: .english)].compactMap { $0 }
    private var vectors: [String: [Double]] = [:]

    private func vector(_ text: String) -> [Double]? {
        var sum: [Double] = []
        var n = 0
        for w in text.lowercased().split(whereSeparator: { !$0.isLetter }).map(String.init) where w.count > 2 {
            for e in embeddings {
                if let v = e.vector(for: w) {
                    if sum.isEmpty { sum = v } else { for i in 0..<min(sum.count, v.count) { sum[i] += v[i] } }
                    n += 1; break
                }
            }
        }
        return n > 0 ? sum.map { $0 / Double(n) } : nil
    }

    private func cosine(_ a: [Double], _ b: [Double]) -> Double {
        var d = 0.0, x = 0.0, y = 0.0
        for i in 0..<min(a.count, b.count) { d += a[i] * b[i]; x += a[i] * a[i]; y += b[i] * b[i] }
        return x > 0 && y > 0 ? d / (x.squareRoot() * y.squareRoot()) : 0
    }

    /// Entries whose title means something similar to the query (e.g. "Mietvertrag" finds "Wohnung Vertrag Vermieter").
    func semantic(_ query: String, excluding: Set<String>, limit: Int, threshold: Double = 0.62) -> [SearchEntry] {
        guard let q = vector(query) else { return [] }
        var scored: [(SearchEntry, Double)] = []
        for (k, e) in entries where !excluding.contains(k) {
            let v: [Double]
            if let c = vectors[k] { v = c } else if let c = vector(e.title) { vectors[k] = c; v = c } else { continue }
            let c = cosine(q, v)
            if c >= threshold { scored.append((e, c)) }
        }
        return scored.sorted { $0.1 > $1.1 }.prefix(limit).map { $0.0 }
    }

    func has(_ chat: Int64, _ msg: Int64) -> String { key(chat, msg) }

    private static func within(_ maxDist: Int, _ a: String, _ b: String) -> Bool {
        let x = Array(a), y = Array(b)
        if abs(x.count - y.count) > maxDist { return false }
        var prev = Array(0...y.count)
        for i in 1...max(x.count, 1) where !x.isEmpty {
            var cur = [i] + Array(repeating: 0, count: y.count)
            for j in 1...max(y.count, 1) where !y.isEmpty {
                cur[j] = min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (x[i - 1] == y[j - 1] ? 0 : 1))
            }
            prev = cur
        }
        return (prev.last ?? 0) <= maxDist
    }
}

extension Library {
    /// Builds the entry for one message (nil for hierarchy link posts and system messages).
    func searchEntry(chat: Int64, message m: JSON) -> SearchEntry? {
        let type = m.d("content")?.type ?? ""
        if Self.undeletable.contains(type) { return nil }
        if type == "messageText" && isLinkPost([m], in: chat) { return nil }
        let p = Item.parse(m.d("content") ?? [:])
        let oneLine = !p.text.contains("\n") && p.text.count <= 200
        let first = p.text.split(separator: "\n").first.map(String.init) ?? ""
        let title = p.symbol == "text.alignleft" ? (first.isEmpty ? "Post" : String(first.prefix(120))) : ((oneLine && !p.text.isEmpty) ? p.text : (p.name ?? "Datei"))
        var text = String(p.text.prefix(600))
        if let n = p.name, n != title { text += " " + n }
        let album = m.i("media_album_id")
        return SearchEntry(chat: chat, msg: m.i("id"), title: title, text: text, date: Double(m.i("date")), file: p.symbol != "text.alignleft", album: album)
    }

    /// Reads new messages of every folder into the index (first run: everything; later: only what is newer).
    func indexAllFolders() async {
        if indexing { return }
        indexing = true
        defer { indexing = false }
        let settingsTitle = Self.settingsTitle
        // Entries of chats that are not folders (deleted, left, foreign) are dropped.
        if folders.count > 1 {
            let known = Set(folders.map(\.id))
            for chat in Set(searchIndex.entries.values.map(\.chat)) where !known.contains(chat) { searchIndex.removeChat(chat) }
        }
        for f in folders where f.title != settingsTitle && !isHidden(f.id) {
            if Task.isCancelled { return }
            await indexFolder(f)
        }
        searchIndex.scheduleSave()
    }

    func indexFolder(_ f: Folder) async {
        let known = searchIndex.indexedUpTo[f.id] ?? 0
        var newest = known
        var from: Int64 = 0
        for _ in 0..<100 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": f.id, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
            let msgs = r.a("messages")
            if r.type == "error" || msgs.isEmpty { break }
            for m in msgs {
                newest = max(newest, m.i("id"))
                if let e = searchEntry(chat: f.id, message: m) { searchIndex.put(e) }
            }
            from = msgs.last!.i("id")
            if from <= known { break }
        }
        searchIndex.indexedUpTo[f.id] = newest
        searchIndex.scheduleSave()
    }

    /// Live changes from Telegram keep the index current.
    func indexLive(chat: Int64, message m: JSON) {
        if let e = searchEntry(chat: chat, message: m) { searchIndex.put(e) }
        searchIndex.indexedUpTo[chat] = max(searchIndex.indexedUpTo[chat] ?? 0, m.i("id"))
        searchIndex.scheduleSave()
    }

    func indexRefresh(chat: Int64, messageId: Int64) {
        Task {
            let r = await client.call(["@type": "getMessage", "chat_id": chat, "message_id": messageId])
            if r.type == "message" { indexLive(chat: chat, message: r) }
        }
    }

    func indexDeleted(chat: Int64, ids: [Int64]) { searchIndex.remove(chat: chat, msgs: ids); searchIndex.scheduleSave() }

    /// Suggestions while typing: matching folders first, then files and posts from everywhere.
    func updateSuggestions() {
        let q = searchText.trimmingCharacters(in: .whitespaces)
        guard q.count >= 1 else { suggestions = []; return }
        var out: [Suggestion] = []
        let fq = SearchIndex.fold(q)
        for f in folders where !f.isSaved && !isHidden(f.id) && f.title != Self.settingsTitle && SearchIndex.fold(f.title).contains(fq) {
            out.append(Suggestion(id: "f\(f.id)", title: f.title, subtitle: pathName(f) == f.title ? "Ordner" : pathName(f), symbol: "folder.fill", chat: f.id, msg: nil))
            if out.count >= 3 { break }
        }
        for (e, _) in searchIndex.search(q, folderPathOf: { [unowned self] c in self.folders.first { $0.id == c }.map { self.pathName($0) } ?? "" }, limit: 40) where !isHidden(e.chat) {
            if out.filter({ $0.msg != nil }).count >= 8 { break }
            let folder = folders.first { $0.id == e.chat }
            out.append(Suggestion(id: "m\(e.chat)-\(e.msg)", title: e.title, subtitle: folder.map { pathName($0) } ?? "",
                                  symbol: e.file ? "doc" : "text.alignleft", chat: e.chat, msg: e.msg))
        }
        // Fewer than 8 literal hits: add entries that mean something similar.
        let literal = Set(out.filter { $0.msg != nil }.map { "\($0.chat)-\($0.msg!)" })
        if out.filter({ $0.msg != nil }).count < 8, q.count >= 3 {
            for e in searchIndex.semantic(q, excluding: literal, limit: 8 - out.filter({ $0.msg != nil }).count) where !isHidden(e.chat) {
                let folder = folders.first { $0.id == e.chat }
                out.append(Suggestion(id: "s\(e.chat)-\(e.msg)", title: e.title, subtitle: "≈ " + (folder.map { pathName($0) } ?? ""),
                                      symbol: e.file ? "doc" : "text.alignleft", chat: e.chat, msg: e.msg))
            }
        }
        suggestions = out
    }

    /// Jumps to a suggestion: opens the folder and selects the entry.
    func openSuggestion(_ s: Suggestion) {
        guard let f = folders.first(where: { $0.id == s.chat }) else { return }
        searchText = ""
        suggestions = []
        selected = f
        guard let m = s.msg else { return }
        typeFilter = "all"
        Task {
            await loadItems(for: f)
            guard let hit = items.first(where: { $0.messages.contains { $0.i("id") == m } }) else {
                error = "Die Datei wurde in diesem Ordner nicht gefunden (vielleicht gelöscht)."
                return
            }
            let id = "i\(hit.id)"
            // the list rebuilds a moment after the items arrive: select again once it is there, then bring the row into view
            for _ in 0..<8 {
                selection = [id]
                try? await Task.sleep(nanoseconds: 150_000_000)
                if visibleRows.contains(where: { $0.id == id }) { break }
            }
            selection = [id]
            revealRow(id)
        }
    }

    /// Scrolls the file list (table view) so that the row is visible.
    func revealRow(_ id: String) {
        guard let idx = visibleRows.firstIndex(where: { $0.id == id }), let root = NSApp.keyWindow?.contentView else { return }
        func find(_ v: NSView) -> NSTableView? {
            if let t = v as? NSTableView, !Self.isSidebarTable(t) { return t }
            for s in v.subviews { if let t = find(s) { return t } }
            return nil
        }
        if let t = find(root), idx < t.numberOfRows { t.scrollRowToVisible(idx) }
    }

    private static func isSidebarTable(_ t: NSView) -> Bool {
        var v: NSView = t
        while let sup = v.superview {
            if let split = sup as? NSSplitView { return split.subviews.first === v }
            v = sup
        }
        return false
    }
}


// MARK: Folder tree cache and the shared index snapshot

struct TreeRecord: Codable {
    var folders: [[String]]               // [id, title, "1" if Saved Messages]
    var parents: [String: Int64]
    var order: [String: [Int64]]
}

extension Library {
    private static var treeFile: URL {
        CacheSettings.directory.appendingPathComponent("search", isDirectory: true).appendingPathComponent("tree.json")
    }

    func treeRecord() -> TreeRecord {
        TreeRecord(folders: folders.map { [String($0.id), $0.title, $0.isSaved ? "1" : "0"] },
                   parents: Dictionary(uniqueKeysWithValues: parents.map { (String($0.key), $0.value) }),
                   order: Dictionary(uniqueKeysWithValues: childOrder.map { (String($0.key), $0.value) }))
    }

    func applyTree(_ t: TreeRecord, savedId: Int64) {
        var list = [Folder(id: savedId, title: "Meine Dateien", isSaved: true)]
        for f in t.folders where f.count == 3 && f[2] != "1" { if let id = Int64(f[0]), id != savedId { list.append(Folder(id: id, title: f[1])) } }
        folders = list
        parents = Dictionary(uniqueKeysWithValues: t.parents.compactMap { k, v in Int64(k).map { ($0, v) } })
        childOrder = Dictionary(uniqueKeysWithValues: t.order.compactMap { k, v in Int64(k).map { ($0, v) } })
    }

    func saveTree() {
        try? FileManager.default.createDirectory(at: Self.treeFile.deletingLastPathComponent(), withIntermediateDirectories: true)
        if let d = try? JSONEncoder().encode(treeRecord()) { try? d.write(to: Self.treeFile) }
    }

    func restoreTree(savedId: Int64) {
        guard folders.count <= 1, let d = try? Data(contentsOf: Self.treeFile), let t = try? JSONDecoder().decode(TreeRecord.self, from: d) else { return }
        applyTree(t, savedId: savedId)
    }

    // ---- snapshot: one compressed file in the settings channel with the folder tree and the search index

    private static let snapMarker = "TELEFILES-INDEX v1"

    private func snapshotData() -> Data? {
        let e: [[Any]] = searchIndex.entries.values.map { [$0.chat, $0.msg, $0.title, $0.text, Int($0.date), $0.file ? 1 : 0, $0.album] }
        let tree = treeRecord()
        guard let treeData = try? JSONEncoder().encode(tree), let treeObj = try? JSONSerialization.jsonObject(with: treeData) else { return nil }
        let obj: [String: Any] = ["v": 1, "t": Int(Date().timeIntervalSince1970), "tree": treeObj, "e": e,
                                  "u": Dictionary(uniqueKeysWithValues: searchIndex.indexedUpTo.map { (String($0.key), $0.value) })]
        guard let json = try? JSONSerialization.data(withJSONObject: obj) else { return nil }
        return try? (json as NSData).compressed(using: .zlib) as Data
    }

    private func decodeSnapshot(_ data: Data, savedId: Int64) -> Bool {
        guard let raw = try? (data as NSData).decompressed(using: .zlib) as Data,
              let o = (try? JSONSerialization.jsonObject(with: raw)) as? [String: Any], (o["v"] as? Int) == 1 else { return false }
        var list: [SearchEntry] = []
        for row in (o["e"] as? [[Any]]) ?? [] where row.count >= 7 {
            guard let c = (row[0] as? NSNumber)?.int64Value, let m = (row[1] as? NSNumber)?.int64Value, let t = row[2] as? String, let x = row[3] as? String,
                  let d = (row[4] as? NSNumber)?.doubleValue else { continue }
            list.append(SearchEntry(chat: c, msg: m, title: t, text: x, date: d, file: (row[5] as? NSNumber)?.intValue == 1, album: (row[6] as? NSNumber)?.int64Value ?? 0))
        }
        var upTo: [Int64: Int64] = [:]
        for (k, v) in (o["u"] as? [String: Any]) ?? [:] { if let c = Int64(k), let m = (v as? NSNumber)?.int64Value { upTo[c] = m } }
        searchIndex.merge(entries: list, upTo: upTo)
        // a new device without a saved tree takes the shared one
        if folders.count <= 1, let tr = o["tree"], let td = try? JSONSerialization.data(withJSONObject: tr), let t = try? JSONDecoder().decode(TreeRecord.self, from: td) {
            applyTree(t, savedId: savedId)
        }
        return true
    }

    /// The newest snapshot message in the settings channel: (message id, time, file id).
    private func findSnapshots() async -> [(msg: Int64, time: Int, file: Int)] {
        guard let sc = chats.first(where: { $0.value.s("title") == Self.settingsTitle && isManaged($0.value) })?.key else { return [] }
        var out: [(Int64, Int, Int)] = []
        var from: Int64 = 0
        for _ in 0..<15 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": sc, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
            let msgs = r.a("messages")
            if r.type == "error" || msgs.isEmpty { break }
            for m in msgs {
                guard let cap = m.d("content")?.d("caption")?.s("text"), cap.hasPrefix(Self.snapMarker),
                      let fid = m.d("content")?.d("document")?.d("document")?.i("id") else { continue }
                let t = cap.components(separatedBy: "t=").last.flatMap { Int($0.trimmingCharacters(in: CharacterSet.whitespaces)) } ?? Int(m.i("date"))
                out.append((m.i("id"), t, Int(fid)))
            }
            from = msgs.last!.i("id")
        }
        return out.sorted { $0.1 > $1.1 }
    }

    func loadIndexSnapshot() async {
        let snaps = await findSnapshots()
        guard let newest = snaps.first, let p = await path(forFile: newest.file),
              let data = try? Data(contentsOf: URL(fileURLWithPath: p)) else { return }
        _ = decodeSnapshot(data, savedId: myUserId)
    }

    /// Uploads a fresh snapshot when the newest one is older than an hour; older snapshots are removed.
    func maintainSnapshot() async {
        guard !searchIndex.entries.isEmpty else { return }
        let snaps = await findSnapshots()
        if let newest = snaps.first, Date().timeIntervalSince1970 - Double(newest.time) < 3600 { return }
        guard let data = snapshotData(), let sc = await ensureSettingsChat() else { return }
        let file = CacheSettings.directory.appendingPathComponent("search", isDirectory: true).appendingPathComponent("telefiles-index.bin")
        try? data.write(to: file)
        let r = await client.call(["@type": "sendMessage", "chat_id": sc, "input_message_content": [
            "@type": "inputMessageDocument",
            "document": ["@type": "inputDocument", "document": ["@type": "inputFileLocal", "path": file.path] as JSON, "disable_content_type_detection": true] as JSON,
            "caption": ["@type": "formattedText", "text": "\(Self.snapMarker) t=\(Int(Date().timeIntervalSince1970))"] as JSON] as JSON])
        if r.type == "error" { return }
        let old = snaps.map(\.msg)
        if !old.isEmpty { _ = await client.call(["@type": "deleteMessages", "chat_id": sc, "message_ids": old, "revoke": true]) }
    }

    /// While the app is open: once in a while check whether the shared snapshot got old and refresh it.
    func startSnapshotLoop() {
        guard snapshotLoop == nil else { return }
        snapshotLoop = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 20 * 60 * 1_000_000_000)
                guard let self else { return }
                if self.expensiveNet { continue }        // hotspot / Low Data Mode: the index waits
                await self.indexAllFolders()
                await self.maintainSnapshot()
            }
        }
    }
}
