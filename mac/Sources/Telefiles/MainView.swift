import SwiftUI
import PDFKit
import AppKit
import AVKit

/// The folder a search is limited to (the chip in the search field).
struct SearchScope: Identifiable, Hashable { let id: Int64; let title: String }

struct MainView: View {
    @ObservedObject private var library = Library.shared
    @ObservedObject private var webJobs = WebImport.shared
    @ObservedObject private var pins = Pins.shared          // the sidebar puts pinned folders first
    @ObservedObject private var tabs = MacTabs.shared
    @AppStorage("telefiles.splitRightWidth") private var splitWidth: Double = 0
    @State private var splitStart: Double = 0
    @AppStorage("viewMode") private var viewMode = "list"
    @State private var newFolderName = ""
    private var readOnly: Bool { library.isReadOnly(library.selected?.id) }
    private var uploadHelp: String { readOnly ? "Diesen Ordner darfst du nur ansehen" : "Dateien auswählen und in diesen Ordner hochladen" }
    private var windowTitle: String {
        if library.showChats { return "Chats" }
        if library.showFeed { return "Kanäle" }
        return (library.selected?.title ?? "Telefiles") + (readOnly ? " · nur ansehen" : "")
    }
    var showAddChannels: Binding<Bool> { Binding(get: { library.showFolderSheet }, set: { library.showFolderSheet = $0 }) }
    @State private var renameText = ""

    var body: some View {
        NavigationSplitView {
            List(selection: Binding(get: {
                if library.showChats { return Set<Int64>([-1]) }          // the two entries above the folders
                if library.showFeed { return Set<Int64>([-2]) }
                if let s = library.selected?.id, !library.sidebarSel.contains(s) { return [s] }
                return library.sidebarSel
            }, set: { new in
                // Chats and Kanäle open in the second tab, folders in the files tab (like on the phone)
                if new.contains(-1) { MacTabs.shared.setMode(1); return }
                if new.contains(-2) { MacTabs.shared.setMode(2); return }
                if library.showChats || library.showFeed || library.showYouTube { MacTabs.shared.openFirst() }
                let added = new.subtracting(library.sidebarSel)
                library.sidebarSel = new
                if !new.isEmpty { library.showFeed = false; library.showChats = false }
                if let id = added.first ?? (new.count == 1 ? new.first : nil) { library.selected = library.folders.first { $0.id == id } }
            })) {
                // (Chats and Kanäle are in the tabs at the top now)
                ForEach(library.tree) { node in SidebarNode(library: library, node: node) }
            }
            .onDrop(of: [.fileURL, .plainText, .telefilesDrag], isTargeted: nil) { library.acceptDrop($0, to: nil, root: true) }
            .safeAreaInset(edge: .bottom) { SyncStatusBar(library: library) }
            .navigationSplitViewColumnWidth(min: 180, ideal: 220)
            .toolbar {
                // one menu instead of a row of buttons: the sidebar can be narrow and nothing gets lost
                ToolbarItem {
                    Menu {
                        Button("Mac-Ordner verknüpfen …") { library.linkMacFolder() }
                        Toggle("Nur Offline-Ordner zeigen", isOn: $library.offlineFilter)
                        Button("Ordner ein-/ausblenden …") { library.showFolderSheet = true }
                    } label: { Label("Mehr", systemImage: "ellipsis.circle") }
                    .help("Mac-Ordner verknüpfen, Offline-Ordner, Ordner ein-/ausblenden").accessibilityLabel("Mac-Ordner verknüpfen, Offline-Ordner, Ordner ein-/ausblenden")
                }
            }
        } detail: {
            // the tabs above the content, like in the Finder (a strip of its own, so nothing slides under it)
            VStack(spacing: 0) {
                MacTabStrip(library: library)
                // wide enough and a second tab with Chats, Kanäle or YouTube: both side by side (files left, the other right),
                // so files can be dragged straight into a chat. Narrower: one at a time, as before.
                GeometryReader { geo in
                    let splitMode = tabs.tabs.count > 1 ? tabs.tabs[1].mode : 0
                    let isSplit = geo.size.width >= 1000 && (1...3).contains(splitMode)
                    let _ = DispatchQueue.main.async { if tabs.splitActive != isSplit { tabs.splitActive = isSplit } }
                    if isSplit {
                        HStack(spacing: 0) {
                            ContentArea(library: library, viewMode: viewMode).frame(maxWidth: .infinity, maxHeight: .infinity)
                            let rightW = min(max(splitWidth > 0 ? splitWidth : geo.size.width * 0.42, 320), max(320, geo.size.width - 380))
                            // the line between them: take hold of it and drag to change the widths (kept for the next start)
                            Rectangle().fill(Color.primary.opacity(0.12)).frame(width: 1).frame(maxHeight: .infinity)
                                .overlay {
                                    Color.clear.frame(width: 11).contentShape(Rectangle())
                                        .onHover { inside in if inside { NSCursor.resizeLeftRight.push() } else { NSCursor.pop() } }
                                        .gesture(DragGesture(minimumDistance: 1, coordinateSpace: .global)
                                            .onChanged { v in
                                                if splitStart == 0 { splitStart = rightW }
                                                splitWidth = min(max(splitStart - v.translation.width, 320), max(320, geo.size.width - 380))
                                            }
                                            .onEnded { _ in splitStart = 0 })
                                        .help("Ziehen, um die Breite zu ändern").accessibilityLabel("Trennlinie zwischen Dateien und Chat, ziehen zum Ändern der Breite")
                                }
                            Group { if splitMode == 1 { ChatsView(library: library) } else if splitMode == 2 { FeedView(library: library) } else { YouTubeView(library: library) } }
                                .frame(width: rightW).frame(maxHeight: .infinity)
                        }
                    } else {
                        Group { if library.showChats { ChatsView(library: library) } else if library.showFeed { FeedView(library: library) } else if library.showYouTube { YouTubeView(library: library) } else { ContentArea(library: library, viewMode: viewMode) } }
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
                // the toolbar without its own (lighter) background: it has the window colour, the same as the open tab below it (Finder)
                .toolbarBackground(.hidden, for: .windowToolbar)
                .overlay { GlobalBusyBar(library: library) }
                .overlay(alignment: .bottomTrailing) { ErrorToast(library: library).animation(.spring(response: 0.45, dampingFraction: 0.62), value: library.error) }
                // inside a folder the search field carries the folder as a chip; deleting the chip (✕ or ⌫) searches everything
                .searchable(text: $library.searchText, tokens: Binding(get: { library.searchRoot.map { [SearchScope(id: $0.id, title: $0.title)] } ?? [] },
                                                                        set: { if $0.isEmpty { library.searchEverywhere = true } }),
                            placement: .toolbar, prompt: library.searchRoot == nil ? "Alles durchsuchen" : "In diesem Ordner suchen") { t in
                    Label(t.title, systemImage: "folder")
                }
                .navigationTitle(windowTitle)
                .navigationSubtitle(library.selected.flatMap { sel in library.parent(of: sel.id).flatMap { p in library.folders.first { $0.id == p }.map { library.pathName($0) } } } ?? "")
                .toolbar {
                    ToolbarItem(placement: .navigation) {
                        Button { library.goUp() } label: { Label("Eine Ebene hoch", systemImage: "chevron.up") }
                        .disabled(!library.canGoUp)
                    }
                    ToolbarItem {
                        Menu {
                            Button("Neues Dokument…") { library.startNewPost() }
                            Button("Neuer Ordner…") { library.newFolderParent = nil; library.showNewFolder = true }
                            Button("Aus dem Web…") { WebImport.shared.open(NSPasteboard.general.string(forType: .string)) }
                        } label: { Label("Neu", systemImage: "plus") }
                        .help("Neues Dokument oder neuen Ordner erstellen").accessibilityLabel("Neues Dokument oder neuen Ordner erstellen")
                    }
                    ToolbarItem { Button { library.pickFiles() } label: { Label("Dateien hochladen", systemImage: "icloud.and.arrow.up") }
                        .help(uploadHelp).disabled(readOnly) }
                    ToolbarItem { Button { Task { await library.downloadItems(library.selectedRows.compactMap(\.item)) } } label: { Label("Herunterladen", systemImage: "icloud.and.arrow.down") }
                        .help("Ausgewählte Dateien in den Downloads-Ordner laden").accessibilityLabel("Ausgewählte Dateien in den Downloads-Ordner laden")
                        .disabled(library.selectedRows.compactMap(\.item).isEmpty) }
                    ToolbarItem {
                        Menu {
                            Picker("Dateityp", selection: $library.typeFilter) {
                                Label("Alle Typen", systemImage: "square.grid.2x2").tag("all")
                                Label("Bilder", systemImage: "photo").tag("image")
                                Label("Videos", systemImage: "film").tag("video")
                                Label("Audio", systemImage: "waveform").tag("audio")
                                Label("Dokumente", systemImage: "doc").tag("doc")
                                Label("Archive", systemImage: "archivebox").tag("archive")
                                Label("Posts & Notizen", systemImage: "text.alignleft").tag("post")
                            }.pickerStyle(.inline)
                        } label: { Label("Filter", systemImage: library.typeFilter == "all" ? "line.3.horizontal.decrease.circle" : "line.3.horizontal.decrease.circle.fill") }
                        .help("Nach Dateityp filtern").accessibilityLabel("Nach Dateityp filtern")
                    }
                    ToolbarItem {
                        Picker("Ansicht", selection: $viewMode) {
                            Label("Liste", systemImage: "list.bullet").tag("list")
                            Label("Spalten", systemImage: "rectangle.split.3x1").tag("columns")
                            Label("Raster", systemImage: "square.grid.2x2").tag("grid")
                        }
                        .pickerStyle(.segmented)
                    }
                    ToolbarItem {
                        Button { library.togglePreview() } label: { Label("Vorschau", systemImage: "sidebar.right") }
                            .help("Vorschau-Leiste ein-/ausblenden").accessibilityLabel("Vorschau-Leiste ein-/ausblenden")
                    }
                }
                .onDrop(of: [.fileURL], isTargeted: nil) { providers in
                    guard let folder = library.selected, !library.isReadOnly(folder.id) else { return false }
                    // our own rows are moved, not uploaded again
                    if providers.contains(where: { $0.hasItemConformingToTypeIdentifier(Library.dragTagType) }) { return library.acceptDrop(providers, to: folder, inList: true) }
                    for p in providers {
                        _ = p.loadObject(ofClass: URL.self) { url, _ in
                            if let url { Task { @MainActor in await library.upload(urls: [url], to: folder) } }
                        }
                    }
                    return true
                }
                .safeAreaInset(edge: .bottom) {
                    VStack(spacing: 0) {
                        AudioDockBar()
                        if !library.uploads.isEmpty || !library.waiting.isEmpty || library.packing != nil || library.shrinking != nil || !webJobs.jobs.isEmpty { UploadsBar(library: library) }
                        ZipHintBar(library: library)
                        RestoredBar(library: library)
                        SelectionBar(library: library)
                    }
                }
        }
        .overlay {
            // Not a modal sheet: a click anywhere outside the panel closes it (the optimization keeps running).
            if library.showZipOptimizer {
                ZStack {
                    Color.black.opacity(0.25).ignoresSafeArea().onTapGesture { library.showZipOptimizer = false }
                    ZipOptimizerSheet(library: library, close: { library.showZipOptimizer = false })
                        .background(Color(nsColor: .windowBackgroundColor), in: RoundedRectangle(cornerRadius: 14))
                        .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(Color.primary.opacity(0.12)))
                        .shadow(color: .black.opacity(0.3), radius: 24, y: 8)
                }
            }
        }
        .task { await library.start() }
        .task(id: library.selected) {
            if let f = library.selected { await library.loadItems(for: f) }
        }
        .inspector(isPresented: Binding(get: { library.postToShow != nil }, set: { if !$0 { library.postToShow = nil } })) {
            if let item = library.postToShow {
                Group {
                    if item.kind == .post { PostDetailView(library: library, item: item) }
                    else { FilePreviewView(library: library, item: item) }
                }
                .id(item.id)
                .inspectorColumnWidth(min: 340, ideal: 460, max: 900)
            }
        }
        .alert("Zu einem Archiv zusammenführen?", isPresented: Binding(get: { library.mergeAsk != nil }, set: { if !$0 { library.mergeAsk = nil } })) {
            Button("Abbrechen", role: .cancel) { library.mergeAsk = nil }
            Button("Zusammenführen") { if let l = library.mergeAsk { library.mergeAsk = nil; Task { await library.mergeZips(l) } } }
        } message: {
            let keys = Set((library.mergeAsk ?? []).compactMap { $0.fileName.flatMap(Library.zipClusterKey) })
            Text("\(keys.sorted().map { "„\($0)“" }.joined(separator: ", ")) werden ein Archiv „\(keys.isEmpty ? "" : Library.mergeName(keys))“ mit Inhaltsverzeichnis. Dafür werden alle Teile heruntergeladen, entpackt, neu verpackt und als ein Post hochgeladen – das dauert so lange wie das Herunter- und Hochladen. Erst wenn alles oben ist, kommen die alten Posts in den Papierkorb (30 Tage wiederherstellbar).")
        }
        .alert("\(library.pendingDelete?.count ?? 0) Einträge löschen?", isPresented: Binding(get: { library.pendingDelete != nil }, set: { if !$0 { library.pendingDelete = nil } })) {
            Button("Nein", role: .cancel) { library.pendingDelete = nil }
                .keyboardShortcut(.defaultAction)
            Button("Ja, löschen", role: .destructive) { let picked = library.pendingDelete; Task { await library.confirmDelete(picked) } }
        } message: { Text("Die Nachrichten werden auch aus Telegram gelöscht. Das lässt sich nicht rückgängig machen.") }
        .sheet(item: $library.shareTarget) { ShareFolderSheet(library: library, folder: $0) }
        .sheet(isPresented: Binding(get: { WebImport.shared.dialogURL != nil }, set: { if !$0 { WebImport.shared.dialogURL = nil } })) {
            WebImportSheet(library: library, url: WebImport.shared.dialogURL ?? "")
        }
        .alert("Ordner „\(library.pendingFolderDelete?.title ?? "")“ endgültig löschen?",
               isPresented: Binding(get: { library.pendingFolderDelete != nil }, set: { if !$0 { library.pendingFolderDelete = nil } })) {
            Button("Nein", role: .cancel) { library.pendingFolderDelete = nil }
                .keyboardShortcut(.defaultAction)
            Button("Ja, löschen", role: .destructive) {
                let f = library.pendingFolderDelete
                Task { await library.confirmDeleteFolder(f) }
            }
        } message: { Text("Der Telegram-Kanal und alle Dateien und Posts darin werden für immer gelöscht, auch auf deinem Handy. Das lässt sich nicht rückgängig machen.") }
        .sheet(item: $library.infoTarget) { target in InfoSheet(library: library, target: target) }
        .sheet(item: $library.zipView) { v in ZipContentSheet(library: library, view: v) }
        .onChange(of: library.composing?.id) {
            if let m = library.composing { ComposerWindow.shared.show(library: library, model: m) }
            else { ComposerWindow.shared.close() }
        }
        .sheet(isPresented: showAddChannels) { FolderVisibilitySheet(library: library) }
        .onChange(of: library.playing?.id) { if let item = library.playing { PlayerWindowController.show(library, item); library.playing = nil } }
        .alert("Umbenennen", isPresented: Binding(get: { library.renaming != nil }, set: { if !$0 { library.renaming = nil } })) {
            TextField("Name", text: $renameText)
            Button("Umbenennen") {
                guard let target = library.renaming else { return }
                let name = renameText
                library.renaming = nil
                Task {
                    switch target.kind {
                    case .item(let item): await library.rename(item, to: name)
                    case .folder(let f): await library.renameFolder(f.id, to: name)
                    }
                }
            }
            Button("Abbrechen", role: .cancel) { library.renaming = nil }
        } message: { Text("Der Anzeigename wird als Bildunterschrift in Telegram gespeichert.") }
        .onChange(of: library.renaming?.id) { renameText = library.renaming?.currentName ?? "" }
        .alert(library.newFolderParent == nil ? "Neuer Ordner" : "Neuer Unterordner", isPresented: $library.showNewFolder) {
            TextField("Name", text: $newFolderName)
            Button("Erstellen") {
                let n = newFolderName.trimmingCharacters(in: .whitespaces)
                newFolderName = ""
                let parent = library.newFolderParent
                if !n.isEmpty { Task { await library.createFolder(named: n, parent: parent) } }
            }
            Button("Abbrechen", role: .cancel) { newFolderName = "" }
        } message: { Text("Es wird ein privater Telegram-Kanal angelegt.") }
    }
}

/// Remembers recent progress samples to compute the upload speed over the last few seconds.
final class SpeedSamples { var list: [(Date, Int64)] = [] }

struct UploadsBar: View {
    @ObservedObject var web = WebImport.shared
    @ObservedObject var library: Library
    @State private var samples = SpeedSamples()

    private func clock(_ s: Int) -> String {
        s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String(format: "%d:%02d", s / 60, s % 60)
    }

    var body: some View {
        let active = library.uploads.filter { $0.failure == nil }
        let failed = library.uploads.filter { $0.failure != nil }
        // the whole run: finished + running + waiting (so percent and time left are for everything, not only the file that runs)
        let waitingBytes = library.waiting.reduce(Int64(0)) { $0 + $1.size }
        let total = library.uploadDone + active.reduce(Int64(0)) { $0 + max($1.size, 1) } + waitingBytes
        let filesAll = library.uploadDoneCount + active.count + library.waiting.count
        let sent = library.uploadDone + active.reduce(Int64(0)) { $0 + min($1.uploaded, max($1.size, 1)) }
        VStack(alignment: .leading, spacing: 8) {
            if let sh = library.shrinking {
                HStack(spacing: 10) {
                    Image(systemName: "film").foregroundStyle(Color.accentColor)
                    VStack(alignment: .leading, spacing: 3) {
                        HStack { Text("Verkleinere „\(sh.name)“ für Telegram …").lineLimit(1); Spacer(); Text("\(Int(sh.progress * 100)) %").font(.headline).monospacedDigit() }
                        ProgressView(value: sh.progress)
                    }
                }
            }
            ForEach(web.jobs) { j in
                HStack(spacing: 10) {
                    Image(systemName: "globe").foregroundStyle(Color.accentColor)
                    VStack(alignment: .leading, spacing: 3) {
                        HStack { Text(j.title).lineLimit(1); Spacer(); Text(j.phase).font(.caption).foregroundStyle(.secondary).monospacedDigit() }
                        ProgressView(value: j.progress)
                    }
                }
            }
            if let pk = library.packing {
                TimelineView(.periodic(from: .now, by: 1)) { ctx in
                    let el = max(1, ctx.date.timeIntervalSince(pk.start))
                    let speed = Double(pk.done) / el
                    let left = speed > 1024 ? Int(Double(pk.total - pk.done) / speed) : -1
                    let pct = Double(pk.done) / Double(pk.total)
                    let fmt = { (b: Int64) in ByteCountFormatter.string(fromByteCount: b, countStyle: .file) }
                    HStack(spacing: 10) {
                        Image(systemName: "doc.zipper").foregroundStyle(Color.accentColor)
                        VStack(alignment: .leading, spacing: 3) {
                            HStack {
                                Text("Packe „\(pk.name)“ als ZIP …").lineLimit(1)
                                Spacer()
                                Text("\(Int(pct * 100)) %").font(.headline).monospacedDigit()
                            }
                            ProgressView(value: pct)
                            HStack(spacing: 0) {
                                HStack(spacing: 4) {
                                    Text(fmt(pk.done)).frame(width: 72, alignment: .trailing)
                                    Text("von")
                                    Text(fmt(pk.total)).frame(width: 72, alignment: .leading)
                                }.frame(maxWidth: .infinity, alignment: .leading)
                                Text("\(fmt(Int64(speed)))/s").frame(width: 90, alignment: .trailing)
                                Text("seit \(clock(Int(el)))").frame(width: 90, alignment: .trailing)
                                Text(left >= 0 ? "noch \(clock(left))" : "noch …").frame(width: 100, alignment: .trailing)
                            }
                            .font(.caption).foregroundStyle(.secondary).monospacedDigit()
                        }
                    }
                }
            }
            if !active.isEmpty || !library.waiting.isEmpty {
                TimelineView(.periodic(from: .now, by: 1)) { ctx in
                    let now = ctx.date
                    let _ = {
                        samples.list.append((now, sent))
                        samples.list.removeAll { now.timeIntervalSince($0.0) > 8 }
                    }()
                    let first = samples.list.first
                    let speed: Double = {
                        guard let f = first, now.timeIntervalSince(f.0) > 0.5 else { return 0 }
                        return max(0, Double(sent - f.1) / now.timeIntervalSince(f.0))
                    }()
                    let elapsed = max(0, Int(now.timeIntervalSince(library.uploadStart)))
                    let left = speed > 1024 ? Int(Double(total - sent) / speed) : -1
                    let pct = total > 0 ? Double(sent) / Double(total) : 0
                    let fmt = { (b: Int64) in ByteCountFormatter.string(fromByteCount: b, countStyle: .file) }
                    HStack(spacing: 10) {
                        Image(systemName: "arrow.up.circle").foregroundStyle(Color.accentColor)
                        VStack(alignment: .leading, spacing: 3) {
                            HStack {
                                if filesAll > 1 { Text("Datei \(min(filesAll, library.uploadDoneCount + 1)) von \(filesAll)").font(.headline).monospacedDigit() }
                                Text(active.first?.name ?? library.waiting.first?.name ?? "").lineLimit(1).foregroundStyle(filesAll > 1 ? .secondary : .primary)
                                Spacer()
                                Text("\(Int(pct * 100)) %").font(.headline).monospacedDigit()
                            }
                            ProgressView(value: pct)
                            HStack(spacing: 0) {
                                HStack(spacing: 4) {
                                    Text(fmt(sent)).frame(width: 72, alignment: .trailing)
                                    Text("von")
                                    Text(fmt(total)).frame(width: 72, alignment: .leading)
                                }.frame(maxWidth: .infinity, alignment: .leading)
                                Text(speed > 0 ? "\(fmt(Int64(speed)))/s" : "…").frame(width: 90, alignment: .trailing)
                                Text(library.waiting.isEmpty ? "" : "\(library.waiting.count) warten").frame(width: 80, alignment: .trailing)
                                Text("seit \(clock(elapsed))").frame(width: 90, alignment: .trailing)
                                Text(left >= 0 ? "noch \(clock(left))" : "noch …").frame(width: 100, alignment: .trailing)
                            }
                            .font(.caption).foregroundStyle(.secondary).monospacedDigit()
                        }
                    }
                }
            }
            ForEach(failed.prefix(3)) { u in
                HStack(spacing: 10) {
                    Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(Color.red)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(u.name).lineLimit(1)
                        Text(u.failure ?? "").font(.caption).foregroundStyle(.red).lineLimit(1)
                    }
                    Button("OK") { library.uploads.removeAll { $0.id == u.id } }.buttonStyle(.borderless)
                }
            }
            if failed.count > 3 {
                HStack { Text("und \(failed.count - 3) weitere Fehler").font(.caption).foregroundStyle(.red)
                    Button("Alle schließen") { library.uploads.removeAll { $0.failure != nil } }.buttonStyle(.borderless) }
            }
        }
        .padding(12)
        .background(.regularMaterial)
    }
}

/// One sidebar entry; entries with subfolders can be expanded (small arrow right next to the icon), and the expansion is remembered.
struct SidebarNode: View {
    @ObservedObject var library: Library
    let node: FolderNode
    var depth = 0

    var body: some View {
        let open = library.expanded.contains(node.id)
        let hasKids = !(node.children ?? []).isEmpty
        HStack(spacing: 0) {
            Color.clear.frame(width: CGFloat(depth) * 14, height: 1)
            Image(systemName: "chevron.right")
                .font(.system(size: 9, weight: .bold)).foregroundStyle(.secondary)
                .rotationEffect(.degrees(open ? 90 : 0))
                .frame(width: 14, height: 18)
                .contentShape(Rectangle())
                .opacity(hasKids ? 1 : 0)
                .onTapGesture {
                    guard hasKids else { return }
                    withAnimation(.easeOut(duration: 0.12)) { if open { library.expanded.remove(node.id) } else { library.expanded.insert(node.id) } }
                }
            FolderRow(library: library, folder: node.folder) {
                library.newFolderParent = node.id; library.showNewFolder = true
            }
        }
        .tag(node.id)
        if open, let kids = node.children {
            ForEach(kids) { SidebarNode(library: library, node: $0, depth: depth + 1) }
        }
    }
}

/// Text field for renaming in place (sidebar, grid).
struct InlineNameField: View {
    @ObservedObject var library: Library
    @FocusState private var focused: Bool
    var body: some View {
        TextField("", text: $library.renameDraft)
            .textFieldStyle(.roundedBorder)
            .focused($focused)
            .onSubmit { library.commitRename() }
            .onExitCommand { library.cancelRename() }
            .onAppear { focused = true }
    }
}


/// Small status mark on a folder icon: green check = offline copy up to date, progress = loading, orange = files changed on this Mac.
struct OfflineBadge: View {
    @ObservedObject var library: Library
    let id: Int64
    private var kind: Int {
        guard library.isOffline(id) else { return 0 }
        let st = library.offlineState[id]
        if st?.syncing == true { return 1 }
        if (st?.failed ?? 0) > 0 { return 2 }
        if (st?.modified ?? 0) > 0 { return 3 }
        return 4
    }
    var body: some View {
        let st = library.offlineState[id]
        Group {
            switch kind {
            case 1:
                ProgressView(value: (st?.total ?? 0) > 0 ? Double(st!.done) / Double(st!.total) : nil)
                    .progressViewStyle(.linear).frame(width: 22).controlSize(.mini)
                    .help("Wird synchronisiert: \(st?.done ?? 0) von \(st?.total ?? 0)")
            case 2:
                Image(systemName: "exclamationmark.circle.fill").foregroundStyle(.red).font(.system(size: 12))
                    .help((st?.message ?? "Beim Synchronisieren ist etwas schiefgegangen.") + "\nRechtsklick → „Jetzt synchronisieren“ versucht es erneut.")
            case 3:
                Image(systemName: "checkmark.circle.fill").foregroundStyle(.orange).font(.system(size: 12))
                    .help("Synchron, aber einzelne Dateien wurden auf dem Mac geändert").accessibilityLabel("Synchron, aber einzelne Dateien wurden auf dem Mac geändert")
            case 4:
                Image(systemName: "checkmark.circle.fill").foregroundStyle(.green).font(.system(size: 12))
                    .help("Synchron mit Telegram").accessibilityLabel("Synchron mit Telegram")
            default: EmptyView()
            }
        }
        .transition(.scale.combined(with: .opacity))
        .animation(.spring(duration: 0.3), value: kind)
    }
}

/// Bottom of the sidebar: what the app is doing right now (syncing, uploading, downloading) or that everything is up to date.
struct SyncStatusBar: View {
    @ObservedObject var library: Library
    @State private var showDownloads = false

    var body: some View {
        let syncing = library.offlineState.filter { $0.value.syncing }
        let failed = library.offlineState.filter { $0.value.failed > 0 && library.isOffline($0.key) }
        let active = library.uploads.filter { $0.failure == nil }
        let blocked = (library.createBlockedUntil ?? .distantPast) > Date()
        let hasSync = !library.offlineRoots.isEmpty
        if hasSync || !active.isEmpty || !library.waiting.isEmpty || library.downloadingName != nil || !library.downloadStats.isEmpty {
            VStack(alignment: .leading, spacing: 6) {
                if !syncing.isEmpty || library.offlineBusy {
                    let done = syncing.values.reduce(0) { $0 + $1.done }, total = syncing.values.reduce(0) { $0 + $1.total }
                    HStack(spacing: 6) { ProgressView().controlSize(.small); Text("Synchronisiere …").font(.callout.weight(.medium)) }
                    if total > 0 { ProgressView(value: Double(done) / Double(total)); Text("\(done) von \(total) Dateien").font(.caption).foregroundStyle(.secondary) }
                } else if let first = failed.values.first {
                    Label("\(failed.count) Ordner mit Fehler", systemImage: "exclamationmark.triangle.fill").foregroundStyle(.red).font(.callout.weight(.medium))
                    Text(first.message ?? "Beim Synchronisieren ist etwas schiefgegangen.").font(.caption).foregroundStyle(.secondary).lineLimit(3)
                } else if hasSync {
                    Label("Alles synchron", systemImage: "checkmark.circle.fill").foregroundStyle(.green).font(.callout.weight(.medium))
                    if let t = library.lastOfflineSync {
                        TimelineView(.periodic(from: .now, by: 30)) { _ in
                            Text("Zuletzt " + RelativeDateTimeFormatter().localizedString(for: t, relativeTo: Date())).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
                if library.folderPlanCount > 0 {
                    Label("\(library.folderPlanCount) Unterordner warten", systemImage: "folder.badge.plus").font(.caption.weight(.medium))
                    if let eta = library.folderPlanETA {
                        Text("Telegram begrenzt neue Ordner (\(Library.dailyChannelLimit) pro Tag). Alle sind in etwa \(Library.humanDuration(until: eta)) angelegt.").font(.caption).foregroundStyle(.secondary)
                    }
                    if library.folderPlanNeedsApproval {
                        Button { library.approveSubfolders() } label: { Label("Unterordner jetzt anlegen", systemImage: "plus.circle") }.buttonStyle(.borderedProminent).controlSize(.small)
                    }
                }
                if let sb = library.sendBlockedUntil, sb > Date() {
                    Label("Telegram bremst Uploads bis \(sb.formatted(date: .omitted, time: .shortened))", systemImage: "hourglass").font(.caption).foregroundStyle(.orange)
                }
                if blocked, let b = library.createBlockedUntil {
                    Label("Neue Ordner ab \(b.formatted(date: .omitted, time: .shortened)) (Telegram-Limit)", systemImage: "clock").font(.caption).foregroundStyle(.orange)
                }
                if !active.isEmpty || !library.waiting.isEmpty { Label(library.waiting.isEmpty ? "Upload läuft" : "Upload läuft · \(library.waiting.count) warten", systemImage: "arrow.up.circle").font(.caption).foregroundStyle(Color.accentColor) }
                if library.downloadingName != nil || !library.downloadStats.isEmpty {
                    // a click shows what is loading, where, how fast – and stops it
                    Button { showDownloads.toggle() } label: {
                        let n = library.downloadStats.count
                        Label(library.downloadingName.map { "Lädt „\($0)“ herunter" } ?? (n == 1 ? "Lädt 1 Datei herunter" : "Lädt \(n) Dateien herunter"), systemImage: "arrow.down.circle")
                            .font(.caption).foregroundStyle(Color.accentColor).lineLimit(1)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain).focusEffectDisabled().help("Zeigen, was gerade geladen wird").accessibilityLabel("Zeigen, was gerade geladen wird")
                    .popover(isPresented: $showDownloads, arrowEdge: .trailing) { DownloadsPanel(library: library) }
                }
                if hasSync {
                    Button { library.syncNow() } label: { Label("Jetzt synchronisieren", systemImage: "arrow.clockwise") }
                        .buttonStyle(.link).font(.caption).disabled(library.offlineBusy)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(10)
            .background(.regularMaterial)
            .animation(.easeInOut(duration: 0.25), value: library.offlineBusy)
            .animation(.easeInOut(duration: 0.25), value: failed.count)
        }
    }
}

@MainActor func offlineMenu(_ library: Library, _ f: Folder) -> some View {
    Group {
        // podcasts: what you have heard goes into the Papierkorb after 5 days – only in folders where this is switched on
        if !f.isSaved {
            Button(library.autoTrashOn(f.id) ? "Gehörtes nicht mehr automatisch löschen" : "Gehörtes nach \(Library.heardKeepDays) Tagen löschen") { library.setAutoTrash(f.id, !library.autoTrashOn(f.id)) }
        }
        if library.linked[f.id] != nil {
            Button("Verknüpfung mit Mac-Ordner aufheben") { library.unlinkMacFolder(f) }
        } else if library.isOfflineRoot(f.id) {
            Button("Offline-Kopie entfernen…") { library.requestRemoveOffline(f) }
        } else if library.isOffline(f.id) {
            Text("Offline über übergeordneten Ordner")
        } else {
            Button("Offline verfügbar machen") { library.setOffline(f, true) }
        }
        if library.isOffline(f.id) {
            Button("Jetzt synchronisieren") { library.syncNow() }
            Button("Im Finder zeigen") { library.revealOffline(f) }
        }
    }
}

struct FolderRow: View {
    @ObservedObject var library: Library
    let folder: Folder
    let newSubfolder: () -> Void
    @State private var targeted = false

    var body: some View {
        let label = HStack {
            Image(systemName: folder.isSaved ? "folder.fill" : library.trashChatId() == folder.id ? "trash.fill" : library.sharedIds.contains(folder.id) ? "folder.fill.badge.person.crop" : "folder.fill")
                .foregroundStyle(folder.isSaved ? Color.yellow : library.folderColor(folder.id))
                .overlay(alignment: .bottomTrailing) { if !library.offlineState.isEmpty || !library.offlineRoots.isEmpty { OfflineBadge(library: library, id: folder.id).offset(x: 5, y: 4) } }
            if library.inlineRename == "f\(folder.id)" { InlineNameField(library: library) } else { Text(folder.title) }
            // the size of everything: all your files, and what is in the Papierkorb
            if let b = folder.isSaved ? library.allBytes() : library.trashChatId() == folder.id ? library.trashBytes() : nil, b > 0 {
                Spacer(minLength: 4)
                Text(ByteCountFormatter.string(fromByteCount: b, countStyle: .file)).font(.caption).monospacedDigit().foregroundStyle(.secondary)
            }
        }
        .padding(.horizontal, 4).padding(.vertical, 2)
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(Rectangle())
        // the drag of a folder can swallow the click on its name: a plain click always selects the folder
        // (with ⌘ or ⇧ the list's own multiple selection takes over)
        .simultaneousGesture(TapGesture().onEnded {
            if NSEvent.modifierFlags.intersection([.command, .shift]).isEmpty { library.selectInSidebar(folder) }
        })
        .background(RoundedRectangle(cornerRadius: 6).fill(Color.accentColor.opacity(targeted ? 0.35 : 0)))
        .overlay(RoundedRectangle(cornerRadius: 6).stroke(Color.accentColor, lineWidth: targeted ? 2 : 0))
        if folder.isSaved {
            label.onDrop(of: [.fileURL, .plainText, .telefilesDrag], isTargeted: $targeted) { library.acceptDrop($0, to: folder) }
            .contextMenu {
                Button("Neuer Unterordner…", action: newSubfolder)
                Divider()
                offlineMenu(library, folder)
            }
        } else if library.sidebarSel.count > 1, library.sidebarSel.contains(folder.id) {
            label.contextMenu {
                MoveFoldersMenu(library: library)
                Button("\(library.sidebarSel.count) Ordner in den Papierkorb", role: .destructive) { library.requestDeleteFolders(library.sidebarSel) }
            }
        } else if library.trashChatId() == folder.id {
            label.onDrop(of: [.fileURL, .plainText, .telefilesDrag], isTargeted: $targeted) { library.acceptDrop($0, to: folder) }
                .contextMenu { Button("Papierkorb leeren…", role: .destructive) { library.requestEmptyTrash() } }
        } else {
            label
                .modifier(FolderDrag(folder: library.trashChatId() == folder.id ? nil : folder))
                .onDrop(of: [.fileURL, .plainText, .telefilesDrag], isTargeted: $targeted) { library.acceptDrop($0, to: folder) }
                .contextMenu {
                    if library.trashChatId() == folder.id {
                        Button("Papierkorb leeren…", role: .destructive) { library.requestEmptyTrash() }
                    } else {
                    Button("Neuer Unterordner…", action: newSubfolder)
                    Button("Umbenennen") { library.beginRename(rowId: "f\(folder.id)") }
                    if !folder.isSaved { Button("Teilen …") { library.shareTarget = folder } }
                    offlineMenu(library, folder)
                    Menu("Farbe ändern") {
                        ForEach(Array(Library.folderPalette.enumerated()), id: \.offset) { i, p in
                            Button { library.setFolderColor(folder.id, i) } label: { Label { Text(p.name) } icon: { Image(nsImage: Library.colorDot(i)) }.labelStyle(.titleAndIcon) }
                        }
                        Divider()
                        Button("Zurücksetzen") { library.setFolderColor(folder.id, nil) }
                    }
                    Button("Ausblenden") { library.setHidden(folder.id, true) }
                    Divider()
                    Button("Ordner in den Papierkorb", role: .destructive) { library.requestDeleteFolder(folder) }
                    MoveFolderMenu(library: library, folder: folder)
                    }
                }
        }
    }
}

struct SubfolderCard: View {
    @ObservedObject var library: Library = .shared
    let folder: Folder
    var body: some View {
        VStack(spacing: 6) {
            ZStack {
                RoundedRectangle(cornerRadius: 10).fill(.quaternary)
                Image(systemName: library.trashChatId() == folder.id ? "trash.fill" : "folder.fill").font(.system(size: 44)).foregroundStyle(library.folderColor(folder.id))
            }
            .frame(height: 110)
            Text(folder.title).font(.callout).lineLimit(2).multilineTextAlignment(.center)
            Text("Ordner").font(.caption).foregroundStyle(.secondary)
        }
        .contentShape(Rectangle())
    }
}

struct ContentArea: View {
    @ObservedObject var library: Library
    let viewMode: String

    var body: some View {
        VStack(spacing: 0) {
            // who is there (shared folders): three faces, "Anna und 12 weitere sind online"
            if let s = library.selected, !s.isSaved, Direct.shared.isShared(s.id) {
                HStack { PresencePill(chat: s.id); Spacer() }.padding(.horizontal, 10).padding(.vertical, 4)
            }
            if viewMode == "grid" { ItemsGrid(library: library).id(library.selected?.id ?? 0) }
            else if viewMode == "columns" { ColumnsView(library: library) }
            else { FileListView(library: library).id(library.selected?.id ?? 0) }
        }
    }
}

struct ItemsGrid: View {
    @ObservedObject var library: Library

    var body: some View {
        ScrollView {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 160, maximum: 200), spacing: 16)], spacing: 16) {
                if let sel = library.selected {
                    ForEach(library.visibleSubfolders(of: sel.id)) { sub in
                        SubfolderCard(folder: sub)
                            .onTapGesture(count: 2) { library.selected = sub }
                            .draggable(String(sub.id))
                            .onDrop(of: [.fileURL, .plainText, .telefilesDrag], isTargeted: nil) { library.acceptDrop($0, to: sub) }
                    }
                }
                ForEach(library.filteredItems) { item in
                    ItemCard(library: library, item: item)
                        .onTapGesture(count: 2) { library.open(item) }
                        .contextMenu {
                            Button("Öffnen") { library.open(item) }
                            if item.messages.filter({ $0.d("content")?.type != "messageText" }).count >= 2 {
                                Button("Datei(en) aus Post herauslösen") { Task { await library.splitItems([item]) } }
                            }
                            Button("Umbenennen") { library.beginRename(rowId: "i\(item.id)") }
                            Divider()
                            Button("Herunterladen") { Task { await library.downloadItems([item]) } }
                            Button("Löschen…", role: .destructive) { library.selection = ["i\(item.id)"]; library.requestDeleteSelection() }
                        }
                }
            }
            .padding()
            if library.items.isEmpty && !library.loading && library.children(of: library.selected?.id).isEmpty {
                Text("Keine Einträge").foregroundStyle(.secondary).padding(.top, 60)
            }
        }
        .overlay { if library.loading && library.items.isEmpty { ProgressView() } }
    }
}

struct ItemCard: View {
    @ObservedObject var library: Library
    let item: Item
    @State private var thumb: NSImage?

    var body: some View {
        VStack(spacing: 6) {
            ZStack {
                RoundedRectangle(cornerRadius: 10).fill(.quaternary)
                if let thumb {
                    Image(nsImage: thumb).resizable().scaledToFill()
                } else {
                    Image(systemName: item.symbol).font(.system(size: 36)).foregroundStyle(.secondary)
                }
            }
            .frame(height: 110)
            .clipShape(RoundedRectangle(cornerRadius: 10))
            .overlay(alignment: .topTrailing) {
                if item.kind == .post {
                    Image(systemName: "paperplane.fill").font(.caption2).padding(5)
                        .background(.ultraThinMaterial, in: Circle()).padding(5)
                }
            }
            if library.inlineRename == "i\(item.id)" { InlineNameField(library: library) }
            else { Text(item.title).font(.callout).lineLimit(2).multilineTextAlignment(.center) }
            Text(item.subtitle.isEmpty ? item.date.formatted(date: .abbreviated, time: .omitted) : item.subtitle)
                .font(.caption).foregroundStyle(.secondary).lineLimit(1)
        }
        .contentShape(Rectangle())
        .task(id: item.id) {
            if let fid = item.thumbFileId, let p = await library.path(forFile: fid) { thumb = NSImage(contentsOfFile: p) }
        }
    }
}

// MARK: - Post detail ("the post as a file")

struct PostDetailView: View {
    @ObservedObject var library: Library
    let item: Item

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                MacCloseButton { library.autoPreview = false; library.postToShow = nil }
                VStack(alignment: .leading) {
                    Text(item.subtitle.isEmpty ? "Post" : item.subtitle).font(.headline)
                    Text(item.date.formatted(date: .long, time: .shortened)).font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                Button("Bearbeiten…") {
                    library.postToShow = nil
                    Task { await library.startCompose([item]) }
                }
            }
            .padding()
            Divider()
            PostBody(library: library, item: item)
        }
    }
}

/// The post as one scrollable page: all media one below the other, then the text.
private struct PostSoftKey: EnvironmentKey { static let defaultValue = false }
private struct PostFrameKey: EnvironmentKey { static let defaultValue: ((NSImage) -> Void)? = nil }
extension EnvironmentValues {
    var postSoft: Bool { get { self[PostSoftKey.self] } set { self[PostSoftKey.self] = newValue } }
    var postFrame: ((NSImage) -> Void)? { get { self[PostFrameKey.self] } set { self[PostFrameKey.self] = newValue } }
}
/// Soft edge: the fade is 40 pt wide and centred on the picture's edge (20 inside, 20 outside: the picture is drawn 20 larger on every side).
struct SoftEdge: ViewModifier {
    let on: Bool
    func body(content: Content) -> some View {
        if on { content.mask { Rectangle().padding(20).blur(radius: 13) }.padding(-20) } else { content }
    }
}

struct PostBody: View {
    @ObservedObject var library: Library
    let item: Item
    /// When the post was opened on purpose (space bar, double-click), its first video or audio starts playing.
    var autoplay = false
    /// Ambient light: the first picture, blurred, and its colours (top, middle, bottom) glow around the page like a TV's backlight.
    @State private var glow: NSImage?
    @State private var bands: [Color] = []
    @State private var paperHS: (h: Double, s: Double)?
    @State private var mediaRect: CGRect?
    @State private var liveFrame: NSImage?

    private func loadGlow() async {
        for m in item.messages {
            let c = m.d("content") ?? [:]
            let fid: Int?
            if c.type == "messagePhoto" { fid = c.d("photo")?.a("sizes").last?.d("photo").map { Int($0.i("id")) } }
            else if c.type == "messageVideo" { fid = c.d("video")?.d("thumbnail")?.d("file").map { Int($0.i("id")) } }
            else { continue }
            guard let fid, let path = await library.path(forFile: fid), let img = NSImage(contentsOfFile: path), let cg = img.cgImage(forProposedRect: nil, context: nil, hints: nil) else { continue }
            // three average colours of the picture (scaled down to 1 × 3 pixels)
            var px = [UInt8](repeating: 0, count: 12)
            let ctx = CGContext(data: &px, width: 1, height: 3, bitsPerComponent: 8, bytesPerRow: 4, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
            ctx?.interpolationQuality = .medium
            ctx?.draw(cg, in: CGRect(x: 0, y: 0, width: 1, height: 3))
            // (the context's first row is the bottom one)
            bands = [2, 1, 0].map { i in
                let c = NSColor(red: CGFloat(px[i * 4]) / 255, green: CGFloat(px[i * 4 + 1]) / 255, blue: CGFloat(px[i * 4 + 2]) / 255, alpha: 1)
                return Color(hue: Double(c.hueComponent), saturation: min(1, Double(c.saturationComponent) * 1.2), brightness: 1)
            }
            // the colour that shows most (not the average, which makes teal + red + white a muddy pink)
            var big = [UInt8](repeating: 0, count: 48 * 48 * 4)
            let c2 = CGContext(data: &big, width: 48, height: 48, bitsPerComponent: 8, bytesPerRow: 48 * 4, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
            c2?.interpolationQuality = .medium
            c2?.draw(cg, in: CGRect(x: 0, y: 0, width: 48, height: 48))
            var w = [Double](repeating: 0, count: 36), sS = w, hS = w
            for i in 0..<(48 * 48) {
                let n = NSColor(red: CGFloat(big[i * 4]) / 255, green: CGFloat(big[i * 4 + 1]) / 255, blue: CGFloat(big[i * 4 + 2]) / 255, alpha: 1)
                let h = Double(n.hueComponent), sa = Double(n.saturationComponent), v = Double(n.brightnessComponent)
                if v < 0.15 || sa < 0.12 { continue }
                let wt = sa * sa * v, b = min(35, Int(h * 36))
                w[b] += wt; sS[b] += sa * wt; hS[b] += h * wt
            }
            var best = 0, bw = 0.0
            for b in 0..<36 { let v = w[(b + 35) % 36] * 0.5 + w[b] + w[(b + 1) % 36] * 0.5; if v > bw { bw = v; best = b } }
            paperHS = (bw < 1.5 || w[best] <= 0) ? (0.11, 0.04) : (hS[best] / w[best], min(0.2, max(0.06, sS[best] / w[best] * 0.5)))
            glow = img
            return
        }
    }

    /// The top 5 % of a picture (stretched upwards for the ambient light).
    /// The blurred glow behind the picture is switched off: only the paper takes the picture's colour.
    static let glowOn = false

    static func topStrip(_ img: NSImage) -> NSImage? {
        guard let cg = img.cgImage(forProposedRect: nil, context: nil, hints: nil) else { return nil }
        let h = max(1, Int(Double(cg.height) * 0.05))
        guard let c = cg.cropping(to: CGRect(x: 0, y: 0, width: cg.width, height: h)) else { return nil }
        return NSImage(cgImage: c, size: NSSize(width: c.width, height: c.height))
    }

    /// left / right 4 % of a picture (optionally only its top 5 %), stretched sideways to the window edge.
    static func sideStrip(_ img: NSImage, right: Bool, topOnly: Bool) -> NSImage? {
        guard let cg = img.cgImage(forProposedRect: nil, context: nil, hints: nil) else { return nil }
        let w = max(1, Int(Double(cg.width) * 0.04)); let h = topOnly ? max(1, Int(Double(cg.height) * 0.05)) : cg.height
        guard let c = cg.cropping(to: CGRect(x: right ? cg.width - w : 0, y: 0, width: w, height: h)) else { return nil }
        return NSImage(cgImage: c, size: NSSize(width: c.width, height: c.height))
    }

    static func bottomStrip(_ img: NSImage) -> NSImage? {
        guard let cg = img.cgImage(forProposedRect: nil, context: nil, hints: nil) else { return nil }
        let h = max(1, Int(Double(cg.height) * 0.05))
        guard let c = cg.cropping(to: CGRect(x: 0, y: cg.height - h, width: cg.width, height: h)) else { return nil }
        return NSImage(cgImage: c, size: NSSize(width: c.width, height: c.height))
    }

    private func tone(_ c: Color, _ v: Double) -> Color {
        let n = NSColor(c).usingColorSpace(.deviceRGB) ?? .gray
        return Color(hue: Double(n.hueComponent), saturation: Double(n.saturationComponent), brightness: v)
    }

    /// Paper in the picture's hue: as light as paper (dark appearance: as dark), only the colour comes from the picture.
    private var paperTint: Color {
        guard glow != nil, let p = paperHS else { return Color(nsColor: .textBackgroundColor) }
        return colorScheme == .dark ? Color(hue: p.h, saturation: min(0.28, p.s * 0.9), brightness: 0.17) : Color(hue: p.h, saturation: p.s, brightness: 0.96)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                let visual = ["messagePhoto", "messageVideo", "messageAnimation"]
                let pics = item.messages.filter { visual.contains(($0.d("content") ?? [:]).type) }
                // several photos/videos: stacked into one square block; a click opens one big
                if pics.count > 1 { PostCollage(library: library, item: item, messages: pics).mediaFrame() }
                let firstPlayable = item.messages.firstIndex { Item.parse($0.d("content") ?? [:]).stream != nil }
                ForEach(Array(item.messages.enumerated()), id: \.offset) { idx, m in
                    if pics.count < 2 || !visual.contains((m.d("content") ?? [:]).type) {
                        MessagePart(library: library, item: item, content: m.d("content") ?? [:], messageId: m.i("id"),
                                    autoplay: autoplay && idx == firstPlayable)
                            .modifier(FirstMediaFrame(on: pics.count < 2 && visual.contains((m.d("content") ?? [:]).type) && item.messages.firstIndex(where: { visual.contains(($0.d("content") ?? [:]).type) }) == idx))
                    }
                }
                if item.formatted != nil {
                    VStack(alignment: .leading, spacing: 0) {
                        let paras = RichText.paragraphs(from: item.formatted)
                        ForEach(Array(paras.enumerated()), id: \.offset) { i, p in
                            p.text.textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
                                .padding(.top, i == 0 ? 0 : (p.afterBlank ? 18 : 6))
                        }
                    }
                }
            }
            .padding()
            .background(alignment: .top) {
                // ambient light: the picture itself, lightly blurred, behind the top of the post; it only fades out shortly before the text
                if let glow, bands.count == 3, Self.glowOn {
                    // only 5 % bigger than the picture itself, blurred: its edge melts into the glow, no line to see
                    if let mf = mediaRect, mf.height > 20 {
                        // the picture itself (blurred) and its top 5 % stretched up to the top of the page; at the bottom it fades out (no edge to see)
                        let gh = mf.maxY + 24
                        let img = liveFrame ?? glow
                        GeometryReader { gp in
                        ZStack(alignment: .topLeading) {
                            let e = 120.0; let tail = 240.0; let lw = mf.minX + 22 + e; let rx = mf.maxX - 22 + e; let rw = max(1, gp.size.width - rx)
                            // ambient: the whole picture spread over the whole area (also past the window edges), blurred a lot – no streaks, no hard tiles
                            Image(nsImage: img).resizable().frame(width: gp.size.width, height: gh + tail).blur(radius: 60)
                            ZStack(alignment: .topLeading) {
                            if let st = Self.topStrip(img) {
                                Image(nsImage: st).resizable().frame(width: mf.width + 36, height: mf.minY + 96).offset(x: mf.minX - 18 + e, y: -90)
                            }
                            Image(nsImage: img).resizable().frame(width: mf.width + 36, height: mf.height + 24).offset(x: mf.minX - 18 + e, y: mf.minY)
                            }
                            .frame(width: gp.size.width, height: gh + tail, alignment: .topLeading)
                            .blur(radius: 28)
                        }
                        }
                        .padding(.horizontal, -120)      // wider than the window: the blur must not fade to paper at its edge
                        .frame(maxWidth: .infinity, alignment: .topLeading).frame(height: gh + 240, alignment: .topLeading)
                        .opacity(0.9)
                        .mask(LinearGradient(stops: {
                            let t = gh + 240, a = max(0, (gh - 40) / t), b = (gh + 140) / t
                            let al = [1.0, 0.96, 0.8, 0.5, 0.15, 0.0]
                            var st: [Gradient.Stop] = [.init(color: .black, location: 0)]
                            for (i, v) in al.enumerated() { st.append(.init(color: .black.opacity(v), location: a + (b - a) * Double(i) / 5)) }
                            st.append(.init(color: .clear, location: 1))
                            return st
                        }(), startPoint: .top, endPoint: .bottom))
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
                    } else {
                    Image(nsImage: liveFrame ?? glow).resizable().scaledToFill()
                        .frame(maxWidth: .infinity).frame(height: 420).clipped()
                        .scaleEffect(1.2).blur(radius: 26).opacity(0.9)
                        .mask(LinearGradient(stops: [.init(color: .black, location: 0), .init(color: .black, location: 0.86), .init(color: .clear, location: 1)], startPoint: .top, endPoint: .bottom))
                    }
                }
            }
        }
        .coordinateSpace(name: "postContent")
        .onPreferenceChange(MediaFrameKey.self) { mediaRect = $0 }
        .background { paperTint.ignoresSafeArea() }
        .overlay(alignment: .topTrailing) {
            // save the post into "Meine Dateien" (Saved Messages)
            if let saved = library.folders.first(where: \.isSaved), saved.id != item.chatId {
                Button { Task { await library.copyItems([item], to: saved.id) } } label: { Image(systemName: "bookmark") }
                    .buttonStyle(.borderless).help("In „Meine Dateien“ speichern").padding(10)
            }
        }
        .environment(\.postSoft, Self.glowOn && glow != nil && bands.count == 3)
        .environment(\.postFrame, { img in liveFrame = img })
        .task(id: item.id) { glow = nil; liveFrame = nil; bands = []; await loadGlow() }
    }
    @Environment(\.colorScheme) private var colorScheme
}

struct MessagePart: View {
    @Environment(\.postSoft) private var soft
    @ObservedObject var library: Library
    let item: Item
    let content: JSON
    var messageId: Int64 = 0
    var autoplay = false
    @State private var path: String?
    @State private var failed = false

    var body: some View {
        let p = Item.parse(content)
        Group {
            switch content.type {
            case "messagePhoto":
                if let path, let img = NSImage(contentsOfFile: path) {
                    if soft { Image(nsImage: img).resizable().scaledToFit().modifier(SoftEdge(on: true)) }
                    else { Image(nsImage: img).resizable().scaledToFit().clipShape(RoundedRectangle(cornerRadius: 8)) }
                } else { placeholder }
            case "messageVideo":
                // the frame has the video's own shape (no black bars); very tall ones get narrower
                if let info = p.stream {
                    let v = content.d("video"); let w = CGFloat(v?.i("width") ?? 0), h = CGFloat(v?.i("height") ?? 0)
                    StreamingPlayer(library: library, item: item, info: info, autoplay: autoplay, ratio: w > 0 && h > 0 ? min(max(w / h, 0.3), 3) : nil)
                }
            case "messageAudio", "messageVoiceNote":
                VStack(alignment: .leading) {
                    Label(p.name ?? "Audio", systemImage: "waveform")
                    if let info = p.stream { StreamingPlayer(library: library, item: item, info: info, autoplay: autoplay) }
                }
            case "messageAnimation":
                if let path { PlayerView(url: URL(fileURLWithPath: path)).frame(height: 360).clipShape(RoundedRectangle(cornerRadius: 8)) }
                else { placeholder }
            case "messageDocument":
                let ext = ((p.name ?? "") as NSString).pathExtension.lowercased()
                let isImage = p.mime.hasPrefix("image/") || ["png", "jpg", "jpeg", "gif", "heic", "tiff", "bmp", "webp"].contains(ext)
                let isPDF = p.mime == "application/pdf" || ext == "pdf"
                VStack(alignment: .leading, spacing: 8) {
                    if let info = p.stream {
                        StreamingPlayer(library: library, item: item, info: info, autoplay: autoplay)
                    } else if isImage, let path, let img = NSImage(contentsOfFile: path) {
                        Image(nsImage: img).resizable().scaledToFit().clipShape(RoundedRectangle(cornerRadius: 8))
                    } else if isPDF, let path {
                        PDFPreview(url: URL(fileURLWithPath: path)).frame(height: 520).clipShape(RoundedRectangle(cornerRadius: 8))
                    }
                    HStack {
                        Label(p.name ?? "Datei", systemImage: p.stream != nil ? (p.stream!.isVideo ? "film" : "waveform") : "doc")
                        Spacer()
                        if let path { Button("Öffnen") { NSWorkspace.shared.open(URL(fileURLWithPath: path)) } }
                        else if p.stream == nil { placeholder }
                    }
                    .padding(10).background(.quaternary, in: RoundedRectangle(cornerRadius: 8))
                }
            default:
                EmptyView()   // plain text is shown once below the media
            }
        }
        .overlay(alignment: .topTrailing) {
            if messageId != 0, content.type != "messageText", item.messages.count > 1 {
                Image(systemName: "arrow.up.and.down.and.arrow.left.and.right")
                    .font(.caption).padding(6)
                    .background(.ultraThinMaterial, in: Circle())
                    .padding(6)
                    .help("Ziehen, um die Datei aus dem Post in einen Ordner zu legen").accessibilityLabel("Ziehen, um die Datei aus dem Post in einen Ordner zu legen")
                    .onDrag { NSItemProvider(object: "tfmsg:\(item.chatId):\(messageId)" as NSString) }
            }
        }
        .task {
            if let fid = p.file, content.type != "messageText", p.stream == nil {
                path = await library.path(forFile: fid)
                failed = path == nil
            }
        }
    }

    @ViewBuilder private var placeholder: some View {
        if failed { Label("Konnte nicht geladen werden", systemImage: "exclamationmark.triangle").foregroundStyle(.secondary) }
        else { ProgressView().frame(maxWidth: .infinity, minHeight: 80) }
    }
}

/// PDF pages shown inline (PDFKit), scrollable.
struct PDFPreview: NSViewRepresentable {
    let url: URL
    func makeNSView(context: Context) -> PDFView {
        let v = PDFView()
        v.document = PDFDocument(url: url)
        v.autoScales = true
        v.displayMode = .singlePageContinuous
        return v
    }
    func updateNSView(_ nsView: PDFView, context: Context) {}
}

/// AppKit player. SwiftUI's VideoPlayer crashes when the app is built without Xcode.
struct PlayerView: NSViewRepresentable {
    let url: URL
    var listenKey: String? = nil       // go on where you stopped (this Mac or the phone) and remember where you are
    var autoplay = false
    var grabFocus = false
    var onFullscreen: (() -> Void)?
    var onFail: (() -> Void)?
    var onLoading: ((Bool) -> Void)?
    @Environment(\.postFrame) private var postFrame

    func makeCoordinator() -> Coordinator { Coordinator() }

    final class Coordinator {
        var observation: NSKeyValueObservation?
        var rateObservation: NSKeyValueObservation?
        var timeObserver: Any?
        var endObserver: Any?
        var presenceObserver: Any?
        var key: String?
        var frameTimer: Timer?
        deinit { frameTimer?.invalidate() }
    }
    /// Saves the place of the player (milliseconds) under its key.
    @MainActor static func remember(_ player: AVPlayer?, key: String?, ended: Bool = false) {
        guard let key, let p = player, let item = p.currentItem else { return }
        let d = item.duration.seconds
        let len = d.isFinite && d > 0 ? Int64(d * 1000) : 0
        let pos = p.currentTime().seconds
        guard pos.isFinite else { return }
        if len > 0 && len < 30_000 && !ended { return }          // very short clips: nothing to remember
        Listening.shared.save(key, ms: ended ? len : Int64(pos * 1000), length: len, ended: ended)
    }

    func makeNSView(context: Context) -> AVPlayerView {
        let v = KeyPlayerView()
        v.grabFocus = grabFocus
        v.onFullscreen = onFullscreen
        let item = AVPlayerItem(url: url)
        let player = AVPlayer(playerItem: item)
        v.player = player
        v.controlsStyle = .inline
        v.showsFullScreenToggleButton = false
        if let key = listenKey {
            context.coordinator.key = key
            // where you stopped last time (on any device); less than 5 s in: from the start
            if let st = MainActor.assumeIsolated({ Listening.shared.state(key) }), st.done == 0, st.pos > 5000 {
                player.seek(to: CMTime(value: Listening.resumeMs(st), timescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero)
            }
            context.coordinator.timeObserver = player.addPeriodicTimeObserver(forInterval: CMTime(seconds: 10, preferredTimescale: 1), queue: .main) { [weak player] _ in
                guard let player, player.rate != 0 else { return }
                MainActor.assumeIsolated { PlayerView.remember(player, key: key) }
            }
            // the others in a shared folder see where you are (every 2 s while it plays)
            context.coordinator.presenceObserver = player.addPeriodicTimeObserver(forInterval: CMTime(seconds: 2, preferredTimescale: 1), queue: .main) { [weak player] t in
                guard let player, let d = player.currentItem?.duration.seconds, d.isFinite else { return }
                let playing = player.rate != 0
                MainActor.assumeIsolated { MacPresence.shared.report(key: key, ms: Int64(t.seconds * 1000), dur: Int64(d * 1000), playing: playing) }
            }
            context.coordinator.endObserver = NotificationCenter.default.addObserver(forName: .AVPlayerItemDidPlayToEndTime, object: item, queue: .main) { [weak player] _ in
                MainActor.assumeIsolated { PlayerView.remember(player, key: key, ended: true) }
            }
        }
        // the ambient light of a post follows the picture: a small copy of the current frame, a few times a second
        if let postFrame {
            let out = AVPlayerItemVideoOutput(pixelBufferAttributes: [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA])
            item.add(out)
            let ci = CIContext()
            context.coordinator.frameTimer = Timer.scheduledTimer(withTimeInterval: 0.05, repeats: true) { [weak player] _ in
                guard let player, player.rate != 0 else { return }
                let t = player.currentTime()
                guard out.hasNewPixelBuffer(forItemTime: t), let pb = out.copyPixelBuffer(forItemTime: t, itemTimeForDisplay: nil) else { return }
                var img = CIImage(cvPixelBuffer: pb)
                let k = 96 / max(img.extent.width, 1)
                img = img.transformed(by: CGAffineTransform(scaleX: k, y: k))
                if let cg = ci.createCGImage(img, from: img.extent) { postFrame(NSImage(cgImage: cg, size: NSSize(width: cg.width, height: cg.height))) }
            }
        }
        if autoplay { player.play() }
        context.coordinator.observation = item.observe(\.status, options: [.new]) { item, _ in
            if item.status == .failed { DispatchQueue.main.async { onFail?() } }
        }
        // "loading" = not ready yet, or stalled waiting for data (also after a seek)
        let report: () -> Void = { [weak player, weak item] in
            guard let player, let item else { return }
            let loading = item.status != .readyToPlay || player.timeControlStatus == .waitingToPlayAtSpecifiedRate
            DispatchQueue.main.async { onLoading?(loading) }
        }
        context.coordinator.rateObservation = player.observe(\.timeControlStatus, options: [.new]) { _, _ in report() }
        return v
    }

    func updateNSView(_ nsView: AVPlayerView, context: Context) {}

    static func dismantleNSView(_ nsView: AVPlayerView, coordinator: Coordinator) {
        if let k = coordinator.key { MainActor.assumeIsolated { remember(nsView.player, key: k) } }
        if let t = coordinator.timeObserver { nsView.player?.removeTimeObserver(t) }
        if let e = coordinator.endObserver { NotificationCenter.default.removeObserver(e) }
        nsView.player?.pause()
        nsView.player = nil
    }
}

/// A fixed height, or the video's own shape (fit into the width, at most 560 pt high, centred).
struct PlayerShape: ViewModifier {
    let ratio: CGFloat?
    let height: CGFloat
    func body(content: Content) -> some View {
        if let ratio {
            content.aspectRatio(ratio, contentMode: .fit).frame(maxWidth: .infinity, maxHeight: 560)
        } else { content.frame(height: height) }
    }
}

/// Photos and videos of a post as one square block (rows of 1–3, like Telegram's album). A click opens one big:
/// a photo in Quick Look, a video in the player window.
struct PostCollage: View {
    @ObservedObject var library: Library
    let item: Item
    let messages: [JSON]

    var body: some View {
        let n = messages.count
        let rows: [Int] = {
            switch n {
            case 2: return [2]; case 3: return [1, 2]; case 4: return [2, 2]; case 5: return [2, 3]; case 6: return [3, 3]
            case 7: return [2, 2, 3]; case 8: return [2, 3, 3]; case 9: return [3, 3, 3]; case 10: return [2, 2, 3, 3]
            default: return Array(repeating: 3, count: n / 3) + (n % 3 > 0 ? [n % 3] : [])
            }
        }()
        let starts = rows.indices.map { rows.prefix($0).reduce(0, +) }
        Color.clear.aspectRatio(1, contentMode: .fit).frame(maxWidth: 560).frame(maxWidth: .infinity)
            .overlay {
                VStack(spacing: 2) {
                    ForEach(rows.indices, id: \.self) { r in
                        HStack(spacing: 2) {
                            ForEach(0..<rows[r], id: \.self) { j in cell(messages[starts[r] + j]) }
                        }
                    }
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: soft ? 0 : 10))
            .mask { if soft { Rectangle().padding(20).blur(radius: 13) } else { Rectangle() } }
    }
    @Environment(\.postSoft) private var soft

    private func cell(_ m: JSON) -> some View {
        let c = m.d("content") ?? [:]
        let p = Item.parse(c)
        return CollageCell(library: library, fileId: c.type == "messagePhoto" ? (p.file ?? p.thumb) : p.thumb, isVideo: c.type != "messagePhoto")
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .contentShape(Rectangle())
            .onTapGesture { open(m, p) }
    }

    private func open(_ m: JSON, _ p: Item.Parsed) {
        if p.stream != nil {
            PlayerWindowController.show(library, Item.make(chatId: item.chatId, messages: [m], originName: { _ in nil }))
            return
        }
        guard let fid = p.file else { return }
        Task { if let path = await library.path(forFile: fid) { QuickLook.shared.show([URL(fileURLWithPath: path)]) } }
    }
}

private struct CollageCell: View {
    @ObservedObject var library: Library
    let fileId: Int?
    let isVideo: Bool
    @State private var img: NSImage?
    var body: some View {
        ZStack {
            Color.secondary.opacity(0.15)
            if let img { Image(nsImage: img).resizable().scaledToFill() } else { ProgressView().controlSize(.small) }
            if isVideo { Image(systemName: "play.circle.fill").font(.system(size: 30)).foregroundStyle(.white.opacity(0.9)).shadow(radius: 3) }
        }
        .clipped()
        .task(id: fileId) { if let fileId, let path = await library.path(forFile: fileId) { img = NSImage(contentsOfFile: path) } }
    }
}

/// Plays a Telegram video/audio file by streaming it in parts through the local server.
struct ClipUnlessSoft: ViewModifier {
    let on: Bool
    @ViewBuilder func body(content: Content) -> some View { if on { content } else { content.clipShape(RoundedRectangle(cornerRadius: 8)) } }
}

struct StreamingPlayer: View {
    @Environment(\.postSoft) private var soft
    @ObservedObject var library: Library
    let item: Item
    let info: StreamInfo
    var height: CGFloat? = 360
    var autoplay = false
    /// width / height of the video: the frame takes its shape (up to 560 pt high) instead of a fixed height
    var ratio: CGFloat? = nil
    @State private var url: URL?
    @State private var failed = false
    @State private var loading = true

    var body: some View {
        Group {
            if failed {
                VStack(spacing: 8) {
                    Label("Dieses Format kann nicht direkt abgespielt werden.", systemImage: "exclamationmark.triangle")
                        .foregroundStyle(.secondary)
                    Button("Ganz herunterladen und öffnen") {
                        Task { if let p = await library.path(forFile: info.fileId) { NSWorkspace.shared.open(URL(fileURLWithPath: p)) } }
                    }
                }
                .frame(maxWidth: .infinity, minHeight: 120)
            } else if let url {
                if let height {
                    PlayerView(url: url, listenKey: item.mediaKey, autoplay: autoplay, onFullscreen: { PlayerWindowController.show(library, item) }, onFail: { failed = true }, onLoading: { loading = $0 })
                        .modifier(PlayerShape(ratio: info.isVideo ? ratio : nil, height: info.isVideo ? height : 90))
                        // the others in a shared folder who watch it right now: their face at their place
                        .overlay(alignment: .bottom) { if info.isVideo { PlayMarkers(key: item.mediaKey, light: true).padding(.horizontal, 12).padding(.bottom, 44) } }
                        .modifier(SoftEdge(on: soft && info.isVideo))
                        .modifier(ClipUnlessSoft(on: soft && info.isVideo))
                        .overlay(alignment: .topTrailing) {
                            if info.isVideo {
                                Button { PlayerWindowController.show(library, item) } label: {
                                    Image(systemName: "arrow.up.left.and.arrow.down.right").font(.system(size: 11, weight: .semibold))
                                        .padding(7).background(.black.opacity(0.55), in: Circle()).foregroundStyle(.white)
                                }
                                .buttonStyle(.plain).padding(8).help("Vollbild (F)").accessibilityLabel("Vollbild (F)")
                            }
                        }
                } else {
                    PlayerView(url: url, listenKey: item.mediaKey, autoplay: autoplay, grabFocus: true, onFail: { failed = true }, onLoading: { loading = $0 })
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            } else {
                Color.clear.frame(maxWidth: .infinity, minHeight: 80)
            }
        }
        .overlay { if !failed && (loading || url == nil) { StreamLoadingOverlay(library: library, info: info) } }
        .task { library.prefetchStream(info); url = await library.streamURL(info) }
        .onDisappear { library.stopStream(info.fileId) }
    }
}



/// All channels are folders by default; here the user can hide the ones he does not want to see.
struct FolderVisibilitySheet: View {
    @ObservedObject var library: Library
    @Environment(\.dismiss) private var dismiss
    @State private var filter = ""

    var body: some View {
        let rows = library.allFoldersForDialog.filter { filter.isEmpty || $0.path.localizedCaseInsensitiveContains(filter) }
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 10) { MacCloseButton { dismiss() }; Text("Ordner anzeigen").font(.title3.bold()) }
            Text("Alle deine Kanäle sind Ordner. Entferne den Haken, um einen Ordner (und alles darin) auszublenden. Der Kanal in Telegram bleibt unverändert.")
                .foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            HStack {
                TextField("Suchen", text: $filter).textFieldStyle(.roundedBorder)
                Button("Alle anzeigen") { library.setAllHidden(false) }
                Button("Alle ausblenden") { library.setAllHidden(true) }
            }
            if rows.isEmpty {
                Text(library.folders.count <= 1 ? "Ordner werden noch geladen …" : "Keine Treffer.")
                    .foregroundStyle(.secondary).frame(maxWidth: .infinity, minHeight: 160)
            } else {
                List(rows, id: \.folder.id) { row in
                    Toggle(isOn: Binding(get: { !library.hidden.contains(row.folder.id) },
                                         set: { library.setHidden(row.folder.id, !$0) })) {
                        Text(row.path).lineLimit(1)
                    }
                }
                .frame(minHeight: 280)
            }
            HStack {
                Text("\(library.allFoldersForDialog.filter { !library.hidden.contains($0.folder.id) }.count) von \(library.allFoldersForDialog.count) sichtbar")
                    .font(.caption).foregroundStyle(.secondary)
                Spacer()
            }
        }
        .padding(20)
        .frame(width: 520)
    }
}


/// Deleting a channel is final, so the folder name has to be typed to confirm.
struct FolderDeleteSheet: View {
    @ObservedObject var library: Library
    let folder: Folder
    @State private var typed = ""

    var body: some View {
        let subfolders = library.children(of: folder.id).count
        VStack(alignment: .leading, spacing: 12) {
            Label("Ordner „\(folder.title)“ endgültig löschen?", systemImage: "exclamationmark.triangle.fill")
                .font(.title3.bold()).foregroundStyle(.red)
            Text("Der Telegram-Kanal und **alle Dateien und Posts darin** werden für immer gelöscht, auch in der Telegram-App auf deinem Handy. Das lässt sich nicht rückgängig machen.")
                .fixedSize(horizontal: false, vertical: true)
            if subfolders > 0 {
                Text("Die \(subfolders) Unterordner werden nicht gelöscht, sie rutschen auf die oberste Ebene.")
                    .foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            }
            Text("Tippe zur Bestätigung den Namen des Ordners ein:").foregroundStyle(.secondary)
            TextField(folder.title, text: $typed).textFieldStyle(.roundedBorder)
            HStack {
                Spacer()
                Button("Abbrechen") { library.pendingFolderDelete = nil }.keyboardShortcut(.cancelAction)
                Button("Endgültig löschen", role: .destructive) { Task { await library.confirmDeleteFolder() } }
                    .disabled(typed.trimmingCharacters(in: .whitespaces) != folder.title)
            }
        }
        .padding(20)
        .frame(width: 440)
    }
}


/// Read-only view of the folders and files inside a ZIP that was uploaded with Telefiles.
struct ZipContentSheet: View {
    @ObservedObject var library: Library
    let view: ZipView
    @Environment(\.dismiss) private var dismiss

    final class Node: Identifiable {
        let id: String; let name: String; var size: Int64 = 0; var kids: [Node]? = nil; var entry: ZipEntry? = nil
        init(_ n: String, parent: String = "") { name = n; id = parent + "/" + n }
    }

    @State private var open: Set<String> = []
    @State private var picked: Set<String> = []
    private func pickedFiles() -> [ZipEntry] {
        var out: [ZipEntry] = []
        func walk(_ nodes: [Node]) { for n in nodes { if picked.contains(n.id) { out += files(of: n) } else { walk(n.kids ?? []) } } }
        walk(roots)
        var seen = Set<String>()
        return out.filter { seen.insert($0.path).inserted }
    }
    /// Dragging a row (or, if it is ticked, the whole ticked selection) out to Finder or another app.
    private func dragPayload(for n: Node) -> ZipDrag {
        let list = picked.contains(n.id) ? pickedFiles() : files(of: n)
        return ZipDrag(view: view, entries: list, name: n.name)
    }
    private var busy: Bool { library.zipDl.map { !$0.finished } ?? false }
    private func files(of n: Node) -> [ZipEntry] {
        if let e = n.entry { return [e] }
        return (n.kids ?? []).flatMap { files(of: $0) }
    }
    struct FlatRow: Identifiable { let node: Node; let depth: Int; var id: String { node.id } }
    private func rows(_ nodes: [Node], depth: Int) -> [FlatRow] {
        nodes.flatMap { n -> [FlatRow] in
            [FlatRow(node: n, depth: depth)] + (open.contains(n.id) ? rows(n.kids ?? [], depth: depth + 1) : [])
        }
    }

    private var roots: [Node] {
        let top = Node("")
        top.kids = []
        for e in view.entries {
            var cur = top
            let parts = e.path.split(separator: "/").map(String.init)
            for (i, p) in parts.enumerated() {
                let isFile = i == parts.count - 1
                if let n = cur.kids?.first(where: { $0.name == p && (($0.kids == nil) == isFile) }) { cur = n }
                else { let n = Node(p, parent: cur.id); if !isFile { n.kids = [] }; cur.kids?.append(n); cur = n }
                if isFile { cur.size = e.size; cur.entry = e }
            }
        }
        func sum(_ n: Node) -> Int64 { if let k = n.kids { n.size = k.reduce(0) { $0 + sum($1) }; n.kids = k.sorted { ($0.kids != nil ? 0 : 1, $0.name.lowercased()) < ($1.kids != nil ? 0 : 1, $1.name.lowercased()) } }; return n.size }
        _ = sum(top)
        return top.kids ?? []
    }

    private var candidate: ZipCandidate {
        let id = "\(view.item.chatId)|\(view.title)"
        if let c = library.zipCandidates.first(where: { $0.id == id }) { return c }
        let size = view.item.messages.reduce(Int64(0)) { $0 + (Item.parse($1.d("content") ?? [:]).size) }
        return ZipCandidate(id: id, chatId: view.item.chatId, key: view.title, folderName: "", messages: view.item.messages.sorted { $0.i("id") < $1.i("id") },
                            parts: view.item.messages.count, size: size, reason: "", indexOnly: view.item.messages.count == 1)
    }

    @ViewBuilder private var optimizeControl: some View {
        let c = candidate
        if let o = library.zipOpt, o.key == c.key {
            ProgressView(value: o.fraction).frame(width: 90)
            Text("\(o.phase) · \(Int(o.fraction * 100)) %").font(.caption).foregroundStyle(.secondary).lineLimit(1)
        } else if library.zipDone.contains(c.id) {
            Label("Optimiert", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
        } else {
            Button {
                let item = view.item
                Task { await library.optimizeZip(c); if library.zipDone.contains(c.id) { if c.indexOnly { await library.showZipContents(item) } else { library.zipView = nil } } }
            } label: {
                Label(c.indexOnly ? "Inhaltsverzeichnis erstellen" : "Optimieren (\(ZipRates.format(ZipRates.estimate(size: c.size, indexOnly: false))))", systemImage: "wand.and.stars")
            }
            .disabled(library.zipOpt != nil)
        }
    }

    var body: some View {
        let total = view.entries.reduce(Int64(0)) { $0 + $1.size }
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                MacCloseButton { dismiss() }
                Image(systemName: "doc.zipper").font(.title2)
                VStack(alignment: .leading) {
                    Text("\(view.title).zip").font(.title3.bold()).lineLimit(1)
                    Text(view.hasIndex ? "\(view.entries.count) Dateien · \(ByteCountFormatter.string(fromByteCount: total, countStyle: .file))" : (view.parts > 1 ? "\(view.parts) ZIP-Teile" : "ZIP-Datei")).foregroundStyle(.secondary)
                }
                Spacer()
            }
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 0) {
                    ForEach(rows(roots, depth: 0)) { r in
                        HStack(spacing: 6) {
                            Button { if picked.contains(r.node.id) { picked.remove(r.node.id) } else { picked.insert(r.node.id) } } label: {
                                Image(systemName: picked.contains(r.node.id) ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(picked.contains(r.node.id) ? Color.accentColor : Color.secondary.opacity(0.6))
                            }.buttonStyle(.plain).focusEffectDisabled().help("Zum gemeinsamen Herunterladen auswählen").accessibilityLabel("Zum gemeinsamen Herunterladen auswählen")
                            Image(systemName: "chevron.right").font(.caption2.weight(.bold)).foregroundStyle(.secondary)
                                .rotationEffect(.degrees(open.contains(r.node.id) ? 90 : 0)).opacity(r.node.kids != nil ? 1 : 0).frame(width: 12)
                            Image(systemName: r.node.kids != nil ? "folder.fill" : "doc").foregroundStyle(r.node.kids != nil ? Color.accentColor : Color.secondary)
                            Text(r.node.name).lineLimit(1)
                            Spacer()
                            Text(ByteCountFormatter.string(fromByteCount: r.node.size, countStyle: .file)).foregroundStyle(.secondary).monospacedDigit()
                            Button { Task { await library.downloadZipEntries(view, entries: files(of: r.node)) } } label: { Image(systemName: "arrow.down.circle") }
                                .buttonStyle(.borderless).focusEffectDisabled().disabled(busy).help(r.node.kids != nil ? "Diesen Ordner herunterladen (nur die nötigen ZIP-Teile)" : "Diese Datei herunterladen (nur der nötige ZIP-Teil)")
                        }
                        .padding(.leading, CGFloat(r.depth) * 18).padding(.vertical, 5).padding(.horizontal, 8)
                        .contentShape(Rectangle())
                        .draggable(dragPayload(for: r.node))
                        .onTapGesture {
                            guard r.node.kids != nil else { return }
                            withAnimation(.easeOut(duration: 0.15)) { if open.contains(r.node.id) { open.remove(r.node.id) } else { open.insert(r.node.id) } }
                        }
                    }
                }
            }
            .frame(minHeight: 280)
            .overlay { if !view.hasIndex { Text("Für dieses ZIP gibt es noch kein Inhaltsverzeichnis.\nMit „Optimieren“ unten wird es erstellt – bei geteilten ZIPs wird dabei auch alles neu verpackt.").multilineTextAlignment(.center).foregroundStyle(.secondary) } }
            if !picked.isEmpty {
                let sel = pickedFiles()
                HStack {
                    Text("\(sel.count) Datei(en) ausgewählt · \(ByteCountFormatter.string(fromByteCount: sel.reduce(0) { $0 + $1.size }, countStyle: .file))").font(.callout)
                    Spacer()
                    Button("Auswahl aufheben") { picked = [] }.buttonStyle(.borderless)
                    Button { Task { await library.downloadZipEntries(view, entries: sel) } } label: { Label("Auswahl herunterladen", systemImage: "arrow.down.circle.fill") }
                        .disabled(busy || sel.isEmpty)
                }
            }
            if let d = library.zipDl {
                VStack(alignment: .leading, spacing: 4) {
                    if d.finished {
                        Label(d.phase, systemImage: d.failed ? "exclamationmark.triangle.fill" : "checkmark.circle.fill").foregroundStyle(d.failed ? .red : .green).font(.callout)
                    } else {
                        if let f = d.fraction, f > 0 { ProgressView(value: f) } else { ProgressView().progressViewStyle(.linear) }
                        Text(d.phase).font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
            Text("Mit dem Pfeil bei einer Datei oder einem Ordner lädst du nur die dafür nötigen ZIP-Teile und entpackst sie in Downloads.").font(.caption).foregroundStyle(.secondary)
            HStack {
                Button { Task { await library.downloadAndUnpackZip(view.item); } } label: {
                    Label(view.parts > 1 ? "Alle \(view.parts) ZIP-Teile laden und entpacken" : "ZIP laden und entpacken", systemImage: "arrow.down.circle")
                }
                Button("Nur herunterladen") { Task { await library.downloadItems([view.item]) } }
                if !view.hasIndex { optimizeControl }
                Spacer()
            }
        }
        .padding(20)
        .frame(width: 640, height: 520)
        .onAppear { library.zipDl = nil }
    }
}


/// Shown while a video/audio has not started yet: turning ring with the share already loaded, speed and a rough time until the start.
struct StreamLoadingOverlay: View {
    @ObservedObject var library: Library
    let info: StreamInfo
    @State private var downloaded: Int64 = 0
    @State private var prefix: Int64 = 0
    @State private var speed = 0.0
    @State private var spin = 0.0

    var body: some View {
        // The player needs only the first few MB (not the whole file) before it can start.
        let need = min(Int64(info.size), info.isVideo ? 5 * 1024 * 1024 : 1024 * 1024)
        let frac = need > 0 ? min(Double(prefix) / Double(need), 1) : 0
        let secs: Int? = (speed > 20_000 && prefix < need) ? Int(ceil(Double(need - prefix) / speed)) : nil
        let fmt = ByteCountFormatter()
        VStack(spacing: 8) {
            ZStack {
                Circle().stroke(.white.opacity(0.25), lineWidth: 3)
                Circle().trim(from: 0, to: max(frac, 0.08)).stroke(.white, style: StrokeStyle(lineWidth: 3, lineCap: .round))
                    .rotationEffect(.degrees(spin - 90))
                    .animation(.easeOut(duration: 0.4), value: frac)
                Text(prefix >= need ? "…" : (secs.map { "\($0)" } ?? "")).font(.system(size: 20, weight: .semibold)).foregroundStyle(.white).monospacedDigit()
            }
            .frame(width: 56, height: 56)
            Text(prefix >= need ? "Gleich geht’s los …" : (secs.map { "Startet in \($0) s" } ?? "Verbinde …")).font(.callout).foregroundStyle(.white)
            if speed > 20_000 { Text(fmt.string(fromByteCount: Int64(speed)) + "/s").font(.caption).foregroundStyle(.white.opacity(0.75)) }
        }
        .padding(16)
        .background(.black.opacity(0.55), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .allowsHitTesting(false)
        .onAppear { withAnimation(.linear(duration: 1.1).repeatForever(autoreverses: false)) { spin = 360 } }
        .task { await poll() }
    }

    private func poll() async {
        var last: Int64 = -1
        var lastT = Date()
        while !Task.isCancelled {
            let g = await library.client.call(["@type": "getFile", "file_id": info.fileId])
            let local = g.d("local")
            let d = local?.i("downloaded_size") ?? 0
            prefix = local?.i("downloaded_prefix_size") ?? 0
            let now = Date()
            if last >= 0 { let inst = Double(d - last) / max(now.timeIntervalSince(lastT), 0.1); speed = speed == 0 ? inst : speed * 0.6 + inst * 0.4 }
            downloaded = d; last = d; lastT = now
            try? await Task.sleep(nanoseconds: 500_000_000)
        }
    }
}


/// After "Wiederherstellen": a short note with the path where the entry landed and a button to go there.
struct RestoredBar: View {
    @ObservedObject var library: Library
    var body: some View {
        if let n = library.restoredNote {
            HStack(spacing: 10) {
                Image(systemName: "arrow.uturn.backward.circle.fill").foregroundStyle(.green)
                Text(n.text).lineLimit(2).font(.callout)
                Spacer()
                Button("Öffnen") { library.restoredNote = nil; library.selected = n.target }
                Button { library.restoredNote = nil } label: { Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary) }.buttonStyle(.plain)
            }
            .padding(.horizontal, 12).padding(.vertical, 6)
            .background(.bar)
            .task(id: n.text) { try? await Task.sleep(nanoseconds: 9_000_000_000); if library.restoredNote?.text == n.text { library.restoredNote = nil } }
        }
    }
}


/// Like the Finder's status bar: how many entries are selected and how big they are together.
struct SelectionBar: View {
    @ObservedObject var library: Library
    var body: some View {
        let sel = library.selection
        if sel.count >= 1 {
            let rows = library.visibleRows.flatMap { [$0] + ($0.children ?? []) }.filter { sel.contains($0.id) }
            let files = rows.compactMap(\.item)
            let folders = rows.compactMap(\.folder)
            let bytes = files.reduce(Int64(0)) { s, it in s + it.messages.reduce(Int64(0)) { $0 + max(0, Item.parse($1.d("content") ?? [:]).size) } }
                + folders.reduce(Int64(0)) { $0 + (library.folderTotalBytes($1.id) ?? 0) }
            let total = library.visibleRows.count
            var parts: [String] = []
            let _ = {
                if !files.isEmpty { parts.append(files.count == 1 ? "1 Datei" : "\(files.count) Dateien") }
                if !folders.isEmpty { parts.append(folders.count == 1 ? "1 Ordner" : "\(folders.count) Ordner") }
            }()
            HStack(spacing: 6) {
                Text(parts.joined(separator: " und ") + " von \(total) ausgewählt")
                if bytes > 0 { Text("·"); Text(ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)).monospacedDigit() }
            }
            .font(.caption).foregroundStyle(.secondary)
            .frame(maxWidth: .infinity).padding(.vertical, 5)
            .background(.bar)
            .overlay(alignment: .top) { Divider() }
        }
    }
}

/// What is loading right now: each file with its folder, progress, speed and time left, and an X to stop it.
struct DownloadsPanel: View {
    @ObservedObject var library: Library
    var body: some View {
        let list = library.downloadStats.sorted { $0.value.started < $1.value.started }
        VStack(alignment: .leading, spacing: 10) {
            Text("Downloads").font(.headline)
            // a job without its own row (ZIP parts, unpacking …): its name once; a file in the list below is not repeated here
            if let d = library.downloadingName, !list.contains(where: { $0.value.name == d || d.hasPrefix(($0.value.name as NSString).deletingPathExtension) }) {
                Label(d, systemImage: "arrow.down.circle").font(.callout).lineLimit(1).truncationMode(.middle)
            }
            if list.isEmpty {
                Text(library.downloadingName == nil ? "Gerade wird nichts geladen." : "Wird vorbereitet …").font(.caption).foregroundStyle(.secondary)
            }
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    ForEach(list, id: \.key) { id, st in
                        let frac = st.size > 0 ? min(Double(st.have) / Double(st.size), 1) : 0
                        HStack(alignment: .top, spacing: 10) {
                            VStack(alignment: .leading, spacing: 3) {
                                Text(st.name).font(.callout).lineLimit(1).truncationMode(.middle)
                                if let c = st.chatId, let f = library.folders.first(where: { $0.id == c }) {
                                    Button { library.selectInSidebar(f) } label: { Label(library.pathName(f), systemImage: "folder").font(.caption).lineLimit(1) }
                                        .buttonStyle(.link).focusable(false).help("Ordner öffnen").accessibilityLabel("Ordner öffnen")
                                }
                                ProgressView(value: frac).progressViewStyle(.linear)
                                Text(Self.detail(st, frac)).font(.caption2).foregroundStyle(.secondary).monospacedDigit()
                            }
                            Button { library.cancelDownload(id) } label: { Image(systemName: "xmark.circle.fill").font(.title3).foregroundStyle(.secondary) }
                                .buttonStyle(.borderless).focusable(false).focusEffectDisabled().help("Download abbrechen").accessibilityLabel("Download abbrechen")
                        }
                    }
                }
            }
            .frame(maxHeight: 360)
        }
        .padding(14)
        .frame(width: 360)
        .focusEffectDisabled()
    }
    static func detail(_ st: Library.DownloadStat, _ frac: Double) -> String {
        let fmt = { (b: Int64) in ByteCountFormatter.string(fromByteCount: b, countStyle: .file) }
        var t = st.size > 1 ? "\(fmt(st.have)) von \(fmt(st.size)) · \(Int(frac * 100)) %" : "Startet …"
        if st.speed > 1024 {
            t += " · \(fmt(Int64(st.speed)))/s"
            let left = Double(max(0, st.size - st.have)) / st.speed
            t += " · noch \(ZipRates.format(left))"
        } else if st.size > 1 { t += " · warte auf Telegram …" }
        return t
    }
}


/// Where the first picture / video of a post is (in the post's own coordinates): the ambient light is laid right behind it.
struct MediaFrameKey: PreferenceKey {
    static var defaultValue: CGRect? = nil
    static func reduce(value: inout CGRect?, nextValue: () -> CGRect?) { value = value ?? nextValue() }
}
extension View {
    func mediaFrame() -> some View {
        background(GeometryReader { g in Color.clear.preference(key: MediaFrameKey.self, value: g.frame(in: .named("postContent"))) })
    }
}
struct FirstMediaFrame: ViewModifier {
    let on: Bool
    func body(content: Content) -> some View { if on { content.mediaFrame() } else { content } }
}


/// "Verschieben nach" of a folder row. A view of its own: the list of possible targets is only worked out when the menu is opened
/// (inside the row it was worked out for every row on every change of the selection – with many folders the app hung).
struct MoveFolderMenu: View {
    @ObservedObject var library: Library
    let folder: Folder
    var body: some View {
        Menu("Verschieben nach") {
            if library.canMove(folder.id, to: nil) {
                Button("Oberste Ebene") { library.move(folder.id, to: nil) }
            }
            ForEach(library.visibleFolders.filter { library.canMove(folder.id, to: $0.id) }) { t in
                Button(library.pathName(t)) { library.move(folder.id, to: t.id) }
            }
        }
    }
}

/// "N Ordner verschieben nach": worked out only when the menu is opened.
struct MoveFoldersMenu: View {
    @ObservedObject var library: Library
    var body: some View {
        Menu("\(library.sidebarSel.count) Ordner verschieben nach") {
            if library.sidebarSel.allSatisfy({ library.canMove($0, to: nil) }) { Button("Oberste Ebene") { library.moveFolders(library.sidebarSel, to: nil) } }
            ForEach(library.commonMoveTargets(for: library.sidebarSel)) { t in Button(library.pathName(t)) { library.moveFolders(library.sidebarSel, to: t.id) } }
        }
    }
}
