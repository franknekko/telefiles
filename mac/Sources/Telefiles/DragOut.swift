import SwiftUI
import UniformTypeIdentifiers

/// What a dragged list row carries: the internal tag (moving between folders) and, for files, the file itself
/// (downloaded on demand), so it can be dropped into Finder, Mail, Slack, ….
struct DragRow: Transferable {
    let tag: String
    /// The real file name (with extension): without it the receiving app (Finder, Mail, …) names the file "data".
    var name: String = ""
    /// Folders and posts with several files are handed over as a real folder.
    var isDirectory = false

    // The order matters: another app takes the first kind it can use. The file comes first (a chat, Mail, the Finder get the real
    // video or picture); the internal tag (for moving between folders in Telefiles) comes last, so it is never what others take.
    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(exportedContentType: .folder) { d in
            guard let url = await DragExport.export(tag: d.tag) else { throw CocoaError(.fileNoSuchFile) }
            return SentTransferredFile(url, allowAccessingOriginalFile: false)
        }
        .suggestedFileName { $0.name.isEmpty ? nil : $0.name }
        .exportingCondition { $0.isDirectory }
        FileRepresentation(exportedContentType: .data) { d in
            guard let url = await DragExport.export(tag: d.tag) else { throw CocoaError(.fileNoSuchFile) }
            return SentTransferredFile(url, allowAccessingOriginalFile: false)
        }
        .suggestedFileName { $0.name.isEmpty ? nil : $0.name }
        .exportingCondition { !$0.isDirectory }
        DataRepresentation(exportedContentType: .utf8PlainText) { Data($0.tag.utf8) }
    }
}

/// What a drag needs, kept outside the main thread: when a file is dropped into another app (a chat, a mail), that app waits
/// for it on our main thread – so finding the entry and loading the file must work without the main thread, or the app hangs.
final class DragStore: @unchecked Sendable {
    static let shared = DragStore()
    private let lock = NSLock()
    private var items: [String: Item] = [:]
    private var titles: [Int64: String] = [:]
    private var kids: [Int64: [Int64]] = [:]
    func put(_ list: [Item]) { lock.lock(); if items.count > 30000 { items.removeAll() }; for i in list { items["i" + i.id] = i }; lock.unlock() }
    func item(_ rowId: String) -> Item? { lock.lock(); defer { lock.unlock() }; return items[rowId] }
    func putTree(titles t: [Int64: String], kids k: [Int64: [Int64]]) { lock.lock(); titles = t; kids = k; lock.unlock() }
    func title(_ id: Int64) -> String? { lock.lock(); defer { lock.unlock() }; return titles[id] }
    func children(_ id: Int64) -> [Int64] { lock.lock(); defer { lock.unlock() }; return kids[id] ?? [] }
}

enum DragExport {
    /// When a row of this app was last picked up (a drop without our tag can still be told apart from Finder files).
    nonisolated(unsafe) static var lastDragStart = Date.distantPast
    /// The internal tag of the rows picked up last ("tfitems:…" / "tffolders:…").
    nonisolated(unsafe) static var lastTag: String?
    /// All tags of the rows picked up together (several selected files = one provider each).
    nonisolated(unsafe) static var lastTags: [String] = []
    /// files of the current drag that first have to be loaded (counted for one common message)
    nonisolated(unsafe) static var waiting = 0
    nonisolated(unsafe) static var waitingAt = Date.distantPast
    /// Dropped inside this app (the mouse is over one of its windows): nothing is loaded or copied, the app just forwards the messages.
    static func droppedInsideApp() async -> Bool {
        guard Date().timeIntervalSince(lastDragStart) < 600 else { return false }
        return await MainActor.run { let p = NSEvent.mouseLocation; return NSApp.windows.contains { $0.isVisible && $0.frame.contains(p) } }
    }
    static func clean(_ s: String) -> String { s.replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-") }
    static func log(_ s: String) { AppLog.write("Ziehen: " + s) }
    /// The file of a message, loaded without the main thread.
    static func file(_ id: Int) async -> String? {
        for _ in 0..<2 {
            let r = await TDClient.shared.callOffMain(["@type": "downloadFile", "file_id": id, "priority": 32, "offset": 0, "limit": 0, "synchronous": true])
            if r.type == "file", let l = r.d("local"), l["is_downloading_completed"] as? Bool == true, let p = l.s("path"), !p.isEmpty, FileManager.default.fileExists(atPath: p) { return p }
            log("Datei \(id) nicht geladen: \(r.s("message") ?? r.type)")
            _ = await TDClient.shared.callOffMain(["@type": "deleteFile", "file_id": id])
        }
        return nil
    }
    /// A hard link is there at once (also for a file of many GB); copying only when linking is not possible.
    static func linkOrCopy(_ src: String, _ dst: String) -> Bool {
        if (try? FileManager.default.linkItem(atPath: src, toPath: dst)) != nil { return true }
        return (try? FileManager.default.copyItem(atPath: src, toPath: dst)) != nil
    }
    static func busy(_ name: String?) { Task { @MainActor in Library.shared.downloadingName = name } }

    static func export(tag: String) async -> URL? {
        log("Ausgabe angefragt: \(tag)")
        if await droppedInsideApp() {
            // only a small stand-in: the real work is the forwarding in Telegram, the file is not downloaded or copied for that
            let d = FileManager.default.temporaryDirectory.appendingPathComponent("telefiles-drag-\(UUID().uuidString)", isDirectory: true)
            try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
            let u = d.appendingPathComponent("Telefiles")
            FileManager.default.createFile(atPath: u.path, contents: Data())
            log("im Programm abgelegt: nichts geladen, wird weitergeleitet")
            return u
        }
        if tag.hasPrefix("tffolders:") { return await exportFolder(id: Int64(tag.dropFirst(10)) ?? 0) }
        var item: Item?
        if tag.hasPrefix("tfitems:") {
            let ids = tag.dropFirst(8).split(separator: ",").map(String.init)
            if ids.count > 1 { return await exportMany(ids.compactMap { DragStore.shared.item($0) }) }
            item = DragStore.shared.item(ids.first ?? "")
        }
        else if tag.hasPrefix("tfcopy:") {
            // a file from a chat: "tfcopy:<chat>:<message>"
            let parts = tag.dropFirst(7).split(separator: ":")
            if parts.count == 2, let c = Int64(parts[0]), let m = Int64(parts[1]) {
                let r = await TDClient.shared.callOffMain(["@type": "getMessage", "chat_id": c, "message_id": m])
                if r.type == "message" { item = Item.make(chatId: c, messages: [r], originName: { _ in nil }) }
            }
        }
        guard let item else { log("Eintrag nicht gefunden: \(tag)"); return nil }
        let media = item.messages.map { Item.parse($0.d("content") ?? [:]) }.filter { $0.file != nil }
        if media.isEmpty {
            // Text-only post: handed over as a small web page that the Finder opens in the browser.
            let text = item.messages.compactMap { $0.d("content")?.d("text")?.s("text") }.filter { !$0.isEmpty }.joined(separator: "\n\n")
            guard !text.isEmpty else { return nil }
            let d = FileManager.default.temporaryDirectory.appendingPathComponent("telefiles-drag-\(UUID().uuidString)", isDirectory: true)
            try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
            let url = d.appendingPathComponent(fileName(for: item, media: 0))
            do { try postHTML(title: item.title, date: item.date, text: text).write(to: url, atomically: true, encoding: .utf8) } catch { return nil }
            return url
        }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("telefiles-drag-\(UUID().uuidString)", isDirectory: true)
        try? FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        // A post with several files is handed over as a folder named like the post.
        let dir = media.count > 1 ? root.appendingPathComponent(clean(item.title), isDirectory: true) : root
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var firstOut: URL?
        var outFiles: [(name: String, size: Int64)] = []
        busy(item.title); defer { busy(nil) }
        for (i, p) in media.enumerated() {
            guard let fid = p.file, let src = await file(fid) else { continue }
            let ext = ((p.name ?? "") as NSString).pathExtension.isEmpty ? (src as NSString).pathExtension : ((p.name ?? "") as NSString).pathExtension
            var base = (media.count == 1 && item.kind == .file) ? item.title : ((p.name ?? "") as NSString).deletingPathExtension
            if base.isEmpty { base = item.title + (media.count > 1 ? " \(i + 1)" : "") }
            if (base as NSString).pathExtension.lowercased() == ext.lowercased(), !ext.isEmpty { base = (base as NSString).deletingPathExtension }
            var dst = dir.appendingPathComponent(ext.isEmpty ? clean(base) : clean(base) + "." + ext)
            var n = 2
            while FileManager.default.fileExists(atPath: dst.path) { dst = dir.appendingPathComponent(ext.isEmpty ? "\(clean(base)) \(n)" : "\(clean(base)) \(n).\(ext)"); n += 1 }
            if linkOrCopy(src, dst.path) { outFiles.append((dst.lastPathComponent, p.size)); if firstOut == nil { firstOut = dst } }
        }
        if media.count > 1 {
            // The post as a web page next to the files: text, pictures, players and links that open the files.
            let text = item.messages.compactMap { $0.d("content")?.d("caption")?.s("text") ?? $0.d("content")?.d("text")?.s("text") }.filter { !$0.isEmpty }.joined(separator: "\n\n")
            try? postHTML(title: item.title, date: item.date, text: text, files: outFiles).write(to: dir.appendingPathComponent("Post.html"), atomically: true, encoding: .utf8)
        }
        log(firstOut == nil ? "nichts ausgegeben" : "fertig: \((media.count > 1 ? dir : firstOut!).lastPathComponent)")
        return media.count > 1 ? (firstOut == nil ? nil : dir) : firstOut
    }

    /// Several entries at once (a pile of files): handed over as one folder with all of them.
    static func exportMany(_ list: [Item]) async -> URL? {
        guard !list.isEmpty else { return nil }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("telefiles-drag-\(UUID().uuidString)", isDirectory: true)
        let dir = root.appendingPathComponent(clean((list.first?.fileName ?? list.first?.title ?? "Dateien") as String).components(separatedBy: CharacterSet.decimalDigits).first?.trimmingCharacters(in: CharacterSet(charactersIn: " _-.")).nonEmpty ?? "Dateien", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var n = 0
        for it in list {
            for p in it.messages.map({ Item.parse($0.d("content") ?? [:]) }) {
                guard let fid = p.file, let src = await file(fid) else { continue }
                var dst = dir.appendingPathComponent(clean(p.name ?? (src as NSString).lastPathComponent)); var k = 2
                while FileManager.default.fileExists(atPath: dst.path) { let ns = dst.lastPathComponent as NSString; dst = dir.appendingPathComponent("\(ns.deletingPathExtension) \(k).\(ns.pathExtension)"); k += 1 }
                if linkOrCopy(src, dst.path) { n += 1 }
            }
        }
        return n > 0 ? dir : nil
    }

    /// A folder dragged out: all its files and text posts (as web pages) with the subfolders as real folders.
    static func exportFolder(id: Int64) async -> URL? {
        guard let title = DragStore.shared.title(id) else { return nil }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("telefiles-drag-\(UUID().uuidString)", isDirectory: true)
        busy("Ordner „\(title)“"); defer { busy(nil) }
        let skip: Set<String> = ["messageSupergroupChatCreate", "messageBasicGroupChatCreate", "messageChatUpgradeTo", "messageChatUpgradeFrom"]
        func unique(_ dir: URL, _ name: String) -> URL {
            var u = dir.appendingPathComponent(name); var n = 2
            let ns = name as NSString
            while FileManager.default.fileExists(atPath: u.path) { u = dir.appendingPathComponent(ns.pathExtension.isEmpty ? "\(name) \(n)" : "\(ns.deletingPathExtension) \(n).\(ns.pathExtension)"); n += 1 }
            return u
        }
        func fill(_ fid: Int64, _ ftitle: String, into dir: URL) async {
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            var from: Int64 = 0
            for _ in 0..<40 {
                let r = await TDClient.shared.callOffMain(["@type": "getChatHistory", "chat_id": fid, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
                let msgs = r.a("messages")
                if r.type == "error" || msgs.isEmpty { break }
                for m in msgs.reversed() {
                    let type = m.d("content")?.type ?? ""
                    if skip.contains(type) { continue }
                    let p = Item.parse(m.d("content") ?? [:])
                    if let file = p.file {
                        busy("\(ftitle): \(p.name ?? "Datei")")
                        guard let src = await self.file(file) else { continue }
                        let name = clean((p.name ?? "").isEmpty ? (src as NSString).lastPathComponent : p.name!)
                        try? FileManager.default.copyItem(atPath: src, toPath: unique(dir, name).path)
                    } else if type == "messageText", let t = m.d("content")?.d("text")?.s("text"), !t.isEmpty {
                        let lines = t.split(separator: "\n").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
                        if !lines.isEmpty && lines.allSatisfy({ $0.hasPrefix("📁") }) { continue }      // folder links, not posts
                        let first = String(t.split(separator: "\n").first ?? "Post").prefix(50)
                        try? postHTML(title: String(first), date: Date(timeIntervalSince1970: TimeInterval(m.i("date"))), text: t).write(to: unique(dir, clean(String(first)) + ".html"), atomically: true, encoding: .utf8)
                    }
                }
                from = msgs.last!.i("id")
            }
            for c in DragStore.shared.children(fid) { await fill(c, DragStore.shared.title(c) ?? "Ordner", into: dir.appendingPathComponent(clean(DragStore.shared.title(c) ?? "Ordner"), isDirectory: true)) }
        }
        let top = root.appendingPathComponent(clean(title), isDirectory: true)
        await fill(id, title, into: top)
        return top
    }

    static func fileName(for item: Item, media: Int, shown: String? = nil) -> String {
        if media == 0 { let t = clean(String(item.title.prefix(60))); return (t.isEmpty ? "Post" : t) + ".html" }
        if media > 1 { return clean(item.title) }
        return clean(shown ?? item.fileName ?? item.title)
    }

    static func postHTML(title: String, date: Date, text: String, files: [(name: String, size: Int64)] = []) -> String {
        func esc(_ s: String) -> String { s.replacingOccurrences(of: "&", with: "&amp;").replacingOccurrences(of: "<", with: "&lt;").replacingOccurrences(of: ">", with: "&gt;") }
        var body = esc(text)
        if let re = try? NSRegularExpression(pattern: "(https?://[^\\s<]+)") {
            body = re.stringByReplacingMatches(in: body, range: NSRange(body.startIndex..., in: body), withTemplate: "<a href=\"$1\">$1</a>")
        }
        body = body.replacingOccurrences(of: "\n", with: "<br>\n")
        let when = date.formatted(date: .long, time: .shortened)
        let imgExt: Set<String> = ["jpg", "jpeg", "png", "gif", "webp", "heic", "bmp", "tiff", "svg"]
        let vidExt: Set<String> = ["mp4", "mov", "m4v", "webm"]
        let audExt: Set<String> = ["mp3", "m4a", "aac", "wav", "ogg", "oga", "flac", "opus"]
        var media = ""
        for f in files {
            let ext = (f.name as NSString).pathExtension.lowercased()
            let href = f.name.addingPathComponentEncoded()
            if imgExt.contains(ext) { media += "<p><img src=\"\(href)\" style=\"max-width:100%;border-radius:10px\"></p>\n" }
            else if vidExt.contains(ext) { media += "<p><video controls src=\"\(href)\" style=\"max-width:100%;border-radius:10px\"></video></p>\n" }
            else if audExt.contains(ext) { media += "<p><audio controls src=\"\(href)\"></audio> <span class=\"d\">\(esc(f.name))</span></p>\n" }
            else { media += "<p><a class=\"f\" href=\"\(href)\">📎 \(esc(f.name))</a> <span class=\"d\">\(ByteCountFormatter().string(fromByteCount: f.size))</span></p>\n" }
        }
        return """
        <!doctype html><html><head><meta charset="utf-8"><title>\(esc(title))</title>
        <style>body{font:16px/1.55 -apple-system,Helvetica,sans-serif;max-width:720px;margin:48px auto;padding:0 20px;color:#222}
        a.f{display:inline-block;padding:8px 12px;border-radius:10px;background:rgba(128,128,128,.15);text-decoration:none}h1{font-size:22px;margin:0 0 4px}.d{color:#888;font-size:13px;margin-bottom:24px}a{color:#0a64d8}
        @media(prefers-color-scheme:dark){body{background:#1d1d1f;color:#eee}.d{color:#999}a{color:#6cb2ff}}</style></head>
        <body><h1>\(esc(title))</h1><div class="d">\(esc(when))</div><div>\(body)</div>\n\(media)</body></html>
        """
    }
}

extension Library {
    /// The name the receiving app should give the dropped item (with the right extension).
    func dragName(for row: Row) -> String {
        guard let item = row.item else { return row.name.replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-") }
        let media = item.messages.map { Item.parse($0.d("content") ?? [:]) }.filter { $0.file != nil }.count
        return Self.dragFileName(for: item, media: media, shown: row.name)
    }

    static func dragFileName(for item: Item, media: Int, shown: String? = nil) -> String { DragExport.fileName(for: item, media: media, shown: shown) }

    func dragIsDirectory(for row: Row) -> Bool {
        if row.folder != nil { return true }
        guard let item = row.item else { return row.children != nil }      // a pile of files: handed over as a folder
        return item.messages.map { Item.parse($0.d("content") ?? [:]) }.filter { $0.file != nil }.count > 1
    }

    static func postHTML(title: String, date: Date, text: String, files: [(name: String, size: Int64)] = []) -> String { DragExport.postHTML(title: title, date: date, text: text, files: files) }
}

extension String {
    var nonEmpty: String? { isEmpty ? nil : self }
    /// For relative links to files next to the page (spaces, umlauts, …).
    func addingPathComponentEncoded() -> String { addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? self }
}


extension Library {
    /// What a dragged row hands over – like the Finder does it:
    /// - a single file already on this Mac: the real file (its address, with the right type), so Telegram, Claude, Mail … take it,
    /// - otherwise a promise of the file with its real type (loaded from Telegram when it is dropped),
    /// - and, for this app only (other apps never see it), the internal tag for moving between folders.
    func dragProvider(tag: String, name: String, isDirectory: Bool, item: Item?) -> NSItemProvider {
        var clean = DragExport.clean(name)
        var provider: NSItemProvider?
        // the right ending even when the entry is only called "Video" or "Foto" (from the file type)
        if !isDirectory, (clean as NSString).pathExtension.isEmpty, let it = item {
            let mime = it.messages.first.flatMap { m -> String? in let c = m.d("content"); return c?.d("video")?.s("mime_type") ?? c?.d("document")?.s("mime_type") ?? c?.d("audio")?.s("mime_type") ?? c?.d("animation")?.s("mime_type") }
            let ext = mime.flatMap { UTType(mimeType: $0)?.preferredFilenameExtension } ?? (it.symbol == "photo" ? "jpg" : nil)
            if let ext { clean += "." + ext }
        }
        if !isDirectory, let it = item, it.messages.count == 1, let fid = it.mainFileId,
           let src = knownLocalPath(fid) ?? Self.localPathInMessage(it.messages[0], fid), FileManager.default.fileExists(atPath: src) {
            if (clean as NSString).pathExtension.isEmpty { let e = (src as NSString).pathExtension; if !e.isEmpty { clean += "." + e } }
            let dir = FileManager.default.temporaryDirectory.appendingPathComponent("telefiles-drag-\(UUID().uuidString)", isDirectory: true)
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let dst = dir.appendingPathComponent(clean)
            if (try? FileManager.default.linkItem(atPath: src, toPath: dst.path)) == nil { try? FileManager.default.copyItem(atPath: src, toPath: dst.path) }
            if FileManager.default.fileExists(atPath: dst.path) { provider = NSItemProvider(contentsOf: dst) }
        }
        // A single file that is not on this Mac yet: the other app would wait for the download on our main thread and the whole app hangs.
        // So nothing is handed over now – the file is loaded (visible in the download list), a message says so, and the drag is done again later.
        if provider == nil, !isDirectory, let it = item, it.messages.count == 1, let fid = it.mainFileId, knownLocalPath(fid) == nil {
            if Date().timeIntervalSince(DragExport.waitingAt) > 2 { DragExport.waiting = 0 }
            DragExport.waiting += 1; DragExport.waitingAt = Date()
            noteDownload(fid, name: clean, chatId: it.chatId)
            Task { _ = await path(forFile: fid) }
            error = DragExport.waiting == 1 ? "„\(clean)“ muss erst heruntergeladen werden – das passiert jetzt. Danach noch einmal ziehen."
                                            : "\(DragExport.waiting) Dateien müssen erst heruntergeladen werden – das passiert jetzt. Danach noch einmal ziehen."
            AppLog.write("Ziehen: „\(clean)“ noch nicht auf dem Mac, wird geladen, nichts übergeben")
            provider = NSItemProvider()
        }
        if provider == nil {
            let p = NSItemProvider()
            let type: UTType = isDirectory ? .folder : (UTType(filenameExtension: (clean as NSString).pathExtension) ?? .data)
            // apps like Telegram or Claude only take a file address: it is handed over as soon as the file is loaded (without the
            // main thread, so the app does not hang while the other one waits)
            // (a big file that is not on this Mac yet is only promised as a file: the address would make the drop wait for the whole download)
            if !isDirectory, (item?.size ?? 0) < 50_000_000 {
                p.registerDataRepresentation(forTypeIdentifier: UTType.fileURL.identifier, visibility: .all) { done in
                    Task.detached { if let url = await DragExport.export(tag: tag) { done(url.dataRepresentation, nil) } else { done(nil, CocoaError(.fileNoSuchFile)) } }
                    return nil
                }
            }
            // The file is fetched from the moment the drag starts: the receiving app asks for it on our main thread and waits there, so
            // whatever is already loaded by then (all the picked files in parallel, while the mouse is still moving) is not waited for.
            if !isDirectory, let it = item, it.messages.count == 1, let fid = it.mainFileId, knownLocalPath(fid) == nil, !offlineNow, it.size < 1_500_000_000 {
                client.send(["@type": "downloadFile", "file_id": fid, "priority": 32, "offset": 0, "limit": 0, "synchronous": false])
            }
            p.registerFileRepresentation(forTypeIdentifier: type.identifier, fileOptions: [], visibility: .all) { done in
                Task.detached { let url = await DragExport.export(tag: tag); done(url, false, url == nil ? CocoaError(.fileNoSuchFile) : nil) }
                return nil
            }
            provider = p
        }
        let p = provider!
        p.suggestedName = clean
        // the internal tag only under our own type: no other app understands it, so it never ends up as text in a chat
        p.registerDataRepresentation(forTypeIdentifier: Self.dragTagType, visibility: .ownProcess) { done in done(Data(tag.utf8), nil); return nil }
        if Date().timeIntervalSince(DragExport.lastDragStart) > 2 { DragExport.lastTags = [] }
        if !DragExport.lastTags.contains(tag) { DragExport.lastTags.append(tag) }
        DragExport.lastDragStart = Date(); DragExport.lastTag = tag
        AppLog.write("Ziehen beginnt: \(clean)" + (p.registeredTypeIdentifiers.contains(UTType.fileURL.identifier) ? " (Datei liegt auf dem Mac)" : " (wird beim Loslassen geladen)"))
        return p
    }
    nonisolated static let dragTagType = "app.telefiles.drag"
    /// Where TDLib put the file, as the message itself tells (complete and still there).
    static func localPathInMessage(_ m: JSON, _ fid: Int) -> String? {
        func find(_ x: Any?) -> String? {
            if let d = x as? JSON {
                if (d["id"] as? NSNumber)?.intValue == fid, let l = d.d("local"), l["is_downloading_completed"] as? Bool == true, let p = l.s("path"), !p.isEmpty { return p }
                for v in d.values { if let r = find(v) { return r } }
            } else if let a = x as? [Any] { for v in a { if let r = find(v) { return r } } }
            return nil
        }
        return find(m)
    }
}


extension UTType {
    /// The type of our own dragged rows (the internal tag): only Telefiles knows it.
    static let telefilesDrag = UTType(importedAs: "app.telefiles.drag")
}
