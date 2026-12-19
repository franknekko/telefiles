import SwiftUI
import AppKit
import QuickLookThumbnailing
import UniformTypeIdentifiers

/// One line in the Finder-style list: a subfolder or an item.
struct Row: Identifiable {
    let id: String
    let name: String
    let date: Date
    let size: Int64          // -1 for folders (shown as "--")
    let kind: String
    let source: String
    let icon: NSImage?
    let symbol: String?
    let folder: Folder?
    let item: Item?
    var ghost = false
    /// Listening order: started ones first (last listened at the top), then the new ones (newest first), heard ones at the end; folders before all.
    var listenRank: Double = -1
    /// A run of files ("slide 1 bis 6"): opened with the little arrow, its files appear below.
    var children: [Row]? = nil
}

struct FileListView: View {
    @ObservedObject var library: Library
    @ObservedObject private var listening = Listening.shared
    @ObservedObject private var pins = Pins.shared
    @State private var sortOrder = [KeyPathComparator(\Row.name, comparator: NaturalOrder())]

    @State private var rows: [Row] = []
    /// Column order and visibility (drag headers to reorder, right-click a header to show/hide), remembered between launches.
    @State private var customization: TableColumnCustomization<Row> = {
        if let data = UserDefaults.standard.data(forKey: "telefiles.columns"),
           let c = try? JSONDecoder().decode(TableColumnCustomization<Row>.self, from: data) { return c }
        return TableColumnCustomization<Row>()
    }()
    @FocusState private var renameFocused: Bool

    // Sort order is remembered per folder.
    private func sortKey() -> String { "telefiles.sort.\(library.selected?.id ?? 0)" }
    private func saveSort() {
        guard let c = sortOrder.first else { return }
        let col: String = c.keyPath == \Row.date ? "date" : c.keyPath == \Row.size ? "size" : c.keyPath == \Row.kind ? "kind" : c.keyPath == \Row.source ? "source" : c.keyPath == \Row.listenRank ? "listen" : "name"
        UserDefaults.standard.set("\(col)|\(c.order == .forward ? "asc" : "desc")", forKey: sortKey())
    }
    private func loadSort() {
        // a folder with mostly long audio (podcasts) is sorted by listening state until you choose another order (like on the phone)
        let podcasts = library.items.filter { $0.isLongAudio }.count
        let fallback = (podcasts > 0 && podcasts * 3 >= library.items.count * 2) ? "listen|asc" : "name|asc"
        let parts = (UserDefaults.standard.string(forKey: sortKey()) ?? fallback).split(separator: "|").map(String.init)
        let order: SortOrder = parts.last == "desc" ? .reverse : .forward
        switch parts.first {
        case "date": sortOrder = [KeyPathComparator(\Row.date, order: order)]
        case "listen": sortOrder = [KeyPathComparator(\Row.listenRank, order: order)]
        case "size": sortOrder = [KeyPathComparator(\Row.size, order: order)]
        case "source": sortOrder = [KeyPathComparator(\Row.source, comparator: .localizedStandard, order: order)]
        case "kind": sortOrder = [KeyPathComparator(\Row.kind, comparator: .localizedStandard, order: order)]
        default: sortOrder = [KeyPathComparator(\Row.name, comparator: NaturalOrder(), order: order)]
        }
    }

    /// Rebuilt only when the data or the sort order changes, not on every click (selection changes re-run `body`).
    private static func listenRank(_ it: Item) -> Double {
        let st = Listening.shared.state(it.mediaKey)
        if let st, st.done > 0 { return 3 - Double(st.done) / 1e14 }
        if let st, st.started, st.pos > 0 { return 1 - Double(st.last) / 1e14 }
        return 2 - it.date.timeIntervalSince1970 / 1e11
    }
    private func rebuildRows() {
        var folders: [Row] = []
        let inTrash = library.selected.map { library.trashChatId() == $0.id } == true
        if let sel = library.selected {
            folders = library.visibleSubfolders(of: sel.id).map {
                Row(id: "f\($0.id)", name: $0.title, date: inTrash ? (library.trashedFolders[$0.id].map { Date(timeIntervalSince1970: TimeInterval($0)) } ?? .distantPast) : .distantPast, size: (library.trashChatId() == $0.id ? library.trashBytes() : library.folderTotalBytes($0.id)) ?? -1, kind: "Ordner", source: inTrash ? "" : library.searchText.isEmpty ? "" : (library.parent(of: $0.id).flatMap { p in library.folders.first { $0.id == p }.map { library.pathName($0) } } ?? ""),
                    icon: nil, symbol: library.trashChatId() == $0.id ? "trash.fill" : library.sharedIds.contains($0.id) ? "folder.fill.badge.person.crop" : "folder.fill", folder: $0, item: nil)
            }
        }
        let sending = Set(library.uploads.filter { $0.failure == nil }.map(\.id))
        let files = library.filteredItems.filter { it in !(it.messages.first.map { sending.contains($0.i("id")) } ?? false) }
            .map { it -> Row in var r = Row.from(it); r.listenRank = Self.listenRank(it); return r }
        var ghostFolders: [Row] = [], ghostFiles: [Row] = []
        if let sel = library.selected, library.searchText.isEmpty {
            ghostFolders = (library.pendingDirs[sel.id] ?? []).map {
                Row(id: "gd\($0)", name: $0, date: .distantPast, size: -1, kind: "Ordner", source: "", icon: nil, symbol: "folder.fill", folder: nil, item: nil, ghost: true)
            }
            ghostFiles = (library.pendingFiles[sel.id] ?? []).map { g in
                let ext = (g.name as NSString).pathExtension
                let icon = ext.isEmpty ? nil : UTType(filenameExtension: ext).map { IconCache.icon(for: $0) }
                return Row(id: "gf\(g.name)", name: g.name, date: g.date, size: g.size, kind: g.note ?? "Datei", source: "", icon: icon, symbol: "doc", folder: nil, item: nil, ghost: true)
            }
            // files on their way into this folder (also from the web): a faint row with the progress; double click opens the copy on this Mac
            ghostFiles += library.uploads.filter { $0.chatId == sel.id && $0.failure == nil }.map { u in
                let ext = (u.name as NSString).pathExtension
                let icon = ext.isEmpty ? nil : UTType(filenameExtension: ext).map { IconCache.icon(for: $0) }
                return Row(id: "up\(u.id)", name: u.name, date: Date(), size: u.size, kind: "Wird hochgeladen · \(Int(u.progress * 100)) %", source: "", icon: icon, symbol: "arrow.up.circle", folder: nil, item: nil, ghost: true)
            }
        }
        // Papierkorb: folders and files mixed, the most recently deleted first
        if inTrash { rows = (folders + ghostFolders + files + ghostFiles).sorted { $0.date > $1.date } }
        else {
            // pinned ones stay at the top (in your order); runs of numbered files become one row
            func pinFirst(_ l: [Row]) -> [Row] { l.filter { pins.isPinned($0.id) }.sorted { pins.index($0.id) < pins.index($1.id) } + l.filter { !pins.isPinned($0.id) } }
            let sortedFiles = (files + ghostFiles).sorted(using: sortOrder)
            rows = pinFirst((folders + ghostFolders).sorted(using: sortOrder)) + pinFirst(library.searchText.isEmpty ? FileRuns.group(sortedFiles) : sortedFiles)
        }
        library.visibleRows = rows
    }

    private func rowAvailable(_ r: Row) -> Bool {
        if let fo = r.folder { return fo.isSaved || library.offlineRelevant(fo.id) || OfflineFiles.shared.marked.keys.contains { $0.hasPrefix("\(fo.id)-") } }
        if let it = r.item { return it.kind == .post && it.mainFileId == nil || OfflineFiles.shared.state(it) == 2 }
        return true
    }

    var body: some View {
        let data = rows
        Table(of: Row.self, selection: $library.selection, sortOrder: $sortOrder, columnCustomization: $customization) {
            TableColumn("Name", value: \.name, comparator: NaturalOrder()) { r in
                HStack(spacing: 8) {
                    RowIcon(library: library, row: r).frame(width: 22, height: 22)
                    if library.inlineRename == r.id {
                        TextField("", text: $library.renameDraft)
                            .textFieldStyle(.roundedBorder)
                            .focused($renameFocused)
                            .onSubmit { library.commitRename() }
                            .onExitCommand { library.cancelRename() }
                            .onAppear { renameFocused = true }
                    } else {
                        Text(r.name).lineLimit(1).truncationMode(.middle)
                        PinMark(pins: pins, id: r.id)
                        if let it = r.item { ItemOfflineMark(library: library, item: it) }
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                // without a connection: what is not on this Mac looks faded (it cannot open now)
                .opacity(r.ghost ? 0.5 : (library.offlineNow && !rowAvailable(r) ? 0.42 : 1))
                .contentShape(Rectangle())
                .modifier(FolderDropTarget(library: library, folder: r.folder))
            }
            .width(min: 200, ideal: 1200)
            .customizationID("name")
            .disabledCustomizationBehavior(.visibility)
            // how far you are in an audio or video (like on the phone): what is left, or a green tick when heard / seen to the end
            TableColumn("Quelle", value: \.source) { r in Text(r.source).foregroundStyle(.secondary).lineLimit(1) }
                .width(min: 90, ideal: 160)
                .customizationID("source")
            TableColumn(library.selected.map { library.trashChatId() == $0.id } == true ? "Gelöscht am" : "Änderungsdatum", value: \.date) { r in
                Text(r.folder == nil || r.date != .distantPast ? r.date.formatted(date: .abbreviated, time: .shortened) : "--")
                    .foregroundStyle(.secondary)
            }
            .width(min: 120, ideal: 160)
            .customizationID("date")
            TableColumn("Größe", value: \.size) { r in
                Text(r.size < 0 ? "--" : (r.size == 0 ? (r.folder != nil ? "Leer" : "") : ByteCountFormatter.string(fromByteCount: r.size, countStyle: .file)))
                    .foregroundStyle(.secondary)
            }
            .width(min: 70, ideal: 90)
            .customizationID("size")
            TableColumn("Verbleibend") { r in
                if let it = r.item, let t = library.trashChatId(), it.chatId == t {
                    let left = Int(ceil((it.date.addingTimeInterval(30 * 86400).timeIntervalSinceNow) / 86400))
                    Text(left <= 0 ? "noch heute" : (left == 1 ? "noch 1 Tag" : "noch \(left) Tage")).foregroundStyle(.red)
                } else if let f = r.folder, library.trashedFolders[f.id] != nil, library.selected.map({ library.trashChatId() == $0.id }) == true {
                    let left = library.trashDaysLeft(f.id)
                    Text(left <= 0 ? "noch heute" : (left == 1 ? "noch 1 Tag" : "noch \(left) Tage")).foregroundStyle(.red)
                }
            }
            .width(min: 60, ideal: 80)
            .customizationID("remaining")
            TableColumn("Art", value: \.kind) { r in Text(r.kind).foregroundStyle(.secondary) }
                .width(min: 90, ideal: 140)
                .customizationID("kind")
                .defaultVisibility(.hidden)
            Group {
                TableColumn("Hörstand", value: \.listenRank) { (r: Row) in ListenCell(listening: listening, item: r.item, folderId: r.folder?.id) }
                    .width(min: 90, ideal: 110)
                    .customizationID("listen")
            }
        } rows: {
            // Native row dragging (like the Finder): click anywhere on the row, drag after moving the mouse.
            ForEach(data) { r in
                if let kids = r.children {
                    DisclosureTableRow(r) {
                        ForEach(kids) { k in TableRow(k).itemProvider { library.dragProvider(tag: Self.dragString(for: k), name: library.dragName(for: k), isDirectory: false, item: k.item) } }
                    }
                } else {
                    TableRow(r).itemProvider { library.dragProvider(tag: Self.dragString(for: r), name: library.dragName(for: r), isDirectory: library.dragIsDirectory(for: r), item: r.item) }
                }
            }
        }
        .contextMenu(forSelectionType: String.self) { ids in
            RowMenu(library: library, pins: pins, data: data, ids: ids, open: open)
        } primaryAction: { ids in
            library.selection = ids
            library.doubleClickOpen()
        }
        .onDrop(of: [.fileURL, .plainText, .telefilesDrag], isTargeted: nil) { library.acceptDrop($0, to: library.selected, inList: true) }
        .onChange(of: customization) {
            if let d = try? JSONEncoder().encode(customization) { UserDefaults.standard.set(d, forKey: "telefiles.columns") }
        }
        .onAppear { loadSort(); rebuildRows() }
        .onChange(of: library.items.map { $0.id + $0.title }) { rebuildRows() }
        .onChange(of: library.selected) { loadSort(); rebuildRows() }
        .onChange(of: library.folders.map { "\($0.id)\($0.title)" }) { rebuildRows() }
        .onChange(of: library.hidden) { rebuildRows() }
        .onChange(of: library.sharedIds) { rebuildRows() }
        .onChange(of: library.parents) { rebuildRows() }
        .onChange(of: sortOrder) { saveSort(); rebuildRows() }
        .onChange(of: library.searchSignature) { rebuildRows() }
        .modifier(OnRev(rev: listening.rev &* 100_003 &+ pins.list.count &+ pins.list.joined().hashValue &+ library.uploads.reduce(0) { $0 &+ Int($1.uploaded / 500_000) &+ Int($1.id % 9973) }, action: rebuildRows))
        .onKeyPress(phases: .down) { press in
            // Finder shortcuts, active while the list has focus (not while a name is being edited).
            if library.inlineRename != nil { return .ignored }
            let cmd = press.modifiers == .command
            switch press.key {
            case .space where press.modifiers.isEmpty:
                return handleSpace()
            case .downArrow where cmd:
                library.openSelection(); return .handled
            case .upArrow where cmd:
                library.goUp(); return .handled
            default:
                if cmd && press.characters == "c" { library.copySelection(); return .handled }
                if cmd && press.characters == "v" { library.pasteFiles(); return .handled }
                return .ignored
            }
        }
        .overlay {
            if library.loading && data.isEmpty && library.error == nil { ProgressView() }
            else if data.isEmpty { Text("Keine Einträge – Dateien hierher ziehen").foregroundStyle(.secondary) }
        }
    }

    private static func dragString(for r: Row) -> String {
        // a pile of files (slide_1 … slide_6): all of its files at once
        if let kids = r.children, r.item == nil, r.folder == nil { return "tfitems:" + kids.map(\.id).joined(separator: ",") }
        return r.folder != nil ? "tffolders:\(r.id.dropFirst())" : "tfitems:\(r.id)"
    }

    private func handleSpace() -> KeyPress.Result { library.spaceKey() ? .handled : .ignored }

    private func open(_ r: Row) {
        // came here directly from another device: already on this Mac, so it opens while Telegram still gets it
        if r.id.hasPrefix("gf"), let sel = library.selected, let g = library.pendingFiles[sel.id]?.first(where: { "gf\($0.name)" == r.id }), let p = g.path { NSWorkspace.shared.open(URL(fileURLWithPath: p)); return }
        if r.id.hasPrefix("up"), let u = library.uploads.first(where: { "up\($0.id)" == r.id }), let p = u.path { NSWorkspace.shared.open(URL(fileURLWithPath: p)); return }
        if let f = r.folder { library.selected = f }
        else if let i = r.item { library.open(i) }
    }
}

/// The right-click menu of rows (list view and column view): the same commands in both.
struct RowMenu: View {
    let library: Library
    let pins: Pins
    let data: [Row]
    let ids: Set<String>
    let open: (Row) -> Void

    @ViewBuilder var body: some View {
            if ids.isEmpty {
                if library.selected != nil, NSPasteboard.general.canReadObject(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) {
                    Button("Einsetzen") { library.pasteFiles() }
                }
            } else if let r = data.first(where: { ids.contains($0.id) }), r.folder?.id != nil, r.folder?.id == library.trashChatId() {
                Button("Öffnen") { open(r) }
                let trashPicked = data.filter { ids.contains($0.id) }.compactMap(\.item)
                if !trashPicked.isEmpty {
                    Button(trashPicked.count == 1 ? (library.trashOrigin(of: trashPicked[0]).map { "Wiederherstellen in „\($0.title)“" } ?? "Wiederherstellen") : "\(trashPicked.count) Einträge wiederherstellen") {
                        Task { await library.restoreFromTrash(trashPicked) }
                    }
                }
                Button("Papierkorb leeren…", role: .destructive) { library.requestEmptyTrash() }
            } else if let r = data.first(where: { ids.contains($0.id) }) {
                Button("Öffnen") { open(r) }
                let pickedFolders = Set(data.filter { ids.contains($0.id) }.compactMap { $0.folder?.id }.filter { $0 != library.trashChatId() })
                if pickedFolders.count >= 2, data.filter({ ids.contains($0.id) }).allSatisfy({ $0.folder != nil }) {
                    Menu("\(pickedFolders.count) Ordner verschieben nach") {
                        if pickedFolders.allSatisfy({ library.canMove($0, to: nil) }) { Button("Oberste Ebene") { library.moveFolders(pickedFolders, to: nil) } }
                        ForEach(library.commonMoveTargets(for: pickedFolders)) { t in Button(library.pathName(t)) { library.moveFolders(pickedFolders, to: t.id) } }
                    }
                }
                if r.item != nil { Button("Schnellansicht") { library.quickLook(data.filter { ids.contains($0.id) }.compactMap(\.item)) } }
                Divider()
                // a pile counts as all of its files (copy, move, offline, delete … all at once)
                let picked = data.filter { ids.contains($0.id) }.flatMap { r in r.item.map { [$0] } ?? (r.children ?? []).compactMap(\.item) }
                // the other tab (like on the phone): open a folder there, or copy / move straight into the folder open there
                if ids.count == 1, let f = r.folder, !f.isSaved, library.trashChatId() != f.id {
                    Button(MacTabs.shared.tabs.count < 2 ? "In zweitem Tab öffnen" : "Im anderen Tab öffnen") { MacTabs.shared.openInOther(f) }
                }
                if let other = MacTabs.shared.otherFolder(), other.id != library.selected?.id, other.id != library.trashChatId() {
                    let on = other.isSaved ? "Meine Dateien" : other.title
                    if !picked.isEmpty {
                        Button("Nach „\(on)“ kopieren") { Task { await library.copyItems(picked, to: other.id) } }
                        Button("Nach „\(on)“ verschieben") { Task { await library.moveItems(rowIds: picked.map { "i\($0.id)" }, to: other.id) } }
                    } else if !pickedFolders.isEmpty, pickedFolders.allSatisfy({ library.canMove($0, to: other.isSaved ? nil : other.id) }) {
                        Button("Nach „\(on)“ verschieben") { library.moveFolders(pickedFolders, to: other.isSaved ? nil : other.id) }
                    }
                }
                if picked.count >= 2 { Button("Zusammenfügen…") { Task { await library.startCompose(picked) } } }
                if picked.count == 1, picked[0].kind == .post || picked[0].messages.count > 1 {
                    Button("Als Dokument bearbeiten…") { Task { await library.startCompose(picked) } }
                }
                let splittable = picked.filter { Library.canSplit($0) }
                if !splittable.isEmpty { Button(splittable.count == 1 && splittable[0].messages.filter { $0.d("content")?.type != "messageText" }.count == 1 ? "Datei aus Post herauslösen" : "In einzelne Dateien ausbauen") { Task { await library.splitItems(splittable) } } }
                Divider()
                if ids.count == 1, let it = r.item, Library.isZipItem(it) { Button("ZIP-Inhalt ansehen…") { Task { await library.showZipContents(it) } } }
                // several ZIP archives (e.g. what an older optimisation left as separate posts) → one archive
                let zipPicked = picked.filter { Library.isZipItem($0) }
                if zipPicked.count >= 2, zipPicked.count == picked.count, Set(zipPicked.compactMap { $0.fileName.flatMap(Library.zipClusterKey) }).count >= 2 {
                    Button("Zu einem Archiv zusammenführen…") { library.mergeAsk = zipPicked }
                }
                if ids.count == 1 { Button("Umbenennen") { library.beginRename(rowId: r.id) } }
                // names like "Заняття_1_2_Тема.mp4" → "Заняття 1.2 Тема.mp4", for all chosen at once
                let tidy = picked.filter { it in it.kind == .file && Library.tidyName(it.fileName.map { f in it.title.isEmpty ? f : it.title } ?? it.title) != (it.fileName.map { f in it.title.isEmpty ? f : it.title } ?? it.title) }
                if !tidy.isEmpty { Button(tidy.count == 1 ? "Namen aufräumen" : "\(tidy.count) Namen aufräumen") { Task { await library.tidyNames(tidy) } } }
                Button("Informationen") { library.selection = ids; library.showInfoForSelection() }
                // pin to the top of the folder (and back); pinned ones can be moved among themselves
                let pinIds = data.filter { ids.contains($0.id) && ($0.item != nil || $0.folder != nil) }.map(\.id)
                if !pinIds.isEmpty {
                    let allPinned = pinIds.allSatisfy { pins.isPinned($0) }
                    Button(allPinned ? "Nicht mehr anpinnen" : "Oben anpinnen") { pins.set(pinIds, !allPinned) }
                    if pinIds.count == 1, allPinned {
                        Button("Angepinnt: weiter nach oben") { pins.move(pinIds[0], -1) }.disabled(pins.index(pinIds[0]) == 0)
                        Button("Angepinnt: weiter nach unten") { pins.move(pinIds[0], 1) }
                    }
                }
                // single files offline (whole folders: "Offline verfügbar" on the folder)
                let offlinePick = picked.filter { $0.mainFileId != nil && !library.isOffline($0.chatId) }
                if !offlinePick.isEmpty {
                    let allOn = offlinePick.allSatisfy { OfflineFiles.shared.isMarked($0) }
                    Button(allOn ? "Nicht mehr offline verfügbar" : "Offline verfügbar machen") { OfflineFiles.shared.set(offlinePick, !allOn) }
                }
                if picked.contains(where: { $0.kind == .file }) {
                    Divider()
                    Button("Kopieren") { library.selection = ids; library.copySelection() }
                }
                if library.selected != nil, NSPasteboard.general.canReadObject(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) {
                    Button("Einsetzen") { library.pasteFiles() }
                }
                if !picked.isEmpty {
                    Divider()
                    Button("Herunterladen") { Task { await library.downloadItems(picked) } }
                    // a folder shared with you to look at only: nothing to delete
                    if !library.isReadOnly(library.selected?.id) { Button("Löschen…", role: .destructive) { library.selection = ids; library.requestDeleteSelection() } }
                }
                if ids.count == 1, let f = r.folder, library.trashChatId() != f.id {
                    offlineMenu(library, f)
                    if !f.isSaved, library.trashedFolders[f.id] == nil { Button("Teilen …") { library.shareTarget = f } }
                    Menu("Farbe ändern") {
                        ForEach(Array(Library.folderPalette.enumerated()), id: \.offset) { i, p in
                            Button { library.setFolderColor(f.id, i) } label: { Label { Text(p.name) } icon: { Image(nsImage: Library.colorDot(i)) }.labelStyle(.titleAndIcon) }
                        }
                        Divider()
                        Button("Zurücksetzen") { library.setFolderColor(f.id, nil) }
                    }
                    Divider()
                    if library.trashedFolders[f.id] != nil {
                        Button("Wiederherstellen") { library.restoreFolder(f.id) }
                        Button("Endgültig löschen…", role: .destructive) { library.requestHardDeleteFolder(f) }
                    } else {
                        Button("Ordner in den Papierkorb", role: .destructive) { library.requestDeleteFolder(f) }
                    }
                }
            }
    }
}

/// Decoded list previews, kept in memory while the app runs (the system empties it when memory gets short).
enum ThumbMemory { static let cache: NSCache<NSString, NSImage> = { let c = NSCache<NSString, NSImage>(); c.countLimit = 1500; return c }() }

struct RowIcon: View {
    @ObservedObject var library: Library
    let row: Row
    @State private var thumb: NSImage?
    /// Pictures sent as files (jpg, heic …) are worth a bigger download for their preview than other documents.
    private static func isPicture(_ it: Item) -> Bool {
        ["jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "tif", "tiff"].contains(((it.fileName ?? "") as NSString).pathExtension.lowercased())
    }

    var body: some View {
        GeometryReader { g in
            let s = min(g.size.width, g.size.height)
            Group {
            if let kids = row.children, row.item == nil, row.folder == nil, !kids.isEmpty {
                // a pile of files (like on the phone): up to three pictures, each a little turned
                ZStack {
                    ForEach(Array(kids.prefix(3).enumerated()).reversed(), id: \.offset) { k, kid in
                        RowIcon(library: library, row: kid).frame(width: s * 0.82, height: s * 0.82)
                            .rotationEffect(.degrees(Double(k) * 7)).offset(x: CGFloat(k) * s * 0.06, y: -CGFloat(k) * s * 0.06)
                            .shadow(color: .black.opacity(0.18), radius: 1, y: 0.5)
                    }
                }
            } else if let thumb {
                // every preview the same: a square with rounded corners, the picture filling it (like on the phone)
                Color.clear.overlay { Image(nsImage: thumb).resizable().scaledToFill() }
                    .clipShape(RoundedRectangle(cornerRadius: s * 0.24, style: .continuous))
            } else if let icon = row.icon {
                Image(nsImage: icon).resizable().scaledToFit()
            } else {
                Image(systemName: row.symbol ?? "doc").foregroundStyle(row.folder.map { library.folderColor($0.id) } ?? Color.secondary)
                    .font(.system(size: s * 0.75))
            }
            }
            .frame(width: s, height: s)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .overlay {
            if let it = row.item, let fid = it.mainFileId { DownloadRing(library: library, fileId: fid) }
        }
        .overlay(alignment: .bottomTrailing) {
            if let f = row.folder { OfflineBadge(library: library, id: f.id).offset(x: 5, y: 4) }
            else if let it = row.item, library.isLinkedDescendant(it.chatId), !library.uploads.contains(where: { $0.chatId == it.chatId && $0.failure == nil }) {
                Image(systemName: "checkmark.circle.fill").foregroundStyle(.green).font(.system(size: 10)).offset(x: 5, y: 4)
            }
        }
        .task(id: "\(row.id)|\(library.expensiveNet)") {
            // Show a real thumbnail for photos/videos like Finder does; other files keep their type icon.
            // On a hotspot / in Low Data Mode only what is already on this Mac (nothing is loaded just for a picture).
            let cheap = !library.expensiveNet
            func get(_ id: Int) async -> String? { cheap ? await library.thumbPath(forFile: id) : await library.localPath(forFile: id) }
            // shown before: straight from memory (scrolling back is instant)
            if let img = ThumbMemory.cache.object(forKey: row.id as NSString) { thumb = img; return }
            // a row that only flies past must not start anything: it has to stay on screen a moment first
            try? await Task.sleep(nanoseconds: 70_000_000)
            if Task.isCancelled { return }
            defer { if let t = thumb { ThumbMemory.cache.setObject(t, forKey: row.id as NSString) } }
            if let item = row.item, item.symbol == "photo" || item.symbol == "film",
               let fid = item.thumbFileId, let p = await get(fid) {
                thumb = NSImage(contentsOfFile: p)
            } else if let item = row.item, item.kind == .file, item.stream == nil, item.size > 0, item.size <= (Self.isPicture(item) ? 25_000_000 : 8_000_000), let fid = item.mainFileId {
                // Documents (PDF, Office, text, ...) get a preview of their first page, like in the Finder.
                if let tid = item.thumbFileId, let p = await get(tid), let img = NSImage(contentsOfFile: p) { thumb = img; return }
                guard let p = await get(fid) else { return }
                thumb = await QuickLookThumb.make(URL(fileURLWithPath: p))
            }
        }
    }
}

/// Folder rows in the list accept dropped files, posts and folders (move into that folder).
struct FolderDropTarget: ViewModifier {
    let library: Library
    let folder: Folder?
    @State private var targeted = false
    func body(content: Content) -> some View {
        if let folder {
            content
                .background(RoundedRectangle(cornerRadius: 4).fill(Color.accentColor.opacity(targeted ? 0.35 : 0)))
                .onDrop(of: [.fileURL, .plainText, .telefilesDrag], isTargeted: $targeted) { library.acceptDrop($0, to: folder) }
        } else { content }
    }
}

/// Lets items be dragged onto folders in the sidebar.
struct ItemDrag: ViewModifier {
    let library: Library
    let rowId: String?
    func body(content: Content) -> some View {
        if let rowId { content.onDrag { library.dragPayload(for: rowId) } } else { content }
    }
}

/// Makes only folder rows draggable; a drag handler on every row swallows part of the mouse clicks.
struct FolderDrag: ViewModifier {
    let folder: Folder?
    func body(content: Content) -> some View {
        if let folder { content.draggable(String(folder.id)) } else { content }
    }
}

enum IconCache {
    private static var icons: [String: NSImage] = [:]
    static func icon(for type: UTType) -> NSImage {
        if let i = icons[type.identifier] { return i }
        let i = NSWorkspace.shared.icon(for: type)
        icons[type.identifier] = i
        return i
    }
}

extension Row {
    static func from(_ item: Item) -> Row {
        var icon: NSImage?
        var kind: String
        if item.kind == .post {
            kind = "Telegram-Post"
        } else {
            let ext = (item.fileName as NSString?)?.pathExtension ?? ""
            let type = ext.isEmpty ? nil : UTType(filenameExtension: ext)
            kind = type?.localizedDescription?.capitalized ?? (item.symbol == "photo" ? "Foto" : "Dokument")
            if let type { icon = IconCache.icon(for: type) }
        }
        // Show the file format at the end of the name, e.g. "Post von X.zip".
        var shown = item.title
        let fileExt = ((item.fileName ?? "") as NSString).pathExtension
        if !fileExt.isEmpty, !shown.lowercased().hasSuffix("." + fileExt.lowercased()) { shown += "." + fileExt }
        return Row(id: "i\(item.id)", name: shown, date: item.date, size: item.kind == .post ? 0 : item.size,
                   kind: kind, source: item.origin, icon: icon, symbol: item.symbol, folder: nil, item: item)
    }
}


enum QuickLookThumb {
    static func make(_ url: URL) async -> NSImage? {
        let scale = NSScreen.main?.backingScaleFactor ?? 2
        let req = QLThumbnailGenerator.Request(fileAt: url, size: CGSize(width: 64, height: 64), scale: scale, representationTypes: .thumbnail)
        return await withCheckedContinuation { cont in
            QLThumbnailGenerator.shared.generateBestRepresentation(for: req) { rep, _ in cont.resume(returning: rep?.nsImage) }
        }
    }
}


/// While a file loads, a ring turns around its icon and the X in the middle stops the download (like Telegram).
struct DownloadRing: View {
    @ObservedObject var library: Library
    let fileId: Int
    @State private var spin = 0.0
    var body: some View {
        if let frac = library.fileFractions[fileId] {
            ZStack {
                Circle().fill(.black.opacity(0.45))
                Circle().stroke(.white.opacity(0.25), lineWidth: 1.5)
                Circle().trim(from: 0, to: max(frac, 0.08)).stroke(.white, style: StrokeStyle(lineWidth: 1.5, lineCap: .round))
                    .rotationEffect(.degrees(spin - 90))
                Image(systemName: "xmark").font(.system(size: 7, weight: .bold)).foregroundStyle(.white)
            }
            .frame(width: 22, height: 22)
            .contentShape(Circle())
            .onTapGesture { library.cancelDownload(fileId) }
            .help("Download abbrechen").accessibilityLabel("Download abbrechen")
            .onAppear { withAnimation(.linear(duration: 1.1).repeatForever(autoreverses: false)) { spin = 360 } }
            .transition(.opacity)
        }
    }
}

/// Names with numbers in the order people expect, like on the phone: "Заняття 1.2" before "Заняття 1.10"; spaces, "_", "-" and "."
/// count alike, so "Заняття_1_2" and "Заняття 1.2" stand together; letters without case.
struct NaturalOrder: SortComparator, Hashable {
    var order: SortOrder = .forward
    func compare(_ a: String, _ b: String) -> ComparisonResult {
        let r = Self.natural(a, b)
        return order == .forward ? r : (r == .orderedAscending ? .orderedDescending : r == .orderedDescending ? .orderedAscending : .orderedSame)
    }
    static func natural(_ a: String, _ b: String) -> ComparisonResult {
        let x = Array(a.lowercased()), y = Array(b.lowercased())
        var i = 0, j = 0
        func sep(_ c: Character) -> Character { c == "_" || c == "-" || c == "." ? " " : c }
        while i < x.count && j < y.count {
            if x[i].isNumber && y[j].isNumber {
                var ei = i; while ei < x.count && x[ei].isNumber { ei += 1 }
                var ej = j; while ej < y.count && y[ej].isNumber { ej += 1 }
                let na = String(x[i..<ei]).drop(while: { $0 == "0" }), nb = String(y[j..<ej]).drop(while: { $0 == "0" })
                if na.count != nb.count { return na.count < nb.count ? .orderedAscending : .orderedDescending }
                if na != nb { return na < nb ? .orderedAscending : .orderedDescending }
                i = ei; j = ej
            } else {
                let ca = sep(x[i]), cb = sep(y[j])
                if ca != cb { return String(ca) < String(cb) ? .orderedAscending : .orderedDescending }
                i += 1; j += 1
            }
        }
        let ra = x.count - i, rb = y.count - j
        return ra == rb ? .orderedSame : (ra < rb ? .orderedAscending : .orderedDescending)
    }
}

/// How far you are in an audio or video (like on the phone): what is left, or a green tick when heard / seen to the end.
struct ListenCell: View {
    @ObservedObject var listening: Listening
    let item: Item?
    var folderId: Int64? = nil
    var body: some View {
        // a folder full of videos (a course): how much of it you have watched, how long is left
        if let fid = folderId, let p = Library.shared.courseProgress(fid), p.watchedMs > 0 || p.seen > 0 {
            HStack(spacing: 6) {
                if p.fraction >= 0.995 { Label("Angesehen", systemImage: "checkmark.circle.fill").foregroundStyle(.green) }
                else {
                    ProgressView(value: p.fraction).progressViewStyle(.circular).controlSize(.mini)
                    Text("\(Int(p.fraction * 100)) %" + (p.totalMs > 0 ? " · noch \(Library.hoursText(p.leftMs))" : "")).foregroundStyle(.secondary).monospacedDigit()
                }
            }
            .help("\(p.seen) von \(p.videos) Videos fertig angesehen" + (p.totalMs > 0 ? " · zusammen \(Library.hoursText(p.totalMs)), davon noch \(Library.hoursText(p.leftMs))" : ""))
        } else if let it = item, let st = listening.state(it.mediaKey) {
            if st.done > 0 {
                HStack(spacing: 6) {
                    Label(it.stream?.isVideo == true ? "Angesehen" : "Gehört", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
                    if let d = Library.shared.heardDaysLeft(it) { Text(d <= 0 ? "· wird heute gelöscht" : d == 1 ? "· noch 1 Tag" : "· noch \(d) Tage").foregroundStyle(.secondary).help("Wird nach \(Library.heardKeepDays) Tagen automatisch gelöscht (in diesem Ordner eingeschaltet)") }
                }
            } else if st.started, st.pos > 0, let left = st.left(it.mediaLength) {
                HStack(spacing: 6) {
                    ProgressView(value: 1 - left).progressViewStyle(.circular).controlSize(.mini)
                    Text("Noch \(max(1, Int(left * 100))) %").foregroundStyle(.secondary).monospacedDigit()
                }
            }
        }
    }
}

/// Runs [action] when the listening state changed (kept apart: the table's long modifier chain is hard for the compiler).
struct OnRev: ViewModifier {
    let rev: Int
    let action: () -> Void
    func body(content: Content) -> some View { content.onChange(of: rev) { action() } }
}

/// A small pin after the name of a pinned folder or file.
struct PinMark: View {
    @ObservedObject var pins: Pins
    let id: String
    var body: some View { if pins.isPinned(id) { Image(systemName: "pin.fill").font(.caption).foregroundStyle(Color.accentColor).rotationEffect(.degrees(35)) } }
}
