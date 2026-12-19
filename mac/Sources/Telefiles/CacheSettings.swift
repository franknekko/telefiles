import Foundation
import SwiftUI
import AppKit

/// Where downloaded files live and how long / how much of them is kept (like Telegram's "Storage Usage" on mobile).
enum CacheSettings {
    static let dirKey = "telefiles.cacheDir"
    static let limitKey = "cacheLimitGB"     // 0 = unlimited
    static let keepKey = "cacheKeepDays"     // 0 = forever
    static let bigKeepKey = "cacheBigKeepDays"   // for files over bigLimit; 0 = same as all others
    static let bigLimit: Int64 = 100_000_000
    static let bigKeepChoices: [(days: Int, label: String)] = [(1, "1 Tag"), (2, "2 Tage"), (3, "3 Tage"), (0, "Wie andere Dateien")]
    static var bigKeepDays: Int { UserDefaults.standard.object(forKey: bigKeepKey) == nil ? 1 : UserDefaults.standard.integer(forKey: bigKeepKey) }

    /// Removes big cached files (over 100 MB) once they are older than the chosen time. Younger than 10 minutes is never touched.
    static func trimBigFiles() {
        let days = bigKeepDays
        guard days > 0 else { return }
        let fm = FileManager.default
        let cutoff = Date().addingTimeInterval(-Double(max(days, 0)) * 86_400)
        for sub in ["documents", "videos", "video_notes", "animations", "audio", "voice", "music"] {
            let dir = directory.appendingPathComponent(sub, isDirectory: true)
            for u in (try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.fileSizeKey, .contentModificationDateKey, .contentAccessDateKey])) ?? [] {
                let v = try? u.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey, .contentAccessDateKey])
                guard let size = v?.fileSize, Int64(size) > bigLimit, let m = v?.contentModificationDate else { continue }
                let last = max(m, v?.contentAccessDate ?? m)
                if last < cutoff, Date().timeIntervalSince(m) > 600 { try? fm.removeItem(at: u) }
            }
        }
    }

    static let limitChoices: [(gb: Int, label: String)] = [
        (1, "1 GB"), (2, "2 GB"), (5, "5 GB"), (10, "10 GB"), (20, "20 GB"), (50, "50 GB"), (0, "Unbegrenzt"),
    ]
    static let keepChoices: [(days: Int, label: String)] = [
        (1, "1 Tag"), (3, "3 Tage"), (7, "1 Woche"), (30, "1 Monat"), (0, "Immer"),
    ]

    /// Default: ~/Documents/Telefiles/Cache
    static var directory: URL {
        if let p = UserDefaults.standard.string(forKey: dirKey), !p.isEmpty, p != oldDefault.path { return URL(fileURLWithPath: p, isDirectory: true) }
        return FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("Telefiles/Cache", isDirectory: true)
    }
    /// The cache used to live in Downloads; it moves to Documents once (before the database opens).
    static var oldDefault: URL { FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0].appendingPathComponent("Telefiles", isDirectory: true) }

    static func ensureDirectory() -> String {
        let d = directory
        let fm = FileManager.default
        if d.path != oldDefault.path, fm.fileExists(atPath: oldDefault.appendingPathComponent("documents").path) || fm.fileExists(atPath: oldDefault.appendingPathComponent("temp").path),
           !fm.fileExists(atPath: d.path) {
            try? fm.createDirectory(at: d.deletingLastPathComponent(), withIntermediateDirectories: true)
            try? fm.moveItem(at: oldDefault, to: d)
        }
        try? fm.createDirectory(at: d, withIntermediateDirectories: true)
        return d.path
    }

    static var limitGB: Int {
        UserDefaults.standard.object(forKey: limitKey) == nil ? 5 : UserDefaults.standard.integer(forKey: limitKey)
    }
    static var keepDays: Int {
        UserDefaults.standard.object(forKey: keepKey) == nil ? 7 : UserDefaults.standard.integer(forKey: keepKey)
    }
}

struct StorageUsage {
    var total: Int64 = 0
    var byType: [(label: String, size: Int64)] = []
}

struct SettingsView: View {
    @ObservedObject var library: Library
    @AppStorage(CacheSettings.limitKey) private var limitGB = 5
    @AppStorage(CacheSettings.keepKey) private var keepDays = 7
    @AppStorage(CacheSettings.bigKeepKey) private var bigKeepDays = 1
    @State private var usage: StorageUsage?
    @State private var confirmClear = false
    @ObservedObject private var direct = Direct.shared
    @AppStorage("telefiles.direct") private var directOn = true
    @State private var working = false
    @State private var dirPath = CacheSettings.directory.path

    var body: some View {
        Form {
            Section("Kanäle") {
                TranslatePicker()
                Text("Beiträge auf Russisch erscheinen in der gewählten Sprache – andere Sprachen bleiben, wie sie sind.").font(.caption).foregroundStyle(.secondary)
            }
            Section("Direkt senden") {
                Toggle("Dateien direkt zwischen meinen Geräten senden (im selben WLAN)", isOn: $directOn)
                Text(directOn ? (direct.peers > 0 ? "Verbunden mit \(direct.peers) Gerät(en). Eine Datei, die du in einen Ordner legst, der auf dem anderen Gerät offline ist, geht gleichzeitig direkt dorthin und zu Telegram."
                                                  : "Kein anderes Gerät im Netz gefunden. Beide Geräte brauchen diese Version, dasselbe Konto und dasselbe WLAN.")
                                 : "Aus: Dateien gehen nur über Telegram. Gilt nach einem Neustart der App.").font(.caption).foregroundStyle(.secondary)
                if let st = direct.status { Text(st).font(.caption) }
            }
            Section("Speicherort") {
                Text(dirPath).font(.callout).textSelection(.enabled).foregroundStyle(.secondary)
                HStack {
                    Button("Im Finder zeigen") {
                        _ = CacheSettings.ensureDirectory()
                        NSWorkspace.shared.activateFileViewerSelecting([CacheSettings.directory])
                    }
                    Button("Ändern…") { chooseFolder() }
                }
                Text("Eine neue Wahl gilt nach einem Neustart der App für neue Downloads.").font(.caption).foregroundStyle(.secondary)
            }
            Section("Aufbewahrung") {
                Picker("Dateien behalten", selection: $keepDays) {
                    ForEach(CacheSettings.keepChoices, id: \.days) { Text($0.label).tag($0.days) }
                }
                Picker("Große Dateien (über 100 MB)", selection: $bigKeepDays) {
                    ForEach(CacheSettings.bigKeepChoices, id: \.days) { Text($0.label).tag($0.days) }
                }
                Picker("Maximale Cache-Größe", selection: $limitGB) {
                    ForEach(CacheSettings.limitChoices, id: \.gb) { Text($0.label).tag($0.gb) }
                }
                Text("Ältere oder überzählige Dateien werden automatisch gelöscht. In Telegram bleiben sie erhalten und werden bei Bedarf neu geladen.")
                    .font(.caption).foregroundStyle(.secondary)
            }
            Section("Belegter Speicher") {
                if let usage {
                    LabeledContent("Gesamt", value: ByteCountFormatter.string(fromByteCount: usage.total, countStyle: .file))
                    ForEach(usage.byType, id: \.label) { row in
                        LabeledContent(row.label, value: ByteCountFormatter.string(fromByteCount: row.size, countStyle: .file))
                    }
                } else {
                    ProgressView().controlSize(.small)
                }
                HStack {
                    Button("Cache leeren…", role: .destructive) { confirmClear = true }
                    if working { ProgressView().controlSize(.small) }
                }
            }
        }
        .formStyle(.grouped)
        .frame(width: 480)
        .padding(.vertical, 8)
        .task { await refresh() }
        .onChange(of: limitGB) { run { await library.optimizeCache() } }
        .onChange(of: keepDays) { run { await library.optimizeCache() } }
        .onChange(of: bigKeepDays) { run { await library.optimizeCache() } }
        .confirmationDialog("Gesamten Cache leeren?", isPresented: $confirmClear) {
            Button("Cache leeren", role: .destructive) { run { await library.optimizeCache(clearAll: true) } }
            Button("Abbrechen", role: .cancel) {}
        } message: { Text("Alle heruntergeladenen Dateien werden von diesem Mac gelöscht. In Telegram bleibt alles erhalten.") }
    }

    private func run(_ work: @escaping () async -> Void) {
        working = true
        Task { await work(); await refresh(); working = false }
    }

    private func refresh() async { usage = await library.storageUsage() }

    private func chooseFolder() {
        let p = NSOpenPanel()
        p.canChooseDirectories = true; p.canChooseFiles = false; p.canCreateDirectories = true
        p.message = "Ordner für heruntergeladene Dateien wählen"
        if p.runModal() == .OK, let url = p.url {
            UserDefaults.standard.set(url.path, forKey: CacheSettings.dirKey)
            dirPath = url.path
        }
    }
}
