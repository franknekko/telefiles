import Foundation
import AppKit

extension Library {
    /// Part number from a name like "Name (Teil 7 von 36).zip".
    private static func partNumber(_ name: String) -> Int? {
        guard let re = try? NSRegularExpression(pattern: #"\(Teil (\d+) von \d+\)"#),
              let m = re.firstMatch(in: name, range: NSRange(name.startIndex..., in: name)),
              let r = Range(m.range(at: 1), in: name) else { return nil }
        return Int(name[r])
    }

    private static func zipNames(_ file: String) async -> Set<String> {
        await Task.detached {
            let p = Process()
            p.executableURL = URL(fileURLWithPath: "/usr/bin/unzip"); p.arguments = ["-Z1", file]
            let pipe = Pipe(); p.standardOutput = pipe; p.standardError = FileHandle.nullDevice
            do { try p.run() } catch { return [] }
            let d = pipe.fileHandleForReading.readDataToEndOfFile()
            p.waitUntilExit()
            return Set(String(decoding: d, as: UTF8.self).split(separator: "\n").map(String.init))
        }.value
    }

    private static func globEscape(_ s: String) -> String {
        var o = ""
        for ch in s { if "\\[]*?".contains(ch) { o.append("\\") }; o.append(ch) }
        return o
    }

    /// Downloads only the ZIP parts that hold the chosen files and unpacks just those files into Downloads/<ZIP name>/ (folder structure kept).
    func downloadZipEntries(_ view: ZipView, entries: [ZipEntry], into target: URL? = nil) async {
        lastZipExtracted = []
        guard !entries.isEmpty, downloadingName == nil else { return }
        let fm = FileManager.default
        let msgs = view.item.messages.filter { Item.parse($0.d("content") ?? [:]).file != nil }
        var byPart: [Int: JSON] = [:]
        for m in msgs { if let n = Item.parse(m.d("content") ?? [:]).name, let p = Self.partNumber(n) { byPart[p] = m } }
        if msgs.count == 1 { byPart[1] = msgs[0] }
        guard !byPart.isEmpty, byPart.count == msgs.count else {
            await downloadAndUnpackZip(view.item)      // parts of one cut-up archive: only the whole thing can be unpacked
            return
        }
        loading = true
        zipDl = ZipDlState(phase: "Starte …", fraction: nil)
        var okEnd = false
        defer {
            downloadingName = nil; loading = false
            if !okEnd { zipDl = ZipDlState(phase: error ?? "Nicht abgeschlossen", fraction: nil, finished: true, failed: true) }
        }
        let dl = fm.urls(for: .downloadsDirectory, in: .userDomainMask).first ?? URL(fileURLWithPath: NSHomeDirectory() + "/Downloads")
        let safe = view.title.replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-")
        let dest = target ?? dl.appendingPathComponent(safe, isDirectory: true)
        try? fm.createDirectory(at: dest, withIntermediateDirectories: true)

        var fetched: [Int: String] = [:]
        var done = 0
        var stageBase = 0.0, stageSpan = 1.0
        var stageLabel = ""
        func fetch(_ p: Int, total: Int) async -> String? {
            if let f = fetched[p] { return f }
            downloadingName = "ZIP-Teil \(p) laden (\(done + 1)/\(total))"
            guard let m = byPart[p], let fid = Item.parse(m.d("content") ?? [:]).file else { return nil }
            let size = max(Item.parse(m.d("content") ?? [:]).size, 1)
            let label = stageLabel.isEmpty ? "Lade ZIP-Teil \(p) (\(done + 1) von \(total))" : stageLabel
            let (base, span) = (stageBase, stageSpan)
            let poll = Task { @MainActor [weak self] in
                while !Task.isCancelled {
                    let r = await self?.client.call(["@type": "getFile", "file_id": fid]) ?? [:]
                    let got = r.d("local")?.i("downloaded_size") ?? 0
                    let f = min(Double(got) / Double(size), 1)
                    self?.zipDl = ZipDlState(phase: "\(label) · \(Int(f * 100)) %", fraction: base + span * f * 0.9)
                    try? await Task.sleep(nanoseconds: 400_000_000)
                }
            }
            if !(await wasLocal(fid)) { tempFids.append(fid) }
            let path = await self.path(forFile: fid)
            poll.cancel()
            guard let path else { return nil }
            fetched[p] = path; done += 1
            return path
        }
        var assign: [Int: [String]] = [:]
        var unknown: [String] = []
        for e in entries { if let p = e.part, byPart[p] != nil { assign[p, default: []].append(e.path) } else { unknown.append(e.path) } }
        // Enough space? Big downloads are announced first (not while dragging files out: no dialog in the middle of a drag).
        do {
            let need = (unknown.isEmpty ? Array(assign.keys) : Array(byPart.keys)).reduce(Int64(0)) { $0 + (byPart[$1].map { Item.parse($0.d("content") ?? [:]).size } ?? 0) }
            if !(await confirmBigDownload(download: need, write: entries.reduce(Int64(0)) { $0 + $1.size }, ask: target == nil)) { okEnd = true; zipDl = nil; return }
        }
        var tempFids: [Int] = []
        defer { let t = tempFids; Task { await self.releaseTemp(t) } }
        // Entries without a known part (older uploads): look into the parts one after the other until everything is found.
        var learned: [String: Int] = [:]
        if !unknown.isEmpty {
            for p in byPart.keys.sorted() where !unknown.isEmpty {
                stageLabel = "Suche die Datei in ZIP-Teil \(p) von \(byPart.count)"; stageBase = 0; stageSpan = 0
                guard let lp = await fetch(p, total: byPart.count) else { error = "ZIP-Teil \(p) konnte nicht geladen werden."; return }
                let names = await Self.zipNames(lp)
                let hit = unknown.filter { names.contains($0) }
                if !hit.isEmpty { assign[p, default: []] += hit; hit.forEach { learned[$0] = p }; unknown.removeAll { names.contains($0) } }
            }
            if !unknown.isEmpty { error = "\(unknown.count) Datei(en) wurden in keinem ZIP-Teil gefunden."; return }
        }
        var extracted: [URL] = []
        let total = assign.count
        var step = 0
        stageLabel = ""
        for p in assign.keys.sorted() {
            step += 1
            stageBase = Double(step - 1) / Double(total); stageSpan = 1 / Double(total)
            if fetched[p] == nil { downloadingName = "ZIP-Teil \(p) laden (\(step)/\(total))" }
            guard let lp = await fetch(p, total: total) else { error = "ZIP-Teil \(p) konnte nicht geladen werden."; return }
            downloadingName = "Entpacke aus Teil \(p) …"
            zipDl = ZipDlState(phase: "Entpacke aus ZIP-Teil \(p) (\(step) von \(total))", fraction: Double(step - 1) / Double(total) + 0.9 / Double(total))
            let names = assign[p] ?? []
            var ok = true
            for chunk in stride(from: 0, to: names.count, by: 150) {
                let part = names[chunk..<min(chunk + 150, names.count)].map { Self.globEscape($0) }
                let status: Int32 = await Task.detached {
                    let pr = Process()
                    pr.executableURL = URL(fileURLWithPath: "/usr/bin/unzip")
                    pr.arguments = ["-o", "-q", lp] + part + ["-d", dest.path]
                    pr.standardOutput = FileHandle.nullDevice; pr.standardError = FileHandle.nullDevice
                    do { try pr.run() } catch { return -1 }
                    pr.waitUntilExit()
                    return pr.terminationStatus
                }.value
                if status > 1 { ok = false }
            }
            if !ok { error = "Entpacken aus Teil \(p) ist fehlgeschlagen."; return }
            extracted += names.map { dest.appendingPathComponent($0) }
        }
        // remember what was learned about older ZIPs, so the next download needs no searching
        if !learned.isEmpty {
            let file = zipIndexFileURL(chatId: view.item.chatId, key: view.title)
            if let d = try? Data(contentsOf: file), var list = try? JSONDecoder().decode([ZipEntry].self, from: d) {
                for i in list.indices { if let p = learned[list[i].path] { list[i].part = p } }
                if let out = try? JSONEncoder().encode(list) { try? out.write(to: file) }
            }
        }
        let existing = extracted.filter { fm.fileExists(atPath: $0.path) }
        okEnd = true
        lastZipExtracted = existing
        if target != nil { zipDl = nil; return }
        zipDl = ZipDlState(phase: "\(existing.count) Datei(en) in Downloads/\(safe) gespeichert", fraction: 1, finished: true)
        NSWorkspace.shared.activateFileViewerSelecting(existing.isEmpty ? [dest] : (existing.count == 1 ? existing : [dest]))
    }
}
