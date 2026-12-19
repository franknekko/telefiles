import Foundation
import Network
import SwiftUI
import AppKit
import UniformTypeIdentifiers
import AVFoundation

struct Folder: Identifiable, Hashable {
    let id: Int64            // TDLib chat id
    var title: String
    var isSaved = false
}

/// A folder with its subfolders, for the sidebar tree.
/// Progress of the offline copy of one folder.
struct OfflineState {
    var done = 0
    var total = 0
    var syncing = false
    var modified = 0     // files changed on this Mac; they are kept and not overwritten
    var failed = 0
    var message: String?   // why the last step failed (shown as tooltip and in the status bar)
}

private struct OfflineEntry: Codable { var name: String; var size: Int64; var mtime: Double; var localSize: Int64 }
private struct OfflineManifest: Codable { var files: [String: OfflineEntry] = [:]; var large: [String: Bool]? }

struct FolderNode: Identifiable {
    let folder: Folder
    var children: [FolderNode]?
    var id: Int64 { folder.id }
}

/// Progress of creating ZIP files (shown in the bar at the bottom).
struct PackProgress {
    var name: String
    var total: Int64
    var done: Int64 = 0
    var start = Date()
}

/// Progress of downloading single files out of a ZIP.
struct ZipDlState { var phase: String; var fraction: Double?; var finished = false; var failed = false }

/// One file inside a ZIP, as stored in the index.
struct PackedStash { let zips: [URL]; let entries: [ZipEntry] }

struct ZipEntry: Codable { let path: String; let size: Int64; var part: Int? = nil }

/// A browsable (read-only) view of a ZIP's content.
struct ZipView: Identifiable { let id = UUID(); let title: String; let entries: [ZipEntry]; let item: Item; let parts: Int; let hasIndex: Bool }

/// Counts bytes of files that zip reports as added (thread safe enough for a progress display).
final class PackCounter: @unchecked Sendable { var bytes: Int64 = 0; var buffer = "" }

/// What the info window (⌘I) shows.
enum InfoTarget: Identifiable {
    case item(Item), folder(Folder)
    var id: String {
        switch self { case .item(let i): return "i\(i.id)"; case .folder(let f): return "f\(f.id)" }
    }
}

/// What the rename dialog is currently renaming.
struct RenameTarget: Identifiable {
    enum Kind { case item(Item), folder(Folder) }
    let kind: Kind
    let currentName: String
    var id: String {
        switch kind { case .item(let i): return "i\(i.id)"; case .folder(let f): return "f\(f.id)" }
    }
}

/// A file that is waiting for its turn (uploads run one after the other).
struct WaitingUpload: Equatable { let path: String; let name: String; let size: Int64 }

struct Upload: Identifiable {
    let id: Int64            // temporary message id
    let name: String
    let fileId: Int
    let chatId: Int64
    var size: Int64
    var uploaded: Int64 = 0
    var failure: String?
    var path: String? = nil   // the file on this Mac (it can be opened while it is being sent)
    var progress: Double { size > 0 ? min(1, Double(uploaded) / Double(size)) : 0 }
}

/// Folders (Saved Messages + marked channels) and their items.
@MainActor
final class Library: ObservableObject {
    private var pullObserver = false
    var lastPull = Date.distantPast
    static let marker = "[telefiles-folder]"
    /// Folders created with the Telegram Drive app are channels with this marker and a " [TD]" title suffix.
    static let legacyMarker = "[telegram-drive-folder]"

    @Published var folders: [Folder] = [] { didSet { Task { @MainActor in self.storeTree() } } }
    /// "Kanäle" is shown instead of a folder.
    @Published var showFeed = false
    /// "Chats" is shown instead of a folder.
    @Published var showChats = false
    /// The YouTube feed is shown instead of a folder.
    @Published var showYouTube = false
    /// A click on a folder in the sidebar: it is the one selected and shown (also when "Kanäle" was open).
    func selectInSidebar(_ f: Folder) {
        if showFeed || showChats || showYouTube { MacTabs.shared.openFirst() }     // folders open in the files tab
        showFeed = false; showChats = false; showYouTube = false
        if sidebarSel != [f.id] { sidebarSel = [f.id] }
        if selected?.id != f.id { selected = f }
    }
    @Published var selected: Folder? {
        didSet {
            if selected?.id != oldValue?.id {
                AppLog.write("Ordner: \(selected?.title ?? "–")")
                selection = []; searchText = ""; searchEverywhere = false
                // An opened chat makes TDLib fetch its newest messages from Telegram right away.
                if let o = oldValue { client.send(["@type": "closeChat", "chat_id": o.id]) }
                if let n = selected { client.send(["@type": "openChat", "chat_id": n.id]) }
                startPollLoop()
            }
        }
    }
    @Published var selection = Set<String>() {         // ids of selected rows in the list
        didSet { if selection != oldValue { schedulePreview(); prefetchSelected() } }
    }
    /// A clicked file is loaded in the background (not on a hotspot): small files (up to 40 MB) whole, so dragged into
    /// another app a moment later they are handed over at once; of a larger video or audio only the first 40 MB, so it starts
    /// playing at once. Other large files are not loaded.
    private var prefetchTask: Task<Void, Never>?
    static let prefetchLimit: Int64 = 40_000_000
    private func prefetchSelected() {
        prefetchTask?.cancel()
        guard selection.count <= 3, !expensiveNet, !offlineNow else { return }
        let picked = visibleRows.filter { selection.contains($0.id) }.compactMap(\.item)
            .filter { $0.messages.count == 1 && $0.size > 0 && ($0.size <= Self.prefetchLimit || $0.stream != nil) }
        guard !picked.isEmpty else { return }
        prefetchTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 400_000_000)
            for it in picked {
                guard let self, !Task.isCancelled, let fid = it.mainFileId, self.knownLocalPath(fid) == nil else { continue }
                if it.size <= Self.prefetchLimit { _ = await self.path(forFile: fid) }
                else { self.client.send(["@type": "downloadFile", "file_id": fid, "priority": 1, "offset": 0, "limit": Self.prefetchLimit, "synchronous": false]) }
            }
        }
    }
    /// The side panel follows the selection (posts only; videos start only on request).
    @Published var showFolderSheet = false
    /// Folders with other administrators ("shared"), remembered between launches.
    @Published var sharedIds: Set<Int64> = Set(((UserDefaults.standard.array(forKey: "telefiles.shared") as? [Int]) ?? []).map { Int64($0) })
    /// Rewrite styles offered by Telegram (name, title), filled from updateTextCompositionStyles.
    @Published var aiStyles: [(name: String, title: String)] = []
    @Published var autoPreview: Bool = (UserDefaults.standard.object(forKey: "telefiles.autoPreview") as? Bool) ?? true {
        didSet { UserDefaults.standard.set(autoPreview, forKey: "telefiles.autoPreview") }
    }
    private var previewToken = 0
    /// Expanded sidebar entries (Saved Messages starts expanded).
    @Published var expanded: Set<Int64> = Set(((UserDefaults.standard.array(forKey: "telefiles.expanded") as? [Int]) ?? []).map { Int64($0) }) {
        didSet { UserDefaults.standard.set(expanded.map { Int($0) }, forKey: "telefiles.expanded") }
    }

    private var movingPreview = false
    func schedulePreview() {
        previewToken += 1
        let token = previewToken
        let fromMove = movingPreview
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: 150_000_000)   // skip rows flying by while arrow keys are held
            guard let self, token == self.previewToken else { return }
            let rows = self.selectedRows
            guard rows.count == 1, let item = rows[0].item else { return }
            if QuickLook.shared.isVisible || PostPanel.shared.isVisible || PlayerWindowController.isOpen {   // a large preview is open: it follows a click on another file
                if !fromMove {
                    if item.kind == .post { QuickLook.shared.hide() } else { PostPanel.shared.hide() }
                    self.quickLook([item], toggle: false)
                }
                return
            }
            if self.autoPreview || self.postToShow != nil { self.postToShow = item }
        }
    }

    func togglePreview() {
        if autoPreview || postToShow != nil { autoPreview = false; postToShow = nil }
        else { autoPreview = true; schedulePreview() }
    }
    var visibleRows: [Row] = []                       // kept up to date by the list view
    @Published var searchText = "" { didSet { scheduleSearch(); if oldValue != searchText { scrollListToTop() } } }
    /// Searching inside a folder looks only there and below it; removing the folder chip in the search field searches everything.
    @Published var searchEverywhere = false { didSet { if oldValue != searchEverywhere { scheduleSearch() } } }
    /// The folder the search is limited to (nil: everywhere).
    var searchRoot: Folder? { guard let s = selected, !s.isSaved, s.id != trashChatId(), !searchEverywhere, !showChats, !showFeed else { return nil }; return s }
    @Published var suggestions: [Suggestion] = []
    let searchIndex = SearchIndex()
    var indexing = false
    var snapshotLoop: Task<Void, Never>?
    /// Results of searching the current folder and everything below it (filled a moment after typing).
    @Published var searchHits: [Item] = [] { didSet { DragStore.shared.put(searchHits) } }
    @Published var searching = false
    private var searchTask: Task<Void, Never>?
    var searchSignature: String { "\(typeFilter)|\(searchText)|\(searchHits.count)|\(searchHits.first?.id ?? "")|\(pendingRevision)" }
    /// Files and folders of a linked Mac folder that are not in Telegram yet; shown half transparent until they are uploaded.
    struct GhostFile { let name: String; let size: Int64; let date: Date; var path: String? = nil; var note: String? = nil }
    @Published var pendingRevision = 0
    @Published var sidebarSel: Set<Int64> = []
    @Published private(set) var createBlockedUntil: Date? = { let t = UserDefaults.standard.double(forKey: "telefiles.createBlocked"); return t > Date().timeIntervalSince1970 ? Date(timeIntervalSince1970: t) : nil }()
    private static let skippedDirs: Set<String> = ["node_modules", ".git", "build", "dist", "target", "venv", ".venv", "__pycache__", "Pods", "DerivedData", ".build", ".gradle"]
    private(set) var pendingFiles: [Int64: [GhostFile]] = [:]
    private(set) var pendingDirs: [Int64: [String]] = [:]
    private func setPending(files: [GhostFile]?, dirs: [String]?, for id: Int64) {
        if let files { if files.isEmpty { pendingFiles[id] = nil } else { pendingFiles[id] = files } }
        if let dirs { if dirs.isEmpty { pendingDirs[id] = nil } else { pendingDirs[id] = dirs } }
        pendingRevision += 1
    }
    /// A file that arrived directly from another device and whose Telegram message is still on its way: shown half transparent.
    func directGhost(_ chat: Int64, name: String, size: Int64, add: Bool, path: String? = nil, note: String? = nil) {
        var g = pendingFiles[chat] ?? []
        let date = g.first { $0.name == name }?.date ?? Date()
        g.removeAll { $0.name == name }
        if add { g.append(GhostFile(name: name, size: size, date: date, path: path, note: note)) }
        setPending(files: g, dirs: nil, for: chat)
    }
    @Published var pendingDelete: [Item]?
    @Published var serviceMessageIds: [Int64] = []     // system messages ("Livestream gestartet", ...) in the open folder
    @Published var confirmCleanup = false
    @Published var inlineRename: String?          // id of the row being renamed in place ("f<chat>" / "i<item>")
    @Published var renameDraft = ""
    @Published var pendingFolderDelete: Folder?
    @Published var shareTarget: Folder?
    /// While a ZIP is optimized on an external drive: where packed ZIPs are written (not the Mac).
    var zipUploadTmp: URL?
    /// After a restore: where the entry landed, with a way to go there.
    @Published var restoredNote: (text: String, target: Folder)?
    @Published var infoTarget: InfoTarget?
    @Published var showNewFolder = false
    @Published var newFolderParent: Int64?
    @Published var items: [Item] = [] { didSet { DragStore.shared.put(items); if let f = selected, autoTrashOn(f.id) { Task { await trashHeard() } } } }
    @Published var loading = false
    /// No connection to Telegram right now.
    @Published var offlineNow = false
    /// The Mac is online through a phone's hotspot or in Low Data Mode (like mobile data on the phone): nothing loads by itself then –
    /// no previews, offline copies, feed or sync; what you open yourself still loads.
    @Published var expensiveNet = false
    private var netMonitor: NWPathMonitor?
    func watchNetwork() {
        if netMonitor != nil { return }
        let m = NWPathMonitor(); netMonitor = m
        m.pathUpdateHandler = { path in
            let exp = path.isExpensive || path.isConstrained
            let net = path.usesInterfaceType(.wifi) || path.usesInterfaceType(.wiredEthernet) ? "networkTypeWiFi" : (path.usesInterfaceType(.cellular) ? "networkTypeMobile" : "networkTypeOther")
            Task { @MainActor in
                let lib = Library.shared
                // TDLib adapts its connections to the kind of network (like Telegram X does)
                if path.status == .satisfied { lib.client.send(["@type": "setNetworkType", "type": ["@type": net]]) }
                if lib.expensiveNet == exp { return }
                lib.expensiveNet = exp
                AppLog.write(exp ? "Teure Verbindung (Hotspot / Datensparmodus): nichts lädt von selbst" : "Normale Verbindung: Automatisches läuft wieder")
                if !exp { lib.requestOfflineSync(after: 2); Task { await OfflineFiles.shared.sync(); await Listening.shared.push() } }
            }
        }
        m.start(queue: DispatchQueue(label: "telefiles.net"))
    }
    /// The file only if it is already on this Mac (for previews on an expensive connection).
    func localPath(forFile id: Int) async -> String? {
        if let p = filePaths[id], FileManager.default.fileExists(atPath: p) { return p }
        if let p = await OfflineFiles.shared.pathFor(id) { return p }
        let g = await client.call(["@type": "getFile", "file_id": id])
        guard let l = g.d("local"), l["is_downloading_completed"] as? Bool == true, let p = l.s("path"), FileManager.default.fileExists(atPath: p) else { return nil }
        return p
    }
    @Published var error: String? { didSet { if let e = error { AppLog.write("Fehler: \(e)") } } }
    @Published var packing: PackProgress?
    /// A video that is being made smaller so it fits Telegram's limit (name, 0…1).
    @Published var shrinking: (name: String, progress: Double)?
    /// The answer for too big files, kept for the rest of a folder ("für alle weiteren").
    private var bigDecision: NSApplication.ModalResponse?
    @Published var zipView: ZipView?
    @Published var zipCandidates: [ZipCandidate] = []
    @Published var typeFilter = "all"
    @Published var zipDl: ZipDlState?
    @Published var fileFractions: [Int: Double] = [:]
    var lastZipExtracted: [URL] = []
    @Published var zipScanning = false
    /// Where each copy in the Papierkorb came from (trash message id -> original folder); synced through the settings channel.
    var trashOrigins: [Int64: Int64] = {
        var m: [Int64: Int64] = [:]
        for (k, v) in (UserDefaults.standard.dictionary(forKey: "telefiles.trashOrigins") as? [String: String]) ?? [:] { if let a = Int64(k), let b = Int64(v) { m[a] = b } }
        return m
    }()
    var pendingTrashOrigin: [Int64: Int64] = [:]
    var trashMapTask: Task<Void, Never>?
    var zipLiveKeys: Set<String> = []
    var zipTrashKeys: Set<String> = []
    var zipTrashComplete = false
    var zipScannedChats: Set<Int64> = []
    var zipAutoIndexing = false
    var zipAutoFailed: Set<String> = []
    @Published var zipDone: Set<String> = []
    @Published var zipOpt: ZipOptState?
    @Published var showZipOptimizer = false
    /// The ZIP archives "Zu einem Archiv zusammenführen" asks about.
    @Published var mergeAsk: [Item]?
    var zipOptCancel = false
    var zipPrefetchDownloaded: Set<String> = []
    var packedStash: [String: PackedStash] = [:]
    @Published var zipQueue: [String] = []
    var zipWorkerRunning = false
    var zipAllRunning = false
    var zipFailedInRun: Set<String> = []
    var zipPrefetched: [String: Task<ZipPrepared?, Never>] = [:]
    @Published var zipPrefetching: [String: String] = [:]
    @Published var zipPrefetchProgress: [String: Double] = [:]
    var netBusy = false
    var netHeldByUpload = false
    var holdNetForUpload = false
    var lastUploadIds: [Int64] = []
    @Published var uploads: [Upload] = [] {
        didSet {
            // Keep totals of the current upload run (finished files still count) for the speed / time display.
            let newIds = Set(uploads.map(\.id))
            for u in oldValue where u.failure == nil && !newIds.contains(u.id) { uploadDone += max(u.size, u.uploaded); uploadDoneCount += 1 }
            if !oldValue.contains(where: { $0.failure == nil }) && uploads.contains(where: { $0.failure == nil }) && waiting.isEmpty && uploadDoneCount == 0 { uploadDone = 0; uploadStart = Date() }
        }
    }
    /// Files that wait for their turn: the bar counts them in (how many, how big), so percent and time left are for everything.
    @Published var waiting: [WaitingUpload] = [] {
        didSet {
            // a new run starts when nothing was going on
            if oldValue.isEmpty && !waiting.isEmpty && !uploads.contains(where: { $0.failure == nil }) { uploadDone = 0; uploadDoneCount = 0; uploadStart = Date() }
        }
    }
    @Published var uploadDoneCount = 0
    /// Puts files (also all files inside dropped folders) into the waiting list, so the bar knows the whole amount from the start.
    func enqueue(_ urls: [URL]) {
        var add: [WaitingUpload] = []
        func walk(_ u: URL) {
            let v = try? u.resourceValues(forKeys: [.isDirectoryKey, .fileSizeKey])
            if v?.isDirectory == true { let l = listDirectory(u); l.files.forEach(walk); l.dirs.forEach(walk); return }
            let size = Int64(v?.fileSize ?? 0)
            if size > 0, size <= Self.maxFileSize, !waiting.contains(where: { $0.path == u.path }), !add.contains(where: { $0.path == u.path }) { add.append(WaitingUpload(path: u.path, name: u.lastPathComponent, size: size)) }
        }
        urls.forEach(walk)
        if !add.isEmpty { waiting.append(contentsOf: add) }
    }
    var uploadDone: Int64 = 0
    var uploadStart = Date()
    @Published var postToShow: Item?
    @Published var playing: Item?
    @Published var renaming: RenameTarget?
    @Published var composing: ComposerModel?
    /// Folder hierarchy: child chat id -> parent chat id. It is stored where the user can see it on any device:
    /// every parent folder contains a post with links to its subfolders (one "📁 Name" link per line).
    @Published var parents: [Int64: Int64] = [:]

    var childOrder: [Int64: [Int64]] = [:]        // parent -> children in the order of the post
    private var hierarchyMsg: [Int64: Int64] = [:]        // folder -> id of its link post
    private var pendingHierarchy: [Int64: Int64] = [:]    // temporary message id -> folder
    private var folderLinks: [Int64: String] = [:]
    var myUserId: Int64 = 0
    private var savedId: Int64 { myUserId }
    private var triedOrigins = Set<Int64>()
    private var cleanedFolders = Set<Int64>()
    private var hashIndex: [String: Int64] = (UserDefaults.standard.dictionary(forKey: "telefiles.linkindex") as? [String: NSNumber])?.mapValues { $0.int64Value } ?? [:]
    private var floodUntil = Date.distantPast

    static func inviteHash(_ link: String) -> String? {
        guard let r = link.range(of: "/+") ?? link.range(of: "joinchat/") else { return nil }
        return String(link[r.upperBound...]).split(whereSeparator: { "/?#".contains($0) }).first.map(String.init)
    }

    /// Learns the invite links of all own channels locally, so resolving a link needs no (rate-limited) server check.
    private func buildLinkIndex(for ids: [Int64]) async {
        for id in ids {
            guard let sg = chats[id]?.d("type")?.i("supergroup_id") else { continue }
            let info = await client.call(["@type": "getSupergroupFullInfo", "supergroup_id": sg])
            if let h = info.d("invite_link")?.s("invite_link").flatMap(Self.inviteHash) { hashIndex[h] = id }
            if myUserId != 0 {
                let ex = await client.call(["@type": "getChatInviteLinks", "chat_id": id, "creator_user_id": myUserId,
                                            "is_revoked": false, "offset_date": 0, "offset_invite_link": "", "limit": 100])
                Self.debugLog("index \(displayTitle(chats[id] ?? [:])): primary=\(info.d("invite_link")?.s("invite_link") ?? "nil") links=\(ex.a("invite_links").count) \(ex.type == "error" ? (ex.s("message") ?? "") : "")")
                for l in ex.a("invite_links") { if let h = l.s("invite_link").flatMap(Self.inviteHash) { hashIndex[h] = id } }
            }
        }
        UserDefaults.standard.set(hashIndex.mapValues { NSNumber(value: $0) }, forKey: "telefiles.linkindex")
    }
    private var lastPostText: [Int64: String] = [:]
    private var pinnedHierarchy = Set<Int64>()     // folders whose link post is known to be pinned
    private var linkChat: [String: Int64] = [:]           // resolved link -> chat id
    private struct PendingPublish { var waiting: Set<Int64>; let chatId: Int64; let deleteIds: [Int64]; var name = ""; var newIds: [Int64] = [] }
    private var pendingPublishes: [PendingPublish] = []
    private var writeChain: Task<Void, Never>?
    private var supergroups: [Int64: JSON] = [:]      // supergroup id -> info (status etc.), filled by TDLib updates
    /// Folders the user chose to hide (they stay in Telegram, they just do not show up here).
    @Published var hidden: Set<Int64> = Set(((UserDefaults.standard.array(forKey: "telefiles.hidden") as? [Int]) ?? []).map { Int64($0) })
    /// Folders in the Papierkorb: id -> deletion time (epoch seconds). Hidden everywhere, restorable for 30 days, then really deleted.
    @Published var trashedFolders: [Int64: Int] = {
        var m: [Int64: Int] = [:]
        for e in (UserDefaults.standard.stringArray(forKey: "telefiles.trashedFolders") ?? []) {
            let p = e.split(separator: ":"); if p.count == 2, let a = Int64(p[0]), let b = Int(p[1]) { m[a] = b }
        }
        return m
    }()
    func saveTrashedFolders() { UserDefaults.standard.set(trashedFolders.map { "\($0.key):\($0.value)" }, forKey: "telefiles.trashedFolders") }
    /// Folder colors the user picked (index into `folderPalette`); other folders get a stable color from their id.
    @Published var folderColorIdx: [Int64: Int] = {
        var m: [Int64: Int] = [:]
        for e in (UserDefaults.standard.stringArray(forKey: "telefiles.folderColors") ?? []) {
            let p = e.split(separator: ":"); if p.count == 2, let a = Int64(p[0]), let b = Int(p[1]) { m[a] = b }
        }
        return m
    }()
    static let folderPalette: [(name: String, color: Color)] = [
        ("Blau", Color(red: 0.54, green: 0.71, blue: 0.97)), ("Lila", Color(red: 0.77, green: 0.54, blue: 0.98)),
        ("Grün", Color(red: 0.51, green: 0.79, blue: 0.58)), ("Rot", Color(red: 0.95, green: 0.55, blue: 0.51)),
        ("Gelb", Color(red: 0.99, green: 0.84, blue: 0.39)), ("Grau", Color(red: 0.74, green: 0.76, blue: 0.78)),
        ("Türkis", Color(red: 0.47, green: 0.85, blue: 0.93)), ("Orange", Color(red: 0.99, green: 0.65, blue: 0.36)),
        ("Rosa", Color(red: 0.96, green: 0.56, blue: 0.69)), ("Braun", Color(red: 0.63, green: 0.53, blue: 0.48))]
    /// A small filled circle in the folder color, for menu items (menus ignore tinted SF Symbols, but show real images).
    static func colorDot(_ index: Int) -> NSImage {
        let ns = NSColor(folderPalette[index].color)
        let img = NSImage(size: NSSize(width: 14, height: 14), flipped: false) { rect in
            ns.setFill(); NSBezierPath(ovalIn: rect.insetBy(dx: 1, dy: 1)).fill(); return true
        }
        img.isTemplate = false
        return img
    }
    func folderColor(_ id: Int64) -> Color {
        let i = folderColorIdx[id] ?? Int(abs(id) % 7)
        return Self.folderPalette[min(max(i, 0), Self.folderPalette.count - 1)].color
    }
    func setFolderColor(_ id: Int64, _ idx: Int?) {
        if let idx { folderColorIdx[id] = idx } else { folderColorIdx[id] = nil }
        saveColors(); stamp([id]); FolderPhoto.sync(only: id)
    }
    func saveColors() { UserDefaults.standard.set(folderColorIdx.map { "\($0.key):\($0.value)" }, forKey: "telefiles.folderColors") }

    // MARK: Settings sync through the private channel "Telefiles Einstellungen"

    private func stamp(_ ids: [Int64]) {
        let now = Int(Date().timeIntervalSince1970)
        for id in ids { settingsT[id] = now }
        UserDefaults.standard.set(settingsT.map { "\($0.key):\($0.value)" }, forKey: "telefiles.settingsT")
        settingsSyncTask?.cancel()
        settingsSyncTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            if !Task.isCancelled { await self?.syncSettings() }
        }
    }

    /// Merges hidden folders and folder colors with the text message in the private settings channel (newest change per folder wins)
    /// and writes the result back when this device has newer values. The channel is created on the first write and never shown as a folder.
    func syncSettings() async {
        // direct transfer between own devices – started only after the hidden folders are known (nothing of Telefiles goes into a hidden channel)
        defer { Task { await Direct.shared.start(); FolderPhoto.sync() } }
        var remote: [Int64: (hidden: Int, color: Int, t: Int)] = [:]
        var chatId = chats.first(where: { $0.value.s("title") == Self.settingsTitle && isManaged($0.value) })?.key
        var msgId: Int64 = 0
        if let cid = chatId {
            var from: Int64 = 0
            pages: for _ in 0..<60 {       // the settings message may lie far back behind ZIP indexes
                let r = await client.call(["@type": "getChatHistory", "chat_id": cid, "from_message_id": from, "offset": 0, "limit": 100, "only_local": offlineNow])
                let msgs = r.a("messages")
                if r.type == "error" || msgs.isEmpty { break }
                for m in msgs {
                    guard let text = m.d("content")?.d("text")?.s("text"), text.hasPrefix(Self.settingsMarker),
                          let body = text.split(separator: "\n", maxSplits: 1).last, let data = String(body).data(using: .utf8),
                          let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
                          let f = obj["f"] as? [String: [Int]] else { continue }
                    msgId = m.i("id")
                    for (k, v) in f where v.count == 3 { if let id = Int64(k) { remote[id] = (v[0], v[1], v[2]) } }
                    break pages
                }
                from = msgs.last!.i("id")
            }
        }
        // Values from before sync existed count as "old" (t = 1) so that real changes always win over them.
        for id in hidden.union(folderColorIdx.keys).union(trashedFolders.keys) where settingsT[id] == nil { settingsT[id] = 1 }
        var changedLocal = false, needsWrite = false
        for id in Set(remote.keys).union(settingsT.keys) {
            let lt = settingsT[id] ?? 0
            if let r = remote[id], r.t > lt {
                // first number: 0 visible, 1 hidden, anything larger = moved to the Papierkorb at that time (epoch seconds)
                if r.hidden > 1 { trashedFolders[id] = r.hidden; hidden.remove(id) }
                else { trashedFolders[id] = nil; if r.hidden == 1 { hidden.insert(id) } else { hidden.remove(id) } }
                if r.color >= 0 { folderColorIdx[id] = r.color } else { folderColorIdx[id] = nil }
                settingsT[id] = r.t; changedLocal = true
            } else if lt > (remote[id]?.t ?? -1) { needsWrite = true }
        }
        if changedLocal {
            saveHidden(); saveColors(); saveTrashedFolders()
            UserDefaults.standard.set(settingsT.map { "\($0.key):\($0.value)" }, forKey: "telefiles.settingsT")
            fixSelection()
        }
        guard needsWrite else { return }
        var entries: [String: [Int]] = [:]
        for (id, t) in settingsT { entries[String(id)] = [trashedFolders[id] ?? (hidden.contains(id) ? 1 : 0), folderColorIdx[id] ?? -1, t] }
        guard let data = try? JSONSerialization.data(withJSONObject: ["f": entries], options: [.sortedKeys]),
              let json = String(data: data, encoding: .utf8) else { return }
        let text = Self.settingsMarker + "\n" + json
        if text.count > 4000 { error = "Einstellungen sind zu groß für die Synchronisierung."; return }
        if chatId == nil {
            let r = await client.call(["@type": "createNewSupergroupChat", "title": Self.settingsTitle, "is_channel": true,
                                       "description": "Interne Einstellungen von Telefiles (Synchronisierung). Bitte nicht löschen."])
            if r.type == "error" { error = "Einstellungen-Kanal nicht möglich: \(r.s("message") ?? "")"; return }
            chatId = r.i("id"); chats[r.i("id")] = r
            _ = await client.call(["@type": "addChatToList", "chat_id": r.i("id"), "chat_list": ["@type": "chatListArchive"] as JSON])
        }
        guard let cid = chatId else { return }
        let content: JSON = ["@type": "inputMessageText", "text": ["@type": "formattedText", "text": text] as JSON,
                             "link_preview_options": ["@type": "linkPreviewOptions", "is_disabled": true] as JSON]
        if msgId != 0 {
            _ = await client.call(["@type": "editMessageText", "chat_id": cid, "message_id": msgId, "input_message_content": content])
        } else {
            _ = await client.call(["@type": "sendMessage", "chat_id": cid, "input_message_content": content])
        }
    }
    /// When each folder's hidden/color setting was last changed on any device (seconds); used to merge the synced settings.
    var settingsT: [Int64: Int] = {
        var m: [Int64: Int] = [:]
        for e in (UserDefaults.standard.stringArray(forKey: "telefiles.settingsT") ?? []) {
            let p = e.split(separator: ":"); if p.count == 2, let a = Int64(p[0]), let b = Int(p[1]) { m[a] = b }
        }
        return m
    }()
    private var settingsSyncTask: Task<Void, Never>?
    static let settingsTitle = "Telefiles Einstellungen"
    static let settingsMarker = "TELEFILES-SETTINGS v1"
    private var qlToken = 0
    private var streamOffsets: [Int: Int64] = [:]   // file id -> offset of the download we started last

    /// One instance for the main window and the settings window.
    static let shared = Library()

    /// Telegram's upload limit: 2 GB, or 4 GB with Telegram Premium (read from the account at start).
    nonisolated(unsafe) static var isPremium = UserDefaults.standard.bool(forKey: "telefiles.premium")
    nonisolated static var maxFileSize: Int64 { isPremium ? 4_000_000_000 : 2_000_000_000 }
    nonisolated static var maxFileLabel: String { isPremium ? "4 GB" : "2 GB" }

    let client = TDClient.shared
    var chats: [Int64: JSON] = [:]
    private var filePaths: [Int: String] = [:]
    /// The file on this Mac, if it is known to be here already (no waiting): for dragging it into another app.
    func knownLocalPath(_ fid: Int) -> String? { filePaths[fid] ?? OfflineFiles.shared.knownPath(fid) }

    init() {
        StreamServer.shared.reader = { [weak self] id, offset, count in
            await self?.readStream(fileId: id, offset: offset, count: count)
        }
        client.addListener { [weak self] json in
            MainActor.assumeIsolated { self?.handle(json) }
        }
        installKeyMonitor()
        installMouseMonitor()
        QuickLook.shared.onNavigate = { [weak self] delta in MainActor.assumeIsolated { self?.previewMove(delta) } }
    }

    /// Arrow keys while a preview is open: select the next/previous entry and show it in the preview.
    /// Who the arrow keys in Quick Look step through: the chat sets its own list (otherwise the folder's list).
    var previewNavigator: ((Int) -> Void)?
    func previewMove(_ delta: Int) {
        if let n = previewNavigator { n(delta); return }
        // in the order of the list: the files of a pile come right after the pile's place, before the next entry
        let rows = visibleRows.flatMap { $0.item != nil ? [$0] : ($0.children ?? []) }.filter { $0.item != nil }
        guard !rows.isEmpty else { return }
        let cur = rows.firstIndex { selection.contains($0.id) } ?? (delta > 0 ? -1 : rows.count)
        let next = min(max(cur + delta, 0), rows.count - 1)
        movingPreview = true; selection = [rows[next].id]; movingPreview = false
        guard let item = rows[next].item else { return }
        if item.kind == .post { QuickLook.shared.hide() } else { PostPanel.shared.hide() }
        quickLook([item], toggle: false)
    }

    // MARK: Key handling

    private var keyMonitor: Any?

    /// ⌘⌫ and Return reach the file list only unreliably, so they are caught here, but only when the user
    /// is not typing in a text field and no dialog is open.
    private func installKeyMonitor() {
        keyMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
            guard let self else { return event }
            return MainActor.assumeIsolated { self.handleKey(event) ? nil : event }
        }
    }

    private var mouseMonitor: Any?
    private var lastDoubleClick = Date.distantPast

    /// Double-click on a row of the file list opens it. Watched here because the table's own double-click is unreliable.
    private func installMouseMonitor() {
        mouseMonitor = NSEvent.addLocalMonitorForEvents(matching: .leftMouseDown) { [weak self] event in
            if let self, event.clickCount == 1, MainActor.assumeIsolated({ self.modifierClick(event) }) { return nil }
            guard let self, event.clickCount == 2, let win = event.window, win === NSApp.keyWindow, !(win is PreviewPanel),
                  win.attachedSheet == nil, let hit = win.contentView?.hitTest(event.locationInWindow) else { return event }
            MainActor.assumeIsolated {
                var v: NSView? = hit
                var table: NSTableView?
                while let cur = v {
                    if cur is NSTableHeaderView || cur is NSText { return }
                    if table == nil, let t = cur as? NSTableView { table = t }
                    v = cur.superview
                }
                guard let table, !Self.inSidebar(table) else { return }
                let point = table.convert(event.locationInWindow, from: nil)
                guard table.row(at: point) >= 0 else { return }
                // The first click of the double-click has selected the row; read the selection afterwards.
                DispatchQueue.main.async { [weak self] in self?.doubleClickOpen() }
            }
            return event
        }
    }

    /// ⌘-click (add / remove one) and ⇧-click (everything up to the last clicked row) in the file list, done here on the table
    /// itself: the list's own handling lost these clicks. Plain clicks only remember the row the next ⇧-click starts from.
    private var selectAnchor = -1
    private func modifierClick(_ event: NSEvent) -> Bool {
        guard let win = event.window, win === NSApp.keyWindow, !(win is PreviewPanel), win.attachedSheet == nil,
              let hit = win.contentView?.hitTest(event.locationInWindow) else { return false }
        var v: NSView? = hit
        var table: NSTableView?
        while let cur = v {
            if cur is NSTableHeaderView || cur is NSText || cur is NSButton || cur is NSControl && !(cur is NSTableView) { return false }
            if table == nil, let t = cur as? NSTableView { table = t }
            v = cur.superview
        }
        guard let table, table.allowsMultipleSelection, !Self.inSidebar(table) else { return false }
        let row = table.row(at: table.convert(event.locationInWindow, from: nil))
        guard row >= 0 else { return false }
        let mods = event.modifierFlags.intersection([.command, .shift, .option, .control])
        if mods == .command {
            if table.isRowSelected(row) { table.deselectRow(row) } else { table.selectRowIndexes(IndexSet(integer: row), byExtendingSelection: true) }
            selectAnchor = row
        } else if mods == .shift {
            let from = selectAnchor >= 0 && selectAnchor < table.numberOfRows ? selectAnchor : (table.selectedRow >= 0 ? table.selectedRow : row)
            table.selectRowIndexes(IndexSet(integersIn: min(from, row)...max(from, row)), byExtendingSelection: true)
        } else {
            if mods.isEmpty { selectAnchor = row }
            return false
        }
        win.makeFirstResponder(table)
        return true
    }

    /// Opens the selected entry like the Finder's double-click: folders are entered, videos play,
    /// posts and files open in the large preview.
    func doubleClickOpen() {
        guard Date().timeIntervalSince(lastDoubleClick) > 0.4 else { return }
        lastDoubleClick = Date()
        openPrimary()
    }

    /// What a double click and ⌘O do with a single selected entry (always the same).
    func openPrimary() {
        let rows = selectedRows
        guard rows.count == 1 else { return }
        if let f = rows[0].folder { selected = f; return }
        guard let item = rows[0].item else { return }
        if Self.isZipItem(item) { Task { await showZipContents(item) }; return }   // ZIP: look inside, download from there
        if item.kind == .post { Task { await startCompose([item]) }; return }   // double click on a post = edit it
        if let st = item.stream, !st.isVideo, item.messages.count == 1 { open(item); return }
        if item.stream != nil, item.messages.count == 1 { playing = item; return }
        quickLook([item], toggle: false)
    }

    /// Space (list and column view): audio plays in the player at the bottom (again: pause / play); other files in Quick Look.
    func spaceKey() -> Bool {
        previewNavigator = nil          // the arrows step through this list again
        if QuickLook.shared.isVisible { QuickLook.shared.hide(); return true }
        if PostPanel.shared.isVisible { PostPanel.shared.hide(); return true }
        let items = selectedRows.compactMap(\.item)
        if items.count == 1, let st = items[0].stream, !st.isVideo {
            if MacAudio.shared.current?.id == items[0].id { MacAudio.shared.toggle() } else { open(items[0]) }
            return true
        }
        if items.isEmpty, MacAudio.shared.current != nil { MacAudio.shared.toggle(); return true }
        guard !items.isEmpty else { return false }
        quickLook(items)
        return true
    }

    /// True if the focused view sits in the first pane of the split view, i.e. the folder sidebar.
    private static func inSidebar(_ responder: NSResponder?) -> Bool {
        guard var v = responder as? NSView else { return false }
        while let sup = v.superview {
            if let split = sup as? NSSplitView { return split.subviews.first === v }
            v = sup
        }
        return false
    }

    private func handleKey(_ e: NSEvent) -> Bool {
        guard let win = NSApp.keyWindow, !(win is PreviewPanel), win.attachedSheet == nil, win.sheetParent == nil,
              !(win.firstResponder is NSText),
              !win.title.localizedCaseInsensitiveContains("einstellungen"), !win.title.localizedCaseInsensitiveContains("settings"),
              composing == nil, infoTarget == nil, pendingFolderDelete == nil, pendingDelete == nil, renaming == nil,
              inlineRename == nil else { return false }
        let mods = e.modifierFlags.intersection(.deviceIndependentFlagsMask).subtracting([.capsLock, .numericPad, .function])
        // Sidebar focused: Return renames the selected folder. Deleting folders is deliberately not on a key.
        if Self.inSidebar(win.firstResponder), let f = selected, !f.isSaved {
            switch (e.keyCode, mods) {
            case (36, []), (76, []): beginRename(rowId: "f\(f.id)"); return true
            case (51, .command), (117, .command): return true      // swallow: never delete from the sidebar by key
            default: break
            }
        }
        guard !selection.isEmpty else { return false }
        switch (e.keyCode, mods) {
        case (51, .command), (117, .command):          // ⌘⌫, ⌘⌦
            requestDeleteSelection(); return true
        case (36, []), (76, []):                       // Return, Enter
            renameSelection(); return true
        default:
            return false
        }
    }

    private func handle(_ json: JSON) {
        switch json.type {
        case "updateConnectionState":
            // no connection: folders come from what TDLib has on this Mac, only offline files open; when it is back, everything reloads
            let st = json.d("state")?.type ?? ""
            let now = st != "connectionStateReady" && st != "connectionStateUpdating"
            if now != offlineNow {
                offlineNow = now
                AppLog.write("Verbindung: \(st)")
                if !now { reload(); Task { await OfflineFiles.shared.sync() } }
            }
        case "updateTextCompositionStyles":
            Self.debugLog("styles update: \(json)")
            aiStyles = json.a("styles").compactMap { st in
                let n = st.s("name") ?? st.d("style")?.s("name") ?? ""
                guard !n.isEmpty else { return nil }
                return (n, st.s("title") ?? st.d("style")?.s("title") ?? n)
            }
        case "updateNewChat":
            if let chat = json.d("chat") {
                chats[chat.i("id")] = chat
                // a channel that appears while the app runs may be a folder made on another device (phone, other Mac)
                if !folders.isEmpty, isFolderChat(chat), !folders.contains(where: { $0.id == chat.i("id") }) { scheduleFolderRescan() }
            }
        case "updateSupergroup":
            if let sg = json.d("supergroup") { supergroups[sg.i("id")] = sg }
        case "updateFile":
            guard let f = json.d("file"), let i = uploads.firstIndex(where: { $0.fileId == Int(f.i("id")) }) else { return }
            uploads[i].uploaded = f.d("remote")?.i("uploaded_size") ?? 0
            if f.i("size") > 0 { uploads[i].size = f.i("size") }
        case "updateMessageSendSucceeded":
            Direct.shared.sendSucceeded(old: json.i("old_message_id"), new: json.d("message")?.i("id") ?? 0)
            if let origin = pendingTrashOrigin.removeValue(forKey: json.i("old_message_id")), let nid = json.d("message")?.i("id") { recordTrashOrigin(nid, origin) }
            if let folder = pendingHierarchy.removeValue(forKey: json.i("old_message_id")) {
                hierarchyMsg[folder] = json.d("message")?.i("id")
            }
            let old = json.i("old_message_id")
            if let idx = pendingPublishes.firstIndex(where: { $0.waiting.contains(old) }) {
                pendingPublishes[idx].waiting.remove(old)
                pendingPublishes[idx].newIds.append(json.d("message")?.i("id") ?? 0)
                if pendingPublishes[idx].waiting.isEmpty {
                    let done = pendingPublishes.remove(at: idx)
                    Task { await finishPublish(done) }
                }
            }
            let before = uploads.count
            uploads.removeAll { $0.id == json.i("old_message_id") }
            if uploads.count < before, uploads.allSatisfy({ $0.failure != nil }), let f = selected { Task { await loadItems(for: f) } }
        case "updateMessageSendFailed":
            if let idx = pendingPublishes.firstIndex(where: { $0.waiting.contains(json.i("old_message_id")) }) {
                pendingPublishes.remove(at: idx)   // keep the originals: nothing is deleted
                AppLog.write("Löschen: Senden der Kopie fehlgeschlagen – \(json.s("error_message") ?? "")")
                error = "Speichern fehlgeschlagen, Originale bleiben erhalten: \(json.s("error_message") ?? "")"
            }
            if let i = uploads.firstIndex(where: { $0.id == json.i("old_message_id") }) {
                uploads[i].failure = json.s("error_message") ?? "Fehler beim Hochladen"
            }
            noteFlood(json.s("error_message"))
        case "updateNewMessage":
            if let m = json.d("message") { indexLive(chat: m.i("chat_id"), message: m) }
            if let m = json.d("message") { Feed.shared.onNewMessage(m) }
            if let m = json.d("message") { Direct.shared.messageArrived(m) }
            // a new subfolder from another device: its link post ("📁 …") arrives in the parent folder – show it right away
            if let m = json.d("message"), (m.d("content")?.d("text")?.s("text") ?? "").contains("📁"), let c = chats[m.i("chat_id")], isFolderChat(c), m["is_outgoing"] as? Bool == true { scheduleFolderRescan() }
            noteChatChanged(json.d("message")?.i("chat_id") ?? 0)
        case "updateMessageInteractionInfo":
            let mid = json.i("message_id"), rs = json.d("interaction_info")?.d("reactions")?.a("reactions") ?? []
            DispatchQueue.main.async { ReactionStore.shared.map[mid] = rs }
        case "updateMessageContent":
            indexRefresh(chat: json.i("chat_id"), messageId: json.i("message_id"))
            noteChatChanged(json.i("chat_id"))
        case "updateDeleteMessages":
            if json["is_permanent"] as? Bool == true {
                indexDeleted(chat: json.i("chat_id"), ids: json.a("message_ids").compactMap { ($0 as? NSNumber)?.int64Value })
                noteChatChanged(json.i("chat_id"))
            }
        case "updateChatPosition":
            // keep the chat's place in the chat lists (Kanäle shows only channels you still follow, i.e. that are in a list)
            if let pos = json.d("position"), let listType = pos.d("list")?.type, chats[json.i("chat_id")] != nil {
                let cid = json.i("chat_id")
                var ps = chats[cid]?.a("positions").filter { $0.d("list")?.type != listType } ?? []
                if pos.i("order") != 0 { ps.append(pos) }
                chats[cid]?["positions"] = ps
            }
            // A Telefiles channel that shows up in Telegram's main chat list goes back into the archive.
            if let pos = json.d("position"), pos.d("list")?.type == "chatListMain", pos.i("order") != 0 {
                let id = json.i("chat_id")
                if let c = chats[id], isManaged(c), !hidden.contains(id), id != myUserId { Task { await archiveChat(id) } }
            }
        case "updateChatTitle":
            let id = json.i("chat_id")
            chats[id]?["title"] = json.s("title")
        default: break
        }
    }

    /// start() runs once: the main view's .task can fire again (view re-created, window re-opened), and a second run would
    /// reset the folder list and jump back to the top folder (the whole window flickered).
    private var didStart = false
    func start() async {
        guard !didStart else { return }
        didStart = true
        let me = await client.call(["@type": "getMe"])
        let meId = me.i("id")
        myUserId = meId
        Self.isPremium = me["is_premium"] as? Bool ?? false
        UserDefaults.standard.set(Self.isPremium, forKey: "telefiles.premium")
        _ = await client.call(["@type": "createPrivateChat", "user_id": meId, "force": false])
        let saved = Folder(id: meId, title: "Meine Dateien", isSaved: true)
        folders = [saved]
        restoreTree(savedId: meId)      // last known folder tree: shown at once, Telegram fills in changes afterwards
        if UserDefaults.standard.object(forKey: "telefiles.expanded") == nil { expanded = [meId] }
        selected = saved
        startCacheCleaner()
        await scanFolders()
        startOfflineLoop()
        Feed.shared.startBackground()
        YouTube.shared.startBackground()
        Task { try? await Task.sleep(nanoseconds: 15_000_000_000); while !Task.isCancelled { await self.measureFolders(); try? await Task.sleep(nanoseconds: 6 * 3600 * 1_000_000_000) } }
        Task { await OfflineFiles.shared.sync() }
        watchNetwork()
        Task { await loadIndexSnapshot(); if !expensiveNet { await indexAllFolders(); await maintainSnapshot() }; startSnapshotLoop() }
        Task {
            await loadTrashMap()
            await archiveManaged()
            let redo = await resumeZipJobs()          // finish or clean up what an earlier run left half-done
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            await scanZipCandidates()
            for id in redo { if let c = zipCandidates.first(where: { $0.id == id }) { await optimizeZip(c) } }
            await maintainIfDue()
        }
        await purgeTrash()
    }

    // MARK: Cache

    private var cleaner: Task<Void, Never>?

    /// Applies the user's limits now and then every 30 minutes while the app runs.
    private func startCacheCleaner() {
        guard cleaner == nil else { return }
        cleaner = Task { [weak self] in
            while !Task.isCancelled {
                await self?.optimizeCache()
                try? await Task.sleep(nanoseconds: 30 * 60 * 1_000_000_000)
            }
        }
    }

    /// Deletes cached files over the size limit or older than the retention time (TDLib's storage optimizer).
    /// Files created in the last 10 minutes are never touched, so running playback is safe.
    func optimizeCache(clearAll: Bool = false) async {
        if !clearAll { CacheSettings.trimBigFiles() }
        let size: Int64 = clearAll ? 0 : (CacheSettings.limitGB == 0 ? Int64.max : Int64(CacheSettings.limitGB) * 1_000_000_000)
        let ttl: Int = clearAll ? 0 : (CacheSettings.keepDays == 0 ? 2_000_000_000 : CacheSettings.keepDays * 86_400)
        let r = await client.call(["@type": "optimizeStorage", "size": size, "ttl": ttl, "count": clearAll ? 0 : 2_000_000_000,
                                   "immunity_delay": clearAll ? 0 : 600,
                                   "file_types": [] as [JSON], "chat_ids": [] as [Int64], "exclude_chat_ids": [] as [Int64],
                                   "return_deleted_file_statistics": false, "chat_limit": 0])
        if r.type == "error" { error = "Aufräumen nicht möglich: \(r.s("message") ?? "")" }
        if clearAll { filePaths.removeAll(); localFiles = [] }
    }

    /// Size of the cache in total and by kind (photos, videos, ...).
    func storageUsage() async -> StorageUsage {
        let r = await client.call(["@type": "getStorageStatistics", "chat_limit": 0])
        var usage = StorageUsage(total: r.i("size"))
        var sizes: [String: Int64] = [:]
        for chat in r.a("by_chat") {
            for t in chat.a("by_file_type") {
                let label: String
                switch t.d("file_type")?.type ?? "" {
                case "fileTypePhoto", "fileTypeProfilePhoto", "fileTypeThumbnail", "fileTypeWallpaper", "fileTypePhotoStory": label = "Fotos"
                case "fileTypeVideo", "fileTypeVideoNote", "fileTypeAnimation", "fileTypeVideoStory": label = "Videos"
                case "fileTypeDocument": label = "Dokumente"
                case "fileTypeAudio", "fileTypeVoiceNote": label = "Audio"
                default: label = "Sonstiges"
                }
                sizes[label, default: 0] += t.i("size")
            }
        }
        usage.byType = ["Fotos", "Videos", "Dokumente", "Audio", "Sonstiges"].compactMap { l in sizes[l].flatMap { $0 > 0 ? (l, $0) : nil } }
        return usage
    }

    /// Loads the main chat list and the archive; private channels are often archived.
    private func loadAllChats() async {
        for list in ["chatListMain", "chatListArchive"] {
            for _ in 0..<50 {
                let r = await client.call(["@type": "loadChats", "chat_list": ["@type": list] as JSON, "limit": 200])
                if r.type == "error" { break }   // 404 = everything loaded
            }
        }
    }

    func isChannel(_ chat: JSON) -> Bool {
        guard let type = chat.d("type") else { return false }
        return type.type == "chatTypeSupergroup" && type["is_channel"] as? Bool == true
    }

    private func displayTitle(_ chat: JSON) -> String {
        let t = (chat.s("title") ?? "Ordner").replacingOccurrences(of: " [TD]", with: "")
            .replacingOccurrences(of: "[TD]", with: "").trimmingCharacters(in: .whitespaces)
        return t.isEmpty ? "Ordner" : t
    }

    func saveHidden() { UserDefaults.standard.set(hidden.map { Int($0) }, forKey: "telefiles.hidden") }

    func archiveChat(_ id: Int64) async {
        _ = await client.call(["@type": "addChatToList", "chat_id": id, "chat_list": ["@type": "chatListArchive"] as JSON])
    }

    /// Every folder channel (and the settings and trash channels) belongs in Telegram's archive, never in the main chat list.
    /// Channels hidden in the app are left alone.
    func archiveManaged() async {
        for (id, c) in chats where isManaged(c) && !hidden.contains(id) && id != myUserId {
            if c.a("positions").contains(where: { $0.d("list")?.type == "chatListMain" && $0.i("order") != 0 }) { await archiveChat(id) }
        }
    }

    private var folderRescan: Task<Void, Never>?
    /// Folders made on another device show up within seconds, not only on the next start.
    func scheduleFolderRescan() {
        folderRescan?.cancel()
        folderRescan = Task { try? await Task.sleep(nanoseconds: 4_000_000_000); if Task.isCancelled { return }; await scanFolders() }
    }
    /// Files sent before a fix on the phone carry a time number in front of their name ("1794766260038-164 (1).pdf"):
    /// they get their real name back as their title (like on the phone).
    private var nameFixed = Set<String>()
    func fixStampedNames(_ list: [Item]) async {
        for it in list where it.kind == .file && !nameFixed.contains(it.id) && !isReadOnly(it.chatId) {
            guard let fn = it.fileName, let r = fn.range(of: "^\\d{13}[-_]", options: .regularExpression) else { continue }
            let cap = it.messages.first?.d("content")?.d("caption")?.s("text") ?? ""
            if !cap.isEmpty { continue }
            nameFixed.insert(it.id)
            await rename(it, to: String(fn[r.upperBound...]))
        }
    }

    /// Folders someone shared with you to look at only (you are a plain member; the channel carries the Telefiles marker) – as on the phone.
    @Published var readOnlyFolders: Set<Int64> = []
    func isReadOnly(_ id: Int64?) -> Bool { id.map { readOnlyFolders.contains($0) } ?? false }
    func isFolderChat(_ chat: JSON) -> Bool { isManaged(chat) || readOnlyFolders.contains(chat.i("id")) }
    private func findReadOnlyFolders() async {
        var found = Set<Int64>()
        for (id, c) in chats where isChannel(c) && !isManaged(c) {
            guard let sg = c.d("type")?.i("supergroup_id"), supergroups[sg]?.d("status")?.type == "chatMemberStatusMember" else { continue }
            let info = await client.call(["@type": "getSupergroupFullInfo", "supergroup_id": sg])
            if (info.s("description") ?? "").contains(Self.marker) { found.insert(id) }
        }
        readOnlyFolders = found
    }

    /// True if the user owns or administers the channel.
    func isManaged(_ chat: JSON) -> Bool {
        guard isChannel(chat), let sgId = chat.d("type")?.i("supergroup_id"),
              let status = supergroups[sgId]?.d("status")?.type else { return false }
        return status == "chatMemberStatusCreator" || status == "chatMemberStatusAdministrator"
    }

    /// Every channel the user owns or administers becomes a folder; links in their posts define the nesting.
    func scanFolders() async {
        Self.debugLog("---- scan start \(Date())")
        await loadAllChats()
        await findReadOnlyFolders()
        let seeds = chats.filter { isFolderChat($0.value) && $0.value.s("title") != Self.settingsTitle }
            .sorted { displayTitle($0.value).localizedCaseInsensitiveCompare(displayTitle($1.value)) == .orderedAscending }
            .map(\.key)
        // Channels that still carry the " [TD]" suffix of Telegram Drive get their plain name back.
        for id in seeds {
            guard let c = chats[id], (c.s("title") ?? "").contains("[TD]") else { continue }
            let clean = displayTitle(c)
            let r = await client.call(["@type": "setChatTitle", "chat_id": id, "title": clean])
            if r.type == "error" {
                if (r.s("message") ?? "").contains("Too Many Requests") { break }
                continue
            }
            chats[id]?["title"] = clean
        }
        for id in seeds where !folders.contains(where: { $0.id == id }) {
            if let c = chats[id] { folders.append(Folder(id: id, title: displayTitle(c))) }   // all visible right away
        }
        await buildLinkIndex(for: seeds)
        await crawl(from: [savedId] + seeds)
        await loadSharedFlags(seeds)
        // Folders that no longer exist in Telegram disappear (only when the chat list was really loaded).
        if !seeds.isEmpty {
            let gone = folders.filter { !$0.isSaved && chats[$0.id] == nil }.map(\.id)
            if !gone.isEmpty { folders.removeAll { gone.contains($0.id) }; for g in gone { parents[g] = nil; childOrder[g] = nil } }
        }
        saveTree()
        await syncSettings()
        await Listening.shared.pull(self)          // where you are in audio and video files, from the phone too
        // coming back to the app: take over what the phone changed meanwhile (pins, listening state) – at most every 30 s
        if !pullObserver {
            pullObserver = true
            NotificationCenter.default.addObserver(forName: NSApplication.didBecomeActiveNotification, object: nil, queue: .main) { _ in
                Task { @MainActor in
                    let lib = Library.shared
                    guard Date().timeIntervalSince(lib.lastPull) > 30 else { return }
                    lib.lastPull = Date(); await Listening.shared.pull(lib)
                }
            }
        }
        MacTabs.shared.restoreSaved()               // the tabs of last time (now that the folders are known)
    }

    /// Folders (channels) that have other administrators are "shared" and get their own icon.

    private func loadSharedFlags(_ ids: [Int64]) async {
        var shared = Set<Int64>()
        for id in ids {
            guard let sg = chats[id]?.d("type")?.i("supergroup_id"), sg != 0 else { continue }
            let r = await client.call(["@type": "getSupergroupFullInfo", "supergroup_id": sg])
            if r.type == "error" {
                if (r.s("message") ?? "").contains("Too Many Requests") { break }
                if sharedIds.contains(id) { shared.insert(id) }      // keep the old answer on a failed lookup
                continue
            }
            if r.i("administrator_count") > 1 { shared.insert(id) }
        }
        sharedIds = shared
        UserDefaults.standard.set(shared.map { Int($0) }, forKey: "telefiles.shared")
    }

    /// Breadth-first walk over the link posts. Folders appear in the sidebar as soon as they are found.
    private func crawl(from seeds: [Int64]) async {
        var queue = seeds
        var visited = Set<Int64>()
        while !queue.isEmpty {
            let id = queue.removeFirst()
            guard visited.insert(id).inserted, let chat = chats[id], isChannel(chat) || id == savedId else { continue }
            if !folders.contains(where: { $0.id == id }) { folders.append(Folder(id: id, title: displayTitle(chat))) }
            let kids = await readChildren(of: id)
            childOrder[id] = kids
            for k in kids where k != id && !isDescendant(id, of: k) {
                parents[k] = id
                if !visited.contains(k) { queue.append(k) }
                else if !folders.contains(where: { $0.id == k }), let c = chats[k] { folders.append(Folder(id: k, title: displayTitle(c))) }
            }
        }
    }

    /// Reads the folder's link post(s): finds posts containing links, resolves each link to a channel.
    private func readChildren(of id: Int64) async -> [Int64] {
        let r = await client.call(["@type": "searchChatMessages", "chat_id": id, "query": "", "from_message_id": 0,
                                   "offset": 0, "limit": 100, "filter": ["@type": "searchMessagesFilterUrl"] as JSON])
        var best: (msg: Int64, kids: [Int64]) = (0, [])
        Self.debugLog("readChildren \(displayTitle(chats[id] ?? [:])): \(r.type) \(r.a("messages").count) url-messages \(r.s("message") ?? "")")
        for m in r.a("messages") {
            guard let content = m.d("content"), content.type == "messageText", let text = content.d("text") else { continue }
            if id == savedId {
                // In Saved Messages only the app's own link post counts, never the user's saved links.
                let lines = (text.s("text") ?? "").split(separator: "\n").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
                guard !lines.isEmpty, lines.allSatisfy({ $0.hasPrefix("📁") }) else { continue }
            }
            var kids: [Int64] = []
            for link in Self.links(in: text) {
                if let cid = await resolve(link: link), cid != id, !kids.contains(cid), let c = chats[cid], isFolderChat(c) { kids.append(cid) }
            }
            if kids.count > best.kids.count { best = (m.i("id"), kids) }
        }
        if best.msg != 0 {
            hierarchyMsg[id] = best.msg
            if r.a("messages").first(where: { $0.i("id") == best.msg })?["is_pinned"] as? Bool == true { pinnedHierarchy.insert(id) }
        }
        return best.kids
    }

    static func debugLog(_ line: String) {
        let url = URL(fileURLWithPath: "/tmp/telefiles-debug.log")
        let data = (line + "\n").data(using: .utf8)!
        if let h = try? FileHandle(forWritingTo: url) { h.seekToEndOfFile(); h.write(data); try? h.close() }
        else { try? data.write(to: url) }
    }

    /// All URLs of a formatted text (hidden links and plain ones). Entity offsets are UTF-16 based.
    static func links(in text: JSON) -> [String] {
        let str = (text.s("text") ?? "") as NSString
        var out: [String] = []
        for e in text.a("entities") {
            guard let t = e.d("type") else { continue }
            if t.type == "textEntityTypeTextUrl", let u = t.s("url") { out.append(u) }
            else if t.type == "textEntityTypeUrl" {
                let range = NSRange(location: Int(e.i("offset")), length: Int(e.i("length")))
                if range.location >= 0, NSMaxRange(range) <= str.length { out.append(str.substring(with: range)) }
            }
        }
        return out
    }

    /// Turns a t.me link into the chat id of a channel the user belongs to.
    private func resolve(link raw: String) async -> Int64? {
        if let c = linkChat[raw] { return c }
        var l = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        for prefix in ["https://", "http://"] where l.lowercased().hasPrefix(prefix) { l = String(l.dropFirst(prefix.count)) }
        l = l.replacingOccurrences(of: "telegram.me/", with: "t.me/").replacingOccurrences(of: "telegram.dog/", with: "t.me/")
        guard l.lowercased().hasPrefix("t.me/") else { return nil }
        let comps = l.dropFirst(5).split(whereSeparator: { "/?#".contains($0) }).map(String.init)
        guard let first = comps.first else { return nil }

        var chatId: Int64?
        if first == "c", comps.count >= 2, let n = Int64(comps[1]) {
            chatId = Int64("-100\(n)")
        } else if first.hasPrefix("+") || first == "joinchat" {
            if let h = Self.inviteHash(l), let known = hashIndex[h] { chatId = known }
            else if Date() < floodUntil { return nil }
            else {
            let r = await client.call(["@type": "checkChatInviteLink", "invite_link": "https://" + l])
            if r.type == "chatInviteLinkInfo", r.i("chat_id") != 0 { chatId = r.i("chat_id"); if let h = Self.inviteHash(l) { hashIndex[h] = r.i("chat_id") } }
            else {
                if (r.s("message") ?? "").contains("Too Many Requests") { floodUntil = Date().addingTimeInterval(120) }
                Self.debugLog("checkChatInviteLink \(l) -> \(r.type) \(r.s("message") ?? "") chat_id=\(r.i("chat_id"))") }
            }
        } else {
            let r = await client.call(["@type": "searchPublicChat", "username": first])
            if r.type == "chat" { chatId = r.i("id"); chats[r.i("id")] = r }
        }
        guard let id = chatId else { return nil }
        if chats[id] == nil {
            let r = await client.call(["@type": "getChat", "chat_id": id])
            if r.type == "chat" { chats[id] = r }
        }
        guard let chat = chats[id], isChannel(chat) else { return nil }
        linkChat[raw] = id
        return id
    }

    // MARK: Hierarchy

    /// Parent that actually exists; folders whose parent vanished fall back to the top level.
    func parent(of id: Int64) -> Int64? {
        guard let p = parents[id], p != id, folders.contains(where: { $0.id == p }) else { return nil }
        return p
    }

    /// The folder tree for dragging folders out (read without the main thread).
    func storeTree() {
        var t: [Int64: String] = [:]; var k: [Int64: [Int64]] = [:]
        for f in folders { t[f.id] = f.title; k[f.id] = children(of: f.id).map(\.id) }
        DragStore.shared.putTree(titles: t, kids: k)
    }

    func children(of id: Int64?) -> [Folder] {
        let order = id.flatMap { childOrder[$0] } ?? []
        func rank(_ f: Folder) -> Int { order.firstIndex(of: f.id) ?? Int.max }
        return folders.filter { !$0.isSaved && !hidden.contains($0.id) && trashedFolders[$0.id] == nil && parent(of: $0.id) == id }
            .sorted { rank($0) != rank($1) ? rank($0) < rank($1)
                                           : $0.title.localizedCaseInsensitiveCompare($1.title) == .orderedAscending }
    }

    var tree: [FolderNode] {
        // pinned folders first, in their order (like in the list); the rest keeps its order
        let pins = Pins.shared
        func pinned(_ l: [Folder]) -> [Folder] {
            l.enumerated().sorted { a, b in
                let pa = pins.index("f\(a.element.id)"), pb = pins.index("f\(b.element.id)")
                return pa != pb ? pa < pb : a.offset < b.offset
            }.map(\.element)
        }
        func node(_ f: Folder) -> FolderNode? {
            if offlineFilter && !offlineRelevant(f.id) { return nil }
            let kids = pinned(children(of: f.id)).compactMap(node)
            return FolderNode(folder: f, children: kids.isEmpty ? nil : kids)
        }
        // "Gespeicherte Nachrichten" is the root: folders without a parent (e.g. made on the phone) are shown inside it too;
        // only the Papierkorb stays beside it
        let trash = trashChatId()
        guard let saved = folders.first(where: \.isSaved) else { return pinned(children(of: nil)).compactMap(node) }
        let inside = children(of: saved.id)
        let loose = children(of: nil).filter { $0.id != trash && !$0.isSaved && !inside.contains($0) }
        var kids = pinned(inside + loose).compactMap(node)
        let root = FolderNode(folder: saved, children: kids.isEmpty ? nil : kids)
        return [root] + children(of: nil).filter { $0.id == trash }.compactMap(node)
    }

    /// "A / B / C" for a folder.
    func pathName(_ f: Folder) -> String {
        var names = [f.title]
        var cur = parent(of: f.id)
        var guardCount = 0
        while let c = cur, guardCount < 50, let pf = folders.first(where: { $0.id == c }) {
            names.insert(pf.title, at: 0); cur = parent(of: c); guardCount += 1
        }
        return names.joined(separator: " / ")
    }

    func isDescendant(_ candidate: Int64?, of ancestor: Int64) -> Bool {
        var cur = candidate
        var n = 0
        while let c = cur, n < 100 {
            if c == ancestor { return true }
            cur = parents[c]; n += 1
        }
        return false
    }

    func canMove(_ id: Int64, to target: Int64?) -> Bool {
        guard let f = folders.first(where: { $0.id == id }), !f.isSaved, trashChatId() != id else { return false }   // Saved Messages and the Papierkorb cannot be moved
        return id != target && !isDescendant(target, of: id) && parent(of: id) != target
    }

    func move(_ id: Int64, to target: Int64?) {
        guard canMove(id, to: target) else { return }
        let old = parent(of: id)
        if let old { childOrder[old]?.removeAll { $0 == id } }
        if let target {
            parents[id] = target
            childOrder[target, default: []].append(id)
        } else {
            parents.removeValue(forKey: id)
        }
        if let old { scheduleRewrite(of: old) }
        if let target { scheduleRewrite(of: target) }
    }

    // MARK: Writing the link posts

    private func scheduleRewrite(of folder: Int64) {
        let previous = writeChain
        writeChain = Task { [weak self] in
            await previous?.value
            await self?.rewriteLinkPost(of: folder)
        }
    }

    /// Primary invite link of a channel (works for the owner on every device, opens the channel directly).
    private func folderLink(_ id: Int64) async -> String? {
        if let l = folderLinks[id] { return l }
        guard let chat = chats[id], let sg = chat.d("type")?.i("supergroup_id") else { return nil }
        let info = await client.call(["@type": "getSupergroupFullInfo", "supergroup_id": sg])
        var link = info.d("invite_link")?.s("invite_link")
        if link == nil, myUserId != 0 {
            // Reuse a link created earlier: Telegram limits how many extra links an admin may have.
            let existing = await client.call(["@type": "getChatInviteLinks", "chat_id": id, "creator_user_id": myUserId,
                                              "is_revoked": false, "offset_date": 0, "offset_invite_link": "", "limit": 20])
            link = existing.a("invite_links").compactMap { $0.s("invite_link") }.first
        }
        if link == nil {
            // Primary link: does not count against the limit of additional links.
            let r = await client.call(["@type": "replacePrimaryChatInviteLink", "chat_id": id])
            link = r.s("invite_link")
        }
        if let link { folderLinks[id] = link }
        return link
    }

    /// Regenerates the post in `folder` that lists its subfolders as "📁 Name" links.
    private func rewriteLinkPost(of folder: Int64) async {
        let kids = (childOrder[folder] ?? []).compactMap { id in folders.first { $0.id == id } }
        var text = ""
        var entities: [JSON] = []
        for k in kids {
            guard let link = await folderLink(k.id) else { continue }
            if !text.isEmpty { text += "\n\n" }
            let label = "📁 " + k.title
            entities.append(["@type": "textEntity", "offset": text.utf16.count, "length": label.utf16.count,
                             "type": ["@type": "textEntityTypeTextUrl", "url": link] as JSON])
            text += label
        }
        if text.isEmpty { text = "📁 Keine Unterordner" }
        let content: JSON = [
            "@type": "inputMessageText",
            "text": ["@type": "formattedText", "text": text, "entities": entities] as JSON,
            "link_preview_options": ["@type": "linkPreviewOptions", "is_disabled": true] as JSON,
        ]
        if hierarchyMsg[folder] != nil, lastPostText[folder] == text + "\u{0}\(entities.count)" + entities.compactMap { ($0.d("type"))?.s("url") }.joined() { return }
        lastPostText[folder] = text + "\u{0}\(entities.count)" + entities.compactMap { ($0.d("type"))?.s("url") }.joined()
        func sendNew() async {
            let r = await client.call(["@type": "sendMessage", "chat_id": folder, "input_message_content": content])
            if r.type == "error" { error = r.s("message"); return }
            let temp = r.i("id")
            pendingHierarchy[temp] = folder
            hierarchyMsg.removeValue(forKey: folder)
            for _ in 0..<100 where hierarchyMsg[folder] == nil { try? await Task.sleep(nanoseconds: 100_000_000) }
            pinnedHierarchy.remove(folder)
        }
        if let mid = hierarchyMsg[folder] {
            let r = await client.call(["@type": "editMessageText", "chat_id": folder, "message_id": mid, "input_message_content": content])
            let msg = (r.s("message") ?? "").lowercased()
            if r.type == "error", !msg.contains("message_not_modified") {
                if msg.contains("edit") || msg.contains("invalid") || msg.contains("not found") {
                    // The old post cannot be edited any more: write a new one and remove the old one.
                    await sendNew()
                    _ = await client.call(["@type": "deleteMessages", "chat_id": folder, "message_ids": [mid], "revoke": true])
                } else { error = r.s("message") }
            }
        } else if !kids.isEmpty {
            await sendNew()
        }
        // Keep the link post pinned at the top of the channel.
        if let mid = hierarchyMsg[folder], !pinnedHierarchy.contains(folder) {
            let r = await client.call(["@type": "pinChatMessage", "chat_id": folder, "message_id": mid,
                                       "disable_notification": true, "only_for_self": false])
            if r.type != "error" { pinnedHierarchy.insert(folder) }
        }
    }

    // MARK: Finder-style commands (keyboard and menu)

    /// The selected rows, also the files inside an opened pile (they are rows of their own in the list).
    var selectedRows: [Row] {
        let all = visibleRows.flatMap { [$0] + ($0.children ?? []) }
        var seen = Set<String>()
        return all.filter { selection.contains($0.id) && seen.insert($0.id).inserted }
    }

    var filteredItems: [Item] {
        let q = searchText.trimmingCharacters(in: .whitespaces)
        var list: [Item]
        if q.isEmpty { list = items }
        else {
            let local = items.filter { Self.tokenMatch($0.title, q) }
            list = searchHits.isEmpty ? local : searchHits    // hits come from the folder and all subfolders
        }
        return typeFilter == "all" ? list : list.filter { Self.fileType($0) == typeFilter }
    }

    /// "image", "video", "audio", "doc", "archive" or "post".
    static func fileType(_ item: Item) -> String {
        if item.kind == .post { return "post" }
        let ext = ((item.fileName ?? "") as NSString).pathExtension.lowercased()
        if isZipItem(item) || ["rar", "7z", "tar", "gz", "tgz", "bz2", "xz"].contains(ext) { return "archive" }
        switch item.symbol {
        case "photo": return "image"
        case "film": return "video"
        case "waveform": return "audio"
        case "text.alignleft": return "post"
        default: return "doc"
        }
    }

    /// Folders shown in the list: the direct subfolders, or while searching every matching folder below the current one.
    func visibleSubfolders(of id: Int64?) -> [Folder] {
        let q = searchText.trimmingCharacters(in: .whitespaces)
        if id != nil, id == trashChatId() {
            // The Papierkorb lists deleted folders (the topmost ones of each deleted tree), newest first.
            return folders.filter { trashedFolders[$0.id] != nil && (q.isEmpty || Self.tokenMatch($0.title, q)) }
                .sorted { (trashedFolders[$0.id] ?? 0) > (trashedFolders[$1.id] ?? 0) }
        }
        if q.isEmpty {
            // in "Gespeicherte Nachrichten" also the folders without a parent (made on another device without one)
            var list = children(of: id)
            if let id, folders.first(where: { $0.id == id })?.isSaved == true {
                list += children(of: nil).filter { !$0.isSaved && $0.id != trashChatId() && !list.contains($0) }
            }
            return list.filter { !offlineFilter || offlineRelevant($0.id) }
        }
        let inside = searchRoot.map { Set(descendants(of: $0.id).map(\.id)) }
        return folders.filter { !$0.isSaved && !isHidden($0.id) && $0.title != Self.settingsTitle && Self.tokenMatch($0.title, q) && (inside == nil || inside!.contains($0.id)) }
    }

    /// Search results always start at the first row.
    func scrollListToTop() {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) {
            guard let root = NSApp.keyWindow?.contentView else { return }
            func find(_ v: NSView) -> NSTableView? {
                if let t = v as? NSTableView, t.numberOfColumns > 1 { return t }
                for s in v.subviews { if let t = find(s) { return t } }
                return nil
            }
            if let t = find(root), t.numberOfRows > 0 { t.scrollRowToVisible(0) }
        }
    }

    func descendants(of id: Int64?) -> [Folder] {
        var out: [Folder] = []
        var seen = Set<Int64>()
        func walk(_ p: Int64?) { for c in children(of: p) where seen.insert(c.id).inserted { out.append(c); walk(c.id) } }
        walk(id)
        return out
    }

    private func scheduleSearch() {
        searchTask?.cancel()
        let q = searchText.trimmingCharacters(in: .whitespaces)
        guard !q.isEmpty, let start = searchRoot ?? folders.first(where: { $0.isSaved }) ?? selected else { searchHits = []; searching = false; return }
        let rootOnly = searchRoot != nil
        searching = true
        searchTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 100_000_000)
            guard let self, !Task.isCancelled else { return }
            var hits: [Item] = []
            var seen = Set<String>()
            let all = rootOnly ? [start] + self.descendants(of: start.id) : [start] + self.folders.filter { $0.id != start.id }
            let scope = Set(all.map(\.id))
            // 1) The local index answers at once: one batched request per folder, all folders in parallel.
            let localHits = self.searchIndex.search(q, folderPathOf: { _ in "" }, limit: 600).map(\.0).filter { scope.contains($0.chat) && !self.isHidden($0.chat) }.prefix(100)
            var byChat: [Int64: [Int64]] = [:]
            for e in localHits { byChat[e.chat, default: []].append(e.msg) }
            let client = self.client
            let fetched: [(Int64, [JSON])] = await withTaskGroup(of: (Int64, [JSON]).self) { g in
                for (chat, ids) in byChat { g.addTask { let r = await client.call(["@type": "getMessages", "chat_id": chat, "message_ids": ids]); return (chat, r.a("messages")) } }
                var out: [(Int64, [JSON])] = []
                for await x in g { out.append(x) }
                return out
            }
            if Task.isCancelled { return }
            for (chat, msgs) in fetched {
                guard let folder = self.folders.first(where: { $0.id == chat }) else { continue }
                for m in msgs {
                    var item = Item.make(chatId: chat, messages: [m], originName: { [weak self] in self?.originName($0) })
                    item.origin = self.pathName(folder)
                    if seen.insert(item.id).inserted { hits.append(item) }
                }
            }
            self.searchHits = hits.sorted { $0.date > $1.date }
            // 2) Telegram's own search adds what the index does not know yet (8 folders at a time).
            let targets = all.filter { !self.isHidden($0.id) && $0.title != Self.settingsTitle }
            var idx = 0
            while idx < targets.count {
                if Task.isCancelled { return }
                let batch = Array(targets[idx..<min(idx + 8, targets.count)]); idx += 8
                let results: [(Folder, [JSON])] = await withTaskGroup(of: (Folder, [JSON]).self) { g in
                    for f in batch { g.addTask { let r = await client.call(["@type": "searchChatMessages", "chat_id": f.id, "query": q, "from_message_id": 0, "offset": 0, "limit": 100]); return (f, r.type == "error" ? [] : r.a("messages")) } }
                    var out: [(Folder, [JSON])] = []
                    for await x in g { out.append(x) }
                    return out
                }
                for (folder, msgs) in results {
                    for m in msgs {
                        let type = m.d("content")?.type ?? ""
                        if type == "messageText" && self.isLinkPost([m], in: folder.id) { continue }
                        if Self.undeletable.contains(type) { continue }
                        var item = Item.make(chatId: folder.id, messages: [m], originName: { [weak self] in self?.originName($0) })
                        item.origin = self.pathName(folder)
                        if seen.insert(item.id).inserted { hits.append(item) }
                    }
                }
                self.searchHits = hits.sorted { $0.date > $1.date }
            }
            if Task.isCancelled { return }
            self.searchHits = hits.sorted { $0.date > $1.date }
            self.searching = false
        }
    }

    /// All words of the query occur in the title, in any order (case and accents ignored).
    static func tokenMatch(_ title: String, _ query: String) -> Bool {
        let t = SearchIndex.fold(title)
        let tokens = SearchIndex.fold(query).split(whereSeparator: { !$0.isLetter && !$0.isNumber })
        return !tokens.isEmpty && tokens.allSatisfy { t.contains($0) }
    }

    func matchesSearch(_ title: String) -> Bool {
        let q = searchText.trimmingCharacters(in: .whitespaces)
        return q.isEmpty || Self.tokenMatch(title, q)
    }

    /// ⌘O / ⌘↓: opens a folder, or the selected files and posts.
    func openSelection() {
        let rows = selectedRows
        if rows.count == 1 { openPrimary(); return }
        var postShown = false
        for r in rows {
            guard let item = r.item else { continue }
            if item.kind == .post { if !postShown { open(item); postShown = true } } else { open(item) }
        }
    }

    /// Return: rename the single selected row in place, like the Finder. Works for folders, files and posts.
    func renameSelection() {
        let rows = selectedRows
        guard rows.count == 1 else { return }
        beginRename(rowId: rows[0].id)
    }

    func beginRename(rowId: String) {
        if rowId.hasPrefix("f"), let id = Int64(rowId.dropFirst()), let f = folders.first(where: { $0.id == id }), !f.isSaved, trashChatId() != f.id {
            renameDraft = f.title
        } else if rowId.hasPrefix("i"), let item = items.first(where: { "i\($0.id)" == rowId }) {
            renameDraft = item.title
        } else { return }
        inlineRename = rowId
    }

    func cancelRename() { inlineRename = nil }

    func commitRename() {
        guard let key = inlineRename else { return }
        inlineRename = nil
        let name = renameDraft.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "\n", with: " ")
        guard !name.isEmpty else { return }
        if key.hasPrefix("f"), let id = Int64(key.dropFirst()) {
            if folders.first(where: { $0.id == id })?.title != name { Task { await renameFolder(id, to: name) } }
        } else if let item = items.first(where: { "i\($0.id)" == key }), item.title != name {
            Task { await rename(item, to: name) }
        }
    }

    /// ⌘⌫: asks for confirmation, then deletes the selected files/posts from Telegram.
    func requestDeleteSelection() {
        let rows = selectedRows
        // a selected pile of files stands for all the files in it
        var seen = Set<String>()
        let items = rows.flatMap { $0.item != nil ? [$0] : ($0.children ?? []) }.compactMap(\.item).filter { seen.insert($0.id).inserted }
        if items.isEmpty {
            let folders = rows.compactMap(\.folder)
            if folders.count == 1 { requestDeleteFolder(folders[0]) }
            else if folders.count > 1 { requestDeleteFolders(Set(folders.map(\.id))) }
            return
        }
        // Goes to the Papierkorb anyway (kept 30 days), so no question. Only permanent deletion asks.
        if !items.contains(where: { $0.chatId == trashChatId() }) {
            Task { await confirmDelete(items) }
            return
        }
        let names = items.prefix(5).map { "„\($0.title)“" }.joined(separator: "\n") + (items.count > 5 ? "\nund \(items.count - 5) weitere" : "")
        let title = items.count == 1 ? "„\(items[0].title)“ löschen?" : "\(items.count) Einträge löschen?"
        let message = (items.count > 1 ? names + "\n\n" : "") + (items.allSatisfy { $0.chatId == trashChatId() }
            ? "Wird für immer aus Telegram gelöscht. Das lässt sich nicht rückgängig machen."
            : "Kommt in den Ordner „Papierkorb“ und wird dort nach 30 Tagen automatisch gelöscht.")
        // Asked outside the key handler; "Nein" is the default answer.
        DispatchQueue.main.async { [weak self] in
            if Self.askDelete(title: title, message: message, icon: Self.deleteIcon(for: items)) { Task { await self?.confirmDelete(items) } }
        }
    }

    /// The icon of the file that is about to be deleted (its type icon), or a stack of documents for several.
    static func deleteIcon(for items: [Item]) -> NSImage? {
        guard items.count == 1, let item = items.first else {
            return NSImage(systemSymbolName: "doc.on.doc.fill", accessibilityDescription: nil)
        }
        let ext = ((item.fileName ?? "") as NSString).pathExtension
        if item.kind == .file, !ext.isEmpty, let type = UTType(filenameExtension: ext) { return IconCache.icon(for: type) }
        return NSImage(systemSymbolName: item.symbol, accessibilityDescription: nil)
    }

    /// Yes/No question with "Nein" as the default button, so Return or Space never delete by accident.
    static func askDelete(title: String, message: String, icon: NSImage? = nil) -> Bool {
        let alert = NSAlert()
        if let icon { alert.icon = icon }
        alert.alertStyle = .warning
        alert.messageText = title
        alert.informativeText = message
        // macOS puts the first button on the right: "Ja" first, so "Nein" sits on the left, but it is the default.
        let yes = alert.addButton(withTitle: "Ja, löschen")
        yes.keyEquivalent = ""
        yes.hasDestructiveAction = true
        let no = alert.addButton(withTitle: "Nein")
        no.keyEquivalent = "\r"
        alert.window.initialFirstResponder = no
        alert.window.defaultButtonCell = no.cell as? NSButtonCell
        return alert.runModal() == .alertFirstButtonReturn
    }

    // MARK: Moving items between folders (drag and drop)

    func dragPayload(for rowId: String) -> NSItemProvider {
        let isFolder = rowId.hasPrefix("f")
        let picked = selection.contains(rowId)
            ? visibleRows.filter { selection.contains($0.id) && (isFolder ? $0.folder != nil : $0.item != nil) }.map(\.id)
            : [rowId]
        let tag = isFolder ? "tffolders:" : "tfitems:"
        let payload = isFolder ? picked.map { String($0.dropFirst()) } : picked
        return NSItemProvider(object: (tag + payload.joined(separator: ",")) as NSString)
    }

    /// Handles a drop of "tfitems:…" (whole list entries) or "tfmsg:chat:id" (one file out of a post) on a folder.
    /// Channel-creation messages cannot be deleted in Telegram, so they are simply not shown.
    static let undeletable: Set<String> = ["messageSupergroupChatCreate", "messageBasicGroupChatCreate", "messageChatUpgradeTo", "messageChatUpgradeFrom"]

    /// Several dragged rows arrive as several strings; they are combined before moving.
    func handleDrops(_ strings: [String], to folder: Folder) -> Bool {
        var items: [String] = [], folders: [String] = [], other: [String] = []
        for s in strings {
            if s.hasPrefix("tfitems:") { items.append(String(s.dropFirst(8))) }
            else if s.hasPrefix("tffolders:") { folders.append(String(s.dropFirst(10))) }
            else { other.append(s) }
        }
        var ok = false
        if !items.isEmpty { ok = handleDrop("tfitems:" + items.joined(separator: ","), to: folder) || ok }
        if !folders.isEmpty { ok = handleDrop("tffolders:" + folders.joined(separator: ","), to: folder) || ok }
        for o in other { ok = handleDrop(o, to: folder) || ok }
        return ok
    }

    /// Drop on the file list itself: a file dragged out of a post becomes its own entry in the current folder.
    /// Handles everything that can be dropped on a folder, the list or the sidebar: files from Finder are uploaded as they are
    /// (as documents, no compression), internal drags (items, folders, files out of posts) keep working.
    func acceptDrop(_ providers: [NSItemProvider], to folder: Folder?, inList: Bool = false, root: Bool = false) -> Bool {
        AppLog.write("Abgelegt: \(providers.count) Element(e) → \(folder?.title ?? (root ? "oberste Ebene" : "aktueller Ordner"))")
        // our own rows carry the internal tag: they are moved or copied, never uploaded again as new files
        let own = providers.contains { $0.hasItemConformingToTypeIdentifier(Self.dragTagType) }
        // the Papierkorb: never an upload. Our own rows are deleted; when the tag got lost on the way, the rows being dragged
        // are the selected ones (a drag in the list always takes the selection)
        if let folder, folder.id == trashChatId(), !own {
            let fromList = Date().timeIntervalSince(DragExport.lastDragStart) < 120
            let picked = selectedRows.compactMap(\.item).filter { $0.chatId != folder.id }
            let pickedFolders = selectedRows.compactMap(\.folder).filter { !$0.isSaved && $0.id != folder.id }
            AppLog.write("Papierkorb: ohne Kennung (Typen: \(providers.flatMap(\.registeredTypeIdentifiers).joined(separator: ", "))), aus der Liste: \(fromList), Auswahl: \(picked.count) Dateien, \(pickedFolders.count) Ordner")
            guard fromList, !(picked.isEmpty && pickedFolders.isEmpty) else { return false }
            // only when what arrived is really ours (a copy in our drag folder or our cache), never a file from the Finder
            let urlProviders = providers.filter { $0.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) }
            var urls: [URL] = []; var left = urlProviders.count
            func finish() {
                let ours = urls.count == urlProviders.count && urls.allSatisfy { $0.path.contains("telefiles-drag-") || $0.path.hasPrefix(CacheSettings.directory.path) }
                AppLog.write("Papierkorb: Dateien \(urls.map(\.lastPathComponent).joined(separator: ", ")) – von Telefiles: \(ours)")
                guard ours else { return }
                if !picked.isEmpty { Task { await self.confirmDelete(picked) } }
                for f in pickedFolders { self.trashFolder(f.id) }
            }
            if urlProviders.isEmpty { finish(); return true }
            for p in urlProviders {
                _ = p.loadObject(ofClass: URL.self) { url, _ in
                    Task { @MainActor in if let url { urls.append(url) }; left -= 1; if left == 0 { finish() } }
                }
            }
            return true
        }
        AppLog.write("Abgelegt: Kennung \(own ? "da" : "fehlt"), Typen: \(providers.flatMap(\.registeredTypeIdentifiers).joined(separator: ", ")), letztes Ziehen: \(DragExport.lastTag ?? "-")")
        // the internal tag can get lost on the way (the file on this Mac is handed over under its own type): a drop of a row that was
        // picked up in this app a moment ago is a move, never an upload of the copy in the drag folder
        if let folder, !own, folder.id != trashChatId(), Date().timeIntervalSince(DragExport.lastDragStart) < 120, let tag = DragExport.lastTag {
            let urlProviders = providers.filter { $0.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) }
            // the drop hands over empty providers (no types at all): nothing from outside, so it is the row picked up a moment ago
            if urlProviders.isEmpty, providers.allSatisfy({ $0.registeredTypeIdentifiers.isEmpty }) {
                AppLog.write("Verschieben (Kennung verloren): \(tag.prefix(60)) → \(folder.title)")
                DragExport.lastTag = nil
                _ = handleDrops(DragExport.lastTags.isEmpty ? [tag] : DragExport.lastTags, to: folder)
                return true
            }
        }
        let fileProviders = own ? [] : providers.filter { $0.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) }
        if !fileProviders.isEmpty {
            guard let target = folder ?? selected else { return false }
            for p in fileProviders {
                _ = p.loadObject(ofClass: URL.self) { url, _ in
                    if let url { Task { @MainActor in await Library.shared.upload(urls: [url], to: target) } }
                }
            }
            return true
        }
        // our own rows: the tag under our own type
        if own {
            var strings: [String] = []; var left = providers.count
            for p in providers {
                p.loadDataRepresentation(forTypeIdentifier: Self.dragTagType) { data, _ in
                    Task { @MainActor in
                        if let data, let s = String(data: data, encoding: .utf8) { strings.append(s) }
                        left -= 1
                        if left == 0 {
                            let lib = Library.shared
                            AppLog.write("Abgelegt: Kennung gelesen: \(strings.joined(separator: " | ").prefix(120))")
                            if root { _ = lib.handleDropsOnRoot(strings) } else if inList { _ = lib.handleDropsInList(strings) } else if let folder { _ = lib.handleDrops(strings, to: folder) }
                        }
                    }
                }
            }
            return true
        }
        let texts = providers.filter { $0.canLoadObject(ofClass: NSString.self) }
        guard !texts.isEmpty else { return false }
        var strings: [String] = []
        var remaining = texts.count
        for p in texts {
            _ = p.loadObject(ofClass: NSString.self) { obj, _ in
                Task { @MainActor in
                    if let s = obj as? String { strings.append(s) }
                    remaining -= 1
                    if remaining == 0 {
                        let lib = Library.shared
                        if root { _ = lib.handleDropsOnRoot(strings) }
                        else if inList { _ = lib.handleDropsInList(strings) }
                        else if let folder { _ = lib.handleDrops(strings, to: folder) }
                    }
                }
            }
        }
        return true
    }

    /// Saves the files of the given entries into the Downloads folder (all media of a post, each under its own name).
    func downloadItems(_ items: [Item]) async {
        let dir = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first ?? URL(fileURLWithPath: NSHomeDirectory() + "/Downloads")
        var saved: [URL] = []
        var stopped = 0
        loading = true
        defer { loading = false; downloadingName = nil }
        for item in items {
            downloadingName = item.title
            let media = item.messages.map { Item.parse($0.d("content") ?? [:]) }.filter { $0.file != nil }
            for (i, p) in media.enumerated() {
                if let fid = p.file { noteDownload(fid, name: p.name ?? item.title, chatId: item.chatId) }
                guard let fid = p.file, let src = await path(forFile: fid) else {
                    if let fid = p.file, cancelledDownloads.remove(fid) != nil { stopped += 1; continue }      // stopped by you: no error
                    error = "„\(item.title)“ konnte nicht geladen werden."; continue
                }
                // A renamed file keeps its new name (the caption) plus the original extension.
                let ext = ((p.name ?? "") as NSString).pathExtension.isEmpty ? (src as NSString).pathExtension : ((p.name ?? "") as NSString).pathExtension
                var base = (media.count == 1 && item.kind == .file) ? item.title : ((p.name ?? "") as NSString).deletingPathExtension
                if base.isEmpty { base = item.title + (media.count > 1 ? " \(i + 1)" : "") }
                if (base as NSString).pathExtension.lowercased() == ext.lowercased(), !ext.isEmpty { base = (base as NSString).deletingPathExtension }
                base = base.replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-")
                var target = dir.appendingPathComponent(ext.isEmpty ? base : base + "." + ext)
                var n = 2
                while FileManager.default.fileExists(atPath: target.path) {
                    target = dir.appendingPathComponent(ext.isEmpty ? "\(base) \(n)" : "\(base) \(n).\(ext)"); n += 1
                }
                do { try FileManager.default.copyItem(atPath: src, toPath: target.path); saved.append(target) }
                catch { self.error = "Speichern nicht möglich: \(error.localizedDescription)" }
            }
        }
        if saved.isEmpty { if error == nil && stopped == 0 { error = "Keine Dateien zum Herunterladen (nur Text)." } }
        else { NSWorkspace.shared.activateFileViewerSelecting(saved) }
    }

    // MARK: Offline folders (copies in ~/Dokumente/Telefiles, kept in sync with Telegram)

    @Published private(set) var offlineRoots: Set<Int64> = Set(((UserDefaults.standard.array(forKey: "telefiles.offline") as? [Int]) ?? []).map { Int64($0) })
    @Published private(set) var offlineState: [Int64: OfflineState] = [:]
    @Published var offlineFilter = false
    private var offlineRunning = false
    @Published private(set) var offlineBusy = false
    @Published private(set) var lastOfflineSync: Date?
    @Published var downloadingName: String?
    /// "Jetzt synchronisieren": checks every offline and linked folder again and retries what failed.
    func syncNow() {
        offlineDeclined.removeAll()
        for k in offlineState.keys { offlineState[k]?.failed = 0; offlineState[k]?.message = nil }
        requestOfflineSync(after: 0)
    }
    private var offlineDirty = false
    private var offlineTimer: Task<Void, Never>?
    private var offlineLoop: Task<Void, Never>?
    private var offlineDeclined = Set<Int64>()
    private var offlineSent = Set<String>()

    static var offlineBase: URL {
        (FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first ?? URL(fileURLWithPath: NSHomeDirectory() + "/Documents"))
            .appendingPathComponent("Telefiles", isDirectory: true)
    }

    func isOfflineRoot(_ id: Int64) -> Bool { offlineRoots.contains(id) }

    /// A folder is offline when it, or any folder above it, was made available offline.
    func isOffline(_ id: Int64) -> Bool {
        if offlineRoots.isEmpty { return false }
        var cur: Int64? = id; var n = 0
        while let c = cur, n < 100 { if offlineRoots.contains(c) { return true }; cur = parent(of: c); n += 1 }
        return false
    }

    /// Offline itself, or has an offline folder somewhere below (so the path stays visible in the filtered tree).
    func offlineRelevant(_ id: Int64) -> Bool {
        isOffline(id) || descendants(of: id).contains { isOffline($0.id) }
    }

    func setOffline(_ f: Folder, _ on: Bool) {
        if on { offlineRoots.insert(f.id) } else { offlineRoots.remove(f.id) }
        UserDefaults.standard.set(offlineRoots.map { Int($0) }, forKey: "telefiles.offline")
        if on { requestOfflineSync(after: 0) }
    }

    func requestRemoveOffline(_ f: Folder) {
        let a = NSAlert()
        a.messageText = "Offline-Kopie von „\(f.title)“ entfernen?"
        a.informativeText = "Die Dateien in Dokumente/Telefiles kommen in den Papierkorb. In Telegram bleibt alles erhalten. Dateien, die du auf dem Mac geändert hast, bleiben liegen."
        a.addButton(withTitle: "Entfernen"); a.addButton(withTitle: "Abbrechen")
        guard a.runModal() == .alertFirstButtonReturn else { return }
        setOffline(f, false)
        let subtree = offlineSubtree(f.id, stopAtOtherRoots: true)
        for sf in subtree { removeLocalCopy(of: sf); offlineState[sf.id] = nil }
    }

    func revealOffline(_ f: Folder) {
        let dir = offlineDir(f)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        NSWorkspace.shared.open(dir)
    }

    private func offlineSubtree(_ root: Int64, stopAtOtherRoots: Bool) -> [Folder] {
        folders.filter { f in
            guard isDescendant(f.id, of: root) else { return false }
            if stopAtOtherRoots {
                var cur: Int64? = f.id; var n = 0
                while let c = cur, c != root, n < 100 { if offlineRoots.contains(c) { return false }; cur = parent(of: c); n += 1 }
            }
            return true
        }
    }

    private func safeName(_ s: String) -> String {
        let t = s.replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-").trimmingCharacters(in: .whitespaces)
        return t.isEmpty ? "Ordner" : t
    }

    func offlineDir(_ f: Folder) -> URL {
        var comps: [String] = []
        var base = Self.offlineBase
        var cur: Int64? = f.id; var n = 0
        while let c = cur, n < 50, let fo = folders.first(where: { $0.id == c }) {
            if let p = linked[c] { base = URL(fileURLWithPath: p, isDirectory: true); break }
            if !fo.isSaved { comps.insert(safeName(fo.title), at: 0) }
            cur = parent(of: c); n += 1
        }
        if comps.isEmpty && base == Self.offlineBase { comps = ["Gespeicherte Nachrichten"] }
        return comps.reduce(base) { $0.appendingPathComponent($1, isDirectory: true) }
    }

    private func readManifest(_ dir: URL) -> OfflineManifest {
        guard let d = try? Data(contentsOf: dir.appendingPathComponent(".telefiles-sync.json")),
              let m = try? JSONDecoder().decode(OfflineManifest.self, from: d) else { return OfflineManifest() }
        return m
    }
    private func writeManifest(_ m: OfflineManifest, _ dir: URL) {
        let enc = JSONEncoder(); enc.outputFormatting = .sortedKeys
        let url = dir.appendingPathComponent(".telefiles-sync.json")
        if let d = try? enc.encode(m), (try? Data(contentsOf: url)) != d { try? d.write(to: url) }   // unchanged: no write, so the watcher does not loop
    }
    private func fileStamp(_ url: URL) -> (mtime: Double, size: Int64)? {
        guard let a = try? FileManager.default.attributesOfItem(atPath: url.path) else { return nil }
        return ((a[.modificationDate] as? Date)?.timeIntervalSince1970 ?? 0, (a[.size] as? NSNumber)?.int64Value ?? 0)
    }

    private func removeLocalCopy(of f: Folder) {
        let dir = offlineDir(f)
        let m = readManifest(dir)
        for (_, e) in m.files {
            let url = dir.appendingPathComponent(e.name)
            if let s = fileStamp(url), s.mtime == e.mtime, s.size == e.localSize { try? FileManager.default.trashItem(at: url, resultingItemURL: nil) }
        }
        try? FileManager.default.removeItem(at: dir.appendingPathComponent(".telefiles-sync.json"))
        if (try? FileManager.default.contentsOfDirectory(atPath: dir.path))?.isEmpty == true { try? FileManager.default.removeItem(at: dir) }
    }

    /// File name on disk: renamed files keep the new name, photos get ".jpg", a post's files keep their own names.
    private func offlineFileName(_ item: Item, _ p: Item.Parsed, index: Int, count: Int) -> String {
        var ext = ((p.name ?? "") as NSString).pathExtension
        if ext.isEmpty && p.symbol == "photo" { ext = "jpg" }
        var base = (count == 1 && item.kind == .file) ? item.title : ((p.name ?? "") as NSString).deletingPathExtension
        if base.isEmpty { base = item.title + (count > 1 ? " \(index + 1)" : "") }
        if !ext.isEmpty, (base as NSString).pathExtension.lowercased() == ext.lowercased() { base = (base as NSString).deletingPathExtension }
        base = safeName(base)
        return ext.isEmpty ? base : base + "." + ext
    }

    func requestOfflineSync(after seconds: Double = 3) {
        offlineDirty = true
        offlineTimer?.cancel()
        offlineTimer = Task { [weak self] in
            if seconds > 0 { try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000)) }
            if !Task.isCancelled { await self?.runOfflineSync() }
        }
    }

    /// Checks everything again every few minutes (changes on Telegram's side that arrive as updates trigger it sooner).
    func startOfflineLoop() {
        guard offlineLoop == nil else { return }
        startOfflineWatcher()
        offlineLoop = Task { [weak self] in
            while !Task.isCancelled {
                self?.requestOfflineSync(after: 0)
                await self?.purgeTrash()
                try? await Task.sleep(nanoseconds: 3 * 60 * 1_000_000_000)
            }
        }
    }

    /// Watches ~/Dokumente/Telefiles, so files added or changed in Finder are uploaded within seconds.
    private var fsStream: FSEventStreamRef?
    func restartOfflineWatcher() {
        if let s = fsStream { FSEventStreamStop(s); FSEventStreamInvalidate(s); FSEventStreamRelease(s); fsStream = nil }
        startOfflineWatcher()
    }
    private func startOfflineWatcher() {
        guard fsStream == nil else { return }
        try? FileManager.default.createDirectory(at: Self.offlineBase, withIntermediateDirectories: true)
        var ctx = FSEventStreamContext(version: 0, info: Unmanaged.passUnretained(self).toOpaque(), retain: nil, release: nil, copyDescription: nil)
        let cb: FSEventStreamCallback = { _, info, _, _, _, _ in
            guard let info else { return }
            let lib = Unmanaged<Library>.fromOpaque(info).takeUnretainedValue()
            Task { @MainActor in if !lib.offlineRoots.isEmpty { lib.requestOfflineSync(after: 3) } }
        }
        guard let s = FSEventStreamCreate(nil, cb, &ctx, ([Self.offlineBase.path] + Array(linked.values)) as CFArray, FSEventStreamEventId(kFSEventStreamEventIdSinceNow), 2.0,
                                          FSEventStreamCreateFlags(kFSEventStreamCreateFlagFileEvents | kFSEventStreamCreateFlagUseCFTypes)) else { return }
        FSEventStreamSetDispatchQueue(s, .main)
        FSEventStreamStart(s)
        fsStream = s
    }

    private var viewReload: Task<Void, Never>?
    private var pollLoop: Task<Void, Never>?

    /// Realtime: when the open folder changes in Telegram (another device, the official app), the list updates quietly.
    private func scheduleViewReload() {
        viewReload?.cancel()
        viewReload = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 800_000_000)
            guard !Task.isCancelled, let self, let f = self.selected, !self.loading else { return }
            await self.loadItems(for: f, quiet: true)
        }
    }

    /// Safety net in case an update gets lost: re-reads the open folder every 20 seconds.
    func startPollLoop() {
        guard pollLoop == nil else { return }
        pollLoop = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 20_000_000_000)
                guard let self, NSApp.isActive, let f = self.selected, !self.loading, self.composing == nil else { continue }
                await self.loadItems(for: f, quiet: true)
            }
        }
    }

    private func noteChatChanged(_ chatId: Int64) {
        if selected?.id == chatId { scheduleViewReload() }
        if !offlineRoots.isEmpty, isOffline(chatId) { requestOfflineSync() }
    }

    private func runOfflineSync() async {
        guard !offlineRunning else { return }
        if expensiveNet { return }          // hotspot / Low Data Mode: offline copies wait for a normal connection
        offlineRunning = true; offlineBusy = true
        defer { offlineRunning = false; offlineBusy = false; lastOfflineSync = Date() }
        while offlineDirty {
            offlineDirty = false
            await syncLinkedStructure()
            var done = Set<Int64>()
            for root in offlineRoots {
                for f in offlineSubtree(root, stopAtOtherRoots: false) where done.insert(f.id).inserted {
                    await syncOfflineFolder(f)
                }
            }
        }
    }

    private func syncOfflineFolder(_ f: Folder) async {
        var st = OfflineState(syncing: true)
        st.modified = offlineState[f.id]?.modified ?? 0
        offlineState[f.id] = st
        // 1. read the folder from Telegram; on an error nothing is deleted
        var all: [JSON] = []
        var from: Int64 = 0
        for _ in 0..<60 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": f.id, "from_message_id": from, "offset": 0, "limit": 100, "only_local": offlineNow])
            if r.type == "error" { st.syncing = false; st.failed = 1; st.message = "Telegram antwortet nicht: \(r.s("message") ?? "Fehler")"; offlineState[f.id] = st; return }
            let msgs = r.a("messages")
            if msgs.isEmpty { break }
            all += msgs
            from = msgs.last!.i("id")
        }
        var groups: [[JSON]] = []
        var albumIndex: [Int64: Int] = [:]
        for m in all {
            let album = m.i("media_album_id")
            if album != 0, let idx = albumIndex[album] { groups[idx].append(m); continue }
            if album != 0 { albumIndex[album] = groups.count }
            groups.append([m])
        }
        groups = groups.filter { !isLinkPost($0, in: f.id) && !Self.undeletable.contains($0.first?.d("content")?.type ?? "") }
        struct Want { let msgId: Int64; let fileId: Int; let name: String; let size: Int64 }
        var wants: [Want] = []
        var usedNames = Set<String>()
        for g in groups {
            let item = Item.make(chatId: f.id, messages: g, originName: { _ in nil })
            let parsed = item.messages.map { ($0.i("id"), Item.parse($0.d("content") ?? [:])) }.filter { $0.1.file != nil }
            for (i, pair) in parsed.enumerated() {
                var name = offlineFileName(item, pair.1, index: i, count: parsed.count)
                var n = 2
                while !usedNames.insert(name.lowercased()).inserted {
                    let ext = (name as NSString).pathExtension, base = (name as NSString).deletingPathExtension
                    name = ext.isEmpty ? "\(base) \(n)" : "\(base) \(n).\(ext)"; n += 1
                }
                wants.append(Want(msgId: pair.0, fileId: pair.1.file!, name: name, size: pair.1.size))
            }
        }
        // 2. compare with what is on disk
        let dir = offlineDir(f)
        var manifest = readManifest(dir)
        let fm = FileManager.default
        if !wants.isEmpty { try? fm.createDirectory(at: dir, withIntermediateDirectories: true) }
        let newBytes = wants.filter { manifest.files[String($0.msgId)] == nil }.reduce(Int64(0)) { $0 + $1.size }
        if newBytes > 5_000_000_000, !offlineDeclined.contains(f.id) {
            let a = NSAlert()
            a.messageText = "„\(f.title)“ ist \(ByteCountFormatter.string(fromByteCount: newBytes, countStyle: .file)) groß."
            a.informativeText = "So viel wird in Dokumente/Telefiles gespeichert. Fortfahren?"
            a.addButton(withTitle: "Laden"); a.addButton(withTitle: "Überspringen")
            if a.runModal() != .alertFirstButtonReturn { offlineDeclined.insert(f.id) }
        }
        if offlineDeclined.contains(f.id) { st.syncing = false; offlineState[f.id] = st; return }
        st.total = wants.count; st.modified = 0
        offlineState[f.id] = st
        var replace: [(String, OfflineEntry)] = []
        // files that were uploaded from here earlier and now show up in Telegram are adopted, not downloaded again
        for w in wants where manifest.files[String(w.msgId)] == nil {
            let url = dir.appendingPathComponent(w.name)
            if let s = fileStamp(url), s.size == w.size, !manifest.files.values.contains(where: { $0.name == w.name }) {
                manifest.files[String(w.msgId)] = OfflineEntry(name: w.name, size: w.size, mtime: s.mtime, localSize: s.size)
            }
        }
        // files deleted on this Mac go to the Papierkorb (only when the folder itself still exists)
        if fm.fileExists(atPath: dir.path) {
            let gone = manifest.files.filter { k, e in wants.contains { String($0.msgId) == k } && !fm.fileExists(atPath: dir.appendingPathComponent(e.name).path) }
            if !gone.isEmpty, gone.count < max(manifest.files.count, 1) || gone.count <= 3 {
                let ids = gone.keys.compactMap { Int64($0) }
                if await moveToTrash(chat: f.id, messageIds: ids) {
                    for k in gone.keys { manifest.files[k] = nil }
                    wants.removeAll { gone.keys.contains(String($0.msgId)) }
                    if selected?.id == f.id { Task { try? await Task.sleep(nanoseconds: 4_000_000_000); if let s = selected, s.id == f.id { await loadItems(for: s) } } }
                }
            }
        }
        for w in wants {
            let key = String(w.msgId)
            if var e = manifest.files[key] {
                let cur = dir.appendingPathComponent(e.name)
                if let s = fileStamp(cur) {
                    if s.mtime != e.mtime || s.size != e.localSize { replace.append((key, e)); st.done += 1; offlineState[f.id] = st; continue }   // changed here: uploaded below
                    if e.name != w.name {
                        let target = dir.appendingPathComponent(w.name)
                        if !fm.fileExists(atPath: target.path), (try? fm.moveItem(at: cur, to: target)) != nil { e.name = w.name; manifest.files[key] = e }
                    }
                    if e.size == w.size || w.size == 0 { st.done += 1; offlineState[f.id] = st; continue }
                    try? fm.removeItem(at: dir.appendingPathComponent(e.name))      // new version: replace the old file
                }
                manifest.files[key] = nil
            }
            if Direct.shared.expects(chat: f.id, name: w.name) { continue }      // is coming in directly from another device
            guard let src = await path(forFile: w.fileId) else { st.failed += 1; st.message = "„\(w.name)“ konnte nicht aus Telegram geladen werden (\(lastFileError)). Wird beim nächsten Sync erneut versucht."; offlineState[f.id] = st; continue }
            var target = dir.appendingPathComponent(w.name)
            var n = 2
            while fm.fileExists(atPath: target.path) {
                let ext = (w.name as NSString).pathExtension, base = (w.name as NSString).deletingPathExtension
                target = dir.appendingPathComponent(ext.isEmpty ? "\(base) \(n)" : "\(base) \(n).\(ext)"); n += 1
            }
            do {
                try fm.copyItem(atPath: src, toPath: target.path)
                if let s = fileStamp(target) { manifest.files[key] = OfflineEntry(name: target.lastPathComponent, size: w.size, mtime: s.mtime, localSize: s.size) }
                st.done += 1
            } catch { st.failed += 1; st.message = "„\(w.name)“ konnte nicht gespeichert werden (Speicherplatz?)." }
            offlineState[f.id] = st
            writeManifest(manifest, dir)
        }
        // 3. upload what was added or changed on this Mac
        let known = Set(manifest.files.values.map(\.name))
        var todo: [(url: URL, old: String?)] = []
        for (key, e) in replace { todo.append((dir.appendingPathComponent(e.name), key)) }
        if let names = try? fm.contentsOfDirectory(atPath: dir.path) {
            for n in names where !n.hasPrefix(".") && !n.hasPrefix("~") && !known.contains(n) && !replace.contains(where: { $0.1.name == n }) {
                let ext = (n as NSString).pathExtension.lowercased()
                if ["part", "crdownload", "download", "tmp"].contains(ext) { continue }
                var isDir: ObjCBool = false
                if fm.fileExists(atPath: dir.appendingPathComponent(n).path, isDirectory: &isDir), !isDir.boolValue { todo.append((dir.appendingPathComponent(n), nil)) }
            }
        }
        var sentAny = false
        let wantedNames = Set(wants.map { $0.name })
        var ghosts: [GhostFile] = todo.compactMap { u in
            guard let s = fileStamp(u.url), s.size > 0, u.old == nil, !wantedNames.contains(u.url.lastPathComponent) else { return nil }
            return GhostFile(name: u.url.lastPathComponent, size: s.size, date: Date(timeIntervalSince1970: s.mtime))
        }
        if linked[f.id] != nil || isLinkedDescendant(f.id) { setPending(files: ghosts, dirs: nil, for: f.id) }
        st.total += todo.count; offlineState[f.id] = st
        for u in todo {
            defer { st.done += 1; offlineState[f.id] = st }
            ghosts.removeAll { $0.name == u.url.lastPathComponent }
            guard let s = fileStamp(u.url) else { continue }
            let sig = "\(u.url.path)|\(s.mtime)|\(s.size)"
            if offlineSent.contains(sig) { continue }
            if s.size == 0 { continue }
            if s.size <= Self.maxFileSize, !(await throttleSend()) { st.failed += 1; st.message = "Telegram bremst gerade das Senden. Es geht automatisch weiter."; break }
            if s.size > Self.maxFileSize {
                // Too big for Telegram: a text post tells where the file is, so it is still visible on the other devices.
                let lsig = "\(u.url.lastPathComponent)|\(s.size)|\(s.mtime)"
                var large = manifest.large ?? [:]
                if large[lsig] == nil {
                    let ext = u.url.pathExtension
                    let kind = UTType(filenameExtension: ext)?.localizedDescription ?? "Datei"
                    let device = Host.current().localizedName ?? "dem Mac"
                    let text = "📎 \(u.url.lastPathComponent)\n\(kind)\(ext.isEmpty ? "" : " (\(ext.uppercased()))") · \(ByteCountFormatter.string(fromByteCount: s.size, countStyle: .file))\n\nZu groß für Telegram (max. \(Self.maxFileLabel)) und deshalb nicht hochgeladen. Die Datei liegt nur auf „\(device)“ in:\n\(u.url.deletingLastPathComponent().path)"
                    let r = await client.call(["@type": "sendMessage", "chat_id": f.id, "input_message_content": [
                        "@type": "inputMessageText", "text": ["@type": "formattedText", "text": text] as JSON,
                        "link_preview_options": ["@type": "linkPreviewOptions", "is_disabled": true] as JSON] as JSON])
                    if r.type != "error" { large[lsig] = true; manifest.large = large; sentAny = true }
                }
                continue
            }
            let r = await client.call([
                "@type": "sendMessage", "chat_id": f.id,
                "input_message_content": ["@type": "inputMessageDocument",
                    "document": ["@type": "inputDocument", "document": ["@type": "inputFileLocal", "path": u.url.path] as JSON,
                                 "disable_content_type_detection": true] as JSON] as JSON,
            ])
            noteFlood(r.s("message"))
            if r.type == "error" { st.failed += 1; st.message = "„\(u.url.lastPathComponent)“ konnte nicht hochgeladen werden: \(r.s("message") ?? "Fehler")"; if u.old != nil { st.modified += 1 }; continue }
            offlineSent.insert(sig); sentAny = true
            setPending(files: ghosts, dirs: nil, for: f.id)
            let fid = Int(r.d("content")?.d("document")?.d("document")?.i("id") ?? 0)
            self.uploads.append(Upload(id: r.i("id"), name: u.url.lastPathComponent, fileId: fid, chatId: f.id, size: s.size))
            if let old = u.old, let mid = Int64(old) {
                _ = await client.call(["@type": "deleteMessages", "chat_id": f.id, "message_ids": [mid], "revoke": true])
                manifest.files[old] = nil
            }
        }
        if sentAny {
            requestOfflineSync(after: 20)
            if selected?.id == f.id { Task { try? await Task.sleep(nanoseconds: 4_000_000_000); if let s = selected, s.id == f.id { await loadItems(for: s) } } }
        }
        // 4. files that are gone from Telegram are removed here, unless the user changed them
        if !wants.isEmpty || manifest.files.isEmpty {
            let wantedKeys = Set(wants.map { String($0.msgId) })
            for (key, e) in manifest.files where !wantedKeys.contains(key) {
                let url = dir.appendingPathComponent(e.name)
                if let s = fileStamp(url), s.mtime == e.mtime, s.size == e.localSize { try? fm.trashItem(at: url, resultingItemURL: nil) }
                manifest.files[key] = nil
            }
        }
        if !manifest.files.isEmpty || fm.fileExists(atPath: dir.path) { writeManifest(manifest, dir) }
        st.syncing = false
        offlineState[f.id] = st
    }

    // MARK: Papierkorb (deleted files wait 30 days in a channel)

    static let trashTitle = "Papierkorb"
    private var trashPurged: Date?

    func trashChatId() -> Int64? {
        trashChatIds().first
    }
    /// All Papierkorb channels (normally one). The oldest (lowest id) is the one every device uses.
    func trashChatIds() -> [Int64] {
        chats.filter { $0.value.s("title") == Self.trashTitle && isManaged($0.value) }.map { $0.key }.sorted(by: >)
    }
    /// Two devices can each have created a Papierkorb: move the entries of the extra ones into the main one.
    func mergeTrashDuplicates() async {
        let ids = trashChatIds()
        guard ids.count > 1, let main = ids.first else { return }
        for dup in ids.dropFirst() {
            var mv: [Int64] = []
            var from: Int64 = 0
            for _ in 0..<200 {
                let r = await client.call(["@type": "getChatHistory", "chat_id": dup, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
                let msgs = r.a("messages")
                if r.type == "error" || msgs.isEmpty { break }
                mv += msgs.filter { !Self.undeletable.contains($0.d("content")?.type ?? "") && !($0.d("content")?.d("text")?.s("text") ?? "").hasPrefix("TELEFILES-TRASHMAP") }.map { $0.i("id") }
                from = msgs.last!.i("id")
            }
            var i = 0
            while i < mv.count {
                let part = Array(mv[i..<min(i + 100, mv.count)]); i += 100
                let r = await client.call(["@type": "forwardMessages", "chat_id": main, "from_chat_id": dup, "message_ids": part, "send_copy": true, "remove_caption": false])
                if r.type == "error" || r.a("messages").isEmpty { return }
                _ = await client.call(["@type": "deleteMessages", "chat_id": dup, "message_ids": part, "revoke": true])
            }
        }
    }

    // MARK: How much is in each folder (like on the phone): its own files, added up with the subfolders when shown
    @Published private(set) var folderBytes: [Int64: Int64] = {
        let d = UserDefaults.standard.dictionary(forKey: "telefiles.folderBytes") as? [String: NSNumber] ?? [:]
        return Dictionary(uniqueKeysWithValues: d.compactMap { k, v in Int64(k).map { ($0, v.int64Value) } })
    }()
    nonisolated static func bytesOf(_ msgs: [JSON]) -> Int64 { msgs.reduce(0) { $0 + max(0, Item.parse($1.d("content") ?? [:]).size) } }
    /// Moves a size between folders at once (a file into the Papierkorb, back out, or gone for good), so the numbers change in real time.
    func shiftBytes(_ n: Int64, from: Int64?, to: Int64?) {
        if n <= 0 { return }
        if let from, let b = folderBytes[from] { noteFolderBytes(from, max(0, b - n)) }
        if let to, let b = folderBytes[to] { noteFolderBytes(to, b + n) }
    }
    func noteFolderBytes(_ id: Int64, _ b: Int64) {
        if folderBytes[id] == b { return }
        folderBytes[id] = b
        UserDefaults.standard.set(Dictionary(uniqueKeysWithValues: folderBytes.map { (String($0.key), NSNumber(value: $0.value)) }), forKey: "telefiles.folderBytes")
    }
    /// Everything in the folder and below it (nil while it was never counted).
    func folderTotalBytes(_ id: Int64) -> Int64? {
        guard let own = folderBytes[id] else { return nil }
        return own + descendants(of: id).reduce(0) { $0 + (folderBytes[$1.id] ?? 0) }
    }
    /// All your files together (Meine Dateien and every folder that is not in the Papierkorb); nil while never counted.
    func allBytes() -> Int64? {
        if folderBytes.isEmpty { return nil }
        let t = trashChatId()
        return folders.filter { $0.id != t && trashedFolders[$0.id] == nil && !$0.isSaved }.reduce(folderBytes[myUserId] ?? 0) { $0 + (folderBytes[$1.id] ?? 0) }
    }
    // MARK: Course progress: the videos of a folder (and its subfolders) – how much is watched, how much is left
    /// Per folder: the Telegram unique id of each video → its length in ms (0 when unknown).
    @Published private(set) var folderVideos: [Int64: [String: Int64]] = {
        let d = UserDefaults.standard.dictionary(forKey: "telefiles.folderVideos") as? [String: [String: NSNumber]] ?? [:]
        return Dictionary(uniqueKeysWithValues: d.compactMap { k, v in Int64(k).map { ($0, v.mapValues { $0.int64Value }) } })
    }()
    nonisolated static func videosOf(_ msgs: [JSON]) -> [String: Int64] {
        var out: [String: Int64] = [:]
        for m in msgs {
            guard let c = m.d("content") else { continue }
            var f: JSON?; var dur: Int64 = 0
            if c.type == "messageVideo" { f = c.d("video")?.d("video"); dur = c.d("video")?.i("duration") ?? 0 }
            else if c.type == "messageDocument", let d = c.d("document"), (d.s("mime_type") ?? "").hasPrefix("video/") || ["mp4", "mov", "m4v", "mkv", "webm", "avi"].contains(((d.s("file_name") ?? "") as NSString).pathExtension.lowercased()) { f = d.d("document") }
            if let k = f?.d("remote")?.s("unique_id"), !k.isEmpty { out[k] = dur * 1000 }
        }
        return out
    }
    func noteFolderVideos(_ id: Int64, _ v: [String: Int64]) {
        if folderVideos[id] == v { return }
        folderVideos[id] = v.isEmpty ? nil : v
        UserDefaults.standard.set(Dictionary(uniqueKeysWithValues: folderVideos.map { (String($0.key), $0.value.mapValues { NSNumber(value: $0) }) }), forKey: "telefiles.folderVideos")
    }
    struct CourseProgress { let videos: Int; let seen: Int; let watchedMs: Int64; let totalMs: Int64
        var fraction: Double { totalMs > 0 ? min(1, Double(watchedMs) / Double(totalMs)) : (videos > 0 ? Double(seen) / Double(videos) : 0) }
        var leftMs: Int64 { max(0, totalMs - watchedMs) }
    }
    /// How far you are in the videos of a folder and its subfolders (nil with fewer than 2 videos). Lengths come from the
    /// messages or, if missing there, from what the player found out; positions are the shared listening states.
    func courseProgress(_ id: Int64) -> CourseProgress? {
        var all: [String: Int64] = folderVideos[id] ?? [:]
        for d in descendants(of: id) { for (k, v) in folderVideos[d.id] ?? [:] { all[k] = v } }
        guard all.count >= 2 else { return nil }
        var watched: Int64 = 0, total: Int64 = 0, seen = 0
        for (k, d) in all {
            let st = Listening.shared.state(k)
            let len = d > 0 ? d : (st?.len ?? 0)
            total += len
            if let st, st.done > 0 { watched += len; seen += 1 }
            else if let st { watched += min(len, max(0, st.pos)) }
        }
        return CourseProgress(videos: all.count, seen: seen, watchedMs: watched, totalMs: total)
    }
    static func hoursText(_ ms: Int64) -> String {
        let m = Int(ms / 60_000)
        if m < 60 { return "\(max(1, m)) Min." }
        return m % 60 == 0 ? "\(m / 60) Std." : "\(m / 60) Std. \(m % 60) Min."
    }

    /// The Papierkorb: its own files plus the deleted folders.
    func trashBytes() -> Int64? {
        guard let t = trashChatId(), let own = folderBytes[t] else { return nil }
        return own + folders.filter { trashedFolders[$0.id] != nil }.reduce(0) { $0 + (folderBytes[$1.id] ?? 0) }
    }
    private var measuring = false
    /// Counts all folders from what TDLib keeps on this Mac (nothing is downloaded); at start and every 6 hours.
    func measureFolders() async {
        if measuring { return }
        measuring = true; defer { measuring = false }
        for id in Set(folders.map(\.id) + [trashChatId()].compactMap { $0 }) where id != myUserId {
            // the Papierkorb is emptied from other devices too: open it once so that Telegram tells this Mac what is gone, and drop what is gone
            if id == trashChatId() && !offlineNow {
                _ = await client.call(["@type": "openChat", "chat_id": id]); try? await Task.sleep(nanoseconds: 1_200_000_000)
                _ = await client.call(["@type": "closeChat", "chat_id": id])
                await reconcileTrash(force: true)
            }
            var from: Int64 = 0, sum: Int64 = 0, n = 0
            var vids: [String: Int64] = [:]
            while n < 60 {
                let r = await client.call(["@type": "getChatHistory", "chat_id": id, "from_message_id": from, "offset": 0, "limit": 100, "only_local": true])
                let ms = r.a("messages"); if r.type == "error" || ms.isEmpty { break }
                sum += Self.bytesOf(ms); vids.merge(Self.videosOf(ms)) { a, _ in a }; from = ms.last!.i("id"); n += 1
            }
            if n > 0 || folderBytes[id] == nil { noteFolderBytes(id, sum) }
            if n > 0 { noteFolderVideos(id, vids) }
        }
    }

    // MARK: Heard media leave by themselves (per folder, like on the phone; off unless switched on)
    static let heardKeepDays = 5
    func autoTrashOn(_ id: Int64) -> Bool { UserDefaults.standard.bool(forKey: "telefiles.autotrash.\(id)") }
    func setAutoTrash(_ id: Int64, _ on: Bool) { UserDefaults.standard.set(on, forKey: "telefiles.autotrash.\(id)"); objectWillChange.send(); if on { Task { await trashHeard() } } }
    /// Days until a heard entry goes into the Papierkorb (nil: it does not).
    func heardDaysLeft(_ it: Item) -> Int? {
        guard autoTrashOn(it.chatId), let st = Listening.shared.state(it.mediaKey), st.done > 0 else { return nil }
        let left = (Double(st.done) + Double(Self.heardKeepDays) * 86_400_000 - Date().timeIntervalSince1970 * 1000) / 86_400_000
        return max(0, Int(left.rounded(.up)))
    }
    private var heardTrashing = Set<String>()
    /// Heard more than 5 days ago, in a folder where this is on: into the Papierkorb.
    func trashHeard() async {
        guard let f = selected, autoTrashOn(f.id), f.id != trashChatId() else { return }
        let due = items.filter { $0.chatId == f.id && !heardTrashing.contains($0.id) && heardDaysLeft($0) == 0 }
        if due.isEmpty { return }
        for it in due { heardTrashing.insert(it.id); AppLog.write("Gehört, wird gelöscht: \(it.title)"); await moveToTrash(chat: it.chatId, messageIds: it.messages.map { $0.i("id") }) }
        reload()
    }

    /// Copies the messages into the "Papierkorb" channel (created on first use) and deletes the originals afterwards.
    @discardableResult
    func moveToTrash(chat: Int64, messageIds: [Int64], forwarded: Bool = false) async -> Bool {
        guard !messageIds.isEmpty else { return true }
        var trash = trashChatId()
        if trash == nil {
            let r = await client.call(["@type": "createNewSupergroupChat", "title": Self.trashTitle, "is_channel": true,
                                       "description": "Gelöschte Dateien von Telefiles. Einträge werden nach 30 Tagen automatisch endgültig gelöscht."])
            if r.type == "error" { error = "Papierkorb nicht möglich: \(r.s("message") ?? "")"; return false }
            chats[r.i("id")] = r
            trash = r.i("id")
            _ = await client.call(["@type": "addChatToList", "chat_id": r.i("id"), "chat_list": ["@type": "chatListArchive"] as JSON])
            await scanFolders()
        }
        guard let t = trash else { return false }
        let r = await client.call(["@type": "forwardMessages", "chat_id": t, "from_chat_id": chat,
                                   "message_ids": messageIds, "send_copy": !forwarded, "remove_caption": false])
        if r.type == "error" { error = "In den Papierkorb nicht möglich: \(r.s("message") ?? "")"; return false }
        let msgs = r.a("messages").filter { $0.i("id") != 0 }
        if msgs.isEmpty { error = "In den Papierkorb nicht möglich (Telegram hat nichts kopiert)."; return false }
        if msgs.count < messageIds.count { error = "Papierkorb: Telegram hat nur \(msgs.count) von \(messageIds.count) Einträgen kopiert."; return false }
        shiftBytes(Self.bytesOf(msgs), from: chat, to: t)
        // Only copies that are still being sent report "sent" later; the others are done already and must not be waited for.
        let new = msgs.filter { $0["sending_state"] != nil }.map { $0.i("id") }
        for m in msgs { if m["sending_state"] != nil { pendingTrashOrigin[m.i("id")] = chat } else { recordTrashOrigin(m.i("id"), chat) } }
        await deleteAfterSend(temps: new, chatId: chat, deleteIds: messageIds, destChat: t)
        return true
    }

    /// Entries of the Papierkorb that this Mac still has stored but that are gone in Telegram (emptied or restored on the phone): asked from
    /// Telegram's own search, and only those that Telegram does not know any more are removed from the Mac (deleting a message that is already gone
    /// only cleans the local copy). Anything that cannot be checked for certain stays.
    private var trashChecked = Date.distantPast
    @discardableResult
    func reconcileTrash(force: Bool = false) async -> Int {
        guard let t = trashChatId(), !offlineNow else { return 0 }
        if !force && Date().timeIntervalSince(trashChecked) < 600 { return 0 }
        trashChecked = Date()
        let kinds: [String: String] = ["searchMessagesFilterDocument": "messageDocument", "searchMessagesFilterPhoto": "messagePhoto", "searchMessagesFilterVideo": "messageVideo",
                                       "searchMessagesFilterAudio": "messageAudio", "searchMessagesFilterVoiceNote": "messageVoiceNote", "searchMessagesFilterVideoNote": "messageVideoNote", "searchMessagesFilterAnimation": "messageAnimation"]
        var server = Set<Int64>()
        for filter in kinds.keys {
            var from: Int64 = 0, pages = 0
            while pages < 300 {
                let r = await client.call(["@type": "searchChatMessages", "chat_id": t, "query": "", "from_message_id": from, "offset": 0, "limit": 100, "filter": ["@type": filter] as JSON])
                if r.type == "error" { return 0 }          // not sure: change nothing
                let ms = r.a("messages"); if ms.isEmpty { break }
                ms.forEach { server.insert($0.i("id")) }
                let next = r.i("next_from_message_id"); if next == 0 || next == from { break }
                from = next; pages += 1
            }
            if pages >= 300 { return 0 }
        }
        if server.isEmpty { return 0 }          // nothing found at all: more likely a failed search than an empty Papierkorb – change nothing
        let now = Int(Date().timeIntervalSince1970)
        var stale: [Int64] = [], from: Int64 = 0, pg = 0
        while pg < 200 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": t, "from_message_id": from, "offset": 0, "limit": 100, "only_local": true])
            let ms = r.a("messages"); if r.type == "error" || ms.isEmpty { break }
            for m in ms {
                guard kinds.values.contains(m.d("content")?.type ?? "") else { continue }
                if m["sending_state"] != nil { continue }
                if now - Int(m.i("date")) < 600 { continue }          // just put there: Telegram's search may not know it yet
                if !server.contains(m.i("id")) { stale.append(m.i("id")) }
            }
            from = ms.last!.i("id"); pg += 1
        }
        if stale.isEmpty { return 0 }
        AppLog.write("Papierkorb: \(stale.count) Einträge sind bei Telegram nicht mehr da und werden auf dem Mac bereinigt")
        var i = 0
        while i < stale.count { _ = await client.call(["@type": "deleteMessages", "chat_id": t, "message_ids": Array(stale[i..<min(i + 100, stale.count)]), "revoke": true]); i += 100 }
        return stale.count
    }

    func requestEmptyTrash() {
        DispatchQueue.main.async { [weak self] in
            if Self.askDelete(title: "Papierkorb leeren?", message: "Alle Einträge und alle Ordner im Papierkorb werden für immer aus Telegram gelöscht. Das lässt sich nicht rückgängig machen.", icon: NSImage(systemSymbolName: "trash.fill", accessibilityDescription: nil)) {
                Task { await self?.emptyTrash() }
            }
        }
    }

    func emptyTrash() async {
        await mergeTrashDuplicates()
        guard let t = trashChatId() else { return }
        loading = true
        defer { loading = false }
        var ids: [Int64] = []
        var from: Int64 = 0
        for _ in 0..<200 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": t, "from_message_id": from, "offset": 0, "limit": 100, "only_local": offlineNow])
            let msgs = r.a("messages")
            if r.type == "error" || msgs.isEmpty { break }
            ids += msgs.filter { !Self.undeletable.contains($0.d("content")?.type ?? "") }.map { $0.i("id") }
            from = msgs.last!.i("id")
        }
        var i = 0
        while i < ids.count {
            let r = await client.call(["@type": "deleteMessages", "chat_id": t, "message_ids": Array(ids[i..<min(i + 100, ids.count)]), "revoke": true])
            if r.type == "error" { error = "Papierkorb leeren nicht möglich: \(r.s("message") ?? "")"; break }
            i += 100
        }
        // deleted folders go for good too (the topmost ones; their subfolders go with them)
        for id in trashedFolders.keys {
            guard let f = folders.first(where: { $0.id == id }) else { trashedFolders[id] = nil; continue }
            if isOwner(id) { await confirmDeleteFolder(f) } else { hidden.insert(id); saveHidden() }
            trashedFolders[id] = nil; stamp([id])
        }
        saveTrashedFolders()
        noteFolderBytes(t, 0)
        selection = []
        if let s = selected, s.id == t { await loadItems(for: s) }
    }

    /// Removes everything from the Papierkorb that has been there for more than 30 days (the copy's date is the day it was deleted).
    func purgeTrash() async {
        await mergeTrashDuplicates()
        guard let t = trashChatId() else { return }
        if let last = trashPurged, Date().timeIntervalSince(last) < 6 * 3600 { return }
        trashPurged = Date()
        let limit = Int(Date().timeIntervalSince1970) - 30 * 86400
        var old: [Int64] = []
        var from: Int64 = 0
        for _ in 0..<100 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": t, "from_message_id": from, "offset": 0, "limit": 100, "only_local": offlineNow])
            let msgs = r.a("messages")
            if r.type == "error" || msgs.isEmpty { break }
            old += msgs.filter { $0.i("date") < limit && !Self.undeletable.contains($0.d("content")?.type ?? "") }.map { $0.i("id") }
            from = msgs.last!.i("id")
        }
        var i = 0
        while i < old.count {
            _ = await client.call(["@type": "deleteMessages", "chat_id": t, "message_ids": Array(old[i..<min(i + 100, old.count)]), "revoke": true])
            i += 100
        }
    }

    // MARK: Linked Mac folders (a folder on this Mac that is kept in sync with a Telegram folder)

    @Published private(set) var linked: [Int64: String] = {
        var m: [Int64: String] = [:]
        for e in (UserDefaults.standard.stringArray(forKey: "telefiles.linked") ?? []) {
            let p = e.split(separator: "|", maxSplits: 1); if p.count == 2, let id = Int64(p[0]) { m[id] = String(p[1]) }
        }
        return m
    }()

    private func saveLinked() {
        UserDefaults.standard.set(linked.map { "\($0.key)|\($0.value)" }, forKey: "telefiles.linked")
        restartOfflineWatcher()
    }

    /// Asks for a folder on this Mac and links it with a new Telegram folder of the same name.
    func linkMacFolder() {
        let p = NSOpenPanel()
        p.canChooseDirectories = true; p.canChooseFiles = false; p.allowsMultipleSelection = false
        p.prompt = "Verknüpfen"; p.message = "Ordner wählen, der mit Telegram synchron gehalten wird"
        guard p.runModal() == .OK, let url = p.url else { return }
        if linked.values.contains(url.path) { error = "Dieser Ordner ist schon verknüpft."; return }
        var count = 0, bytes: Int64 = 0, large = 0, dirs = 0
        if let en = FileManager.default.enumerator(at: url, includingPropertiesForKeys: [.isRegularFileKey, .fileSizeKey, .isPackageKey],
                                                  options: [.skipsHiddenFiles, .skipsPackageDescendants]) {
            for case let u as URL in en {
                let v = try? u.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey, .isDirectoryKey])
                if v?.isDirectory == true { if !Self.skippedDirs.contains(u.lastPathComponent) { dirs += 1 } else { en.skipDescendants() }; continue }
                guard v?.isRegularFile == true else { continue }
                count += 1; let s = Int64(v?.fileSize ?? 0); bytes += s
                if s > Self.maxFileSize { large += 1 }
                if count > 200_000 { break }
            }
        }
        let a = NSAlert()
        a.messageText = "„\(url.lastPathComponent)“ mit Telegram verknüpfen?"
        a.informativeText = "\(count) Dateien (\(ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file))) werden in einen neuen Telegram-Ordner hochgeladen, Unterordner werden zu Unterordnern. Der Ordner bleibt, wo er ist; Änderungen werden in beide Richtungen übernommen. Was du hier löschst, landet im Papierkorb."
            + "\n\nZuerst werden nur die Dateien direkt in diesem Ordner hochgeladen (langsam, damit Telegram nicht bremst). \(dirs == 0 ? "" : "Die \(dirs) Unterordner sind jeweils ein eigener Telegram-Kanal und werden erst angelegt, wenn du es unten links bestätigst. Telegram begrenzt neue Kanäle; die App legt höchstens \(Self.dailyChannelLimit) pro Tag an: fertig in etwa \(etaForChannels(dirs + 1).map { Self.humanDuration(until: $0) } ?? "-").")"
            + "\nDu hast schon \(folders.count) Ordner (Telegram erlaubt insgesamt etwa 500)."
            + (large > 0 ? "\n\n\(large) Datei(en) sind größer als \(Self.maxFileLabel): Dafür wird nur ein Post mit Name, Art und Größe angelegt." : "")
        a.addButton(withTitle: "Verknüpfen"); a.addButton(withTitle: "Abbrechen")
        guard a.runModal() == .alertFirstButtonReturn else { return }
        Task {
            guard let id = await createFolder(named: url.lastPathComponent, parent: nil, select: true) else { return }
            linked[id] = url.path
            offlineRoots.insert(id)
            UserDefaults.standard.set(offlineRoots.map { Int($0) }, forKey: "telefiles.offline")
            saveLinked()
            requestOfflineSync(after: 0)
        }
    }

    func unlinkMacFolder(_ f: Folder) {
        linked[f.id] = nil
        offlineRoots.remove(f.id)
        UserDefaults.standard.set(offlineRoots.map { Int($0) }, forKey: "telefiles.offline")
        saveLinked()
        offlineState[f.id] = nil
    }

    func isLinkedDescendant(_ id: Int64) -> Bool {
        var cur: Int64? = id; var n = 0
        while let c = cur, n < 100 { if linked[c] != nil { return true }; cur = parent(of: c); n += 1 }
        return false
    }

    /// New sub-folders on the Mac become new sub-folders in Telegram.
    private func syncLinkedStructure() async {
        guard !linked.isEmpty else { return }
        let fm = FileManager.default
        var queue = Array(linked.keys)
        var visited = 0
        var plan = 0
        rootsNeedingApproval = []
        func cost(_ names: [String], in dir: URL) -> Int { names.reduce(0) { $0 + 1 + countTree(dir.appendingPathComponent($1)).dirs } }
        while !queue.isEmpty, visited < 500 {
            let id = queue.removeFirst(); visited += 1
            guard let f = folders.first(where: { $0.id == id }) else { continue }
            let dir = offlineDir(f)
            guard let names = try? fm.contentsOfDirectory(atPath: dir.path) else { continue }
            let kids = children(of: id) + folders.filter { parent(of: $0.id) == id && isHidden($0.id) }
            var remaining: [String] = []
            for n in names.sorted() where !n.hasPrefix(".") && !n.hasPrefix("~") {
                let u = dir.appendingPathComponent(n)
                let v = try? u.resourceValues(forKeys: [.isDirectoryKey, .isPackageKey, .isSymbolicLinkKey])
                guard v?.isDirectory == true, v?.isPackage != true, v?.isSymbolicLink != true else { continue }
                if kids.contains(where: { safeName($0.title) == n }) { continue }
                if Self.skippedDirs.contains(n) { continue }
                remaining.append(n)
            }
            setPending(files: nil, dirs: remaining, for: id)      // shown at once, half transparent
            let root = linkedRoot(of: id)
            let approved = root.map { linkedApproved.contains($0) } ?? false
            if !remaining.isEmpty && !approved, let root { rootsNeedingApproval.insert(root) }
            if !approved { plan += cost(remaining, in: dir); for k in kids { queue.append(k.id) }; continue }
            while let n = remaining.first {
                if let slot = nextChannelSlot(spacing: true) {
                    plan += cost(remaining, in: dir)
                    requestOfflineSync(after: min(3600, max(5, slot.timeIntervalSinceNow + 2)))
                    break
                }
                guard let nid = await createFolder(named: n, parent: id, select: false, auto: true) else { plan += cost(remaining, in: dir); break }
                if isOffline(nid) { queue.append(nid) }
                remaining.removeFirst()
                setPending(files: nil, dirs: remaining, for: id)
            }
            for k in kids { queue.append(k.id) }
        }
        folderPlanCount = plan
        folderPlanETA = etaForChannels(plan)
        folderPlanNeedsApproval = !rootsNeedingApproval.isEmpty
    }

    // MARK: Dropped folders (as folder structure or as ZIP)

    /// Text post for a file that is too big for Telegram (name, kind, size, where it is).
    func postLargeNote(_ url: URL, size: Int64, chat: Int64) async {
        let ext = url.pathExtension
        let kind = UTType(filenameExtension: ext)?.localizedDescription ?? "Datei"
        let device = Host.current().localizedName ?? "dem Mac"
        let text = "📎 \(url.lastPathComponent)\n\(kind)\(ext.isEmpty ? "" : " (\(ext.uppercased()))") · \(ByteCountFormatter.string(fromByteCount: size, countStyle: .file))\n\nZu groß für Telegram (max. \(Self.maxFileLabel)) und deshalb nicht hochgeladen. Die Datei liegt nur auf „\(device)“ in:\n\(url.deletingLastPathComponent().path)"
        _ = await client.call(["@type": "sendMessage", "chat_id": chat, "input_message_content": [
            "@type": "inputMessageText", "text": ["@type": "formattedText", "text": text] as JSON,
            "link_preview_options": ["@type": "linkPreviewOptions", "is_disabled": true] as JSON] as JSON])
    }

    private func listDirectory(_ url: URL) -> (files: [URL], dirs: [URL]) {
        let fm = FileManager.default
        var files: [URL] = [], dirs: [URL] = []
        for u in (try? fm.contentsOfDirectory(at: url, includingPropertiesForKeys: [.isDirectoryKey, .isPackageKey, .isSymbolicLinkKey], options: [.skipsHiddenFiles])) ?? [] {
            let v = try? u.resourceValues(forKeys: [.isDirectoryKey, .isPackageKey, .isSymbolicLinkKey])
            if v?.isSymbolicLink == true { continue }
            if v?.isDirectory == true && v?.isPackage != true { if !Self.skippedDirs.contains(u.lastPathComponent) { dirs.append(u) } } else { files.append(u) }
        }
        return (files.sorted { $0.lastPathComponent < $1.lastPathComponent }, dirs.sorted { $0.lastPathComponent < $1.lastPathComponent })
    }

    private func countTree(_ url: URL) -> (files: Int, dirs: Int, bytes: Int64) {
        var r = (files: 0, dirs: 0, bytes: Int64(0))
        let l = listDirectory(url)
        for f in l.files { r.files += 1; r.bytes += Int64((try? f.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0) }
        for d in l.dirs { let c = countTree(d); r.files += c.files; r.dirs += 1 + c.dirs; r.bytes += c.bytes }
        return r
    }

    func handleDroppedDirectory(_ url: URL, to folder: Folder) async {
        let c = countTree(url)
        let a = NSAlert()
        a.messageText = "„\(url.lastPathComponent)“ hochladen"
        a.informativeText = "\(c.files) Dateien (\(ByteCountFormatter.string(fromByteCount: c.bytes, countStyle: .file))), \(c.dirs) Unterordner.\n\nAls Ordner: ein Telegram-Ordner mit allen Dateien und Unterordnern (\(c.dirs + 1) neue Kanäle; heute sind noch \(channelsLeftToday()) erlaubt\(c.dirs + 1 > channelsLeftToday() ? " – dafür besser als ZIP hochladen" : "")).\nAls ZIP: eine ZIP-Datei mit dem Namen des Ordners; über \(Self.maxFileLabel) wird sie in mehrere ZIP-Teile geteilt, die als ein Post erscheinen."
        a.addButton(withTitle: "Als Ordner")
        a.addButton(withTitle: "Als ZIP")
        a.addButton(withTitle: "Abbrechen")
        switch a.runModal() {
        case .alertFirstButtonReturn: await uploadDirectoryAsFolder(url, parent: folder)
        case .alertSecondButtonReturn: await uploadDirectoryAsZip(url, to: folder)
        default: break
        }
    }

    private func uploadDirectoryAsFolder(_ url: URL, parent: Folder, top: Bool = true) async {
        if top { enqueue([url]) }
        guard let id = await createFolder(named: url.lastPathComponent, parent: parent.id, select: false),
              let f = folders.first(where: { $0.id == id }) else { return }
        // the folder is written into its parent's link post first, so other devices see it at once (empty), and its files come in one by one
        await writeChain?.value
        let l = listDirectory(url)
        if !l.files.isEmpty { await upload(urls: l.files, to: f) }
        for d in l.dirs { await uploadDirectoryAsFolder(d, parent: f, top: false) }
        if top { waiting.removeAll { $0.path.hasPrefix(url.path + "/") } }     // whatever could not be sent does not stay in the count
    }

    func uploadDirectoryAsZip(_ url: URL, to folder: Folder, packOnly: Bool = false, sourceIds: [Int64] = []) async {
        // Already packed in advance (pipeline): only the upload is left.
        if !packOnly, let st = packedStash.removeValue(forKey: url.path) {
            await sendPackedZips(st.zips, entries: st.entries, name: url.lastPathComponent, folder: folder)
            return
        }
        let fm = FileManager.default
        let name = url.lastPathComponent
        var tmp = (zipUploadTmp ?? CacheSettings.directory).appendingPathComponent("upload-zips", isDirectory: true)
        // The folder lies on another drive and this Mac is short on space: write the ZIP parts onto that drive.
        if zipUploadTmp == nil {
            let need = ((try? fm.subpathsOfDirectory(atPath: url.path)) ?? []).reduce(Int64(0)) { $0 + Int64((try? fm.attributesOfItem(atPath: url.appendingPathComponent($1).path)[.size] as? Int64) ?? 0) } + 2_000_000_000
            if Self.freeBytes(CacheSettings.directory) < need,
               let vol = (try? url.resourceValues(forKeys: [.volumeURLKey]))?.volume,
               vol != (try? CacheSettings.directory.resourceValues(forKeys: [.volumeURLKey]))?.volume,
               Self.freeBytes(vol) > need {
                tmp = Self.workRoot(on: vol).appendingPathComponent("upload-zips", isDirectory: true)
            }
        }
        try? fm.createDirectory(at: tmp, withIntermediateDirectories: true)
        // leftovers of earlier uploads go after an hour – but never while a job or an upload is still using such files
        if zipOpt == nil, packedStash.isEmpty, !uploads.contains(where: { $0.uploaded < $0.size }) {
            for old in (try? fm.contentsOfDirectory(at: tmp, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [] {
                if let d = (try? old.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate, Date().timeIntervalSince(d) > 3600 { try? fm.removeItem(at: old) }
            }
        }
        // collect all files with their sizes and split them into groups that stay below the limit
        var all: [(rel: String, size: Int64, url: URL)] = []
        if let en = fm.enumerator(at: url, includingPropertiesForKeys: [.isRegularFileKey, .fileSizeKey], options: [.skipsPackageDescendants]) {
            for case let u as URL in en {
                if u.lastPathComponent == ".DS_Store" { continue }
                let v = try? u.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
                guard v?.isRegularFile == true else { continue }
                all.append((name + String(u.path.dropFirst(url.path.count)), Int64(v?.fileSize ?? 0), u))
            }
        }
        if all.isEmpty { error = "„\(name)“ enthält keine Dateien."; return }
        // One archive for everything: if it is bigger than a Telegram file, zip cuts it into parts (name.z01, name.z02 … name.zip).
        let limit: Int64 = Self.maxFileSize / 10 * 9
        let partMB = max(64, Int(limit / 1_048_576))
        let totalAll = all.reduce(Int64(0)) { $0 + $1.size }
        let splitting = totalAll > limit
        var groups: [[String]] = [all.sorted(by: { $0.rel < $1.rel }).map { $0.rel }]
        groups = groups.filter { !$0.isEmpty }
        if groups.isEmpty { return }
        loading = true
        defer { loading = false; packing = nil }
        let sizeOf = Dictionary(all.map { ($0.rel, $0.size) }, uniquingKeysWith: { a, _ in a })
        let totalIn = groups.flatMap { $0 }.reduce(Int64(0)) { $0 + (sizeOf[$1] ?? 0) }
        packing = PackProgress(name: name, total: max(totalIn, 1))
        let parentDir = url.deletingLastPathComponent()
        var zips: [URL] = []
        var packedBefore: Int64 = 0
        for (i, g) in groups.enumerated() {
            let zipName = "\(name).zip"
            let outDir = splitting ? tmp.appendingPathComponent("\(name)-\(Int(Date().timeIntervalSince1970))", isDirectory: true) : tmp
            try? fm.createDirectory(at: outDir, withIntermediateDirectories: true)
            let zipURL = outDir.appendingPathComponent(zipName)
            try? fm.removeItem(at: zipURL)
            let counter = PackCounter()
            let before = packedBefore
            let groupBytes = g.reduce(Int64(0)) { $0 + (sizeOf[$1] ?? 0) }
            // progress: the larger of "bytes of files zip reported as added" and "size of the zip written so far"
            let poll = Task { @MainActor [weak self] in
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: 400_000_000)
                    let out = ((try? fm.contentsOfDirectory(at: outDir, includingPropertiesForKeys: [.fileSizeKey])) ?? [])
                        .filter { $0.lastPathComponent.hasPrefix(name) }
                        .reduce(Int64(0)) { $0 + Int64((try? $1.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0) }
                    let cur = min(max(out, counter.bytes), groupBytes * 99 / 100)
                    self?.packing?.done = before + cur
                }
            }
            let ok: Bool = await Task.detached {
                let p = Process()
                p.executableURL = URL(fileURLWithPath: "/usr/bin/zip")
                p.arguments = ["-X"] + (splitting ? ["-s", "\(partMB)m"] : []) + [zipURL.path, "-@"]
                p.currentDirectoryURL = parentDir
                let pipe = Pipe(), outPipe = Pipe()
                p.standardInput = pipe
                p.standardOutput = outPipe; p.standardError = FileHandle.nullDevice
                outPipe.fileHandleForReading.readabilityHandler = { h in
                    let d = h.availableData
                    guard !d.isEmpty, let str = String(data: d, encoding: .utf8) else { return }
                    counter.buffer += str
                    while let nl = counter.buffer.firstIndex(of: "\n") {
                        let line = String(counter.buffer[..<nl]); counter.buffer.removeSubrange(...nl)
                        if let r = line.range(of: "adding: "), let e = line.range(of: " (", options: .backwards) {
                            let rel = String(line[r.upperBound..<e.lowerBound])
                            counter.bytes += sizeOf[rel] ?? 0
                        }
                    }
                }
                do { try p.run() } catch { return false }
                pipe.fileHandleForWriting.write(g.joined(separator: "\n").data(using: .utf8) ?? Data())
                try? pipe.fileHandleForWriting.close()
                p.waitUntilExit()
                outPipe.fileHandleForReading.readabilityHandler = nil
                return p.terminationStatus == 0
            }.value
            poll.cancel()
            packedBefore += groupBytes
            packing?.done = packedBefore
            guard ok, fm.fileExists(atPath: zipURL.path) else { error = "ZIP konnte nicht erstellt werden."; return }
            if splitting {
                // .z01, .z02 … first, the .zip last
                zips = ((try? fm.contentsOfDirectory(at: outDir, includingPropertiesForKeys: nil)) ?? [])
                    .filter { $0.lastPathComponent.hasPrefix(name) }
                    .sorted { a, b in
                        let ea = a.pathExtension.lowercased(), eb = b.pathExtension.lowercased()
                        if ea == "zip" { return false }; if eb == "zip" { return true }
                        return ea < eb
                    }
            } else { zips.append(zipURL) }
        }
        packing = nil
        // Remember what is inside, so the ZIP can be browsed later (also on other Macs).
        let entries = groups.enumerated().flatMap { (i, g) in g.map { ZipEntry(path: $0, size: sizeOf[$0] ?? 0, part: groups.count > 1 ? i + 1 : nil) } }
        // The optimizer remembers finished packings, so an interruption does not mean packing again.
        if !sourceIds.isEmpty { savePackedRecord(chatId: folder.id, safeKey: name, srcIds: sourceIds, zips: zips, entries: entries) }
        if packOnly { packedStash[url.path] = PackedStash(zips: zips, entries: entries); return }
        await sendPackedZips(zips, entries: entries, name: name, folder: folder)
    }

    /// Sends finished ZIP files (one document, or albums of up to 10) and remembers their content index.
    func sendPackedZips(_ zips: [URL], entries: [ZipEntry], name: String, folder: Folder) async {
        if holdNetForUpload { await netAcquire(); netHeldByUpload = true }
        let indexTask = Task { await self.storeZipIndex(chatId: folder.id, key: name, entries: entries) }
        _ = indexTask
        func doc(_ u: URL, caption: String?) -> JSON {
            var c: JSON = ["@type": "inputMessageDocument",
                           "document": ["@type": "inputDocument", "document": ["@type": "inputFileLocal", "path": u.path] as JSON,
                                        "disable_content_type_detection": true] as JSON]
            if let caption { c["caption"] = ["@type": "formattedText", "text": caption] as JSON }
            return c
        }
        func track(_ msgs: [JSON]) {
            for m in msgs {
                let d = m.d("content")?.d("document")
                let fid = Int(d?.d("document")?.i("id") ?? 0)
                lastUploadIds.append(m.i("id"))
                uploads.append(Upload(id: m.i("id"), name: d?.s("file_name") ?? name, fileId: fid, chatId: folder.id, size: d?.d("document")?.i("size") ?? 0))
            }
        }
        if zips.count == 1 {
            let r = await client.call(["@type": "sendMessage", "chat_id": folder.id, "input_message_content": doc(zips[0], caption: nil)])
            if r.type == "error" { error = r.s("message"); return }
            track([r])
            return
        }
        // several parts: albums of up to 10 documents, shown as one post
        var i = 0
        while i < zips.count {
            let part = Array(zips[i..<min(i + 10, zips.count)])
            let caption = "\(name) – \(zips.count) ZIP-Teile" + (i > 0 ? " (ab Teil \(i + 1))" : "")
            let contents = part.enumerated().map { doc($0.element, caption: $0.offset == 0 ? caption : nil) }
            if !(await throttleSend()) { error = "Telegram bremst gerade das Senden."; return }
            let r = await client.call(["@type": "sendMessageAlbum", "chat_id": folder.id, "input_message_contents": contents])
            noteFlood(r.s("message"))
            if r.type == "error" { error = r.s("message"); return }
            track(r.a("messages"))
            i += 10
        }
    }

    /// One big file as a split ZIP (name.z01, name.z02, ..., name.zip), sent as one post with all parts.
    func uploadLargeFileAsZip(_ url: URL, size: Int64, to folder: Folder) async {
        let fm = FileManager.default
        let tmp = (zipUploadTmp ?? CacheSettings.directory).appendingPathComponent("upload-zips", isDirectory: true)
        try? fm.createDirectory(at: tmp, withIntermediateDirectories: true)
        let base = url.lastPathComponent
        let work = tmp.appendingPathComponent("\(base)-\(Int(Date().timeIntervalSince1970))", isDirectory: true)
        try? fm.createDirectory(at: work, withIntermediateDirectories: true)
        let zipURL = work.appendingPathComponent("\(base).zip")
        let partMB = max(64, Int(Self.maxFileSize / 10 * 9 / 1_048_576))
        loading = true
        defer { loading = false }
        let dir = url.deletingLastPathComponent()
        packing = PackProgress(name: base, total: max(size, 1))
        defer { packing = nil }
        let poll = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 400_000_000)
                let written = ((try? fm.contentsOfDirectory(at: work, includingPropertiesForKeys: [.fileSizeKey])) ?? [])
                    .reduce(Int64(0)) { $0 + Int64((try? $1.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0) }
                self?.packing?.done = min(written, size * 99 / 100)
            }
        }
        defer { poll.cancel() }
        let ok: Bool = await Task.detached {
            let p = Process()
            p.executableURL = URL(fileURLWithPath: "/usr/bin/zip")
            p.arguments = ["-q", "-X", "-s", "\(partMB)m", zipURL.path, base]
            p.currentDirectoryURL = dir
            p.standardOutput = FileHandle.nullDevice; p.standardError = FileHandle.nullDevice
            do { try p.run() } catch { return false }
            p.waitUntilExit()
            return p.terminationStatus == 0
        }.value
        let parts = ((try? fm.contentsOfDirectory(at: work, includingPropertiesForKeys: nil)) ?? []).sorted { a, b in
            // .z01, .z02 ... first, the .zip last
            let ea = a.pathExtension.lowercased(), eb = b.pathExtension.lowercased()
            if ea == "zip" { return false }; if eb == "zip" { return true }
            return ea < eb
        }
        guard ok, parts.count >= 1 else { error = "ZIP-Teile für „\(base)“ konnten nicht erstellt werden."; return }
        packing = nil
        let idxTask = Task { await self.storeZipIndex(chatId: folder.id, key: base, entries: [ZipEntry(path: base, size: size)]) }
        _ = idxTask
        func doc(_ u: URL, caption: String?) -> JSON {
            var c: JSON = ["@type": "inputMessageDocument",
                           "document": ["@type": "inputDocument", "document": ["@type": "inputFileLocal", "path": u.path] as JSON,
                                        "disable_content_type_detection": true] as JSON]
            if let caption { c["caption"] = ["@type": "formattedText", "text": caption] as JSON }
            return c
        }
        var i = 0
        while i < parts.count {
            let part = Array(parts[i..<min(i + 10, parts.count)])
            let caption = "\(base) – \(parts.count) ZIP-Teile (\(ByteCountFormatter.string(fromByteCount: size, countStyle: .file)))\nZum Entpacken alle Teile in einen Ordner legen und die .zip-Datei mit Keka oder The Unarchiver öffnen. Im Terminal: zip -s 0 \(base).zip --out ganz.zip" + (i > 0 ? "\n(ab Teil \(i + 1))" : "")
            let contents = part.enumerated().map { doc($0.element, caption: $0.offset == 0 ? caption : nil) }
            let r = part.count == 1
                ? await client.call(["@type": "sendMessage", "chat_id": folder.id, "input_message_content": contents[0]])
                : await client.call(["@type": "sendMessageAlbum", "chat_id": folder.id, "input_message_contents": contents])
            if r.type == "error" { error = r.s("message"); return }
            for m in (r.type == "message" ? [r] : r.a("messages")) {
                let d = m.d("content")?.d("document")
                lastUploadIds.append(m.i("id"))
                uploads.append(Upload(id: m.i("id"), name: d?.s("file_name") ?? base, fileId: Int(d?.d("document")?.i("id") ?? 0), chatId: folder.id, size: d?.d("document")?.i("size") ?? 0))
            }
            i += 10
        }
    }

    // MARK: ZIP index (what is inside an uploaded ZIP, kept in the settings channel)

    static let zipIndexMarker = "TELEFILES-ZIPINDEX"
    private static func stableHash(_ s: String) -> String {
        var h: UInt64 = 5381
        for b in s.utf8 { h = (h &* 33) &+ UInt64(b) }
        return String(h, radix: 36)
    }
    func zipIndexFileURL(chatId: Int64, key: String) -> URL { zipIndexFile(chatId: chatId, key: key) }
    private func zipIndexFile(chatId: Int64, key: String) -> URL {
        let dir = CacheSettings.directory.appendingPathComponent("zip-index", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir.appendingPathComponent("\(chatId)-\(Self.stableHash(key)).json")
    }

    /// The private settings channel; created when it does not exist yet.
    func ensureSettingsChat() async -> Int64? {
        if let id = chats.first(where: { $0.value.s("title") == Self.settingsTitle && isManaged($0.value) })?.key { return id }
        let r = await client.call(["@type": "createNewSupergroupChat", "title": Self.settingsTitle, "is_channel": true,
                                   "description": "Interne Einstellungen von Telefiles (Synchronisierung). Bitte nicht löschen."])
        if r.type == "error" { return nil }
        chats[r.i("id")] = r
        _ = await client.call(["@type": "addChatToList", "chat_id": r.i("id"), "chat_list": ["@type": "chatListArchive"] as JSON])
        return r.i("id")
    }

    func storeZipIndex(chatId: Int64, key: String, entries: [ZipEntry]) async {
        let file = zipIndexFile(chatId: chatId, key: key)
        guard let data = try? JSONEncoder().encode(entries) else { return }
        try? data.write(to: file)
        guard let sc = await ensureSettingsChat() else { return }
        let caption = "\(Self.zipIndexMarker)|\(chatId)|\(key)"
        _ = await client.call(["@type": "sendMessage", "chat_id": sc, "input_message_content": [
            "@type": "inputMessageDocument",
            "document": ["@type": "inputDocument", "document": ["@type": "inputFileLocal", "path": file.path] as JSON, "disable_content_type_detection": true] as JSON,
            "caption": ["@type": "formattedText", "text": caption] as JSON] as JSON])
    }

    /// Downloads all ZIP parts of an item into Downloads and unpacks them into one folder.
    func downloadAndUnpackZip(_ item: Item) async {
        let fm = FileManager.default
        let dl = fm.urls(for: .downloadsDirectory, in: .userDomainMask).first ?? URL(fileURLWithPath: NSHomeDirectory() + "/Downloads")
        let base = Self.zipKey(item.fileName ?? item.title).replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-")
        var dest = dl.appendingPathComponent(base, isDirectory: true)
        var n = 2
        while fm.fileExists(atPath: dest.path) { dest = dl.appendingPathComponent("\(base) \(n)", isDirectory: true); n += 1 }
        let work = CacheSettings.directory.appendingPathComponent("unzip-\(Int(Date().timeIntervalSince1970))", isDirectory: true)
        try? fm.createDirectory(at: work, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: work); downloadingName = nil; loading = false }
        loading = true
        let parts = item.messages.map { Item.parse($0.d("content") ?? [:]) }.filter { $0.file != nil }
        let totalSize = parts.reduce(Int64(0)) { $0 + $1.size }
        if !(await confirmBigDownload(download: totalSize, write: totalSize * 2)) { return }
        var tempFids: [Int] = []
        defer { let t = tempFids; Task { await self.releaseTemp(t) } }
        var files: [URL] = []
        for (i, p) in parts.enumerated() {
            downloadingName = "ZIP-Teil \(i + 1) von \(parts.count)"
            if let f = p.file, !(await wasLocal(f)) { tempFids.append(f) }
            guard let fid = p.file, let src = await path(forFile: fid) else { error = "ZIP-Teil \(i + 1) konnte nicht geladen werden."; return }
            let target = work.appendingPathComponent(p.name ?? "teil\(i + 1).zip")
            do { try fm.copyItem(atPath: src, toPath: target.path) } catch { self.error = "Speichern nicht möglich: \(error.localizedDescription)"; return }
            files.append(target)
        }
        downloadingName = "Entpacke …"
        try? fm.createDirectory(at: dest, withIntermediateDirectories: true)
        let split = files.contains { let e = $0.pathExtension.lowercased(); return e.hasPrefix("z") && e != "zip" }
        let ok: Bool = await Task.detached {
            func run(_ exe: String, _ args: [String], in dir: URL? = nil) -> Bool {
                let p = Process()
                p.executableURL = URL(fileURLWithPath: exe); p.arguments = args
                if let dir { p.currentDirectoryURL = dir }
                p.standardOutput = FileHandle.nullDevice; p.standardError = FileHandle.nullDevice
                do { try p.run() } catch { return false }
                p.waitUntilExit()
                return p.terminationStatus == 0
            }
            if split {
                // one big file that was cut into parts: join them first, then unpack
                guard let main = files.first(where: { $0.pathExtension.lowercased() == "zip" }) else { return false }
                let joined = work.appendingPathComponent("ganz.zip")
                return run("/usr/bin/zip", ["-q", "-s", "0", main.lastPathComponent, "--out", joined.lastPathComponent], in: work)
                    && run("/usr/bin/unzip", ["-o", "-q", joined.path, "-d", dest.path])
            }
            var all = true
            for f in files { if !run("/usr/bin/unzip", ["-o", "-q", f.path, "-d", dest.path]) { all = false } }
            return all
        }.value
        if ok { NSWorkspace.shared.activateFileViewerSelecting([dest]) }
        else { error = "Entpacken war nicht vollständig. Die ZIP-Teile bleiben im Cache nicht erhalten; über „Nur herunterladen“ bekommst du die Dateien." }
    }

    static func isZipItem(_ item: Item) -> Bool {
        let ext = ((item.fileName ?? "") as NSString).pathExtension.lowercased()
        return ext == "zip" || (ext.hasPrefix("z") && ext.count == 3 && Int(ext.dropFirst()) != nil)
    }

    static func zipKey(_ fileName: String) -> String {
        var n = (fileName as NSString).deletingPathExtension
        if let r = n.range(of: #" \(Teil \d+ von \d+\)$"#, options: .regularExpression) { n.removeSubrange(r) }
        return n
    }

    /// Opens the content list of a ZIP that was uploaded with Telefiles (read-only; files must be downloaded and unpacked to open them).
    func showZipContents(_ item: Item) async {
        guard let fn = item.fileName else { return }
        let key = Self.zipKey(fn)
        let file = zipIndexFile(chatId: item.chatId, key: key)
        var data = try? Data(contentsOf: file)
        if data == nil, let sc = chats.first(where: { $0.value.s("title") == Self.settingsTitle && isManaged($0.value) })?.key {
            var from: Int64 = 0
            search: for _ in 0..<30 {
                let r = await client.call(["@type": "getChatHistory", "chat_id": sc, "from_message_id": from, "offset": 0, "limit": 100, "only_local": offlineNow])
                let msgs = r.a("messages")
                if msgs.isEmpty { break }
                for m in msgs {
                    guard let cap = m.d("content")?.d("caption")?.s("text"), cap == "\(Self.zipIndexMarker)|\(item.chatId)|\(key)",
                          let fid = m.d("content")?.d("document")?.d("document")?.i("id"),
                          let p = await path(forFile: Int(fid)) else { continue }
                    data = try? Data(contentsOf: URL(fileURLWithPath: p))
                    if let d = data { try? d.write(to: file) }
                    break search
                }
                from = msgs.last!.i("id")
            }
        }
        let parts = max(1, item.messages.filter { Item.parse($0.d("content") ?? [:]).file != nil }.count)
        if let d = data, let entries = try? JSONDecoder().decode([ZipEntry].self, from: d) {
            zipView = ZipView(title: key, entries: entries, item: item, parts: parts, hasIndex: true)
        } else {
            zipView = ZipView(title: key, entries: [], item: item, parts: parts, hasIndex: false)
        }
    }

    // MARK: Telegram limits (we stay far below them, so the account is never flagged)

    /// New channels per rolling 24 hours (Telegram publishes no number; people report single digits for new accounts) and the minimum gap between two.
    static let dailyChannelLimit = 8
    static let channelSpacing: TimeInterval = 90
    private var channelCreations: [Date] = ((UserDefaults.standard.array(forKey: "telefiles.channelCreations") as? [Double]) ?? []).map { Date(timeIntervalSince1970: $0) }
    private func recordChannelCreation() {
        channelCreations = channelCreations.filter { Date().timeIntervalSince($0) < 86400 } + [Date()]
        UserDefaults.standard.set(channelCreations.map(\.timeIntervalSince1970), forKey: "telefiles.channelCreations")
    }
    func channelsLeftToday() -> Int { max(0, Self.dailyChannelLimit - channelCreations.filter { Date().timeIntervalSince($0) < 86400 }.count) }

    /// Earliest moment a new channel may be created, or nil if now.
    private func nextChannelSlot(spacing: Bool) -> Date? {
        var t = Date()
        if let b = createBlockedUntil, b > t { t = b }
        let recent = channelCreations.filter { Date().timeIntervalSince($0) < 86400 }.sorted()
        if spacing, let last = recent.last { t = max(t, last.addingTimeInterval(Self.channelSpacing)) }
        if recent.count >= Self.dailyChannelLimit { t = max(t, recent[recent.count - Self.dailyChannelLimit].addingTimeInterval(86400 + 5)) }
        return t > Date().addingTimeInterval(1) ? t : nil
    }

    /// When the last of `n` new channels could be created, if we create them as fast as the limits allow.
    func etaForChannels(_ n: Int) -> Date? {
        guard n > 0 else { return nil }
        var times = channelCreations.filter { Date().timeIntervalSince($0) < 86400 }.sorted()
        var t = Date()
        if let b = createBlockedUntil, b > t { t = b }
        for _ in 0..<n {
            if let last = times.last { t = max(t, last.addingTimeInterval(Self.channelSpacing)) }
            let window = times.filter { $0 > t.addingTimeInterval(-86400) }
            if window.count >= Self.dailyChannelLimit { t = max(t, window[window.count - Self.dailyChannelLimit].addingTimeInterval(86400 + 5)) }
            times.append(t)
        }
        return t
    }

    static func humanDuration(until date: Date) -> String {
        let s = max(0, Int(date.timeIntervalSinceNow))
        let d = s / 86400, h = (s % 86400) / 3600, m = (s % 3600) / 60
        if d > 0 { return "\(d) Tag\(d == 1 ? "" : "en") \(h) Std" }
        if h > 0 { return "\(h) Std \(m) Min" }
        return "\(max(1, m)) Min"
    }

    @Published private(set) var sendBlockedUntil: Date?
    private var lastSendAt = Date.distantPast

    /// Remembers a "retry after N" answer from Telegram so nothing is sent until the wait is over.
    func noteFlood(_ message: String?) {
        guard let msg = message, let range = msg.range(of: "retry after "), let secs = Double(msg[range.upperBound...].prefix { $0.isNumber }) else { return }
        sendBlockedUntil = Date().addingTimeInterval(secs)
    }

    /// Call before every send: at most one message every 3 seconds, at most 4 uploads at the same time, and a pause while Telegram asks for one.
    func throttleSend() async -> Bool {
        while let b = sendBlockedUntil, b > Date() {
            if b.timeIntervalSinceNow > 900 { return false }
            try? await Task.sleep(nanoseconds: 2_000_000_000)
        }
        var n = 0
        // one file at a time: the others wait in order (the bar shows them), and each one is finished before the next starts
        while uploads.filter({ $0.failure == nil }).count >= 1, n < 3600 { try? await Task.sleep(nanoseconds: 1_000_000_000); n += 1 }
        let wait = 3.0 - Date().timeIntervalSince(lastSendAt)
        if wait > 0 { try? await Task.sleep(nanoseconds: UInt64(wait * 1_000_000_000)) }
        lastSendAt = Date()
        return true
    }

    @Published private(set) var folderPlanCount = 0
    @Published private(set) var folderPlanETA: Date?
    @Published private(set) var folderPlanNeedsApproval = false
    private var linkedApproved: Set<Int64> = Set(((UserDefaults.standard.array(forKey: "telefiles.linkedApproved") as? [Int]) ?? []).map { Int64($0) })
    private var rootsNeedingApproval: Set<Int64> = []

    /// "Unterordner anlegen": from now on the sub-folders of the linked folders are created step by step, within the limits.
    func approveSubfolders() {
        linkedApproved.formUnion(rootsNeedingApproval)
        UserDefaults.standard.set(linkedApproved.map { Int($0) }, forKey: "telefiles.linkedApproved")
        folderPlanNeedsApproval = false
        requestOfflineSync(after: 0)
    }

    private func linkedRoot(of id: Int64) -> Int64? {
        var cur: Int64? = id; var n = 0
        while let c = cur, n < 100 { if linked[c] != nil { return c }; cur = parent(of: c); n += 1 }
        return nil
    }

    func handleDropsInList(_ strings: [String]) -> Bool {
        guard let folder = selected else { return false }
        let msgs = strings.filter { $0.hasPrefix("tfmsg:") }
        for m in msgs { _ = handleDrop(m, to: folder) }
        return !msgs.isEmpty
    }

    func handleDropsOnRoot(_ strings: [String]) -> Bool {
        let ids = strings.flatMap { s -> [String] in
            s.hasPrefix("tffolders:") ? String(s.dropFirst(10)).split(separator: ",").map(String.init) : (Int64(s) != nil ? [s] : [])
        }
        return handleDropOnRoot("tffolders:" + ids.joined(separator: ","))
    }

    /// Drop on empty sidebar space: folders go to the top level.
    func handleDropOnRoot(_ s: String) -> Bool {
        let ids: [Int64] = s.hasPrefix("tffolders:") ? String(s.dropFirst(10)).split(separator: ",").compactMap { Int64($0) }
                                                       : (Int64(s).map { [$0] } ?? [])
        var any = false
        for id in ids where canMove(id, to: nil) { move(id, to: nil); any = true }
        return any
    }

    func handleDrop(_ s: String, to folder: Folder) -> Bool {
        let target = folder.id
        // dropped on the Papierkorb: deleted, the same as ⌘⌫ (kept there 30 days, so no question)
        if target == trashChatId() {
            if s.hasPrefix("tfitems:") {
                let rowIds = Set(String(s.dropFirst(8)).split(separator: ",").map(String.init))
                let rows = visibleRows.flatMap { [$0] + ($0.children ?? []) }
                var picked = rows.filter { rowIds.contains($0.id) }.compactMap(\.item)
                picked += items.filter { rowIds.contains("i\($0.id)") && !picked.map(\.id).contains($0.id) }
                picked += rowIds.compactMap { DragStore.shared.item($0) }.filter { d in !picked.contains { $0.id == d.id } }
                picked = picked.filter { $0.chatId != target }
                AppLog.write("Papierkorb: \(s.prefix(120)) → \(picked.count) gefunden")
                guard !picked.isEmpty else { return false }
                AppLog.write("Auf Papierkorb gezogen: \(picked.count) Eintrag/Einträge")
                Task { await confirmDelete(picked) }
                return true
            }
            let ids: [Int64] = Int64(s).map { [$0] } ?? (s.hasPrefix("tffolders:") ? String(s.dropFirst(10)).split(separator: ",").compactMap { Int64($0) } : [])
            guard !ids.isEmpty else { return false }
            for id in ids { trashFolder(id) }
            sidebarSel = []
            return true
        }
        if let single = Int64(s) {      // one folder dragged inside the sidebar
            let dest: Int64? = folder.id
            guard canMove(single, to: dest) else { return false }
            move(single, to: dest); return true
        }
        if s.hasPrefix("tffolders:") {
            // Several folders at once. Dropping on "Gespeicherte Nachrichten" moves them to the top level.
            let ids = String(s.dropFirst(10)).split(separator: ",").compactMap { Int64($0) }
            let dest: Int64? = folder.id
            for id in ids where canMove(id, to: dest) { move(id, to: dest) }
            return true
        }
        if s.hasPrefix("tfitems:") {
            let rows = String(s.dropFirst(8)).split(separator: ",").map(String.init)
            Task { await moveItems(rowIds: rows, to: target) }
            return true
        }
        if s.hasPrefix("tfcopy:") {
            // files dragged out of a chat: copied into the folder (the chat keeps its originals)
            let p = s.split(separator: ":")
            guard p.count == 3, let chat = Int64(p[1]) else { return false }
            let ids = p[2].split(separator: ",").compactMap { Int64($0) }
            Task {
                let r = await client.call(["@type": "forwardMessages", "chat_id": target, "from_chat_id": chat, "message_ids": ids, "send_copy": true, "remove_caption": false])
                if r.type == "error" { error = "Kopieren nicht möglich: \(r.s("message") ?? "")" }
            }
            return true
        }
        if s.hasPrefix("tfmsg:") {
            let p = s.split(separator: ":")
            guard p.count == 3, let chat = Int64(p[1]), let mid = Int64(p[2]) else { return false }
            Task { await moveMessage(chatId: chat, messageId: mid, to: target) }
            return true
        }
        return false
    }

    /// Deletes originals only after Telegram confirmed that every new message was really sent.
    /// A failed send keeps the originals (see updateMessageSendFailed).
    func deleteAfterSend(temps: [Int64], chatId: Int64, deleteIds: [Int64], destChat: Int64? = nil) async {
        let pending = temps.filter { $0 != 0 }
        AppLog.write("Löschen: \(deleteIds.count) Original(e), \(pending.count) Kopie(n) noch im Senden")
        if pending.isEmpty {
            let d = await client.call(["@type": "deleteMessages", "chat_id": chatId, "message_ids": deleteIds, "revoke": true])
            if d.type == "error" { error = "Original nicht gelöscht: \(d.s("message") ?? "")" }
        } else {
            pendingPublishes.append(PendingPublish(waiting: Set(pending), chatId: chatId, deleteIds: deleteIds))
            if let dest = destChat { Task { await watchPending(pending, dest: dest) } }
        }
    }

    /// Safety net for the grey "being uploaded" row: when Telegram's "sent" message is lost, the row would stay for ever next to the real file.
    /// So the sending message is asked for from time to time; once it is gone (replaced by the real one) or no longer "sending", the row goes.
    private func watchUpload(_ u: Upload) async {
        for _ in 0..<480 {
            try? await Task.sleep(nanoseconds: 12_000_000_000)
            guard let i = uploads.firstIndex(where: { $0.id == u.id }), uploads[i].failure == nil else { return }
            let r = await client.call(["@type": "getMessage", "chat_id": u.chatId, "message_id": u.id])
            if r.type == "error" || r["sending_state"] == nil {
                uploads.removeAll { $0.id == u.id }
                if let f = selected, f.id == u.chatId { await loadItems(for: f) }
                return
            }
        }
    }

    /// Safety net: normally "message sent" arrives by itself and the originals are deleted then. If that signal is lost (or the copy was
    /// already finished when asked), the originals would stay in the list for ever – so after a while the copies are asked for directly.
    private func watchPending(_ temps: [Int64], dest: Int64) async {
        for wait in [8.0, 20.0, 45.0, 90.0] {
            try? await Task.sleep(nanoseconds: UInt64(wait * 1_000_000_000))
            for t in temps {
                guard let idx = pendingPublishes.firstIndex(where: { $0.waiting.contains(t) }) else { continue }
                let r = await client.call(["@type": "getMessage", "chat_id": dest, "message_id": t])
                let gone = r.type == "error"
                let sent = !gone && r["sending_state"] == nil
                guard gone || sent else { continue }
                AppLog.write("Löschen: Kopie \(t) ist fertig, das Signal fehlte – Original wird jetzt gelöscht")
                pendingPublishes[idx].waiting.remove(t)
                if pendingPublishes[idx].waiting.isEmpty {
                    let done = pendingPublishes.remove(at: idx)
                    await finishPublish(done)
                }
            }
            if !pendingPublishes.contains(where: { p in temps.contains { p.waiting.contains($0) } }) { return }
        }
    }

    /// "Ausbauen": splits posts with several files into single entries in the same folder, like unzipping.
    /// Every file becomes its own message; the post's text stays as a separate text post. The originals are
    /// deleted only after everything was copied.
    /// A post can be split when it has two or more files, or one file next to text (then the file is pulled out of the post).
    static func canSplit(_ item: Item) -> Bool {
        let media = item.messages.filter { $0.d("content")?.type != "messageText" }.count
        return media >= 2 || (media == 1 && item.kind == .post)
    }

    func splitItems(_ list: [Item]) async {
        let targets = list.filter { Library.canSplit($0) }
        guard !targets.isEmpty else { return }
        loading = true
        defer { loading = false }
        for item in targets {
            let media = item.messages.filter { $0.d("content")?.type != "messageText" }
            var temps: [Int64] = []
            var ok = true
            for m in media {
                var r = await client.call(["@type": "forwardMessages", "chat_id": item.chatId, "from_chat_id": item.chatId,
                                           "message_ids": [m.i("id")], "send_copy": true, "remove_caption": true])
                if r.type == "error" {
                    r = await client.call(["@type": "forwardMessages", "chat_id": item.chatId, "from_chat_id": item.chatId,
                                           "message_ids": [m.i("id")], "send_copy": false, "remove_caption": true])
                }
                if r.type == "error" { error = "Ausbauen nicht möglich: \(r.s("message") ?? "")"; ok = false; break }
                let new = r.a("messages").map { $0.i("id") }
                if new.isEmpty { error = "Ausbauen nicht möglich (Telegram hat nichts kopiert)."; ok = false; break }
                temps += new
            }
            guard ok else { continue }
            if let text = item.formatted, !(text.s("text") ?? "").isEmpty {
                let r = await client.call(["@type": "sendMessage", "chat_id": item.chatId, "input_message_content": [
                    "@type": "inputMessageText", "text": text,
                    "link_preview_options": ["@type": "linkPreviewOptions", "is_disabled": true] as JSON] as JSON])
                temps.append(r.i("id"))
            }
            await deleteAfterSend(temps: temps, chatId: item.chatId, deleteIds: item.messages.map { $0.i("id") })
        }
        selection = []
    }

    /// Takes one file out of a post and puts it into another folder (copy there, then delete the original).
    func moveMessage(chatId: Int64, messageId: Int64, to target: Int64) async {
        guard let msg = items.flatMap(\.messages).first(where: { $0.i("id") == messageId }) else { return }
        // Same folder: the file is pulled out of its post and becomes an entry of its own.
        let same = chatId == target
        if same, items.first(where: { $0.messages.contains { $0.i("id") == messageId } })?.messages.count ?? 0 < 2 { return }
        let forwarded = msg["forward_info"] != nil
        let r = await client.call(["@type": "forwardMessages", "chat_id": target, "from_chat_id": chatId,
                                   "message_ids": [messageId], "send_copy": !forwarded, "remove_caption": same])
        if r.type == "error" { error = "Verschieben nicht möglich: \(r.s("message") ?? "")"; return }
        if r.a("messages").isEmpty { error = "Verschieben nicht möglich (Telegram hat nichts kopiert)."; return }
        await deleteAfterSend(temps: r.a("messages").map { $0.i("id") }, chatId: chatId, deleteIds: [messageId])
    }

    /// Copies entries into another folder (the originals stay).
    func copyItems(_ list: [Item], to target: Int64) async {
        for item in list where item.chatId != target {
            let forwarded = item.messages.first?["forward_info"] != nil
            let r = await client.call(["@type": "forwardMessages", "chat_id": target, "from_chat_id": item.chatId,
                                       "message_ids": item.messages.map { $0.i("id") }, "send_copy": !forwarded, "remove_caption": false])
            if r.type == "error" { error = "Kopieren nicht möglich: \(r.s("message") ?? "")"; return }
        }
    }

    /// Moves items into another folder: copies the messages there, then deletes the originals.
    /// Forwarded posts are forwarded again, so their origin stays visible; other messages are copied.
    func moveItems(rowIds: [String], to target: Int64) async {
        let picked = items.filter { rowIds.contains("i\($0.id)") && $0.chatId != target }
        guard !picked.isEmpty else { return }
        var temps: [Int64: [Int64]] = [:]          // source chat -> new (pending) message ids
        var deletions: [Int64: [Int64]] = [:]      // source chat -> original message ids
        // all entries of one folder go over in one call (one call per entry made many files very slow)
        struct Key: Hashable { let chat: Int64; let forwarded: Bool }
        var groups: [Key: [Int64]] = [:]; var order: [Key] = []
        for item in picked {
            let k = Key(chat: item.chatId, forwarded: item.messages.first?["forward_info"] != nil)
            if groups[k] == nil { order.append(k) }
            groups[k, default: []] += item.messages.map { $0.i("id") }
        }
        for k in order {
            let ids = (groups[k] ?? []).sorted()
            let r = await client.call(["@type": "forwardMessages", "chat_id": target, "from_chat_id": k.chat,
                                       "message_ids": ids, "send_copy": !k.forwarded, "remove_caption": false])
            let new = r.a("messages").map { $0.i("id") }
            if r.type == "error" { error = "Verschieben nicht möglich: \(r.s("message") ?? "")"; break }
            if new.isEmpty { error = "Verschieben nicht möglich (Telegram hat nichts kopiert)."; break }
            temps[k.chat, default: []] += new
            deletions[k.chat, default: []] += ids
        }
        // Originals are removed only after Telegram confirmed that the copies were sent.
        for (chat, ids) in deletions { await deleteAfterSend(temps: temps[chat] ?? [], chatId: chat, deleteIds: ids) }
        selection = []
    }

    /// Deletes the system messages (video chat started/ended, title changes, ...) of the open folder.
    func cleanupServiceMessages() async {
        guard let f = selected, !serviceMessageIds.isEmpty else { return }
        let ids = serviceMessageIds
        for chunk in stride(from: 0, to: ids.count, by: 100) {
            let part = Array(ids[chunk..<min(chunk + 100, ids.count)])
            let r = await client.call(["@type": "deleteMessages", "chat_id": f.id, "message_ids": part, "revoke": true])
            if r.type == "error" { error = "Bereinigen nicht möglich: \(r.s("message") ?? "")"; break }
        }
        await loadItems(for: f)
    }

    func confirmDelete(_ given: [Item]? = nil) async {
        guard let items = given ?? pendingDelete else { return }
        pendingDelete = nil

        // The entry after the deleted one (or the one before, at the end of the list) gets selected, like in the Finder.
        let rows = visibleRows
        let deletedRows = Set(items.map { "i\($0.id)" })
        var neighbor: String?
        if let last = rows.lastIndex(where: { deletedRows.contains($0.id) }) {
            neighbor = rows.suffix(from: last + 1).first { !deletedRows.contains($0.id) }?.id
                ?? rows[..<last].last { !deletedRows.contains($0.id) }?.id
        }
        let hadPreview = QuickLook.shared.isVisible || PostPanel.shared.isVisible

        var failed = false
        for (chat, group) in Dictionary(grouping: items, by: \.chatId) {
            let ids = group.flatMap { $0.messages.map { $0.i("id") } }
            if chat != trashChatId() {
                if await moveToTrash(chat: chat, messageIds: ids, forwarded: group.contains { $0.messages.first?["forward_info"] != nil }) { continue }
                // One entry may not be copyable: try the others one by one so they are not blocked by it.
                if group.count > 1 {
                    var ok = 0
                    for it in group {
                        let one = it.messages.map { $0.i("id") }
                        if await moveToTrash(chat: chat, messageIds: one, forwarded: it.messages.first?["forward_info"] != nil) { ok += 1 }
                    }
                    if ok == group.count { continue }
                }
                failed = true; continue
            }
            let r = await client.call(["@type": "deleteMessages", "chat_id": chat, "message_ids": ids, "revoke": true])
            if r.type == "error" { error = "Löschen nicht möglich: \(r.s("message") ?? "")"; failed = true }
            else { shiftBytes(Self.bytesOf(group.flatMap { $0.messages }), from: chat, to: nil) }
        }
        selection = []
        if let f = selected { await loadItems(for: f) }
        guard !failed, let neighbor else { return }
        selection = [neighbor]
        // An open preview (space bar) moves on to the next entry.
        if hadPreview {
            QuickLook.shared.hide()
            PostPanel.shared.hide()
            if let next = self.items.first(where: { "i\($0.id)" == neighbor }) { quickLook([next], toggle: false) }
        }
    }

    // MARK: Deleting folders (channels)

    /// Only the owner can delete a channel; everyone else gets an explanation.
    func isOwner(_ id: Int64) -> Bool {
        guard let sg = chats[id]?.d("type")?.i("supergroup_id") else { return false }
        return supergroups[sg]?.d("status")?.type == "chatMemberStatusCreator"
    }

    /// "Ordner löschen": moves the folder (with everything below it) to the Papierkorb; in the Papierkorb the same command deletes for good.
    func requestDeleteFolder(_ f: Folder) {
        guard !f.isSaved, trashChatId() != f.id else { return }      // Saved Messages and the Papierkorb cannot be deleted
        if trashedFolders[f.id] == nil { requestDeleteFolders([f.id]); return }
        requestHardDeleteFolder(f)
    }

    func trashFolder(_ id: Int64) {
        guard trashedFolders[id] == nil, let f = folders.first(where: { $0.id == id }), !f.isSaved, trashChatId() != id else { return }
        trashedFolders[id] = Int(Date().timeIntervalSince1970)
        saveTrashedFolders(); stamp([id])
        if let sel = selected, sel.id == id || isDescendant(sel.id, of: id) { selected = parent(of: id).flatMap { p in folders.first { $0.id == p } } ?? folders.first(where: \.isSaved) }
    }

    func restoreFolder(_ id: Int64) {
        guard trashedFolders[id] != nil else { return }
        trashedFolders[id] = nil
        saveTrashedFolders(); stamp([id])
        if let f = folders.first(where: { $0.id == id }) {
            let up = parent(of: id).flatMap { p in folders.first { $0.id == p } }
            restoredNote = (up.map { "Ordner „\(f.title)“ wiederhergestellt in „\(pathName($0))“" } ?? "Ordner „\(f.title)“ wiederhergestellt", f)
        }
    }

    /// Days a folder stays in the Papierkorb.
    static let folderTrashDays = 30
    func trashDaysLeft(_ id: Int64) -> Int {
        guard let t = trashedFolders[id] else { return 0 }
        let left = Double(t) + Double(Self.folderTrashDays) * 86400 - Date().timeIntervalSince1970
        return max(0, Int((left / 86400).rounded(.up)))
    }

    /// Really deletes folders that stayed in the Papierkorb for more than 30 days.
    func purgeTrashedFolders() async {
        let now = Date().timeIntervalSince1970
        for (id, t) in trashedFolders where now - Double(t) > Double(Self.folderTrashDays) * 86400 {
            guard let f = folders.first(where: { $0.id == id }) else { trashedFolders[id] = nil; continue }
            if isOwner(id) { await confirmDeleteFolder(f) }
            else { hidden.insert(id) }       // not yours: it cannot be deleted, so it stays hidden
            trashedFolders[id] = nil
            stamp([id])
        }
        saveTrashedFolders(); saveHidden()
    }

    func requestHardDeleteFolder(_ f: Folder) {
        guard !f.isSaved else { return }
        guard isOwner(f.id) else {
            error = "„\(f.title)“ gehört dir nicht. Nur der Besitzer kann einen Kanal löschen."
            return
        }
        let title = "Ordner „\(f.title)“ endgültig löschen?"
        let subCount = folders.filter { $0.id != f.id && isDescendant($0.id, of: f.id) }.count
        let message = "Der Telegram-Kanal" + (subCount > 0 ? " und alle \(subCount) Unterordner" : "") + " mit allen Dateien und Posts darin werden für immer gelöscht, auch auf deinem Handy. Das lässt sich nicht rückgängig machen."
        DispatchQueue.main.async { [weak self] in
            if Self.askDelete(title: title, message: message, icon: NSImage(named: NSImage.folderName)) { Task { await self?.confirmDeleteFolder(f) } }
        }
    }

    /// Deletes the Telegram channel with everything in it (for all members, on all devices). Cannot be undone.
    func confirmDeleteFolder(_ given: Folder? = nil) async {
        guard let f = given ?? pendingFolderDelete else { return }
        pendingFolderDelete = nil
        guard folders.contains(where: { $0.id == f.id }) else { return }      // already gone with its parent
        defer { saveTrashedFolders() }
        // Everything below the folder goes with it (subfolders first, then the folder itself).
        let subs = folders.filter { $0.id != f.id && !$0.isSaved && isDescendant($0.id, of: f.id) && isOwner($0.id) }
        let oldParent = parent(of: f.id)
        for target in subs + [f] {
            let r = await client.call(["@type": "deleteChat", "chat_id": target.id])
            if r.type == "error" { error = "Löschen nicht möglich: \(r.s("message") ?? "")"; if target.id == f.id { return }; continue }
            for kid in (childOrder[target.id] ?? []) where parents[kid] == target.id { parents.removeValue(forKey: kid) }
            for (kid, p) in parents where p == target.id { parents.removeValue(forKey: kid) }
            childOrder.removeValue(forKey: target.id)
            if let pp = parent(of: target.id) { childOrder[pp]?.removeAll { $0 == target.id } }
            parents.removeValue(forKey: target.id)
            hierarchyMsg.removeValue(forKey: target.id)
            folderLinks.removeValue(forKey: target.id)
            chats.removeValue(forKey: target.id)
            trashedFolders[target.id] = nil
            folders.removeAll { $0.id == target.id }
            if selected?.id == target.id { selected = folders.first(where: \.isSaved) }
        }
        if let oldParent { childOrder[oldParent]?.removeAll { $0 == f.id }; scheduleRewrite(of: oldParent) }
    }

    /// Deletes several folders at once (⌘-click in the sidebar, then right-click).
    /// Moves several folders at once (those that cannot go there are skipped).
    func moveFolders(_ ids: Set<Int64>, to target: Int64?) { for id in ids where canMove(id, to: target) { move(id, to: target) } }
    func commonMoveTargets(for ids: Set<Int64>) -> [Folder] { visibleFolders.filter { t in ids.allSatisfy { canMove($0, to: t.id) } } }

    func requestDeleteFolders(_ ids: Set<Int64>) {
        let picked = folders.filter { ids.contains($0.id) && !$0.isSaved && $0.id != trashChatId() }
        if picked.allSatisfy({ trashedFolders[$0.id] == nil }) {
            // Folders are always asked about: their subfolders go with them.
            guard !picked.isEmpty else { return }
            let names = picked.prefix(8).map { "„\($0.title)“" }.joined(separator: "\n") + (picked.count > 8 ? "\nund \(picked.count - 8) weitere" : "")
            let title = picked.count == 1 ? "Ordner „\(picked[0].title)“ in den Papierkorb?" : "\(picked.count) Ordner in den Papierkorb?"
            let message = (picked.count > 1 ? names + "\n\n" : "") + "Der Ordner und alle seine Unterordner kommen in den Papierkorb und lassen sich dort 30 Tage lang wiederherstellen."
            DispatchQueue.main.async { [weak self] in
                if Self.askDelete(title: title, message: message, icon: NSImage(named: NSImage.folderName)) { for f in picked { self?.trashFolder(f.id) }; self?.sidebarSel = [] }
            }
            return
        }
        let mine = picked.filter { isOwner($0.id) }
        if mine.count < picked.count { error = "\(picked.count - mine.count) Ordner gehören dir nicht und werden übersprungen." }
        guard !mine.isEmpty else { return }
        let names = mine.prefix(8).map { "„\($0.title)“" }.joined(separator: "\n") + (mine.count > 8 ? "\nund \(mine.count - 8) weitere" : "")
        let title = "\(mine.count) Ordner endgültig löschen?"
        let message = names + "\n\nDie Telegram-Kanäle und alle Dateien und Posts darin werden für immer gelöscht, auch auf deinem Handy. Das lässt sich nicht rückgängig machen."
        DispatchQueue.main.async { [weak self] in
            if Self.askDelete(title: title, message: message, icon: NSImage(named: NSImage.folderName)) {
                Task { for f in mine { await self?.confirmDeleteFolder(f) }; self?.sidebarSel = [] }
            }
        }
    }

    func showInfoForSelection() {
        guard let r = selectedRows.first else { return }
        if let f = r.folder { infoTarget = .folder(f) } else if let i = r.item { infoTarget = .item(i) }
    }

    /// ⌘C: downloads the selected files and puts them on the clipboard, so they can be pasted into the Finder.
    func copySelection() {
        let items = selectedRows.compactMap(\.item).filter { $0.kind == .file }
        guard !items.isEmpty else { return }
        Task {
            var urls: [NSURL] = []
            for i in items { if let f = i.mainFileId, let p = await path(forFile: f) { urls.append(NSURL(fileURLWithPath: p)) } }
            guard !urls.isEmpty else { error = "Dateien konnten nicht geladen werden."; return }
            NSPasteboard.general.clearContents()
            NSPasteboard.general.writeObjects(urls)
        }
    }

    /// ⌘V: uploads files from the clipboard (copied in the Finder) into the current folder.
    func pasteFiles() {
        guard let folder = selected,
              let urls = NSPasteboard.general.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL],
              !urls.isEmpty else { return }
        Task { await upload(urls: urls, to: folder) }
    }

    /// Whether there is a level above the open folder (a top-level folder lies in "Meine Dateien").
    var canGoUp: Bool {
        guard let sel = selected, !sel.isSaved else { return false }
        return parent(of: sel.id) != nil || (sel.id != trashChatId() && folders.contains { $0.isSaved })
    }

    func goUp() {
        guard let sel = selected, !sel.isSaved else { return }
        // a folder on the top level lies in "Meine Dateien": one level up is that overview
        if let p = parent(of: sel.id), let f = folders.first(where: { $0.id == p }) { selected = f }
        else if sel.id != trashChatId(), let saved = folders.first(where: \.isSaved) { selected = saved }
    }

    func reload() {
        guard let f = selected else { return }
        Task { await loadItems(for: f); await scanFolders() }
    }

    func pickFiles() {
        guard let folder = selected else { return }
        let panel = NSOpenPanel()
        panel.allowsMultipleSelection = true
        panel.canChooseDirectories = false
        panel.message = "Dateien für „\(folder.title)“ auswählen"
        if panel.runModal() == .OK {
            let urls = panel.urls
            Task { await upload(urls: urls, to: folder) }
        }
    }

    /// Link to the first message of an item, for the info window.
    func messageLink(_ item: Item) async -> String? {
        guard let id = item.messages.first?.i("id") else { return nil }
        let r = await client.call(["@type": "getMessageLink", "chat_id": item.chatId, "message_id": id,
                                   "media_timestamp": 0, "for_album": item.messages.count > 1, "in_message_thread": false])
        return r.type == "messageLink" ? r.s("link") : nil
    }

    func folderInviteLink(_ id: Int64) async -> String? { await folderLink(id) }

    // MARK: Renaming

    /// Renames an item, so that every device sees the name in Telegram.
    /// Plain files: the new name becomes the caption. Posts: the name becomes a bold first line of the post text.
    /// "Заняття_1_2_Особливості_Instagram.ts" → "Заняття 1.2 Особливості Instagram.ts": underscores between numbers become dots, the others spaces (like on the phone).
    nonisolated static func tidyName(_ n: String) -> String {
        let ext = (n as NSString).pathExtension
        let useExt = !ext.isEmpty && ext.count <= 5 && !ext.contains("_") && !ext.contains(" ")
        var base = useExt ? String(n.dropLast(ext.count + 1)) : n
        base = base.replacingOccurrences(of: "(?<=\\d)_(?=\\d)", with: ".", options: .regularExpression)
        base = base.replacingOccurrences(of: "_", with: " ").replacingOccurrences(of: " +", with: " ", options: .regularExpression).trimmingCharacters(in: .whitespaces)
        return useExt ? base + "." + ext : base
    }
    /// Tidies the names of several files at once (only those that change).
    func tidyNames(_ items: [Item]) async {
        for it in items where it.kind == .file {
            let cur = it.fileName.map { f in it.title == f || it.title.isEmpty ? f : it.title } ?? it.title
            let t = Self.tidyName(cur)
            if t != cur { await rename(it, to: t) }
        }
    }

    func rename(_ item: Item, to rawName: String) async {
        let name = rawName.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "\n", with: " ")
        guard !name.isEmpty else { return }
        if item.kind == .file, let msg = item.messages.first {
            let r = await client.call(["@type": "editMessageCaption", "chat_id": item.chatId, "message_id": msg.i("id"),
                                       "caption": ["@type": "formattedText", "text": name] as JSON])
            if r.type == "error", !(r.s("message") ?? "").contains("MESSAGE_NOT_MODIFIED") {
                if (r.s("message") ?? "").lowercased().contains("edit") { await republish(item, name: name) }
                else { error = "Umbenennen nicht möglich: \(r.s("message") ?? "")" }
                return
            }
        } else {
            let text = { (m: JSON) -> JSON? in
                let c = m.d("content")
                let f = c?.type == "messageText" ? c?.d("text") : c?.d("caption")
                return (f?.s("text") ?? "").isEmpty ? nil : f
            }
            let target = item.messages.first { text($0) != nil } ?? item.messages.first
            guard let msg = target else { return }
            var body: JSON?
            if let f = text(msg) { body = Self.splitTitle(f)?.body ?? f }
            let new = Self.titled(name, body: body)
            let isText = msg.d("content")?.type == "messageText"
            let call: JSON = isText
                ? ["@type": "editMessageText", "chat_id": item.chatId, "message_id": msg.i("id"),
                   "input_message_content": ["@type": "inputMessageText", "text": new,
                                             "link_preview_options": ["@type": "linkPreviewOptions", "is_disabled": true] as JSON] as JSON]
                : ["@type": "editMessageCaption", "chat_id": item.chatId, "message_id": msg.i("id"), "caption": new]
            let r = await client.call(call)
            if r.type == "error", !(r.s("message") ?? "").contains("MESSAGE_NOT_MODIFIED") {
                if (r.s("message") ?? "").lowercased().contains("edit") { await republish(item, name: name) }
                else { error = "Umbenennen nicht möglich: \(r.s("message") ?? "")" }
                return
            }
        }
        if let f = selected, f.id == item.chatId { await loadItems(for: f) }
    }

    /// Telegram does not allow editing some messages (for example forwarded ones). The name is then set by writing
    /// a new post (files, text, link to the original source, bold title) and deleting the old one afterwards.
    private func republish(_ item: Item, name: String) async {
        await startCompose([item])
        guard let m = composing else { return }
        composing = nil
        let tv = NSTextView(frame: .zero)               // the formatted text is read from a text view
        tv.textStorage?.setAttributedString(m.initialText)
        m.controller.textView = tv
        m.name = name
        m.deleteOriginals = true
        let ok = await publish(m)
        withExtendedLifetime(tv) {}
        if !ok { error = "Umbenennen nicht möglich: \(m.error ?? "Speichern fehlgeschlagen")" }
    }

    /// A post's title is its first line when that line is completely bold.
    static func splitTitle(_ f: JSON) -> (title: String, body: JSON)? {
        let text = f.s("text") ?? ""
        let ns = text as NSString
        let nl = ns.range(of: "\n").location
        let len = nl == NSNotFound ? ns.length : nl
        guard len > 0, f.a("entities").contains(where: {
            $0.d("type")?.type == "textEntityTypeBold" && $0.i("offset") == 0 && Int($0.i("length")) == len }) else { return nil }
        var start = len, skipped = 0
        while start < ns.length, skipped < 2, ns.character(at: start) == 10 { start += 1; skipped += 1 }
        var ents: [JSON] = []
        for e in f.a("entities") where Int(e.i("offset")) >= start {
            var c = e; c["offset"] = Int(e.i("offset")) - start; ents.append(c)
        }
        return (ns.substring(to: len), ["@type": "formattedText", "text": ns.substring(from: start), "entities": ents])
    }

    /// Bold title line + blank line + the body (with its formatting).
    static func titled(_ name: String, body: JSON?) -> JSON {
        let bodyText = body?.s("text") ?? ""
        var text = name
        var ents: [JSON] = [["@type": "textEntity", "offset": 0, "length": name.utf16.count,
                             "type": ["@type": "textEntityTypeBold"] as JSON]]
        if !bodyText.isEmpty {
            text += "\n\n" + bodyText
            let shift = name.utf16.count + 2
            for e in body?.a("entities") ?? [] { var c = e; c["offset"] = Int(e.i("offset")) + shift; ents.append(c) }
        }
        return ["@type": "formattedText", "text": text, "entities": ents]
    }

    /// Renames the channel; the parent's link post shows the name, so it is rewritten too.
    func renameFolder(_ id: Int64, to name: String) async {
        let name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty, let idx = folders.firstIndex(where: { $0.id == id }) else { return }
        let r = await client.call(["@type": "setChatTitle", "chat_id": id, "title": name])
        if r.type == "error" { error = "Umbenennen nicht möglich: \(r.s("message") ?? "")"; return }
        chats[id]?["title"] = name
        folders[idx].title = name
        if selected?.id == id { selected = folders[idx] }
        if let p = parent(of: id) { scheduleRewrite(of: p) }
    }

    // MARK: Creating / adding folders

    @discardableResult
    func createFolder(named name: String, parent: Int64? = nil, select: Bool = true, auto: Bool = false) async -> Int64? {
        if let slot = nextChannelSlot(spacing: auto) {
            if !auto { error = "Telegram begrenzt neue Ordner (Kanäle). Der nächste kann ab \(slot.formatted(date: .abbreviated, time: .shortened)) angelegt werden, damit dein Konto nicht gesperrt wird." }
            return nil
        }
        let r = await client.call(["@type": "createNewSupergroupChat", "title": name, "is_channel": true,
                                   "description": Self.marker])
        if r.type == "error" {
            let msg = r.s("message") ?? ""
            if let range = msg.range(of: "retry after "), let secs = Double(msg[range.upperBound...].prefix { $0.isNumber }) {
                let first = (createBlockedUntil ?? .distantPast) < Date()
                createBlockedUntil = Date().addingTimeInterval(secs)
                UserDefaults.standard.set(createBlockedUntil!.timeIntervalSince1970, forKey: "telefiles.createBlocked")
                if first {
                    let h = Int((secs / 3600).rounded())
                    error = "Telegram erlaubt gerade keine neuen Ordner (Limit für neue Kanäle erreicht). Neue Ordner werden frühestens in etwa \(h) Stunden angelegt, solange bleiben sie halbtransparent. Dateien in schon vorhandenen Ordnern werden normal hochgeladen."
                }
            } else { error = msg }
            return nil
        }
        _ = await client.call(["@type": "addChatToList", "chat_id": r.i("id"), "chat_list": ["@type": "chatListArchive"] as JSON])
        recordChannelCreation()
        let f = Folder(id: r.i("id"), title: name)
        chats[f.id] = r
        folders.append(f)
        if let parent {
            parents[f.id] = parent
            childOrder[parent, default: []].append(f.id)
            scheduleRewrite(of: parent)
        }
        if select { selected = f }
        return f.id
    }

    // MARK: Visibility

    /// A folder is hidden if it or any folder above it was hidden by the user or is in the Papierkorb.
    func isHidden(_ id: Int64) -> Bool { isHiddenByUser(id) || isInTrashedTree(id) }

    func isHiddenByUser(_ id: Int64) -> Bool {
        var cur: Int64? = id
        var n = 0
        while let c = cur, n < 100 {
            if hidden.contains(c) { return true }
            cur = parent(of: c); n += 1
        }
        return false
    }

    func isInTrashedTree(_ id: Int64) -> Bool {
        if trashedFolders.isEmpty { return false }
        var cur: Int64? = id
        var n = 0
        while let c = cur, n < 100 {
            if trashedFolders[c] != nil { return true }
            cur = parent(of: c); n += 1
        }
        return false
    }

    var visibleFolders: [Folder] { folders.filter { $0.isSaved || !isHidden($0.id) } }

    /// All discovered folders with their path, for the show/hide dialog.
    var allFoldersForDialog: [(folder: Folder, path: String)] {
        folders.filter { !$0.isSaved }.map { ($0, pathName($0)) }
            .sorted { $0.path.localizedCaseInsensitiveCompare($1.path) == .orderedAscending }
    }

    func setHidden(_ id: Int64, _ hide: Bool) {
        if hide { hidden.insert(id) } else { hidden.remove(id) }
        saveHidden(); stamp([id])
        Direct.shared.foldersChanged()          // hidden: Telefiles' key and addresses leave that channel at once
        fixSelection()
    }

    func setAllHidden(_ hide: Bool) {
        let before = hidden
        hidden = hide ? Set(folders.filter { !$0.isSaved }.map(\.id)) : []
        saveHidden(); stamp(Array(before.symmetricDifference(hidden)))
        fixSelection()
    }

    private func fixSelection() {
        if let sel = selected, !sel.isSaved, isHiddenByUser(sel.id) { selected = folders.first(where: \.isSaved) }
    }

    /// ZIP parts that were sent as several albums (more than 10 parts) belong together: they show up as one entry.
    static func mergeZipGroups(_ groups: [[JSON]]) -> [[JSON]] {
        func key(_ g: [JSON]) -> String? {
            for m in g {
                guard let cap = m.d("content")?.d("caption")?.s("text"),
                      let r = cap.range(of: #"^(.+?) – (\d+) ZIP-Teile"#, options: .regularExpression) else { continue }
                let head = String(cap[r])
                return head
            }
            return nil
        }
        var out: [[JSON]] = []
        var at: [String: Int] = [:]
        for g in groups {
            if let k = key(g) {
                if let i = at[k] { out[i] += g; continue }
                at[k] = out.count
            }
            out.append(g)
        }
        return out
    }

    func loadItems(for folder: Folder, quiet: Bool = false) async {
        if !quiet { loading = true; error = nil }
        defer { if !quiet { loading = false } }
        // The Papierkorb is emptied from other devices too: opening the chat makes Telegram fetch what was deleted meanwhile
        if folder.id == trashChatId() && !offlineNow {
            _ = await client.call(["@type": "openChat", "chat_id": folder.id]); try? await Task.sleep(nanoseconds: 400_000_000)
            _ = await client.call(["@type": "closeChat", "chat_id": folder.id])
            await reconcileTrash()
        }
        let known: Set<String> = ["messageText", "messagePhoto", "messageVideo", "messageAudio", "messageDocument", "messageAnimation",
                                  "messageVoiceNote", "messageVideoNote", "messageSticker", "messageLocation", "messageVenue",
                                  "messageContact", "messagePoll", "messageDice", "messageStory", "messageGame", "messageInvoice"]
        var all: [JSON] = []
        var from: Int64 = 0
        for page in 0..<40 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": folder.id, "from_message_id": from,
                                       "offset": 0, "limit": 100, "only_local": offlineNow])
            if r.type == "error" { error = r.s("message"); break }
            let msgs = r.a("messages")
            if msgs.isEmpty { break }
            all += msgs
            from = msgs.last!.i("id")
            // like Telegram X: the first page shows at once, the rest of the folder is read while you already look at it
            if page == 0, !quiet, msgs.count >= 100, selected?.id == folder.id {
                var g1: [[JSON]] = []; var ai: [Int64: Int] = [:]
                for m in all {
                    let album = m.i("media_album_id")
                    if album != 0, let idx = ai[album] { g1[idx].append(m); continue }
                    if album != 0 { ai[album] = g1.count }
                    g1.append([m])
                }
                g1 = Self.mergeZipGroups(g1).filter { !isLinkPost($0, in: folder.id) && known.contains($0.first?.d("content")?.type ?? "") && !Self.undeletable.contains($0.first?.d("content")?.type ?? "") }
                items = g1.map { Item.make(chatId: folder.id, messages: $0, originName: { [weak self] in self?.originName($0) }) }
                loading = false
            }
            if all.count >= 2000 { break }
        }
        if selected?.id == folder.id {
            serviceMessageIds = all.filter { let t = $0.d("content")?.type ?? ""; return !known.contains(t) && !Self.undeletable.contains(t) }.map { $0.i("id") }
            // System messages are removed quietly in the background, once per folder and session.
            if !serviceMessageIds.isEmpty, !cleanedFolders.contains(folder.id), let chat = chats[folder.id], isManaged(chat) {
                cleanedFolders.insert(folder.id)
                let ids = serviceMessageIds, cid = folder.id
                Task {
                    for chunk in stride(from: 0, to: ids.count, by: 100) {
                        _ = await client.call(["@type": "deleteMessages", "chat_id": cid, "message_ids": Array(ids[chunk..<min(chunk + 100, ids.count)]), "revoke": true])
                    }
                }
            }
        }
        // Group albums, keep newest-first order.
        var groups: [[JSON]] = []
        var albumIndex: [Int64: Int] = [:]
        for m in all {
            let album = m.i("media_album_id")
            if album != 0, let idx = albumIndex[album] { groups[idx].append(m); continue }
            if album != 0 { albumIndex[album] = groups.count }
            groups.append([m])
        }
        groups = Self.mergeZipGroups(groups)
        let serviceSet = Set(serviceMessageIds)
        groups = groups.filter { !isLinkPost($0, in: folder.id) && !serviceSet.contains($0.first?.i("id") ?? 0) && !Self.undeletable.contains($0.first?.d("content")?.type ?? "") }
        // Load the source channels of forwarded posts so their names can be shown.
        var missing = Set<Int64>()
        for g in groups { if let o = g.first?.d("forward_info")?.d("origin") {
            let cid = o.type == "messageOriginChannel" ? o.i("chat_id") : (o.type == "messageOriginChat" ? o.i("sender_chat_id") : 0)
            if cid != 0, chats[cid] == nil, !triedOrigins.contains(cid) { missing.insert(cid) }
        } }
        for cid in missing {
            triedOrigins.insert(cid)
            let r = await client.call(["@type": "getChat", "chat_id": cid])
            if r.type == "chat" { chats[cid] = r }
        }
        let built = groups.map { Item.make(chatId: folder.id, messages: $0, originName: { [weak self] in self?.originName($0) }) }
        if selected?.id == folder.id { items = built }
        if all.count < 2000 { noteFolderBytes(folder.id, Self.bytesOf(all)); noteFolderVideos(folder.id, Self.videosOf(all)) }
        if let cur = postToShow, selected?.id == folder.id { postToShow = built.first { $0.id == cur.id } }
        Task { await fixStampedNames(built) }
    }

    /// The post that lists subfolders is structure, not content: keep it out of the file list.
    func isLinkPost(_ group: [JSON], in folder: Int64) -> Bool {
        guard group.count == 1, let m = group.first else { return false }
        if m.i("id") == hierarchyMsg[folder] { return true }
        guard let text = m.d("content")?.d("text")?.s("text"), m.d("content")?.type == "messageText" else { return false }
        if Direct.isServiceText(text) { return true }          // Telefiles' own hidden messages (keys, addresses)
        let lines = text.split(separator: "\n").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
        return !lines.isEmpty && lines.allSatisfy { $0.hasPrefix("📁") }
    }

    func originName(_ message: JSON) -> String? {
        guard let origin = message.d("forward_info")?.d("origin") else { return nil }
        switch origin.type {
        case "messageOriginChannel":
            return chats[origin.i("chat_id")]?.s("title") ?? origin.s("author_signature")
        case "messageOriginChat":
            return chats[origin.i("sender_chat_id")]?.s("title") ?? origin.s("author_signature")
        case "messageOriginHiddenUser": return origin.s("sender_name")
        case "messageOriginUser": return "Nutzer"
        default: return nil
        }
    }

    /// Uploads local files into a folder as documents (original quality, no recompression).
    func upload(urls: [URL], to folder: Folder) async {
        if waiting.isEmpty && !uploads.contains(where: { $0.failure == nil }) { bigDecision = nil }      // a new run asks again
        enqueue(urls.filter { (try? $0.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) != true })
        for url in urls {
            let values = try? url.resourceValues(forKeys: [.isDirectoryKey, .fileSizeKey])
            if values?.isDirectory == true { await handleDroppedDirectory(url, to: folder); continue }
            let size = Int64(values?.fileSize ?? 0)
            if size > Self.maxFileSize {
                // too big for Telegram (2 GB, with Premium 4 GB – the limit of this account): a video can be made smaller, anything else split
                let isVideo = UTType(filenameExtension: url.pathExtension)?.conforms(to: .movie) == true
                var choice = bigDecision
                if choice == nil {
                    let a = NSAlert()
                    a.messageText = "„\(url.lastPathComponent)“ ist größer als \(Self.maxFileLabel)"
                    a.informativeText = "\(ByteCountFormatter.string(fromByteCount: size, countStyle: .file)) – Telegram erlaubt \(Self.isPremium ? "mit deinem Premium" : "ohne Premium") höchstens \(Self.maxFileLabel) pro Datei.\n\n"
                        + (isVideo ? "Das Video kann verkleinert werden (gleiche Länge, etwas geringere Auflösung oder Datenrate), bis es passt. Das Original bleibt auf dem Mac.\n\n" : "")
                        + "Oder die Datei wird in mehrere ZIP-Teile geteilt, die als ein Post hochgeladen werden.\n\n"
                        + "Oder „Nur direkt senden“: in voller Größe, ohne Grenze – aber nicht in Telegram gespeichert. Sie geht nur direkt an deine anderen Geräte und, in geteilten Ordnern und Chats mit Direktsenden, an die Geräte der anderen, die jetzt verbunden sind oder sich in den nächsten 30 Minuten verbinden. Im Ordner erscheint ein Hinweis."
                    a.addButton(withTitle: isVideo ? "Video verkleinern" : "In ZIP-Teile teilen")
                    a.addButton(withTitle: isVideo ? "In ZIP-Teile teilen" : "Nur Hinweis-Post")
                    a.addButton(withTitle: "Nur direkt senden")
                    a.addButton(withTitle: "Überspringen")
                    a.showsSuppressionButton = true
                    a.suppressionButton?.title = "Für alle weiteren zu großen Dateien so machen"
                    let r = a.runModal()
                    choice = r
                    if a.suppressionButton?.state == .on { bigDecision = r }
                }
                switch (choice, isVideo) {
                case (.alertFirstButtonReturn, true):
                    if let small = await shrinkVideo(url) { await upload(urls: [small], to: folder) }
                    else { error = "„\(url.lastPathComponent)“ ließ sich nicht klein genug machen. Du kannst es in ZIP-Teile teilen."; }
                case (.alertFirstButtonReturn, false), (.alertSecondButtonReturn, true): await uploadLargeFileAsZip(url, size: size, to: folder)
                case (.alertSecondButtonReturn, false): await postLargeNote(url, size: size, chat: folder.id)
                case (.alertThirdButtonReturn, _):
                    // too big for Telegram: it goes only directly to devices; in the folder a note says so
                    Direct.shared.offerDirectOnly(url: url, chat: folder.id)
                    let note = "📎 \(url.lastPathComponent)\n\(ByteCountFormatter.string(fromByteCount: size, countStyle: .file))\n\nZu groß für Telegram – nicht in Telegram gespeichert, sondern direkt von „\(Host.current().localizedName ?? "Mac")“ an die verbundenen Geräte geschickt."
                    _ = await client.call(["@type": "sendMessage", "chat_id": folder.id, "input_message_content": ["@type": "inputMessageText", "text": ["@type": "formattedText", "text": note] as JSON,
                        "link_preview_options": ["@type": "linkPreviewOptions", "is_disabled": true] as JSON] as JSON])
                default: break
                }
                continue
            }
            if size == 0 { error = "„\(url.lastPathComponent)“ ist leer."; continue }
            if !(await throttleSend()) { error = "Telegram bremst gerade das Senden. Bitte später erneut versuchen."; waiting.removeAll(); return }
            waiting.removeAll { $0.path == url.path }       // its turn now
            let r = await client.call([
                "@type": "sendMessage", "chat_id": folder.id,
                "input_message_content": [
                    "@type": "inputMessageDocument",
                    "document": ["@type": "inputDocument",
                                 "document": ["@type": "inputFileLocal", "path": url.path] as JSON,
                                 "disable_content_type_detection": true] as JSON,
                ] as JSON,
            ])
            noteFlood(r.s("message"))
            if r.type == "error" { error = r.s("message"); continue }
            let fileId = Int(r.d("content")?.d("document")?.d("document")?.i("id") ?? 0)
            uploads.append(Upload(id: r.i("id"), name: url.lastPathComponent, fileId: fileId, chatId: folder.id, size: size, path: url.path))
            Direct.shared.offer(url: url, chat: folder.id, msgId: r.i("id"))
            if let u = uploads.last { Task { await watchUpload(u) } }
        }
    }

    /// Makes a video small enough for Telegram: the largest of the usual sizes (1080p, 720p, 540p, 480p) that fits, same length.
    /// The copy goes to a temporary folder under the original name (as .mp4); the original stays untouched.
    func shrinkVideo(_ url: URL) async -> URL? {
        let asset = AVURLAsset(url: url)
        let limit = Self.maxFileSize * 95 / 100
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("telefiles-shrink", isDirectory: true).appendingPathComponent(UUID().uuidString, isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let out = dir.appendingPathComponent(url.deletingPathExtension().lastPathComponent + ".mp4")
        defer { shrinking = nil }
        for preset in [AVAssetExportPreset1920x1080, AVAssetExportPreset1280x720, AVAssetExportPreset960x540, AVAssetExportPreset640x480] {
            guard let s = AVAssetExportSession(asset: asset, presetName: preset) else { continue }
            s.outputURL = out; s.outputFileType = .mp4; s.shouldOptimizeForNetworkUse = true
            let est: Int64 = await withCheckedContinuation { c in s.estimateOutputFileLength { n, _ in c.resume(returning: n) } }
            if est > limit { continue }
            try? FileManager.default.removeItem(at: out)
            shrinking = (url.lastPathComponent, 0)
            let poll = Task { @MainActor in while !Task.isCancelled { shrinking = (url.lastPathComponent, Double(s.progress)); try? await Task.sleep(nanoseconds: 500_000_000) } }
            await s.export()
            poll.cancel()
            let got = Int64((try? out.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0)
            if s.status == .completed, got > 0, got <= Self.maxFileSize { return out }
        }
        try? FileManager.default.removeItem(at: dir)
        return nil
    }

    /// Posts open in the detail sheet, plain files are downloaded and opened with the default app.
    func open(_ item: Item) {
        // a post with just one sound or video in it (e.g. forwarded from someone) plays like a file: in the player at the bottom
        let media = item.messages.filter { Item.parse($0.d("content") ?? [:]).file != nil }.count
        if item.kind == .post && !(media == 1 && item.stream != nil) {
            postToShow = item
        } else if let st = item.stream, !st.isVideo {
            // audio plays in the bar at the bottom; the folder (in its order) or the chat it came from is the queue
            MacAudio.shared.play(item, list: items.contains(where: { $0.id == item.id }) ? visibleRows.compactMap(\.item) : ChatsModel.shared.files)
        } else if item.stream != nil {
            playing = item
        } else if let fid = item.mainFileId {
            Task { if let p = await path(forFile: fid) { NSWorkspace.shared.open(URL(fileURLWithPath: p)) } }
        }
    }

    /// Moves the selection one entry up/down and shows that entry in the preview (used while a video/audio player is open).
    func stepPreview(_ delta: Int) {
        let rows = visibleRows.flatMap { $0.item != nil || $0.folder != nil ? [$0] : ($0.children ?? [$0]) }
        guard !rows.isEmpty else { return }
        let cur = rows.firstIndex { selection.contains($0.id) } ?? (delta > 0 ? -1 : rows.count)
        let next = max(0, min(rows.count - 1, cur + delta))
        selection = [rows[next].id]
        playing = nil
        guard let item = rows[next].item else { return }
        Task { try? await Task.sleep(nanoseconds: 250_000_000); quickLook([item], toggle: false) }
    }

    /// Space-bar preview. Downloads the files first; text-only posts open the post view instead.
    func quickLook(_ items: [Item], toggle: Bool = true) {
        if toggle && PostPanel.shared.isVisible { PostPanel.shared.hide(); return }
        if toggle && QuickLook.shared.isVisible { QuickLook.shared.hide(); return }
        guard !items.isEmpty else { return }
        if items.count == 1, let z = items.first, Self.isZipItem(z) { Task { await showZipContents(z) }; return }
        postToShow = nil      // only one preview at a time: the side panel closes
        PlayerWindowController.closeAll()
        // A post is shown as one scrollable page (all media below each other, then the text).
        if items.count == 1, let post = items.first, post.kind == .post { PostPanel.shared.show(library: self, item: post); return }
        if let first = items.first, first.stream != nil, first.messages.count == 1 { QuickLook.shared.hide(); playing = first; return }   // video/audio: stream instead of download
        qlToken += 1
        let token = qlToken
        Task {
            var urls: [URL] = []
            let marked = downloadingName == nil
            if marked { downloadingName = items.first?.title ?? "Vorschau" }
            defer { if marked { downloadingName = nil } }
            for item in items {
                for fid in item.previewFileIds {
                    if let p = await path(forFile: fid) { urls.append(URL(fileURLWithPath: p)) }
                }
            }
            guard token == qlToken else { return }   // a newer selection superseded this one
            if urls.isEmpty, let first = items.first, first.kind == .post, !QuickLook.shared.isVisible { postToShow = first; return }
            if urls.isEmpty { return }
            QuickLook.shared.show(urls)
        }
    }

    // MARK: Merging posts / editing a post

    /// Opens the editor with the selected items merged: their files, their texts and links to the original sources.
    /// Telegram's text tools (fix, translate, rewrite). Returns the new formatted text or an error message.
    func aiText(_ action: String, _ text: JSON, language: String = "", style: String = "") async -> (JSON?, String?) {
        var q: [String: Any] = ["text": text]
        switch action {
        case "fix": q["@type"] = "fixTextWithAi"
        case "translate": q["@type"] = "translateText"; q["to_language_code"] = language
        default:
            q["@type"] = "composeTextWithAi"; q["translate_to_language_code"] = ""
            q["style_name"] = style; q["add_emojis"] = action == "emojis"
        }
        let r = await client.call(q)
        Self.debugLog("ai \(action): \(r)")
        if r.type == "error" { return (nil, r.s("message") ?? "Unbekannter Fehler") }
        if let t = r.d("text") { return (t, nil) }          // fixedText
        if r.type == "formattedText" { return (r, nil) }
        return (nil, "Unerwartete Antwort von Telegram (\(r.type))")
    }

    /// Opens an empty editor to write a new Telegram post in the current folder.
    func startNewPost() {
        guard let folder = selected else { return }
        composing = ComposerModel(chatId: folder.id, title: "Neues Dokument", parts: [],
                                  initialText: NSAttributedString(string: ""), deleteIds: [], limit: 1024)
    }

    func startCompose(_ items: [Item]) async {
        let sorted = items.sorted { $0.date < $1.date }
        guard let chatId = sorted.first?.chatId else { return }
        var parts: [MediaPart] = []
        var ids: [Int64] = []
        var links: [(title: String, url: String)] = []
        var texts: [JSON] = []
        var initialName = ""
        for item in sorted {
            for m in item.messages {
                ids.append(m.i("id"))
                if let p = MediaPart.from(m) { parts.append(p) }
                if let l = await originLink(m), !links.contains(where: { $0.url == l.url }) { links.append(l) }
            }
            if let f = item.formatted, item.kind == .post || item.messages.count > 1 {
                if sorted.count == 1, let (t, b) = Self.splitTitle(f) { initialName = t; texts.append(b) } else { texts.append(f) }
            }
        }

        let text = NSMutableAttributedString()
        for l in links {
            text.append(NSAttributedString(string: "🔗 \(l.title)\n", attributes: [
                .font: RichText.baseFont, .link: URL(string: l.url) as Any, .foregroundColor: NSColor.linkColor]))
        }
        if !links.isEmpty && !texts.isEmpty { text.append(NSAttributedString(string: "\n", attributes: [.font: RichText.baseFont])) }
        for (n, t) in texts.enumerated() {
            if n > 0 { text.append(NSAttributedString(string: "\n\n", attributes: [.font: RichText.baseFont])) }
            text.append(RichText.attributed(from: t))
        }

        let opt = await client.call(["@type": "getOption", "name": "message_caption_length_max"])
        let limit = opt.type == "optionValueInteger" ? Int(opt.i("value")) : 1024
        composing = ComposerModel(chatId: chatId, title: items.count > 1 ? "Posts zusammenfügen" : "Post bearbeiten",
                                  parts: parts, initialText: text, deleteIds: ids, limit: limit,
                                  name: initialName)
    }

    /// Link to the post a message was forwarded from (public channels: t.me/name/id, private: t.me/c/id/id).
    private func originLink(_ message: JSON) async -> (title: String, url: String)? {
        guard let origin = message.d("forward_info")?.d("origin"), origin.type == "messageOriginChannel" else { return nil }
        let cid = origin.i("chat_id"), mid = origin.i("message_id")
        if chats[cid] == nil {
            let r = await client.call(["@type": "getChat", "chat_id": cid])
            if r.type == "chat" { chats[cid] = r }
        }
        let title = chats[cid]?.s("title") ?? origin.s("author_signature") ?? "Original"
        if let sg = chats[cid]?.d("type")?.i("supergroup_id"),
           let name = (supergroups[sg]?.d("usernames")?["active_usernames"] as? [String])?.first {
            return (title, "https://t.me/\(name)/\(mid)")
        }
        let digits = String(-cid)
        if digits.hasPrefix("100") { return (title, "https://t.me/c/\(digits.dropFirst(3))/\(mid)") }
        return nil
    }

    /// Sends the edited post as a new message (album + caption) and, once Telegram confirms, deletes the originals.
    func publish(_ m: ComposerModel) async -> Bool {
        var caption = m.controller.formatted()
        var hasText = !(caption.s("text") ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let title = m.name.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "\n", with: " ")
        if !title.isEmpty { caption = Self.titled(title, body: hasText ? caption : nil); hasText = true }
        let formatted: JSON? = hasText ? caption : nil
        let parts = m.parts
        if parts.isEmpty && !hasText { m.error = "Es gibt nichts zu speichern."; return false }

        var temp: [Int64] = []
        if parts.isEmpty {
            let r = await client.call(["@type": "sendMessage", "chat_id": m.chatId, "input_message_content": [
                "@type": "inputMessageText", "text": formatted!,
                "link_preview_options": ["@type": "linkPreviewOptions", "is_disabled": true] as JSON] as JSON])
            if r.type == "error" { m.error = r.s("message"); return false }
            temp = [r.i("id")]
        } else {
            // Telegram does not take a photo / video / audio file as a document by its id: in a mixed post these are loaded and sent again as plain files
            let mixed = !parts.allSatisfy({ $0.kind == .photo || $0.kind == .video }) && !parts.allSatisfy({ $0.kind == .audio })
            var local: [UUID: String] = [:]
            if mixed {
                for p in parts where p.kind != .document {
                    guard p.fileId != 0, let path = await path(forFile: p.fileId) else { m.error = "„\(p.name)“ konnte nicht geladen werden."; return false }
                    local[p.id] = path
                }
            }
            let contents = Self.albumContents(parts, caption: formatted, local: local)
            if contents.count == 1 {
                let r = await client.call(["@type": "sendMessage", "chat_id": m.chatId, "input_message_content": contents[0]])
                if r.type == "error" { m.error = r.s("message"); return false }
                temp = [r.i("id")]
            } else {
                let r = await client.call(["@type": "sendMessageAlbum", "chat_id": m.chatId, "input_message_contents": contents])
                if r.type == "error" { m.error = r.s("message"); return false }
                temp = r.a("messages").map { $0.i("id") }
            }
        }
        pendingPublishes.append(PendingPublish(waiting: Set(temp), chatId: m.chatId, deleteIds: m.deleteOriginals ? m.deleteIds : [],
                                               name: m.name.trimmingCharacters(in: .whitespacesAndNewlines)))
        return true
    }

    private static func albumContents(_ parts: [MediaPart], caption: JSON?, local: [UUID: String] = [:]) -> [JSON] {
        let media = parts.allSatisfy { $0.kind == .photo || $0.kind == .video }
        let audio = parts.allSatisfy { $0.kind == .audio }
        return parts.enumerated().map { i, p in
            let file: JSON = local[p.id].map { ["@type": "inputFileLocal", "path": $0] as JSON } ?? ["@type": "inputFileRemote", "id": p.remoteId]
            // Current TDLib wraps the file in an input object (inputPhoto, inputVideo, inputAudio, inputDocument).
            var c: JSON
            if media && p.kind == .photo {
                c = ["@type": "inputMessagePhoto",
                     "photo": ["@type": "inputPhoto", "photo": file, "width": p.width, "height": p.height] as JSON]
            } else if media && p.kind == .video {
                c = ["@type": "inputMessageVideo",
                     "video": ["@type": "inputVideo", "video": file, "duration": p.duration, "width": p.width,
                               "height": p.height, "supports_streaming": true] as JSON]
            } else if audio {
                c = ["@type": "inputMessageAudio",
                     "audio": ["@type": "inputAudio", "audio": file, "duration": p.duration] as JSON]
            } else {
                c = ["@type": "inputMessageDocument",
                     "document": ["@type": "inputDocument", "document": file, "disable_content_type_detection": true] as JSON]
            }
            if i == 0, let caption { c["caption"] = caption }
            return c
        }
    }

    private func finishPublish(_ p: PendingPublish) async {
        if !p.deleteIds.isEmpty {
            let r = await client.call(["@type": "deleteMessages", "chat_id": p.chatId, "message_ids": p.deleteIds, "revoke": true])
            if r.type == "error" { error = "Originale konnten nicht gelöscht werden: \(r.s("message") ?? "")" }
        }
        if let f = selected, f.id == p.chatId { await loadItems(for: f) }
    }

    // MARK: Streaming

    func streamURL(_ info: StreamInfo) async -> URL? { await StreamServer.shared.url(for: info) }

    /// Stops a running (background) download once the player is closed. Already downloaded parts stay cached by TDLib.
    func stopStream(_ fileId: Int) {
        streamOffsets.removeValue(forKey: fileId)
        client.send(["@type": "cancelDownloadFile", "file_id": fileId, "only_if_pending": false])
    }

    /// Returns bytes [offset, offset+count) of a file, starting a TDLib download at `offset` if it is not there yet.
    /// Starts downloading from the beginning right away, before the player has asked for its first bytes.
    func prefetchStream(_ info: StreamInfo) {
        guard streamOffsets[info.fileId] == nil else { return }
        streamOffsets[info.fileId] = 0
        client.send(["@type": "downloadFile", "file_id": info.fileId, "priority": 32,
                     "offset": 0, "limit": 0, "synchronous": false])
    }

    func readStream(fileId: Int, offset: Int64, count: Int) async -> Data? {
        let started = Date()
        let deadline = Date().addingTimeInterval(90)
        while Date() < deadline {
            let f = await client.call(["@type": "getFile", "file_id": fileId])
            guard f.type == "file", let local = f.d("local") else { return nil }
            let path = local.s("path") ?? ""
            let completed = local["is_downloading_completed"] as? Bool ?? false
            let active = local["is_downloading_active"] as? Bool ?? false
            let dlOffset = local.i("download_offset")
            let prefix = local.i("downloaded_prefix_size")
            let size = f.i("size")

            let ready: Int64
            if completed { ready = size - offset }
            else if offset >= dlOffset && offset < dlOffset + prefix { ready = dlOffset + prefix - offset }
            else { ready = 0 }

            if ready > 0, !path.isEmpty, let fh = FileHandle(forReadingAtPath: path) {
                defer { try? fh.close() }
                do {
                    try fh.seek(toOffset: UInt64(offset))
                    let waited = Date().timeIntervalSince(started)
                    if waited > 0.8 { Self.debugLog(String(format: "stream: waited %.1fs for offset %lld (size %lld, active %d)", waited, offset, size, active ? 1 : 0)) }
                    return try fh.read(upToCount: Int(min(Int64(count), ready)))
                } catch { return nil }
            }

            // Not available yet. Keep a sequential download running if the wanted position is just ahead of it;
            // otherwise (seek) restart the download at the new position.
            let aheadOfRunning = active && offset >= dlOffset && offset - (dlOffset + prefix) < 8 * 1024 * 1024
            if !aheadOfRunning && !(active && streamOffsets[fileId] == offset) {
                streamOffsets[fileId] = offset
                client.send(["@type": "downloadFile", "file_id": fileId, "priority": 32,
                             "offset": offset, "limit": 0, "synchronous": false])
            }
            try? await Task.sleep(nanoseconds: 40_000_000)
        }
        return nil
    }

    /// Downloads a TDLib file (if needed) and returns its local path.
    var lastFileError = ""
    /// Files that are completely on this Mac (no download button needed).
    @Published var localFiles: Set<Int> = []
    private var manualDownloads: [Int: Task<Void, Never>] = [:]

    func refreshLocal(_ id: Int) async {
        if localFiles.contains(id) { return }
        let g = await client.call(["@type": "getFile", "file_id": id])
        if let local = g.d("local"), local["is_downloading_completed"] as? Bool == true, let p = local.s("path"), FileManager.default.fileExists(atPath: p) { localFiles.insert(id) }
    }
    /// Download button: fetch the file into the cache; the ring around the button follows `fileFractions`.
    func startDownload(_ id: Int) {
        guard manualDownloads[id] == nil else { return }
        manualDownloads[id] = Task { [weak self] in
            guard let self else { return }
            if await self.path(forFile: id) != nil, !Task.isCancelled { self.localFiles.insert(id) }
            self.manualDownloads[id] = nil
        }
    }
    func cancelDownload(_ id: Int) {
        manualDownloads[id]?.cancel(); manualDownloads[id] = nil
        if downloadStats[id] != nil { cancelledDownloads.insert(id) }      // the running download ends, without "failed" and without trying again
        client.send(["@type": "cancelDownloadFile", "file_id": id, "only_if_pending": false])
        fileFractions[id] = nil; downloadStats[id] = nil
        AppLog.write("Download abgebrochen: \(downloadNames[id]?.name ?? "Datei \(id)")")
    }

    /// What is loading right now (for the list behind the status at the bottom left): name, folder, size, speed.
    struct DownloadStat { var name: String; var chatId: Int64?; var size: Int64 = 0; var have: Int64 = 0; var speed: Double = 0; var started = Date() }
    @Published var downloadStats: [Int: DownloadStat] = [:]
    var cancelledDownloads: Set<Int> = []
    /// Names for files about to be loaded (set by whoever starts the download).
    var downloadNames: [Int: (name: String, chatId: Int64?)] = [:]
    func noteDownload(_ id: Int, name: String, chatId: Int64?) { downloadNames[id] = (name, chatId) }
    private func downloadLabel(_ id: Int) -> (name: String, chatId: Int64?) {
        if let n = downloadNames[id] { return n }
        if let it = items.first(where: { $0.mainFileId == id }) { return (it.fileName ?? it.title, it.chatId) }
        if let r = visibleRows.compactMap(\.item).first(where: { $0.mainFileId == id }) { return (r.fileName ?? r.title, r.chatId) }
        AppLog.write("Download ohne Namen: Datei \(id)")
        return ("Datei", nil)
    }

    /// Previews (list icons, gallery): a light request below the ones you ask for – no progress bar, nothing in the download list –
    /// and a row that scrolls away before its picture arrived takes the request back (only while it is still waiting; like Telegram X).
    func thumbPath(forFile id: Int) async -> String? {
        if let p = await OfflineFiles.shared.pathFor(id) { return p }
        if let p = filePaths[id] { if FileManager.default.fileExists(atPath: p) { return p } else { filePaths[id] = nil } }
        let r = await withTaskCancellationHandler {
            await client.call(["@type": "downloadFile", "file_id": id, "priority": 4, "offset": 0, "limit": 0, "synchronous": true])
        } onCancel: {
            Task { @MainActor in self.client.send(["@type": "cancelDownloadFile", "file_id": id, "only_if_pending": true]) }
        }
        if Task.isCancelled { return nil }
        if r.type == "file", let local = r.d("local"), local["is_downloading_completed"] as? Bool == true, let path = local.s("path"), !path.isEmpty,
           FileManager.default.fileExists(atPath: path) { filePaths[id] = path; return path }
        return nil
    }

    func path(forFile id: Int) async -> String? {
        if let p = await OfflineFiles.shared.pathFor(id) { return p }
        if let p = filePaths[id] { if FileManager.default.fileExists(atPath: p) { return p } else { filePaths[id] = nil } }
        // Real progress for every download, shown in the bar at the top of the window and in the list at the bottom left.
        fileFractions[id] = 0
        cancelledDownloads.remove(id)
        let label = downloadLabel(id)
        downloadStats[id] = DownloadStat(name: label.name, chatId: label.chatId)
        let poll = Task { @MainActor [weak self] in
            var lastHave: Int64 = -1, lastT = Date()
            while !Task.isCancelled {
                let g = await self?.client.call(["@type": "getFile", "file_id": id]) ?? [:]
                if Task.isCancelled { return }
                let total = max(g.i("size"), g.i("expected_size"), 1)
                let have = g.d("local")?.i("downloaded_size") ?? 0
                self?.fileFractions[id] = min(Double(have) / Double(total), 1)
                if var st = self?.downloadStats[id] {
                    let now = Date(), dt = now.timeIntervalSince(lastT)
                    if lastHave >= 0, dt > 0 { let inst = Double(max(0, have - lastHave)) / dt; st.speed = st.speed == 0 ? inst : st.speed * 0.8 + inst * 0.2 }
                    lastHave = have; lastT = now
                    st.size = total; st.have = have
                    // nobody gave it a name: TDLib's own file name (the original one) tells which file it is
                    if st.name == "Datei", let lp = g.d("local")?.s("path"), !lp.isEmpty { st.name = (lp as NSString).lastPathComponent }
                    self?.downloadStats[id] = st
                }
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
        }
        defer { poll.cancel(); fileFractions[id] = nil; downloadStats[id] = nil; downloadNames[id] = nil }
        for attempt in 0..<3 {
            let r = await client.call(["@type": "downloadFile", "file_id": id, "priority": 16,
                                       "offset": 0, "limit": 0, "synchronous": true])
            if Task.isCancelled { return nil }          // stopped with the X on the download button
            if cancelledDownloads.contains(id) { lastFileError = "abgebrochen"; return nil }
            if r.type == "file", let local = r.d("local"), local["is_downloading_completed"] as? Bool == true,
               let path = local.s("path"), !path.isEmpty {
                // TDLib may call a file complete although it is gone or truncated (e.g. after clearing the cache): fetch it again then.
                let size = max(r.i("size"), r.i("expected_size"))
                let have = (try? FileManager.default.attributesOfItem(atPath: path)[.size] as? Int64) ?? nil
                if let have, have > 0, size <= 0 || have >= size { filePaths[id] = path; return path }
                _ = await client.call(["@type": "deleteFile", "file_id": id])
                lastFileError = "Datei fehlte lokal"
                continue
            }
            lastFileError = r.type == "error" ? (r.s("message") ?? "Fehler") : "Download unvollständig"
            if attempt < 2 { try? await Task.sleep(nanoseconds: 2_000_000_000) }
        }
        return nil
    }
}
