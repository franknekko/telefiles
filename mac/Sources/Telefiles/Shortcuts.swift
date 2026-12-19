import SwiftUI
import AppKit

/// Menu bar commands with the usual Finder shortcuts. Keys that are also used for text editing
/// (Return, ⌘⌫, ⌘C, ⌘V, Space) are handled by the file list itself, only while it has focus.
struct AppCommands: Commands {
    @ObservedObject var library: Library = .shared
    @AppStorage("viewMode") private var viewMode = "list"

    /// Menu shortcuts are off while a dialog or the editor is open, so ⌘I (italic) etc. work there.
    private var blocked: Bool {
        library.composing != nil || library.renaming != nil || library.showNewFolder || library.infoTarget != nil || library.pendingFolderDelete != nil
    }

    /// ⌘F: puts the cursor into the search field in the toolbar.
    static func focusSearch() {
        guard let win = NSApp.keyWindow, let root = win.contentView?.superview else { return }
        func find(_ v: NSView) -> NSSearchField? {
            if let f = v as? NSSearchField { return f }
            for s in v.subviews { if let f = find(s) { return f } }
            return nil
        }
        if let f = find(root) { win.makeFirstResponder(f) }
    }

    var body: some Commands {
        CommandGroup(replacing: .newItem) {
            Button("Zweiten Ordner öffnen") { MacTabs.shared.new() }
                .keyboardShortcut("t", modifiers: .command).disabled(blocked)
            Button("Zweiten Tab schließen") { MacTabs.shared.close(1) }
                .keyboardShortcut("w", modifiers: [.command, .option]).disabled(blocked || MacTabs.shared.tabs.count < 2)
            Divider()
            Button("Neuer Ordner") { library.newFolderParent = nil; library.showNewFolder = true }
                .keyboardShortcut("n", modifiers: [.command, .shift]).disabled(blocked)
            Button("Neues Dokument…") { library.startNewPost() }
                .keyboardShortcut("n", modifiers: .command).disabled(blocked || library.selected == nil)
            Button("Hochladen…") { library.pickFiles() }
                .keyboardShortcut("u", modifiers: .command).disabled(blocked)
            Divider()
            Button("Öffnen") { library.openSelection() }
                .keyboardShortcut("o", modifiers: .command).disabled(blocked)
            Button("Herunterladen") { Task { await library.downloadItems(library.selectedRows.compactMap(\.item)) } }
                .keyboardShortcut("s", modifiers: [.command, .shift]).disabled(blocked || library.selectedRows.compactMap(\.item).isEmpty)
            Button("Informationen") { library.showInfoForSelection() }
                .keyboardShortcut("i", modifiers: .command).disabled(blocked)
            Button("Datei(en) aus Post herauslösen") {
                let picked = library.selectedRows.compactMap(\.item).filter { Library.canSplit($0) }
                if !picked.isEmpty { Task { await library.splitItems(picked) } }
            }.disabled(blocked)
            Divider()
            Button("Umbenennen") { library.renameSelection() }.disabled(blocked)
            Button("Löschen…") { library.requestDeleteSelection() }.disabled(blocked)
        }
        CommandGroup(after: .textEditing) {
            Button("Suchen") { Self.focusSearch() }
                .keyboardShortcut("f", modifiers: .command).disabled(blocked)
        }
        CommandMenu("Darstellung") {
            Button("Als Raster") { viewMode = "grid" }.keyboardShortcut("1", modifiers: .command)
            Button("Als Liste") { viewMode = "list" }.keyboardShortcut("2", modifiers: .command)
            Button("Als Spalten") { viewMode = "columns" }.keyboardShortcut("3", modifiers: .command)
            Divider()
            Button("Eine Ebene hoch") { library.goUp() }
                .keyboardShortcut(.upArrow, modifiers: .command).disabled(blocked)
            Button("Vorschau-Leiste ein-/ausblenden") { library.togglePreview() }
                .keyboardShortcut("p", modifiers: [.command, .option]).disabled(blocked)
            Button("Ordner ein-/ausblenden…") { library.showFolderSheet = true }.disabled(blocked)
            Divider()
            Button("Offline-Ordner jetzt synchronisieren") { library.syncNow() }
                .keyboardShortcut("r", modifiers: [.command, .option]).disabled(blocked || library.offlineRoots.isEmpty)
            Button("Aktualisieren") { library.reload() }
                .keyboardShortcut("r", modifiers: .command).disabled(blocked)
        }
    }
}

/// "Get Info" window for a file, post or folder.
struct InfoSheet: View {
    @ObservedObject var library: Library
    let target: InfoTarget
    @Environment(\.dismiss) private var dismiss
    @State private var link: String?
    @State private var copied = false

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 10) { MacCloseButton { dismiss() }; Text(title).font(.title3.bold()).lineLimit(2) }
            Divider()
            Grid(alignment: .leadingFirstTextBaseline, horizontalSpacing: 14, verticalSpacing: 8) {
                ForEach(rows, id: \.0) { row in
                    GridRow { Text(row.0).foregroundStyle(.secondary).gridColumnAlignment(.trailing); Text(row.1).textSelection(.enabled) }
                }
            }
            Divider()
            HStack {
                Button(copied ? "Link kopiert" : "Telegram-Link kopieren") {
                    guard let link else { return }
                    NSPasteboard.general.clearContents(); NSPasteboard.general.setString(link, forType: .string)
                    copied = true
                }
                .disabled(link == nil)
                Spacer()
            }
        }
        .padding(20)
        .frame(width: 420)
        .task {
            switch target {
            case .item(let i): link = await library.messageLink(i)
            case .folder(let f): link = await library.folderInviteLink(f.id)
            }
        }
    }

    private var title: String {
        switch target { case .item(let i): return i.title; case .folder(let f): return f.title }
    }

    private var rows: [(String, String)] {
        switch target {
        case .folder(let f):
            let kids = library.children(of: f.id).count
            return [("Art", "Ordner (Telegram-Kanal)"), ("Ort", library.pathName(f)), ("Unterordner", "\(kids)")]
        case .item(let i):
            var r: [(String, String)] = []
            r.append(("Art", i.kind == .post ? "Telegram-Post" : Row.from(i).kind))
            if i.kind == .file, i.size > 0 { r.append(("Größe", ByteCountFormatter.string(fromByteCount: i.size, countStyle: .file))) }
            if i.messages.count > 1 { r.append(("Dateien", "\(i.messages.count)")) }
            r.append(("Datum", i.date.formatted(date: .long, time: .shortened)))
            if let f = library.folders.first(where: { $0.id == i.chatId }) { r.append(("Ort", library.pathName(f))) }
            if let name = i.fileName, i.kind == .file, name != i.title { r.append(("Dateiname", name)) }
            if !i.subtitle.isEmpty, i.kind == .post { r.append(("Quelle", i.subtitle)) }
            r.append(("Nachrichten-ID", "\(i.messages.first?.i("id") ?? 0)"))
            return r
        }
    }
}
