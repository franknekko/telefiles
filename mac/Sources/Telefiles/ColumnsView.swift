import SwiftUI

/// The column view (like the Finder's, and like on the phone): one column per level from "Gespeicherte Nachrichten" down to the
/// open folder; a click on a folder opens the next column to the right. Files can be dragged between the columns, folders take drops.
struct ColumnsView: View {
    @ObservedObject var library: Library
    @ObservedObject private var pins = Pins.shared
    @State private var cache: [Int64: [Item]] = [:]

    /// The folders from the top to the open one (the top is "Gespeicherte Nachrichten").
    private var path: [Folder] {
        guard let sel = library.selected else { return [] }
        var out = [sel]; var cur = library.parent(of: sel.id); var n = 0
        while let c = cur, n < 50, let f = library.folders.first(where: { $0.id == c }) { out.insert(f, at: 0); cur = library.parent(of: c); n += 1 }
        if let saved = library.folders.first(where: { $0.isSaved }), out.first?.id != saved.id { out.insert(saved, at: 0) }
        return out
    }
    private func subfolders(_ f: Folder) -> [Folder] {
        f.isSaved ? library.children(of: f.id) + library.children(of: nil).filter { !$0.isSaved && $0.id != library.trashChatId() && !library.children(of: f.id).contains($0) }
                  : library.children(of: f.id)
    }
    private func files(_ f: Folder) -> [Item] { pinFirst(f.id == library.selected?.id ? library.items : (cache[f.id] ?? []), id: { "i\($0.id)" }) }
    /// The rows of one column (folders, then files), as the list view has them – so the selection, Space, ⌘⌫, Return,
    /// the selection bar, dragging and the right-click menu work the same here.
    private func rows(_ f: Folder) -> [Row] {
        pinFirst(subfolders(f), id: { "f\($0.id)" }).map { s in
            Row(id: "f\(s.id)", name: s.title, date: .distantPast, size: library.folderTotalBytes(s.id) ?? -1, kind: "Ordner", source: "",
                icon: nil, symbol: "folder.fill", folder: s, item: nil)
        } + files(f).map { Row.from($0) }
    }
    /// The selection of one column: a click there makes it the "visible rows"; one folder alone opens the next column.
    private func selection(_ f: Folder) -> Binding<Set<String>> {
        Binding(
            get: { let mine = Set(rows(f).map(\.id)); return library.selection.intersection(mine) },
            set: { new in
                let r = rows(f)
                library.visibleRows = r
                library.selection = new
                if new.count == 1, let id = new.first, let fo = r.first(where: { $0.id == id })?.folder, fo.id != library.selected?.id {
                    library.selectInSidebar(fo)
                }
            })
    }
    /// Pinned entries on top, in their own order (the same as in the list view).
    private func pinFirst<T>(_ l: [T], id: (T) -> String) -> [T] {
        l.filter { pins.isPinned(id($0)) }.sorted { pins.index(id($0)) < pins.index(id($1)) } + l.filter { !pins.isPinned(id($0)) }
    }

    var body: some View {
        let p = path
        ScrollViewReader { proxy in
            ScrollView(.horizontal) {
                HStack(spacing: 0) {
                    ForEach(Array(p.enumerated()), id: \.element.id) { i, f in
                        column(f, next: i + 1 < p.count ? p[i + 1].id : nil)
                            .frame(width: i == p.count - 1 ? 320 : 240)
                            .id(f.id)
                        Divider()
                    }
                }
            }
            .onChange(of: library.selected?.id) { withAnimation(.easeOut(duration: 0.25)) { proxy.scrollTo(library.selected?.id, anchor: .trailing) } }
            .onAppear { proxy.scrollTo(library.selected?.id, anchor: .trailing) }
        }
    }

    @ViewBuilder private func column(_ f: Folder, next: Int64?) -> some View {
        let data = rows(f)
        List(selection: selection(f)) {
            ForEach(data) { r in
                HStack(spacing: 8) {
                    if let s = r.folder {
                        Image(systemName: "folder.fill").foregroundStyle(library.folderColor(s.id))
                    } else {
                        RowIcon(library: library, row: r).frame(width: 20, height: 20)
                    }
                    Text(r.name).lineLimit(1).truncationMode(.middle)
                    PinMark(pins: pins, id: r.id)
                    if let it = r.item { ItemOfflineMark(library: library, item: it) }
                    Spacer()
                    if r.size > 0 { Text(ByteCountFormatter.string(fromByteCount: r.size, countStyle: .file)).font(.caption).foregroundStyle(.secondary) }
                    if r.folder != nil { Image(systemName: "chevron.right").font(.caption2).foregroundStyle(.tertiary) }
                }
                .padding(.vertical, 1)
                // the folder whose column is open to the right stays marked
                .background(r.folder.map { $0.id == next || $0.id == library.selected?.id } == true && !library.selection.contains(r.id) ? Color.accentColor.opacity(0.2) : Color.clear, in: RoundedRectangle(cornerRadius: 6))
                .contentShape(Rectangle())
                .tag(r.id)
                .onDrag { library.dragProvider(tag: r.folder.map { "tffolders:\($0.id)" } ?? "tfitems:\(r.id)", name: r.folder?.title ?? r.item?.fileName ?? r.name, isDirectory: r.folder != nil, item: r.item) }
                .modifier(FolderDropTarget(library: library, folder: r.folder))
            }
        }
        .contextMenu(forSelectionType: String.self) { ids in
            RowMenu(library: library, pins: pins, data: data, ids: ids, open: { r in
                if let fo = r.folder { library.selectInSidebar(fo) } else if let it = r.item { library.open(it) }
            })
        } primaryAction: { ids in
            library.visibleRows = data
            library.selection = ids
            if let id = ids.first, ids.count == 1, let fo = data.first(where: { $0.id == id })?.folder { library.selectInSidebar(fo) }
            else { library.doubleClickOpen() }
        }
        .onKeyPress(phases: .down) { press in
            if library.inlineRename != nil { return .ignored }
            library.visibleRows = data
            let cmd = press.modifiers == .command
            switch press.key {
            case .space where press.modifiers.isEmpty: return library.spaceKey() ? .handled : .ignored
            case .leftArrow where press.modifiers.isEmpty, .upArrow where cmd: library.goUp(); return .handled
            case .downArrow where cmd: library.openSelection(); return .handled
            default:
                if cmd && press.characters == "c" { library.copySelection(); return .handled }
                if cmd && press.characters == "v" { library.pasteFiles(); return .handled }
                return .ignored
            }
        }
        .listStyle(.sidebar)
        // dropped on the empty part of a column: into that folder
        .onDrop(of: [.fileURL, .plainText, .telefilesDrag], isTargeted: nil) { library.acceptDrop($0, to: f) }
        .task(id: f.id) {
            if f.id == library.selected?.id || cache[f.id] != nil { return }
            let r = await library.client.call(["@type": "getChatHistory", "chat_id": f.id, "from_message_id": 0, "offset": 0, "limit": 100, "only_local": library.offlineNow])
            var groups: [[JSON]] = []; var albums: [Int64: Int] = [:]
            for m in r.a("messages") {
                let t = m.d("content")?.type ?? ""
                if t == "messageText" && (m.d("content")?.d("text")?.s("text") ?? "").hasPrefix("📁") { continue }
                if Library.undeletable.contains(t) { continue }
                let a = m.i("media_album_id")
                if a != 0, let gi = albums[a] { groups[gi].append(m); continue }
                if a != 0 { albums[a] = groups.count }
                groups.append([m])
            }
            cache[f.id] = groups.map { Item.make(chatId: f.id, messages: $0.sorted { $0.i("id") < $1.i("id") }, originName: { _ in nil }) }
        }
    }
}
