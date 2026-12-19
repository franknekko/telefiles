import SwiftUI

/// Single files "offline verfügbar" (like on the phone; whole folders already have their copy in Dokumente/Telefiles).
/// Kept in ~/Library/Application Support/Telefiles/offline/<Telegram unique id>/<name> – outside TDLib's cache, so the cache
/// limits never remove them. Opening and playing reads them from there, also without a connection.
@MainActor
final class OfflineFiles: ObservableObject {
    static let shared = OfflineFiles()
    /// entry id ("<chat>-<message>") -> the message ids of the entry (an album has several)
    @Published private(set) var marked: [String: [Int64]] = {
        let d = UserDefaults.standard.dictionary(forKey: "telefiles.offlineFiles") as? [String: [NSNumber]] ?? [:]
        return d.mapValues { $0.map(\.int64Value) }
    }()
    @Published private(set) var ready = Set<String>()
    @Published var work: String?
    private var stored: [String: String] = [:]          // unique id -> path
    private var byFid: [Int: String] = [:]
    private var lib: Library { Library.shared }
    static var dir: URL {
        let d = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("Telefiles/offline", isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d
    }
    private init() {
        for d in (try? FileManager.default.contentsOfDirectory(at: Self.dir, includingPropertiesForKeys: nil)) ?? [] {
            if let f = (try? FileManager.default.contentsOfDirectory(at: d, includingPropertiesForKeys: nil))?.first(where: { !$0.lastPathComponent.hasSuffix(".part") }) { stored[d.lastPathComponent] = f.path }
        }
    }
    private func save() { UserDefaults.standard.set(marked.mapValues { $0.map { NSNumber(value: $0) } }, forKey: "telefiles.offlineFiles") }

    func isMarked(_ it: Item) -> Bool { marked[it.id] != nil }
    /// Offline through its folder (Dokumente/Telefiles) or on its own.
    func isOffline(_ it: Item) -> Bool { marked[it.id] != nil || lib.isOffline(it.chatId) }
    /// For the tick: 0 not offline, 1 offline but not loaded yet, 2 on this Mac.
    func state(_ it: Item) -> Int {
        if lib.isOffline(it.chatId) { return 2 }
        guard marked[it.id] != nil else { return 0 }
        return ready.contains(it.id) ? 2 : 1
    }
    func set(_ items: [Item], _ on: Bool) {
        for it in items { if on { marked[it.id] = it.messages.map { $0.i("id") } } else { marked[it.id] = nil; ready.remove(it.id) } }
        save()
        Task { await sync() }
    }

    func knownPath(_ fid: Int) -> String? { byFid[fid] }
    /// A file that came here directly (also from a chat, which is not offline): kept as the copy of that Telegram file, a week at least.
    private var keepUntil: [String: Double] = (UserDefaults.standard.dictionary(forKey: "telefiles.directKeep") as? [String: Double]) ?? [:]
    func adopt(uid: String, name: String, from src: URL) -> URL? {
        let d = Self.dir.appendingPathComponent(uid, isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        let t = d.appendingPathComponent(name.replacingOccurrences(of: "/", with: "-"))
        try? FileManager.default.removeItem(at: t)
        guard (try? FileManager.default.moveItem(at: src, to: t)) != nil else { return nil }
        stored[uid] = t.path
        keepUntil[uid] = Date().timeIntervalSince1970 + 7 * 86_400
        UserDefaults.standard.set(keepUntil, forKey: "telefiles.directKeep")
        return t
    }
    /// For Library.path(forFile:): the kept copy, if there is one.
    func pathFor(_ fid: Int) async -> String? {
        if let p = byFid[fid], FileManager.default.fileExists(atPath: p) { return p }
        if stored.isEmpty { return nil }
        let g = await lib.client.call(["@type": "getFile", "file_id": fid])
        guard let uid = g.d("remote")?.s("unique_id"), let p = stored[uid], FileManager.default.fileExists(atPath: p) else { return nil }
        byFid[fid] = p
        return p
    }

    private var running = false
    /// Loads what is missing (with a connection) and removes what is no longer offline.
    func sync() async {
        if running { return }
        running = true; defer { running = false; work = nil }
        var want = Set<String>()
        var complete = true
        for (id, mids) in marked {
            let chat = Int64(id[..<(id.lastIndex(of: "-") ?? id.startIndex)]) ?? 0
            let r = await lib.client.call(["@type": "getMessages", "chat_id": chat, "message_ids": mids])
            if r.type == "error" { complete = false; continue }
            var all = true
            for m in r.a("messages") {
                let c = m.d("content") ?? [:]
                guard let fid = Item.parse(c).file else { continue }
                let g = await lib.client.call(["@type": "getFile", "file_id": fid])
                guard let uid = g.d("remote")?.s("unique_id"), !uid.isEmpty else { all = false; continue }
                want.insert(uid)
                if let p = stored[uid], FileManager.default.fileExists(atPath: p) { byFid[fid] = p; continue }
                if lib.offlineNow || lib.expensiveNet { all = false; continue }
                var name = Item.parse(c).name ?? "Datei"
                if name == "Foto" { name = "Foto_\(m.i("id")).jpg" }
                name = name.replacingOccurrences(of: "/", with: "-")
                work = "Offline verfügbar machen: \(name)"
                lib.noteDownload(fid, name: "Offline verfügbar: \(name)", chatId: chat)
                guard let src = await lib.path(forFile: fid) else { all = false; continue }
                let d = Self.dir.appendingPathComponent(uid, isDirectory: true)
                try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
                let t = d.appendingPathComponent(name)
                try? FileManager.default.removeItem(at: t)
                if (try? FileManager.default.copyItem(atPath: src, toPath: t.path)) != nil {
                    stored[uid] = t.path; byFid[fid] = t.path
                    _ = await lib.client.call(["@type": "deleteFile", "file_id": fid])      // not kept twice
                } else { all = false }
            }
            if all { ready.insert(id) } else { ready.remove(id) }
        }
        if complete && !lib.offlineNow {
            for (uid, _) in stored where !want.contains(uid) && (keepUntil[uid] ?? 0) < Date().timeIntervalSince1970 {
                try? FileManager.default.removeItem(at: Self.dir.appendingPathComponent(uid, isDirectory: true)); stored[uid] = nil
            }
            byFid = byFid.filter { FileManager.default.fileExists(atPath: $0.value) }
        }
    }
}

/// The small green tick of an offline file (like on the phone); grey arrow while it is still being loaded.
struct ItemOfflineMark: View {
    @ObservedObject var off = OfflineFiles.shared
    @ObservedObject var library: Library
    let item: Item
    var body: some View {
        let st = off.state(item)
        if st == 2 { Image(systemName: "checkmark.circle.fill").foregroundStyle(.green).font(.system(size: 12)).help("Offline verfügbar") }
        else if st == 1 { Image(systemName: "arrow.down.circle.fill").foregroundStyle(.secondary).font(.system(size: 10)).help("Wird offline verfügbar gemacht") }
    }
}
