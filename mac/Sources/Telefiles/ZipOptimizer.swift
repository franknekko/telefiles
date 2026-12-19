import SwiftUI
import AppKit

/// A ZIP (or a set of ZIP parts) in a folder that does not follow Telefiles' own rules:
/// one post, named after the folder, with a table of contents stored in Telegram.
struct ZipPrepared { let work: URL; var packed = false }

struct ZipCandidate: Identifiable {
    let id: String
    let chatId: Int64
    let key: String
    let folderName: String
    let messages: [JSON]        // all parts, oldest first
    let parts: Int
    let size: Int64
    let reason: String
    let indexOnly: Bool         // a single ZIP that only lacks its table of contents: no re-upload needed
}

/// What the optimizer is doing right now.
struct ZipOptState {
    var key: String
    var phase: String
    var fraction: Double
    var started = Date()
    var estimate: TimeInterval
    var step = 0
    // details of the part that is downloading right now
    var partStates: [Int8] = []      // 0 waiting, 1 loading, 2 done
    var partName = ""
    var partBytes: Int64 = 0
    var partFraction: Double = 0
    var partSpeed: Double = 0        // bytes per second
    var partNote = ""                // e.g. "Kopiere auf Laufwerk …"
    // the upload (step 3)
    var upSent: Int64 = 0
    var upTotal: Int64 = 0
    var upSpeed: Double = 0          // bytes per second, 0 while not known yet
}

/// Measured speeds (bytes per second), smoothed over runs; they feed the time estimates.
enum ZipRates {
    private static func val(_ k: String, _ def: Double) -> Double {
        let v = UserDefaults.standard.double(forKey: "telefiles.rate." + k)
        return v > 0 ? v : def
    }
    static var download: Double { val("dl", 10_000_000) }
    static var upload: Double { val("ul", 5_000_000) }
    static var unpack: Double { val("unpack", 150_000_000) }
    static var pack: Double { val("pack", 40_000_000) }
    static func learn(_ k: String, bytes: Int64, seconds: TimeInterval) {
        guard bytes > 5_000_000, seconds > 0.5 else { return }
        let measured = Double(bytes) / seconds
        let old = UserDefaults.standard.double(forKey: "telefiles.rate." + k)
        UserDefaults.standard.set(old > 0 ? old * 0.6 + measured * 0.4 : measured, forKey: "telefiles.rate." + k)
    }

    /// Estimated seconds for the whole job, split into the phases (download, unpack, pack, upload).
    static func phases(size: Int64, indexOnly: Bool) -> [Double] {
        let s = Double(size)
        if indexOnly { return [s / download, s / (unpack * 3) + 2, 0, 0] }
        let u = s * 1.05
        return [s / download, u / unpack + 3, u / pack + 3, s / upload]
    }
    static func estimate(size: Int64, indexOnly: Bool) -> TimeInterval { phases(size: size, indexOnly: indexOnly).reduce(0, +) }

    static func format(_ t: TimeInterval) -> String {
        // a stalled connection gives a huge or endless time: never turn that into a number (that ended the app)
        guard t.isFinite, t >= 0 else { return "unbekannt" }
        if t > 14 * 86400 { return "mehr als 2 Wochen" }
        let m = Int((t / 60).rounded(.up))
        if t < 45 { return "unter 1 Min." }
        if m < 60 { return "ca. \(m) Min." }
        return "ca. \(m / 60) Std. \(m % 60) Min."
    }
}

extension Library {
    // MARK: Finding ZIPs that are not optimal

    /// Name of the archive without part markers ("x.z01", "x (Teil 2 von 5).zip", "x.part3.zip", "x.zip.001" → "x"); nil if it is no ZIP.
    static func zipClusterKey(_ name: String) -> String? {
        let ns = name as NSString
        let ext = ns.pathExtension.lowercased()
        let lower = name.lowercased()
        let isZ = ext.count == 3 && ext.hasPrefix("z") && ext != "zip" && Int(ext.dropFirst()) != nil
        let isNum = ext.count == 3 && Int(ext) != nil && lower.contains(".zip.")
        guard ext == "zip" || isZ || isNum else { return nil }
        var n = ns.deletingPathExtension
        if n.lowercased().hasSuffix(".zip") { n = (n as NSString).deletingPathExtension }
        for pattern in [#" \(Teil \d+ von \d+\)$"#, #"(?i)[._ -]?part ?\d+$"#, #"(?i)[._ -]teil ?\d+$"#] {
            if let r = n.range(of: pattern, options: .regularExpression) { n.removeSubrange(r) }
        }
        n = n.trimmingCharacters(in: .whitespaces)
        return n.isEmpty ? nil : n
    }

    /// Which (chat, key) pairs already have a table of contents in the settings channel (captions only, nothing is downloaded).
    private func knownZipIndexes() async -> Set<String> {
        var out = Set<String>()
        guard let sc = chats.first(where: { $0.value.s("title") == Self.settingsTitle && isManaged($0.value) })?.key else { return out }
        var from: Int64 = 0
        for _ in 0..<60 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": sc, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
            let msgs = r.a("messages")
            if r.type == "error" || msgs.isEmpty { break }
            for m in msgs {
                guard let cap = m.d("content")?.d("caption")?.s("text"), cap.hasPrefix(Self.zipIndexMarker + "|") else { continue }
                out.insert(String(cap.dropFirst(Self.zipIndexMarker.count + 1)))
            }
            from = msgs.last!.i("id")
        }
        return out
    }

    /// Several ZIP archives of a folder (each maybe in parts) become ONE archive: all are downloaded and unpacked into one folder,
    /// packed again as one (cut into parts if needed), uploaded as one post with a table of contents; only then the old ones go to the Papierkorb.
    func mergeZips(_ items: [Item]) async {
        guard let chatId = items.first?.chatId, items.allSatisfy({ $0.chatId == chatId }), let folder = folders.first(where: { $0.id == chatId }) else { return }
        let keys = Set(items.compactMap { $0.fileName.flatMap(Self.zipClusterKey) })
        guard keys.count >= 2 else { error = "Zum Zusammenführen bitte mindestens zwei verschiedene ZIP-Archive auswählen."; return }
        // every part of these archives in the folder (also parts that are not in the selected rows)
        var msgs: [JSON] = []
        var from: Int64 = 0
        for _ in 0..<60 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": chatId, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
            let ms = r.a("messages")
            if r.type == "error" || ms.isEmpty { break }
            for m in ms where m.d("content")?.type == "messageDocument" {
                if let n = m.d("content")?.d("document")?.s("file_name"), let k = Self.zipClusterKey(n), keys.contains(k) { msgs.append(m) }
            }
            from = ms.last!.i("id")
        }
        msgs.sort { $0.i("id") < $1.i("id") }
        guard !msgs.isEmpty else { error = "Die ZIP-Teile wurden nicht gefunden."; return }
        let name = Self.mergeName(keys)
        let size = msgs.reduce(Int64(0)) { $0 + ($1.d("content")?.d("document")?.d("document")?.i("size") ?? 0) }
        let c = ZipCandidate(id: "\(chatId)|merge|\(name)", chatId: chatId, key: name, folderName: pathName(folder), messages: msgs,
                             parts: msgs.count, size: size, reason: "\(keys.count) Archive zu einem zusammenführen", indexOnly: false)
        zipDone.remove(c.id)
        zipCandidates.removeAll { $0.id == c.id }
        zipCandidates.insert(c, at: 0)
        AppLog.write("ZIP: Zusammenführen von \(keys.sorted().joined(separator: ", ")) zu „\(name)“ – \(msgs.count) Teile, \(size) Bytes")
        showZipOptimizer = true
        enqueueOptimize(c)
    }
    /// The new archive's name: the archive that is not a single big file (no file ending like ".MP4" in its name).
    static func mergeName(_ keys: Set<String>) -> String {
        let sorted = keys.sorted()
        return sorted.first { ($0 as NSString).pathExtension.isEmpty } ?? sorted.first!
    }

    func scanZipCandidates() async {
        if zipScanning || zipOpt != nil { return }
        zipScanning = true
        defer { zipScanning = false }
        zipDone = []
        let indexes = await knownZipIndexes()
        let trash = trashChatId()
        var found: [ZipCandidate] = []
        var liveKeys = Set<String>(), scannedChats = Set<Int64>()
        for f in folders where f.title != Self.settingsTitle && f.id != trash {
            var clusters: [String: [JSON]] = [:]
            var from: Int64 = 0
            var reachedEnd = false
            for _ in 0..<40 {
                let r = await client.call(["@type": "getChatHistory", "chat_id": f.id, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
                let msgs = r.a("messages")
                if r.type == "error" { break }
                if msgs.isEmpty { reachedEnd = true; break }
                for m in msgs {
                    guard m.d("content")?.type == "messageDocument",
                          let name = m.d("content")?.d("document")?.s("file_name"), let key = Self.zipClusterKey(name) else { continue }
                    clusters[key, default: []].append(m)
                }
                from = msgs.last!.i("id")
            }
            if reachedEnd { scannedChats.insert(f.id) }
            for key in clusters.keys { liveKeys.insert("\(f.id)|\(key)") }
            for (key, list) in clusters {
                let msgs = list.sorted { $0.i("id") < $1.i("id") }
                let size = msgs.reduce(Int64(0)) { $0 + ($1.d("content")?.d("document")?.d("document")?.i("size") ?? 0) }
                // "Name – N ZIP-Teile" in the caption says how many parts the post should have
                var expected: Int?
                for m in msgs {
                    if let cap = m.d("content")?.d("caption")?.s("text"),
                       let r = cap.range(of: #"^.+? – (\d+) ZIP-Teile"#, options: .regularExpression),
                       let n = Int(cap[r].split(separator: " ").dropLast().last ?? "") { expected = n; break }
                }
                if let e = expected, e > msgs.count { continue }          // parts are missing: nothing safe to rebuild
                let hasIndex = indexes.contains("\(f.id)|\(key)")
                let structured = msgs.count == 1 || (expected == msgs.count && msgs.allSatisfy { $0.i("media_album_id") != 0 })
                if structured && hasIndex { continue }
                var why: [String] = []
                if !structured { why.append("\(msgs.count) Teile nicht als ein Post") }
                if !hasIndex { why.append("kein Inhaltsverzeichnis") }
                found.append(ZipCandidate(id: "\(f.id)|\(key)", chatId: f.id, key: key, folderName: pathName(f), messages: msgs,
                                          parts: msgs.count, size: size, reason: why.joined(separator: " · "),
                                          indexOnly: msgs.count == 1 && structured))
            }
        }
        // split ZIPs first (those are the ones that need work), then big ones
        zipLiveKeys = liveKeys; zipScannedChats = scannedChats
        // A ZIP that was moved or copied to another folder keeps its parts in one post, but its table of contents stays under the old
        // folder (it is stored per folder). Instead of packing it all over again, the table is taken over from where it was left.
        // The table of contents is still on this Mac (that is why the ZIP opens), only the copy in the settings channel is gone:
        // it is put back there – nothing is packed again.
        var restored = Set<String>()
        for c in found where c.reason == "kein Inhaltsverzeichnis" {
            guard let data = try? Data(contentsOf: zipIndexFileURL(chatId: c.chatId, key: c.key)),
                  let entries = try? JSONDecoder().decode([ZipEntry].self, from: data), !entries.isEmpty else { continue }
            await storeZipIndex(chatId: c.chatId, key: c.key, entries: entries)
            restored.insert(c.id)
            AppLog.write("ZIP: Inhaltsverzeichnis von „\(c.key)“ lag nur noch auf dem Mac, wieder im Einstellungskanal abgelegt, nichts neu gepackt")
        }
        if !restored.isEmpty { found.removeAll { restored.contains($0.id) } }
        var orphanByName: [String: [String]] = [:]
        for k in indexes where !liveKeys.contains(k) {
            if let bar = k.firstIndex(of: "|") { orphanByName[String(k[k.index(after: bar)...]), default: []].append(String(k[..<bar])) }
        }
        var adopted = Set<String>()
        for c in found where c.reason == "kein Inhaltsverzeichnis" {
            guard let srcs = orphanByName[c.key], srcs.count == 1, let src = Int64(srcs[0]),
                  let data = await zipIndexData(chatId: src, key: c.key), let entries = try? JSONDecoder().decode([ZipEntry].self, from: data), !entries.isEmpty else { continue }
            await storeZipIndex(chatId: c.chatId, key: c.key, entries: entries)
            adopted.insert(c.id)
            AppLog.write("ZIP: Inhaltsverzeichnis von „\(c.key)“ übernommen (Ordner gewechselt), nichts neu gepackt")
        }
        if !adopted.isEmpty { found.removeAll { adopted.contains($0.id) } }
        // ZIPs in the Papierkorb keep their table of contents until they are really gone (30 days)
        var trashKeys = Set<String>(), trashIds = Set<Int64>(), trashOK = true
        if let t = trash {
            var from: Int64 = 0
            trashOK = false
            for _ in 0..<40 {
                let r = await client.call(["@type": "getChatHistory", "chat_id": t, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
                let msgs = r.a("messages")
                if r.type == "error" { break }
                if msgs.isEmpty { trashOK = true; break }
                for m in msgs {
                    trashIds.insert(m.i("id"))
                    if m.d("content")?.type == "messageDocument", let n = m.d("content")?.d("document")?.s("file_name"), let k = Self.zipClusterKey(n) {
                        trashKeys.insert("\(trashOrigins[m.i("id")].map(String.init) ?? "?")|\(k)")
                    }
                }
                from = msgs.last!.i("id")
            }
        }
        zipTrashKeys = trashKeys; zipTrashComplete = trashOK
        if trashOK && trash != nil { pruneTrashOrigins(existing: trashIds) }
        let auto = found.filter { $0.indexOnly }
        found = found.filter { !$0.indexOnly }
        if !auto.isEmpty && !zipAutoIndexing { Task { await self.indexQuietly(auto) } }
        let merges = zipCandidates.filter { $0.id.contains("|merge|") && !zipDone.contains($0.id) }
        zipCandidates = merges + found.sorted { ZipRates.estimate(size: $0.size, indexOnly: $0.indexOnly) < ZipRates.estimate(size: $1.size, indexOnly: $1.indexOnly) }
    }

    // MARK: Table of contents for single ZIPs (automatic, in the background, not shown in the list)

    static func readZipEntries(_ file: URL) async -> [ZipEntry] {
        let out = await Task.detached { () -> String in
            let p = Process()
            p.executableURL = URL(fileURLWithPath: "/usr/bin/unzip"); p.arguments = ["-l", file.path]
            let pipe = Pipe(); p.standardOutput = pipe; p.standardError = FileHandle.nullDevice
            do { try p.run() } catch { return "" }
            let d = pipe.fileHandleForReading.readDataToEndOfFile()
            p.waitUntilExit()
            return String(decoding: d, as: UTF8.self)
        }.value
        var entries: [ZipEntry] = []
        for line in out.split(separator: "\n") {
            let parts = line.split(separator: " ", maxSplits: 3, omittingEmptySubsequences: true)
            guard parts.count == 4, let size = Int64(parts[0]), parts[1].contains("-") || parts[1].contains("/"), parts[2].contains(":") else { continue }
            let path = String(parts[3])
            if path.hasSuffix("/") || path.hasPrefix("__MACOSX/") || path.hasSuffix(".DS_Store") { continue }
            entries.append(ZipEntry(path: path, size: size))
        }
        return entries
    }

    /// The stored table of contents of a ZIP (the copy on this Mac, else from the settings channel).
    func zipIndexData(chatId: Int64, key: String) async -> Data? {
        let file = zipIndexFileURL(chatId: chatId, key: key)
        if let d = try? Data(contentsOf: file) { return d }
        guard let sc = chats.first(where: { $0.value.s("title") == Self.settingsTitle && isManaged($0.value) })?.key else { return nil }
        var from: Int64 = 0
        for _ in 0..<60 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": sc, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
            let msgs = r.a("messages")
            if r.type == "error" || msgs.isEmpty { break }
            for m in msgs {
                guard let cap = m.d("content")?.d("caption")?.s("text"), cap == "\(Self.zipIndexMarker)|\(chatId)|\(key)",
                      let fid = m.d("content")?.d("document")?.d("document")?.i("id"), let p = await path(forFile: Int(fid)),
                      let d = try? Data(contentsOf: URL(fileURLWithPath: p)) else { continue }
                return d
            }
            from = msgs.last!.i("id")
        }
        return nil
    }

    func indexQuietly(_ list: [ZipCandidate]) async {
        zipAutoIndexing = true
        defer { zipAutoIndexing = false }
        for c in list {
            if zipAutoFailed.contains(c.id) { continue }
            guard let m = c.messages.first, let fid = Item.parse(m.d("content") ?? [:]).file else { zipAutoFailed.insert(c.id); continue }
            // the whole ZIP has to be loaded once to read what is inside: shown with its name in the download list
            noteDownload(fid, name: "Inhaltsverzeichnis lesen: \(c.key)", chatId: c.chatId)
            AppLog.write("ZIP: lädt „\(c.key)“ (\(c.size / 1_000_000) MB), um das Inhaltsverzeichnis zu lesen")
            guard let p = await path(forFile: fid) else { zipAutoFailed.insert(c.id); continue }
            let entries = await Self.readZipEntries(URL(fileURLWithPath: p))
            if entries.isEmpty { zipAutoFailed.insert(c.id); continue }
            await storeZipIndex(chatId: c.chatId, key: c.key, entries: entries)
        }
    }

    // MARK: Interrupted jobs (app closed or crashed while optimizing)

    struct ZipJob: Codable { var chatId: Int64; var key: String; var oldIds: [Int64]; var started: Double; var phase: String }

    private var zipJobs: [ZipJob] {
        get { (UserDefaults.standard.data(forKey: "telefiles.zipJobs").flatMap { try? JSONDecoder().decode([ZipJob].self, from: $0) }) ?? [] }
        set { UserDefaults.standard.set(try? JSONEncoder().encode(newValue), forKey: "telefiles.zipJobs") }
    }
    func saveZipJob(_ j: ZipJob) { var l = zipJobs.filter { !($0.chatId == j.chatId && $0.key == j.key) }; l.append(j); zipJobs = l }
    func removeZipJob(chatId: Int64, key: String) { zipJobs = zipJobs.filter { !($0.chatId == chatId && $0.key == key) } }

    /// Messages that this job has uploaded so far: ZIP parts with the job's name that were not there before it started.
    private func zipNewMessages(_ job: ZipJob) async -> [JSON] {
        let old = Set(job.oldIds)
        var out: [JSON] = []
        var from: Int64 = 0
        for _ in 0..<5 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": job.chatId, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
            let msgs = r.a("messages")
            if r.type == "error" || msgs.isEmpty { break }
            for m in msgs {
                guard !old.contains(m.i("id")), m.i("date") >= Int64(job.started) - 120, m.d("content")?.type == "messageDocument",
                      let name = m.d("content")?.d("document")?.s("file_name"), Self.zipClusterKey(name) == job.key else { continue }
                out.append(m)
            }
            from = msgs.last!.i("id")
        }
        return out
    }

    /// Brings an interrupted job to a clean end. resume = true (after a restart): if the new ZIP is complete, only the old files are
    /// cleared away; otherwise (or when cancelling) the partial new upload is removed and the old files stay.
    /// Returns true when the job has to be started again.
    @discardableResult
    func recoverZipJob(chatId: Int64, key: String, resume: Bool) async -> Bool {
        guard let job = zipJobs.first(where: { $0.chatId == chatId && $0.key == key }) else { return false }
        var fresh = await zipNewMessages(job)
        if resume {
            var waited = 0       // TDLib sends unsent messages again after a restart: give it time
            while fresh.contains(where: { $0["sending_state"] != nil }) && waited < 240 {
                try? await Task.sleep(nanoseconds: 5_000_000_000); waited += 1
                fresh = await zipNewMessages(job)
            }
        }
        let pending = fresh.filter { $0["sending_state"] != nil }
        let sent = fresh.filter { $0["sending_state"] == nil }
        var complete = false
        if resume, pending.isEmpty, !sent.isEmpty, job.phase != "work" {
            var expected: Int?
            for m in sent {
                if let cap = m.d("content")?.d("caption")?.s("text"),
                   let r = cap.range(of: #"^.+? – (\d+) ZIP-Teile"#, options: .regularExpression),
                   let n = Int(cap[r].split(separator: " ").dropLast().last ?? "") { expected = n; break }
            }
            complete = expected == nil ? sent.count == 1 : expected == sent.count
        }
        if complete {
            let r = await client.call(["@type": "getMessages", "chat_id": chatId, "message_ids": job.oldIds])
            let existing = r.a("messages").map { $0.i("id") }.filter { $0 != 0 }
            if !existing.isEmpty { guard await moveToTrash(chat: chatId, messageIds: existing) else { return false } }
            removeZipJob(chatId: chatId, key: key)
            return false
        }
        if !pending.isEmpty { _ = await client.call(["@type": "deleteMessages", "chat_id": chatId, "message_ids": pending.map { $0.i("id") }, "revoke": true]) }
        if !sent.isEmpty { await moveToTrash(chat: chatId, messageIds: sent.map { $0.i("id") }) }
        removeZipJob(chatId: chatId, key: key)
        return true
    }

    /// At app start: clean up after an interrupted optimization. Returns the ids ("chat|key") of jobs that must run again.
    func resumeZipJobs() async -> [String] {
        let fm = FileManager.default
        pruneWorkDirs()
        for dir in (try? fm.contentsOfDirectory(at: CacheSettings.directory, includingPropertiesForKeys: nil)) ?? [] where dir.lastPathComponent.hasPrefix("optimize-") && !isRegisteredWorkDir(dir) {
            try? fm.removeItem(at: dir)
        }
        cleanExternalWork()
        var redo: [String] = []
        for job in zipJobs {
            if await recoverZipJob(chatId: job.chatId, key: job.key, resume: true) || job.phase == "work" { redo.append("\(job.chatId)|\(job.key)") }
            removeZipJob(chatId: job.chatId, key: job.key)
        }
        return redo
    }

    // MARK: Optimizing

    /// Runs a tool and returns its exit status plus the last line it printed (for error messages).
    private static func runDetailed(_ exe: String, _ args: [String], in dir: URL? = nil) async -> (Int32, String) {
        await Task.detached {
            let p = Process()
            p.executableURL = URL(fileURLWithPath: exe); p.arguments = args
            if let dir { p.currentDirectoryURL = dir }
            let pipe = Pipe(); p.standardOutput = FileHandle.nullDevice; p.standardError = pipe
            do { try p.run() } catch { return (-1, "nicht startbar") }
            let d = pipe.fileHandleForReading.readDataToEndOfFile()
            p.waitUntilExit()
            let last = String(decoding: d, as: UTF8.self).split(separator: "\n").last.map(String.init) ?? ""
            return (p.terminationStatus, last)
        }.value
    }

    /// Unpacks a ZIP: unzip first, and macOS' own ditto if unzip cannot do it (odd file names, newer formats).
    private static func unpack(_ zip: URL, to dir: URL) async -> String? {
        let u = await runDetailed("/usr/bin/unzip", ["-o", "-q", zip.path, "-d", dir.path])
        if u.0 <= 1 { return nil }
        let d = await runDetailed("/usr/bin/ditto", ["-x", "-k", zip.path, dir.path])
        if d.0 == 0 { return nil }
        return "\(zip.lastPathComponent): \(u.1.isEmpty ? "unzip Fehler \(u.0)" : u.1)"
    }

    private func setOpt(_ key: String, _ phase: String, _ done: [Double], _ current: Int, _ inPhase: Double, _ est: [Double]) {
        let total = max(est.reduce(0, +), 1)
        let before = est.prefix(current).reduce(0, +)
        let frac = min(0.99, (before + est[current] * min(max(inPhase, 0), 1)) / total)
        let started = zipOpt?.started ?? Date()
        var n = ZipOptState(key: key, phase: phase, fraction: frac, started: started, estimate: total, step: current)
        if let o = zipOpt, o.key == key, current == 0 {
            n.partStates = o.partStates; n.partName = o.partName; n.partBytes = o.partBytes
            n.partFraction = o.partFraction; n.partSpeed = o.partSpeed; n.partNote = o.partNote
        }
        zipOpt = n
    }
    private func setPart(_ key: String, _ i: Int, _ state: Int8, name: String = "", bytes: Int64 = 0, fraction: Double = 0, speed: Double = 0, note: String = "") {
        guard var o = zipOpt, o.key == key else { return }
        if i < o.partStates.count { o.partStates[i] = state }
        o.partName = name; o.partBytes = bytes; o.partFraction = fraction; o.partSpeed = speed; o.partNote = note
        zipOpt = o
    }


    /// A split ZIP (name.z01 … name.zNN + name.zip) unpacked as one stream: the parts in order (the split mark at the very start
    /// left out) piped into bsdtar, which reads the entries one after the other and checks every checksum. Nil when it worked.
    static func streamSplit(_ files: [URL], main: URL, to dir: URL) async -> String? {
        let parts = files.filter { let e = $0.pathExtension.lowercased(); return e.hasPrefix("z") && e != "zip" && Int(e.dropFirst()) != nil }
            .sorted { (Int($0.pathExtension.dropFirst()) ?? 0) < (Int($1.pathExtension.dropFirst()) ?? 0) }
        guard let first = parts.first else { return "keine Teile" }
        func q(_ u: URL) -> String { "'" + u.path.replacingOccurrences(of: "'", with: "'\\''") + "'" }
        let mark = (try? FileHandle(forReadingFrom: first)).flatMap { h -> Data? in defer { try? h.close() }; return try? h.read(upToCount: 4) }
        let skip = mark == Data([0x50, 0x4b, 0x07, 0x08])
        let cmd = "set -o pipefail; { " + (skip ? "tail -c +5 \(q(first))" : "cat \(q(first))") + "; cat " + (parts.dropFirst() + [main]).map(q).joined(separator: " ")
            + "; } | /usr/bin/bsdtar -xf - -C \(q(dir))"
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let r = await runDetailed("/bin/bash", ["-c", cmd], in: dir)
        return r.0 == 0 ? nil : (r.1.isEmpty ? "Fehler \(r.0)" : r.1)
    }

    /// Joins parts of a cut-up archive if needed and unpacks everything into unDir. Returns (ok, reason).
    func unpackParts(_ files: [URL], inDir: URL, unDir: URL) async -> (Bool, String?) {
        // several archives (when they are merged into one): each is joined and unpacked on its own, all into the same folder
        let groups = Dictionary(grouping: files) { Self.zipClusterKey($0.lastPathComponent) ?? $0.lastPathComponent }
        if groups.count > 1 {
            for (i, k) in groups.keys.sorted().enumerated() {
                let (ok, why) = await unpackOne(groups[k]!, inDir: inDir, unDir: unDir, joinedName: "ganz-\(i).zip")
                try? FileManager.default.removeItem(at: inDir.appendingPathComponent("ganz-\(i).zip"))
                if !ok { return (false, why) }
            }
            return (true, nil)
        }
        return await unpackOne(files, inDir: inDir, unDir: unDir, joinedName: "ganz.zip")
    }
    private func unpackOne(_ files: [URL], inDir: URL, unDir: URL, joinedName: String) async -> (Bool, String?) {
        let fm = FileManager.default
        var ok = true
        var why: String?
        let split = files.contains { let e = $0.pathExtension.lowercased(); return e.hasPrefix("z") && e != "zip" && Int(e.dropFirst()) != nil }
        let numbered = files.contains { Int($0.pathExtension) != nil }
        if split {
            guard let main = files.first(where: { $0.pathExtension.lowercased() == "zip" }) else { return (false, "Das Ende der geteilten ZIP-Datei (.zip) fehlt.") }
            // First choice: read the parts one after the other straight into bsdtar (no joined copy on disk). macOS' zip cannot
            // join parts bigger than 2 GB: it stops silently and the unpacking then reports broken data.
            if let why0 = await Self.streamSplit(files, main: main, to: unDir) { AppLog.write("ZIP: Entpacken über bsdtar ging nicht (\(why0)) – versuche zip") } else { return (true, nil) }
            var j = await Self.runDetailed("/usr/bin/zip", ["-q", "-s", "0", main.lastPathComponent, "--out", joinedName], in: inDir)
            if j.0 != 0 { try? fm.removeItem(at: inDir.appendingPathComponent(joinedName)); j = await Self.runDetailed("/usr/bin/zip", ["-q", "-FF", main.lastPathComponent, "--out", joinedName], in: inDir) }
            if j.0 != 0 { why = "Teile zusammenfügen: \(j.1)"; ok = false }
            if ok { why = await Self.unpack(inDir.appendingPathComponent(joinedName), to: unDir); ok = why == nil }
        } else if numbered {
            let sorted = files.sorted { $0.lastPathComponent < $1.lastPathComponent }
            let joined = inDir.appendingPathComponent(joinedName)
            fm.createFile(atPath: joined.path, contents: nil)
            if let h = try? FileHandle(forWritingTo: joined) {
                for f in sorted { if let r = try? FileHandle(forReadingFrom: f) { while let d = try? r.read(upToCount: 8_000_000), !d.isEmpty { try? h.write(contentsOf: d) }; try? r.close() } }
                try? h.close()
            } else { ok = false }
            if ok { why = await Self.unpack(joined, to: unDir); ok = why == nil }
        } else {
            for f in files where ok { why = await Self.unpack(f, to: unDir); ok = why == nil }
        }
        return (ok, why)
    }

    /// A click on "Optimieren" while something is running puts the ZIP in the queue; it starts when the current one is done.
    func enqueueOptimize(_ c: ZipCandidate) {
        guard !zipQueue.contains(c.id), zipOpt?.key != c.key, !zipDone.contains(c.id) else { return }
        zipQueue.append(c.id)
        if !zipWorkerRunning && !zipAllRunning { Task { await runZipQueue() } }
    }

    func dequeueOptimize(_ id: String) { zipQueue.removeAll { $0 == id }; if let t = zipPrefetched.removeValue(forKey: id) { Task { if let r = await t.value { try? FileManager.default.removeItem(at: r.work) } }; zipPrefetching[id] = nil } }

    private func runZipQueue() async {
        zipWorkerRunning = true
        zipOptCancel = false
        let awake = ProcessInfo.processInfo.beginActivity(options: [.idleSystemSleepDisabled, .userInitiated], reason: "ZIP-Optimierung läuft")
        defer { ProcessInfo.processInfo.endActivity(awake); zipWorkerRunning = false; Task { await discardPrefetched() } }
        while !zipQueue.isEmpty {
            while zipOpt != nil { try? await Task.sleep(nanoseconds: 500_000_000) }
            // one that was prepared in advance goes first, otherwise the order of the clicks counts
            guard let id = zipQueue.first(where: { zipPrefetched[$0] != nil }) ?? zipQueue.first else { break }
            zipQueue.removeAll { $0 == id }
            guard let c = zipCandidates.first(where: { $0.id == id }), !zipDone.contains(id) else { continue }
            await optimizeZip(c, pipeline: true)
            if zipOptCancel { zipQueue = []; break }
        }
    }

    func optimizeAll() async {
        zipOptCancel = false
        zipAllRunning = true
        let awake = ProcessInfo.processInfo.beginActivity(options: [.idleSystemSleepDisabled, .userInitiated], reason: "ZIP-Optimierung läuft")
        defer { ProcessInfo.processInfo.endActivity(awake); zipAllRunning = false; Task { await discardPrefetched() } }
        while !zipOptCancel {
            // a job that was already downloaded in the background goes first; otherwise the fastest one
            // (estimates improve with every finished job, so pick again each time)
            let ready = zipPrefetched.keys.compactMap { id in zipCandidates.first { $0.id == id } }.first
            guard let c = ready ?? nextZipCandidate(excluding: nil) else { break }
            if zipFailedInRun.contains(c.id) { break }
            let before = zipDone.contains(c.id)
            await optimizeZip(c, pipeline: true)
            if !zipDone.contains(c.id) && !before { zipFailedInRun.insert(c.id); if zipOptCancel { break } }
        }
        zipFailedInRun = []
    }

    func nextZipCandidate(excluding id: String?) -> ZipCandidate? {
        if let q = zipQueue.first(where: { $0 != id }), let c = zipCandidates.first(where: { $0.id == q && !zipDone.contains(q) }) { return c }   // queue order
        return zipCandidates.filter { $0.id != id && !zipDone.contains($0.id) && !zipFailedInRun.contains($0.id) && zipQueue.isEmpty }
            .min(by: { ZipRates.estimate(size: $0.size, indexOnly: $0.indexOnly) < ZipRates.estimate(size: $1.size, indexOnly: $1.indexOnly) })
    }

    // MARK: Pipeline: the next ZIP downloads and unpacks while the current one packs and uploads

    /// Downloads and uploads never run at the same time (the connection stays fast): a part-sized turnstile.
    func netAcquire() async {
        while netBusy { try? await Task.sleep(nanoseconds: 250_000_000) }
        netBusy = true
    }
    func netRelease() { netBusy = false }
    /// The upload of the current job takes the turnstile in uploadDirectoryAsZip; this gives it back.
    func netReleaseUpload() { if netHeldByUpload { netHeldByUpload = false; netBusy = false } }

    static func safeName(_ key: String) -> String { key.replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-") }

    // MARK: Remembering finished packings (survives quitting the app)

    struct PackedRecord: Codable { var chatId: Int64; var safeKey: String; var srcIds: [Int64]; var zips: [String]; var sizes: [Int64]; var entries: [ZipEntry]; var date: Double }
    private static let packedKey = "telefiles.zipPacked"
    private func packedRecords() -> [PackedRecord] {
        guard let d = UserDefaults.standard.data(forKey: Self.packedKey), let l = try? JSONDecoder().decode([PackedRecord].self, from: d) else { return [] }
        return l
    }
    private func storePackedRecords(_ l: [PackedRecord]) { UserDefaults.standard.set(try? JSONEncoder().encode(l), forKey: Self.packedKey) }
    func savePackedRecord(chatId: Int64, safeKey: String, srcIds: [Int64], zips: [URL], entries: [ZipEntry]) {
        let sizes = zips.map { Int64((try? FileManager.default.attributesOfItem(atPath: $0.path)[.size] as? Int64) ?? 0) }
        var l = packedRecords().filter { !($0.chatId == chatId && $0.safeKey == safeKey) && Date().timeIntervalSince1970 - $0.date < 2 * 86400 }
        l.append(PackedRecord(chatId: chatId, safeKey: safeKey, srcIds: srcIds, zips: zips.map(\.path), sizes: sizes, entries: entries, date: Date().timeIntervalSince1970))
        storePackedRecords(l)
    }
    func removePackedRecord(chatId: Int64, safeKey: String) { storePackedRecords(packedRecords().filter { !($0.chatId == chatId && $0.safeKey == safeKey) }) }
    /// A remembered packing counts only if the source is the same and every ZIP file still exists with its recorded size.
    func validPacked(for c: ZipCandidate) -> PackedRecord? {
        let ids = Set(c.messages.map { $0.i("id") })
        return packedRecords().first { r in
            r.chatId == c.chatId && r.safeKey == Self.safeName(c.key) && Set(r.srcIds) == ids && !r.zips.isEmpty && r.zips.count == r.sizes.count &&
            zip(r.zips, r.sizes).allSatisfy { p, s in s > 0 && ((try? FileManager.default.attributesOfItem(atPath: p)[.size] as? Int64) ?? -1) == s }
        }
    }

    /// Time for all open ZIPs: one after the other, and with the pipeline (download of the next while the current one packs;
    /// uploads never overlap downloads). Telegram's limits are included: one message per 3 s, a current pause, index and trash steps.
    func zipTotalEstimate() -> (piped: TimeInterval, sequential: TimeInterval, limits: TimeInterval, blockedUntil: Date?, count: Int)? {
        let open = zipCandidates.filter { !zipDone.contains($0.id) }
            .sorted { ZipRates.estimate(size: $0.size, indexOnly: $0.indexOnly) < ZipRates.estimate(size: $1.size, indexOnly: $1.indexOnly) }
        guard !open.isEmpty else { return nil }
        let perPart = Double(Self.maxFileSize / 10 * 9)
        var limitsTotal = 0.0
        var jobs: [(d: Double, cpu: Double, u: Double)] = []
        var sequential = 0.0
        for c in open {
            let ph = ZipRates.phases(size: c.size, indexOnly: c.indexOnly)
            let newParts = max(1, Int((Double(c.size) / perPart).rounded(.up)))
            // sends: one message per album of up to 10 parts (3 s apart) + index document + moving the old files to the trash
            let lim = c.indexOnly ? 3.0 : Double((newParts + 9) / 10) * 3 + 6
            limitsTotal += lim
            sequential += ph.reduce(0, +) + lim
            jobs.append((ph[0], ph[1] + ph[2], ph[3] + lim))
        }
        // pipeline: network order D1, then (D(i+1), U(i)) …; CPU work of a job runs while the next one downloads / the previous uploads
        var net = jobs[0].d
        var cpuDone = net + jobs[0].cpu
        for i in 0..<jobs.count {
            let nextD = i + 1 < jobs.count ? jobs[i + 1].d : 0
            let afterD = net + nextD
            let upStart = max(afterD, cpuDone)
            net = upStart + jobs[i].u
            if i + 1 < jobs.count { cpuDone = max(afterD, cpuDone) + jobs[i + 1].cpu }
        }
        var blocked: Date?
        if let b = sendBlockedUntil, b > Date() { blocked = b; net += b.timeIntervalSinceNow; sequential += b.timeIntervalSinceNow }
        return (net, sequential, limitsTotal, blocked, open.count)
    }

    func packTarget(_ work: URL, key: String) -> URL {
        let safeKey = key.replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-")
        return work.appendingPathComponent("pack", isDirectory: true).appendingPathComponent(safeKey, isDirectory: true)
    }

    /// Brings the unpacked files into our structure: one folder named like the archive.
    func arrangePackTree(unDir: URL, target: URL, kids: [String], merge: Bool = false) -> Bool {
        let fm = FileManager.default
        var kids = kids
        // merging: what the other archives held goes into the folder named like the new archive (when one of them has it)
        let key = target.lastPathComponent
        var isKeyDir: ObjCBool = false
        if merge, kids.count > 1, kids.contains(key), fm.fileExists(atPath: unDir.appendingPathComponent(key).path, isDirectory: &isKeyDir), isKeyDir.boolValue {
            for k in kids where k != key {
                let dest = unDir.appendingPathComponent(key).appendingPathComponent(k)
                if !fm.fileExists(atPath: dest.path) { try? fm.moveItem(at: unDir.appendingPathComponent(k), to: dest) }
            }
            kids = [key]
        }
        try? fm.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
        var isDir: ObjCBool = false
        if kids.count == 1, fm.fileExists(atPath: unDir.appendingPathComponent(kids[0]).path, isDirectory: &isDir), isDir.boolValue {
            do { try fm.moveItem(at: unDir.appendingPathComponent(kids[0]), to: target) } catch { return false }
        } else {
            try? fm.createDirectory(at: target, withIntermediateDirectories: true)
            for k in kids { try? fm.moveItem(at: unDir.appendingPathComponent(k), to: target.appendingPathComponent(k)) }
        }
        return true
    }

    func startPrefetch(after c: ZipCandidate) {
        guard zipPrefetched.isEmpty, !zipOptCancel, let n = nextZipCandidate(excluding: c.id), !n.indexOnly,
              folders.contains(where: { $0.id == n.chatId }) else { return }
        zipPrefetching[n.id] = "Wird im Voraus geladen …"
        zipPrefetched[n.id] = Task { [weak self] in await self?.prefetch(n) }
    }

    private func prefetch(_ n: ZipCandidate) async -> ZipPrepared? {
        let fm = FileManager.default
        let need = n.size * 3 + 200_000_000
        if let free = try? CacheSettings.directory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage, free < need {
            zipPrefetching[n.id] = nil; return nil
        }
        let work = CacheSettings.directory.appendingPathComponent("optimize-\(Int(Date().timeIntervalSince1970))-pre", isDirectory: true)
        let inDir = work.appendingPathComponent("in", isDirectory: true)
        let unDir = work.appendingPathComponent("un", isDirectory: true)
        try? fm.createDirectory(at: inDir, withIntermediateDirectories: true)
        try? fm.createDirectory(at: unDir, withIntermediateDirectories: true)
        func giveUp() -> ZipPrepared? { try? fm.removeItem(at: work); zipPrefetching[n.id] = nil; zipPrefetchProgress[n.id] = nil; return nil }
        var files: [URL] = []
        for (i, m) in n.messages.enumerated() {
            if zipOptCancel { return giveUp() }
            let p = Item.parse(m.d("content") ?? [:])
            zipPrefetching[n.id] = "Wird im Voraus geladen … Teil \(i + 1) von \(n.parts)"
            await netAcquire()
            // download progress: parts done + the fraction of the current one (0 – 60 % of the whole preparation)
            let fid = p.file ?? 0
            let nParts = Double(max(n.messages.count, 1))
            let pollP = Task { @MainActor [weak self] in
                while !Task.isCancelled {
                    let f = self?.fileFractions[fid] ?? 0
                    self?.zipPrefetchProgress[n.id] = (Double(i) + f) / nParts * 0.6
                    try? await Task.sleep(nanoseconds: 300_000_000)
                }
            }
            let src = p.file != nil ? await path(forFile: p.file!) : nil
            pollP.cancel()
            netRelease()
            guard let src else { return giveUp() }
            var name = p.name ?? "teil\(i + 1).zip"
            if files.contains(where: { $0.lastPathComponent == name }) { name = "\(i + 1)-" + name }
            let target = inDir.appendingPathComponent(name)
            do { try fm.linkItem(atPath: src, toPath: target.path) } catch { do { try fm.copyItem(atPath: src, toPath: target.path) } catch { return giveUp() } }
            files.append(target)
        }
        if zipOptCancel { return giveUp() }
        zipPrefetchDownloaded.insert(n.id)
        zipPrefetching[n.id] = "Wird im Voraus entpackt …"
        // unpacking has no exact progress: estimated from the usual speed (60 – 90 %)
        let unStart = Date()
        let unEst = max(ZipRates.phases(size: n.size, indexOnly: false)[1], 1)
        let unTick = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                self?.zipPrefetchProgress[n.id] = 0.6 + 0.3 * min(Date().timeIntervalSince(unStart) / unEst, 0.98)
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
        }
        let (ok, _) = await unpackParts(files, inDir: inDir, unDir: unDir)
        unTick.cancel()
        zipPrefetchProgress[n.id] = 0.9
        let kids = ((try? fm.contentsOfDirectory(atPath: unDir.path)) ?? []).filter { $0 != "__MACOSX" && $0 != ".DS_Store" }
        guard ok, !kids.isEmpty, !zipOptCancel else { return giveUp() }
        try? fm.removeItem(at: unDir.appendingPathComponent("__MACOSX"))
        try? fm.removeItem(at: inDir)
        // Packing in advance too: it waits until the running job is uploading (so two packings never run together).
        let target = packTarget(work, key: n.key)
        guard arrangePackTree(unDir: unDir, target: target, kids: kids, merge: n.id.contains("|merge|")) else { return giveUp() }
        zipPrefetching[n.id] = "Wartet aufs Verpacken …"
        while zipOpt != nil && !netHeldByUpload && !zipOptCancel { try? await Task.sleep(nanoseconds: 500_000_000) }
        if zipOptCancel { return giveUp() }
        zipPrefetching[n.id] = "Wird im Voraus verpackt …"
        let packTick = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                if let p = self?.packing { self?.zipPrefetchProgress[n.id] = 0.9 + 0.1 * Double(p.done) / Double(max(p.total, 1)) }
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
        }
        defer { packTick.cancel() }
        guard let folder = folders.first(where: { $0.id == n.chatId }) else { return giveUp() }
        await uploadDirectoryAsZip(target, to: folder, packOnly: true, sourceIds: n.messages.map { $0.i("id") })
        let packed = packedStash[target.path] != nil
        if error != nil && !packed { error = nil }
        zipPrefetchProgress[n.id] = packed ? 1 : 0.9
        zipPrefetching[n.id] = packed ? "Im Voraus verpackt – nur noch hochladen" : "Im Voraus geladen und entpackt – kommt als Nächste"
        return ZipPrepared(work: work, packed: packed)
    }

    func discardPrefetched() async {
        for (id, t) in zipPrefetched { if let r = await t.value { try? FileManager.default.removeItem(at: r.work) }; zipPrefetching[id] = nil }
        packedStash = [:]
        zipPrefetched = [:]
    }

    func optimizeZip(_ c: ZipCandidate, pipeline: Bool = false) async {
        guard zipOpt == nil, folders.contains(where: { $0.id == c.chatId }), let folder = folders.first(where: { $0.id == c.chatId }) else { return }
        if !pipeline { zipOptCancel = false }
        var pre: ZipPrepared? = pipeline ? await zipPrefetched.removeValue(forKey: c.id)?.value : nil
        zipPrefetching[c.id] = nil
        zipPrefetchDownloaded.remove(c.id)
        let fm = FileManager.default
        // Too little room on this Mac? Then offer a connected drive for unpacking and packing.
        var workRoot = CacheSettings.directory
        var externalWork = false
        // An earlier run of this ZIP was interrupted? Then its folder with the already downloaded parts is used again.
        var reuseWork: URL?
        if pre == nil, !c.indexOnly, let saved = zipWorkDirs[c.id].flatMap({ fm.fileExists(atPath: $0) ? $0 : nil }) ?? findAdoptableWork(for: c)?.path {
            let u = URL(fileURLWithPath: saved, isDirectory: true)
            reuseWork = u; workRoot = u.deletingLastPathComponent()
            let wv = try? u.resourceValues(forKeys: [.volumeURLKey]).volume, cv = try? CacheSettings.directory.resourceValues(forKeys: [.volumeURLKey]).volume
            externalWork = wv != nil && cv != nil && wv != cv
        } else if pre == nil, !c.indexOnly, freeSpace() < c.size * 3 + 200_000_000 {
            guard let chosen = chooseWorkVolume(for: c) else { return }
            workRoot = chosen; externalWork = true
        }
        let est = ZipRates.phases(size: c.size, indexOnly: c.indexOnly)
        zipOpt = ZipOptState(key: c.key, phase: "Starte …", fraction: 0, started: Date(), estimate: est.reduce(0, +))
        let work = pre?.work ?? reuseWork ?? workRoot.appendingPathComponent("optimize-\(Self.stableName(c.id))", isDirectory: true)
        if pre == nil, !c.indexOnly { zipWorkDirs[c.id] = work.path }
        let inDir = work.appendingPathComponent("in", isDirectory: true)
        let unDir = work.appendingPathComponent("un", isDirectory: true)
        try? fm.createDirectory(at: inDir, withIntermediateDirectories: true)
        try? fm.createDirectory(at: unDir, withIntermediateDirectories: true)
        // Packed earlier (before an interruption or a restart)? Then only the upload is left.
        if pre == nil, !c.indexOnly, let rec = validPacked(for: c) {
            packedStash[packTarget(work, key: c.key).path] = PackedStash(zips: rec.zips.map { URL(fileURLWithPath: $0) }, entries: rec.entries)
            pre = ZipPrepared(work: work, packed: true)
        }
        // Journal: if the app is closed in the middle, the next start knows where this job stopped.
        let journaled = !c.indexOnly
        var keepJournal = false
        if journaled { saveZipJob(ZipJob(chatId: c.chatId, key: c.key, oldIds: c.messages.map { $0.i("id") }, started: Date().timeIntervalSince1970, phase: "work")) }
        defer { finishWorkDir(work, id: c.id, done: zipDone.contains(c.id)); zipUploadTmp = nil; zipOpt = nil; downloadingName = nil; holdNetForUpload = false; netReleaseUpload(); if zipDone.contains(c.id) { removePackedRecord(chatId: c.chatId, safeKey: Self.safeName(c.key)) }; if journaled && !keepJournal { removeZipJob(chatId: c.chatId, key: c.key) } }
        func fail(_ m: String) { error = "„\(c.key)“: \(m) Die alten Dateien bleiben unverändert." }

        // enough room for the parts, the unpacked files and the new ZIPs?
        let need = c.size * (c.indexOnly ? 1 : 3) + 200_000_000
        if pre == nil, !externalWork, let free = try? CacheSettings.directory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage,
           free < need {
            fail("Zu wenig freier Speicher (gebraucht ca. \(ByteCountFormatter.string(fromByteCount: need, countStyle: .file))).")
            return
        }

        // 1. download all parts
        let dlStart = Date()
        var files: [URL] = []
        if pre == nil {
        var doneBytes: Int64 = 0
        zipOpt?.partStates = Array(repeating: 0, count: c.messages.count)
        for (i, m) in c.messages.enumerated() {
            if zipOptCancel { return }
            let p = Item.parse(m.d("content") ?? [:])
            setOpt(c.key, "Lade Teil \(i + 1) von \(c.parts) herunter …", [], 0, c.size > 0 ? Double(doneBytes) / Double(c.size) : 0, est)
            var name = p.name ?? "teil\(i + 1).zip"
            if files.contains(where: { $0.lastPathComponent == name }) { name = "\(i + 1)-" + name }
            let target = inDir.appendingPathComponent(name)
            // Already downloaded by an earlier (interrupted) run? Then it is taken as it is.
            if p.size > 0, let sz = (try? fm.attributesOfItem(atPath: target.path))?[.size] as? Int64, sz == p.size {
                files.append(target); doneBytes += p.size
                setOpt(c.key, "Teil \(i + 1) von \(c.parts) war schon geladen", [], 0, c.size > 0 ? Double(doneBytes) / Double(c.size) : 0, est)
                setPart(c.key, i, 2)
                continue
            }
            try? fm.removeItem(at: target)
            if freeSpace() < max(p.size, 1) + 400_000_000 {
                fail("Der Speicher dieses Macs ist fast voll. Schaffe etwas Platz (die Optimierung merkt sich die schon geladenen Teile und macht danach weiter).")
                return
            }
            await netAcquire()
            setPart(c.key, i, 1, name: name, bytes: p.size)
            let partStart = Date()
            let watch = Task { @MainActor [weak self] in
                var lastB: Double = 0, lastT = Date(), speed: Double = 0
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: 700_000_000)
                    guard let self, let fid = p.file else { return }
                    let f = self.fileFractions[fid] ?? 0
                    let b = f * Double(max(p.size, 1))
                    let now = Date(), dt = now.timeIntervalSince(lastT)
                    if dt > 0 { let inst = max(0, b - lastB) / dt; speed = speed == 0 ? inst : speed * 0.7 + inst * 0.3 }
                    lastB = b; lastT = now
                    self.setPart(c.key, i, 1, name: name, bytes: p.size, fraction: f, speed: speed)
                    let whole = c.size > 0 ? (Double(doneBytes) + b) / Double(c.size) : 0
                    if var o = self.zipOpt, o.key == c.key { o.fraction = min(0.99, whole * (est[0] / max(est.reduce(0, +), 1))); self.zipOpt = o }
                    _ = partStart
                }
            }
            let srcPath = p.file != nil ? await path(forFile: p.file!) : nil
            watch.cancel()
            netRelease()
            guard let fid = p.file, let src = srcPath else { fail("Teil \(i + 1) konnte nicht geladen werden."); return }
            if externalWork {          // another drive: move the part there at once and free the cache, so this Mac never fills up
                let partial = inDir.appendingPathComponent(name + ".partial")
                setPart(c.key, i, 1, name: name, bytes: p.size, fraction: 1, note: "Kopiere auf das Laufwerk …")
                try? fm.removeItem(at: partial)
                do { try fm.copyItem(atPath: src, toPath: partial.path); try fm.moveItem(at: partial, to: target) }
                catch { try? fm.removeItem(at: partial); fail("Kopieren auf das Laufwerk nicht möglich (\(error.localizedDescription))."); return }
                _ = await client.call(["@type": "deleteFile", "file_id": fid])
                files.append(target); doneBytes += p.size
                setPart(c.key, i, 2)
                continue
            }
            do { try fm.linkItem(atPath: src, toPath: target.path) } catch {
                do { try fm.copyItem(atPath: src, toPath: target.path) } catch { fail("Speichern nicht möglich (\(error.localizedDescription))."); return }
            }
            files.append(target)
            doneBytes += p.size
            setPart(c.key, i, 2)
        }
        ZipRates.learn("dl", bytes: c.size, seconds: Date().timeIntervalSince(dlStart))
        }

        // Only a single ZIP without table of contents: read what is inside and store that.
        if c.indexOnly {
            setOpt(c.key, "Lese Inhalt …", [], 1, 0.5, est)
            guard let file = files.first else { return }
            let entries = await Self.readZipEntries(file)
            guard !entries.isEmpty else { fail("Der Inhalt der ZIP-Datei konnte nicht gelesen werden."); return }
            await storeZipIndex(chatId: c.chatId, key: c.key, entries: entries)
            zipDone.insert(c.id)
            return
        }

        // While this one unpacks and packs, the next one downloads and unpacks in the background.
        if pipeline && !c.indexOnly { startPrefetch(after: c) }

        // 2. join (if cut into parts) and unpack
        if zipOptCancel { return }
        if pre == nil {
        let unStart = Date()
        setOpt(c.key, "Entpacke …", [], 1, 0, est)
        let tick = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 700_000_000)
                guard let self, let o = self.zipOpt else { return }
                self.setOpt(c.key, o.phase, [], 1, Date().timeIntervalSince(unStart) / max(est[1], 1), est)
            }
        }
        let (ok, why) = await unpackParts(files, inDir: inDir, unDir: unDir)
        tick.cancel()
        guard ok else { fail("Entpacken ist fehlgeschlagen (\(why ?? "keine Dateien gefunden"))."); return }
        ZipRates.learn("unpack", bytes: Int64(Double(c.size) * 1.05), seconds: Date().timeIntervalSince(unStart))
        try? fm.removeItem(at: unDir.appendingPathComponent("__MACOSX"))
        if !externalWork { try? fm.removeItem(at: inDir) }      // parts are no longer needed: free the space before packing (on a drive they stay for a restart)

        }
        let kids = ((try? fm.contentsOfDirectory(atPath: unDir.path)) ?? []).filter { $0 != "__MACOSX" && $0 != ".DS_Store" }
        guard !kids.isEmpty || (pre?.packed ?? false) else { fail("Entpacken ist fehlgeschlagen (keine Dateien gefunden)."); return }

        // 3. bring it into our structure: one folder named like the archive
        let target = packTarget(work, key: c.key)
        if !(pre?.packed ?? false) {
            guard arrangePackTree(unDir: unDir, target: target, kids: kids, merge: c.id.contains("|merge|")) else { fail("Ordner konnte nicht angelegt werden."); return }
        }

        // 4. pack by our rules and upload
        if zipOptCancel { return }
        setOpt(c.key, "Verpacke …", [], 2, 0, est)
        let packStart = Date()
        let packTick = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 700_000_000)
                guard let self, let p = self.packing else { continue }
                self.setOpt(c.key, "Verpacke …", [], 2, Double(p.done) / Double(max(p.total, 1)), est)
            }
        }
        if journaled { keepJournal = true; saveZipJob(ZipJob(chatId: c.chatId, key: c.key, oldIds: c.messages.map { $0.i("id") }, started: Date().timeIntervalSince1970, phase: "upload")) }
        error = nil
        lastUploadIds = []
        // Already packed: first let the next ZIP finish its download (the connection is free right now), then upload
        // this one while the next one unpacks and packs.
        if pipeline, pre?.packed == true {
            while let nid = zipPrefetched.keys.first, zipPrefetching[nid] != nil, !zipPrefetchDownloaded.contains(nid), !zipOptCancel {
                setOpt(c.key, "Wartet, bis die nächste ZIP geladen ist …", [], 2, 1, est)
                try? await Task.sleep(nanoseconds: 700_000_000)
            }
        }
        if externalWork { zipUploadTmp = work.appendingPathComponent("zips", isDirectory: true) }      // packed ZIPs on the drive, not on this Mac
        holdNetForUpload = pipeline      // the upload waits until no download is running
        await uploadDirectoryAsZip(target, to: folder, sourceIds: c.messages.map { $0.i("id") })
        holdNetForUpload = false
        packTick.cancel()
        if error != nil || zipOptCancel { await recoverZipJob(chatId: c.chatId, key: c.key, resume: false); return }
        let ids = Set(lastUploadIds)
        guard !ids.isEmpty else { fail("Es wurde nichts hochgeladen."); await recoverZipJob(chatId: c.chatId, key: c.key, resume: false); return }
        if !(pre?.packed ?? false) { ZipRates.learn("pack", bytes: Int64(Double(c.size) * 1.05), seconds: Date().timeIntervalSince(packStart)) }

        // 5. wait until Telegram has everything
        let upStart = Date()
        var failed = false
        var samples: [(t: Date, b: Int64)] = []      // recent progress, for the real speed
        while true {
            let mine = uploads.filter { ids.contains($0.id) }
            if mine.contains(where: { $0.failure != nil }) { failed = true; break }
            if mine.isEmpty { break }
            let total = mine.reduce(Int64(0)) { $0 + max($1.size, 1) }, sent = mine.reduce(Int64(0)) { $0 + $1.uploaded }
            setOpt(c.key, "Lade hoch …", [], 3, Double(sent) / Double(total), est)
            // the bar and the time follow the real upload (same numbers as the upload panel at the bottom)
            samples.append((Date(), sent)); samples.removeAll { Date().timeIntervalSince($0.t) > 20 }
            if var o = zipOpt, o.key == c.key {
                let f = min(0.999, Double(sent) / Double(total))
                o.fraction = f
                o.upSent = sent; o.upTotal = total
                if let a = samples.first, let z = samples.last, z.t.timeIntervalSince(a.t) >= 3 {
                    let speed = Double(z.b - a.b) / z.t.timeIntervalSince(a.t)
                    o.upSpeed = max(0, speed)
                    if speed > 1024 { o.estimate = Double(total - sent) / speed / max(1 - f, 0.001) }
                }
                zipOpt = o
            }
            if zipOptCancel { break }
            try? await Task.sleep(nanoseconds: 1_000_000_000)
        }
        if failed || zipOptCancel {
            error = "„\(c.key)“: Hochladen nicht abgeschlossen. Die alten Dateien bleiben erhalten, bereits hochgeladene neue Teile werden wieder entfernt."
            await recoverZipJob(chatId: c.chatId, key: c.key, resume: false)
            return
        }
        ZipRates.learn("ul", bytes: c.size, seconds: Date().timeIntervalSince(upStart))
        netReleaseUpload()

        // 6. old files go to the Papierkorb (recoverable for 30 days)
        setOpt(c.key, "Lösche alte Dateien …", [], 3, 1, est)
        zipOpt?.step = 4
        saveZipJob(ZipJob(chatId: c.chatId, key: c.key, oldIds: c.messages.map { $0.i("id") }, started: Date().timeIntervalSince1970, phase: "cleanup"))
        if await moveToTrash(chat: c.chatId, messageIds: c.messages.map { $0.i("id") }) { removeZipJob(chatId: c.chatId, key: c.key) }
        zipDone.insert(c.id)
        if selected?.id == c.chatId { await loadItems(for: folder, quiet: true) }
    }
}

// MARK: UI

/// Small hint at the bottom left: "45 nicht optimierte ZIP-Dateien".
struct ZipHintBar: View {
    @ObservedObject var library: Library

    var body: some View {
        if library.zipOpt != nil || library.zipScanning || library.zipCandidates.contains(where: { !library.zipDone.contains($0.id) }) {
            HStack(spacing: 8) {
                Button { library.showZipOptimizer = true } label: {
                    HStack(spacing: 6) {
                        if let o = library.zipOpt {
                            ProgressView(value: o.fraction).progressViewStyle(.linear).frame(width: 90)
                            Text("Optimiere „\(o.key)“ – \(o.phase)").lineLimit(1)
                        } else if library.zipScanning && !library.zipCandidates.contains(where: { !library.zipDone.contains($0.id) }) {
                            ProgressView().controlSize(.mini)
                            Text("Prüfe ZIP-Dateien …")
                        } else {
                            Image(systemName: "archivebox")
                            let n = library.zipCandidates.filter { !library.zipDone.contains($0.id) }.count
                            Text("\(n) nicht optimierte ZIP-\(n == 1 ? "Datei" : "Dateien")")
                        }
                    }
                    .font(.caption)
                }
                .buttonStyle(.plain)
                .foregroundStyle(.secondary)
                Spacer()
            }
            .padding(.horizontal, 12).padding(.vertical, 5)
            .background(.bar)
        }
    }
}

struct ZipOptimizerSheet: View {
    static let doneNames = ["Herunterladen": "Heruntergeladen", "Entpacken": "Entpackt", "Verpacken": "Verpackt", "Hochladen": "Hochgeladen", "Inhalt lesen": "Inhalt gelesen"]
    @ObservedObject var library: Library
    var close: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 10) {
                MacCloseButton { close() }
                Text("ZIP-Dateien optimieren").font(.title3.bold())
                Spacer()
                if library.zipScanning { ProgressView().controlSize(.small) }
                Button { Task { await library.scanZipCandidates() } } label: { Image(systemName: "arrow.clockwise") }
                    .buttonStyle(.borderless).focusEffectDisabled().help("Neu prüfen").disabled(library.zipScanning || library.zipOpt != nil)
            }
            Text("Diese ZIP-Dateien folgen nicht den Regeln der App (ein Post, benannt wie der Ordner, mit Inhaltsverzeichnis). „Optimieren“ lädt alle Teile, entpackt sie, verpackt sie neu mit Ordnerstruktur und lädt sie hoch. Erst wenn alles oben ist, kommen die alten Dateien in den Papierkorb (dort 30 Tage wiederherstellbar). Die Zeit ist eine Schätzung aus deinen bisherigen Geschwindigkeiten.")
                .font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            if library.zipCandidates.isEmpty {
                Text(library.zipScanning ? "Suche …" : "Alle ZIP-Dateien sind in Ordnung.").foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, minHeight: 120)
            } else {
                let sorted = library.zipCandidates.sorted { ZipRates.estimate(size: $0.size, indexOnly: $0.indexOnly) < ZipRates.estimate(size: $1.size, indexOnly: $1.indexOnly) }
                ScrollView {
                    LazyVStack(spacing: 0) {
                        ForEach(sorted) { c in
                            row(c).padding(.horizontal, 14).padding(.vertical, 10)
                            if c.id != sorted.last?.id { Divider().padding(.leading, 50) }
                        }
                    }
                }
                .frame(minHeight: 260)
                .background(Color.primary.opacity(0.04), in: RoundedRectangle(cornerRadius: 10))
                .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(Color.primary.opacity(0.08)))
                .clipShape(RoundedRectangle(cornerRadius: 10))
            }
            if library.zipCandidates.filter({ !library.zipDone.contains($0.id) }).count > 1 {
                HStack(alignment: .top) {
                    if let t = library.zipTotalEstimate() {
                        VStack(alignment: .leading, spacing: 2) {
                            Label("Alle \(t.count) optimieren: \(ZipRates.format(t.piped))", systemImage: "clock").font(.callout)
                            Text("Einzeln nacheinander wären es \(ZipRates.format(t.sequential)). Eingerechnet: Telegram-Limits (eine Nachricht alle 3 s, Index und Papierkorb: ca. \(ZipRates.format(t.limits)))" + (t.blockedUntil.map { " und eine aktuelle Telegram-Pause bis \($0.formatted(date: .omitted, time: .shortened))" } ?? "") + ". Schätzung aus deinen bisherigen Geschwindigkeiten.")
                                .font(.caption2).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    Spacer()
                    Button { Task { await library.optimizeAll() } } label: { Image(systemName: "play.fill") }
                        .buttonStyle(.borderless).focusEffectDisabled()
                        .help("Alle nacheinander optimieren, die schnellste zuerst").disabled(library.zipOpt != nil)
                }
            }
        }
        .padding(20)
        .frame(width: 640, height: 540)
    }

    private func row(_ c: ZipCandidate) -> some View {
        let running = library.zipOpt?.key == c.key
        return HStack(alignment: .top, spacing: 10) {
            Image(systemName: c.indexOnly ? "list.bullet.rectangle" : "archivebox").font(.title3).foregroundStyle(.secondary).frame(width: 26)
            VStack(alignment: .leading, spacing: 2) {
                Text(c.key).lineLimit(1)
                Text("\(c.folderName) · \(c.parts == 1 ? "1 Datei" : "\(c.parts) Teile") · \(ByteCountFormatter.string(fromByteCount: c.size, countStyle: .file))")
                    .font(.caption).foregroundStyle(.secondary).lineLimit(1)
                if library.zipDone.contains(c.id) {
                    Label("Optimiert – neue ZIP ist hochgeladen\(c.indexOnly ? "" : ", alte Dateien liegen im Papierkorb")", systemImage: "checkmark.circle.fill")
                        .font(.caption).foregroundStyle(.green)
                } else if running, let o = library.zipOpt {
                    let steps = c.indexOnly ? ["Herunterladen", "Inhalt lesen"] : ["Herunterladen", "Entpacken", "Verpacken", "Hochladen", "Alte löschen"]
                    VStack(alignment: .leading, spacing: 3) {
                        ForEach(Array(steps.enumerated()), id: \.offset) { i, name in
                            HStack(spacing: 6) {
                                if i < o.step { Image(systemName: "checkmark.circle.fill").foregroundStyle(.green) }
                                else if i == o.step { ProgressView().controlSize(.mini).frame(width: 12, height: 12) }
                                else { Image(systemName: "circle").foregroundStyle(.tertiary) }
                                Text(i == o.step ? o.phase : (i < o.step ? Self.doneNames[name] ?? name : name)).foregroundStyle(i > o.step ? .tertiary : .primary)
                            }.font(.caption)
                        }
                        if o.step == 0, !o.partStates.isEmpty {
                            VStack(alignment: .leading, spacing: 4) {
                                if !o.partName.isEmpty {
                                    let have = Int64(o.partFraction * Double(o.partBytes))
                                    let left = o.partSpeed > 1 ? Double(max(0, o.partBytes - have)) / o.partSpeed : 0
                                    Text("\(o.partName)").font(.caption2).lineLimit(1).truncationMode(.middle)
                                    ProgressView(value: o.partFraction).progressViewStyle(.linear)
                                    Text(o.partNote.isEmpty
                                         ? "\(ByteCountFormatter.string(fromByteCount: have, countStyle: .file)) von \(ByteCountFormatter.string(fromByteCount: o.partBytes, countStyle: .file)) · \(Int(o.partFraction * 100)) %"
                                           + (o.partSpeed > 0 ? " · \(ByteCountFormatter.string(fromByteCount: Int64(o.partSpeed), countStyle: .file))/s · noch \(ZipRates.format(left))" : " · warte auf Telegram …")
                                         : o.partNote).font(.caption2).foregroundStyle(.secondary)
                                }
                                LazyVGrid(columns: [GridItem(.adaptive(minimum: 9, maximum: 9), spacing: 3)], alignment: .leading, spacing: 3) {
                                    ForEach(Array(o.partStates.enumerated()), id: \.offset) { _, st in
                                        RoundedRectangle(cornerRadius: 2).frame(width: 9, height: 9)
                                            .foregroundStyle(st == 2 ? Color.green : st == 1 ? Color.blue : Color.secondary.opacity(0.25))
                                    }
                                }
                                Text("\(o.partStates.filter { $0 == 2 }.count) von \(o.partStates.count) Teilen fertig").font(.caption2).foregroundStyle(.secondary)
                            }
                        }
                        if o.step == 3, o.upTotal > 0 {
                            let left = o.upSpeed > 1024 ? Double(max(0, o.upTotal - o.upSent)) / o.upSpeed : 0
                            Text("\(ByteCountFormatter.string(fromByteCount: o.upSent, countStyle: .file)) von \(ByteCountFormatter.string(fromByteCount: o.upTotal, countStyle: .file)) hochgeladen"
                                 + (o.upSpeed > 1024 ? " · \(ByteCountFormatter.string(fromByteCount: Int64(o.upSpeed), countStyle: .file))/s · noch \(ZipRates.format(left))" : " · messe Geschwindigkeit …"))
                                .font(.caption2).foregroundStyle(.secondary)
                        }
                        ProgressView(value: o.fraction)
                        HStack {
                            Text("\(Int(o.fraction * 100)) % · noch \(ZipRates.format(o.estimate * (1 - o.fraction)))").font(.caption2).foregroundStyle(.secondary)
                            Spacer()
                            Button { library.zipOptCancel = true } label: { Image(systemName: "stop.circle").font(.title3) }
                                .buttonStyle(.borderless).focusEffectDisabled().help("Abbrechen").accessibilityLabel("Abbrechen")
                        }
                    }.padding(.top, 2)
                } else if let pos = library.zipQueue.firstIndex(of: c.id) {
                    VStack(alignment: .leading, spacing: 3) {
                        Label("In der Warteschlange – Platz \(pos + 1)" + (library.zipPrefetching[c.id].map { " · " + $0 } ?? ""), systemImage: "clock").font(.caption).foregroundStyle(Color.accentColor)
                        if library.zipPrefetching[c.id] != nil, let f = library.zipPrefetchProgress[c.id] {
                            HStack { ProgressView(value: f); Text("\(Int(f * 100)) %").font(.caption2).foregroundStyle(.secondary).monospacedDigit() }
                        }
                    }
                } else if let pf = library.zipPrefetching[c.id] {
                    VStack(alignment: .leading, spacing: 3) {
                        Label(pf, systemImage: "arrow.down.circle").font(.caption).foregroundStyle(Color.accentColor)
                        if let f = library.zipPrefetchProgress[c.id] { HStack { ProgressView(value: f); Text("\(Int(f * 100)) %").font(.caption2).foregroundStyle(.secondary).monospacedDigit() } }
                    }
                } else {
                    Text("\(c.reason) · \(c.indexOnly ? "Inhaltsverzeichnis erstellen" : "Neu verpacken"): \(ZipRates.format(ZipRates.estimate(size: c.size, indexOnly: c.indexOnly)))")
                        .font(.caption2).foregroundStyle(.secondary).lineLimit(2)
                }
            }
            Spacer()
            if library.zipDone.contains(c.id) {
                EmptyView()
            } else {
                if let pos = library.zipQueue.firstIndex(of: c.id) {
                    Button { library.dequeueOptimize(c.id) } label: { Image(systemName: "xmark.circle").font(.title3) }
                        .buttonStyle(.borderless).focusEffectDisabled().help("Aus der Warteschlange nehmen (Platz \(pos + 1))")
                } else {
                    Button { library.enqueueOptimize(c) } label: { Image(systemName: "wand.and.stars").font(.title3) }
                        .buttonStyle(.borderless).focusEffectDisabled().help(library.zipOpt != nil ? "In die Warteschlange legen" : "Optimieren").disabled(running)
                }
            }
        }
        .padding(.vertical, 3)
    }
}
