import AppKit

/// Big downloads: look at the free space first, ask before loading many GB, and remove the temporary parts afterwards.
extension Library {
    /// Free bytes on the volume of [url]. External drives (exFAT, NTFS, ...) report 0 for the "important usage" value, so the plain value counts too.
    static func freeBytes(_ url: URL) -> Int64 {
        let v = try? url.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey, .volumeAvailableCapacityKey])
        let a = v?.volumeAvailableCapacityForImportantUsage ?? 0
        let b = Int64(v?.volumeAvailableCapacity ?? 0)
        let best = max(a, b)
        return best > 0 ? best : (v == nil ? Int64.max : 0)
    }
    /// Work folder on a drive: visible in the Finder ("Telefiles-Arbeit"); an older hidden one (".Telefiles-Arbeit") is renamed.
    static func workRoot(on vol: URL) -> URL {
        let fm = FileManager.default
        let new = vol.appendingPathComponent("Telefiles-Arbeit", isDirectory: true)
        let old = vol.appendingPathComponent(".Telefiles-Arbeit", isDirectory: true)
        if fm.fileExists(atPath: old.path), !fm.fileExists(atPath: new.path) { try? fm.moveItem(at: old, to: new) }
        return new
    }
    func freeSpace() -> Int64 { Self.freeBytes(CacheSettings.directory) }

    /// `download`: bytes loaded from Telegram into the cache; `write`: bytes written to disk by the job.
    /// Returns false when there is not enough space (then an explanation is shown) or when the user declines.
    func confirmBigDownload(download: Int64, write: Int64, ask: Bool = true) async -> Bool {
        let free = freeSpace()
        let fmt = { (b: Int64) in ByteCountFormatter.string(fromByteCount: b, countStyle: .file) }
        if download + write + 300_000_000 > free {
            let a = NSAlert()
            a.messageText = "Nicht genug Speicherplatz"
            a.informativeText = "Dafür müssen \(fmt(download)) geladen und \(fmt(write)) gespeichert werden. Auf diesem Mac sind aber nur \(fmt(free)) frei.\n\nBitte schaffe Platz (zum Beispiel Cache leeren in den Einstellungen) und versuche es noch einmal."
            a.addButton(withTitle: "OK")
            a.runModal()
            return false
        }
        guard ask, download >= 500_000_000 else { return true }
        let secs = Double(download) / ZipRates.download
        let a = NSAlert()
        a.messageText = "Große Datei laden?"
        a.informativeText = "Es werden \(fmt(download)) aus Telegram geladen, das dauert \(ZipRates.format(secs)).\n\nFrei auf diesem Mac: \(fmt(free)). Das Cache-Limit gilt dafür nicht: Die geladenen Teile liegen nur für diese Aktion auf dem Mac und werden danach automatisch gelöscht, der Platz wird wieder frei. Es bleiben nur die entpackten Dateien.\n\nBitte lass die App geöffnet, bis es fertig ist."
        a.addButton(withTitle: "Laden")
        a.addButton(withTitle: "Abbrechen")
        return a.runModal() == .alertFirstButtonReturn
    }

    func wasLocal(_ fid: Int) async -> Bool {
        await client.call(["@type": "getFile", "file_id": fid]).d("local")?["is_downloading_completed"] as? Bool == true
    }

    /// Deletes temporary downloads from the cache again so the space is free right after the job.
    func releaseTemp(_ fids: [Int]) async {
        for f in fids { _ = await client.call(["@type": "deleteFile", "file_id": f]) }
    }
}

extension Library {
    static let extWorkKey = "telefiles.extWorkRoots"

    /// Not enough room on the Mac for unpacking and packing: look at the other connected drives and let the user pick one.
    /// Returns the work folder root on that drive, or nil (explained or cancelled).
    func chooseWorkVolume(for c: ZipCandidate) -> URL? {
        let fmt = { (b: Int64) in ByteCountFormatter.string(fromByteCount: b, countStyle: .file) }
        let main = freeSpace()
        let needHere = c.size + 200_000_000                          // the downloaded parts stay in the app's cache
        let needThere = c.size * 3 + 200_000_000                      // copy of the parts + unpacked files + new ZIPs
        let total = c.size * 3 + 200_000_000
        let cacheVolume = try? CacheSettings.directory.resourceValues(forKeys: [.volumeURLKey]).volume
        let keys: [URLResourceKey] = [.volumeNameKey, .volumeURLKey, .volumeAvailableCapacityForImportantUsageKey, .volumeIsReadOnlyKey]
        var options: [(name: String, free: Int64, url: URL)] = []
        for u in FileManager.default.mountedVolumeURLs(includingResourceValuesForKeys: keys, options: [.skipHiddenVolumes]) ?? [] {
            guard let v = try? u.resourceValues(forKeys: Set(keys)), v.volumeIsReadOnly != true else { continue }
            if let cv = cacheVolume, v.volume == cv { continue }
            let free = Self.freeBytes(u)
            if free >= needThere { options.append((v.volumeName ?? u.lastPathComponent, free, u)) }
        }
        options.sort { $0.free > $1.free }
        if main < needHere || options.isEmpty {
            let a = NSAlert()
            a.alertStyle = .warning
            a.messageText = "Zu wenig Speicherplatz für „\(c.key)“"
            a.informativeText = main < needHere
                ? "Schon zum Herunterladen der ZIP (\(fmt(c.size))) ist auf diesem Mac zu wenig frei (\(fmt(main))). Du kannst den Cache-Ordner in den Einstellungen auf ein anderes Laufwerk legen oder Platz schaffen."
                : "Für das Entpacken und neu Verpacken braucht es etwa \(fmt(total)), auf diesem Mac sind \(fmt(main)) frei. Auch auf keinem angeschlossenen Laufwerk ist genug frei (nötig: \(fmt(needThere)))."
            a.addButton(withTitle: "OK")
            a.runModal()
            return nil
        }
        let a = NSAlert()
        a.messageText = "Zu wenig Platz auf diesem Mac"
        a.informativeText = "Für „\(c.key)“ (\(fmt(c.size))) braucht es etwa \(fmt(total)), frei sind \(fmt(main)).\n\nDie ZIP kann auf einem anderen Laufwerk entpackt, neu gepackt und hochgeladen werden. Danach wird dort alles automatisch wieder gelöscht, der Platz wird frei. Die alten Dateien kommen erst nach dem erfolgreichen Hochladen in den Papierkorb.\n\nBitte lass das Laufwerk angeschlossen und die App geöffnet, bis es fertig ist."
        let shown = Array(options.prefix(3))
        for o in shown { a.addButton(withTitle: "Auf „\(o.name)“ arbeiten (\(fmt(o.free)) frei)") }
        a.addButton(withTitle: "Abbrechen")
        let r = a.runModal().rawValue - NSApplication.ModalResponse.alertFirstButtonReturn.rawValue
        guard r >= 0, r < shown.count else { return nil }
        let root = Self.workRoot(on: shown[r].url)
        try? FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        var known = UserDefaults.standard.stringArray(forKey: Self.extWorkKey) ?? []
        if !known.contains(root.path) { known.append(root.path); UserDefaults.standard.set(known, forKey: Self.extWorkKey) }
        return root
    }

    /// Leftovers of an interrupted job on external drives.
    func cleanExternalWork() {
        let fm = FileManager.default
        for p in UserDefaults.standard.stringArray(forKey: Self.extWorkKey) ?? [] {
            for d in (try? fm.contentsOfDirectory(at: URL(fileURLWithPath: p), includingPropertiesForKeys: nil)) ?? [] where d.lastPathComponent.hasPrefix("optimize-") && !isRegisteredWorkDir(d) {
                // older folders of earlier versions are kept for two weeks: they may hold parts that were already downloaded
                if let m = (try? d.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate, Date().timeIntervalSince(m) > 14 * 86400 { try? fm.removeItem(at: d) }
            }
        }
    }
}


/// Work folders of ZIP optimizations are kept when a job is interrupted, so a restart continues with the parts that are already there.
extension Library {
    static let workDirsKey = "telefiles.zipWorkDirs"
    var zipWorkDirs: [String: String] {
        get { (UserDefaults.standard.dictionary(forKey: Self.workDirsKey) as? [String: String]) ?? [:] }
        set { UserDefaults.standard.set(newValue, forKey: Self.workDirsKey) }
    }
    static func stableName(_ s: String) -> String {
        var h: UInt64 = 5381
        for b in s.utf8 { h = (h &* 33) &+ UInt64(b) }
        return String(h, radix: 36)
    }
    /// True for work folders that belong to a job that may still continue (not older than two weeks).
    func isRegisteredWorkDir(_ url: URL) -> Bool {
        zipWorkDirs.values.contains(url.path)
    }
    /// Forgets work folders that are gone or older than two weeks (and deletes the old ones).
    func pruneWorkDirs() {
        let fm = FileManager.default
        var d = zipWorkDirs
        for (id, p) in d {
            let u = URL(fileURLWithPath: p)
            guard fm.fileExists(atPath: p) else { d[id] = nil; continue }
            let m = (try? u.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate ?? Date()
            if Date().timeIntervalSince(m) > 14 * 86400 { try? fm.removeItem(at: u); d[id] = nil }
        }
        zipWorkDirs = d
    }
}

extension Library {
    /// After a job: a finished one removes its folder; an interrupted or failed one keeps the downloaded parts ("in") for the next run.
    func finishWorkDir(_ work: URL, id: String, done: Bool) {
        let fm = FileManager.default
        if done { try? fm.removeItem(at: work); zipWorkDirs[id] = nil; return }
        for n in ["un", "pack", "zips"] { try? fm.removeItem(at: work.appendingPathComponent(n)) }
    }
}

extension Library {
    /// A work folder from an earlier run (also from before the registry existed) that already holds parts of this ZIP.
    func findAdoptableWork(for c: ZipCandidate) -> URL? {
        let fm = FileManager.default
        let parts = c.messages.map { Item.parse($0.d("content") ?? [:]) }
        var roots = (UserDefaults.standard.stringArray(forKey: Self.extWorkKey) ?? []).map { URL(fileURLWithPath: $0) }
        roots.append(CacheSettings.directory)
        for r in roots {
            for d in (try? fm.contentsOfDirectory(at: r, includingPropertiesForKeys: nil)) ?? [] where d.lastPathComponent.hasPrefix("optimize-") && !d.lastPathComponent.hasSuffix("-pre") {
                if zipWorkDirs.values.contains(d.path) { continue }
                let inDir = d.appendingPathComponent("in")
                let hit = parts.contains { p in
                    guard let n = p.name, p.size > 0, let sz = (try? fm.attributesOfItem(atPath: inDir.appendingPathComponent(n).path))?[.size] as? Int64 else { return false }
                    return sz == p.size
                }
                if hit { return d }
            }
        }
        return nil
    }
}
