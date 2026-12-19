import SwiftUI

/// Tabs like on the phone: each tab remembers what it shows (a folder, a chat, or Kanäle); switching restores it.
@MainActor
final class MacTabs: ObservableObject {
    static let shared = MacTabs()
    struct Tab: Identifiable, Equatable { var id = UUID(); var mode = 0; var folder: Int64?; var chat: Int64? }     // mode: 0 Dateien, 1 Chats, 2 Kanäle
    @Published var tabs: [Tab] = [Tab()] { didSet { save() } }
    @Published var active = 0 { didSet { save() } }
    /// Both tabs are on screen side by side (set by the window when it is wide enough): both are shown as open.
    @Published var splitActive = false
    /// Kept between launches (what each tab shows, and which one was open).
    private func save() {
        let a = tabs.map { ["m": $0.mode, "f": $0.folder ?? 0, "c": $0.chat ?? 0] as [String: Any] }
        UserDefaults.standard.set(a, forKey: "telefiles.tabs"); UserDefaults.standard.set(active, forKey: "telefiles.tabActive")
    }
    private var restored = false
    /// At start: one tab, "Meine Dateien" (a second tab of last time is not opened again).
    func restoreSaved() {
        if restored { return }; restored = true
        tabs = [Tab()]
        active = 0
        // you were quicker than the folder list (it takes a few seconds): what you opened stays, it is not reset to "Meine Dateien"
        if let sel = lib.selected, !sel.isSaved || lib.showChats || lib.showFeed || lib.showYouTube { capture(); return }
        restore()
    }
    private var lib: Library { Library.shared }

    /// What the window shows right now, written into the active tab.
    private func capture() {
        guard tabs.indices.contains(active) else { return }
        tabs[active].mode = lib.showChats ? 1 : lib.showFeed ? 2 : lib.showYouTube ? 3 : 0
        tabs[active].folder = lib.selected?.id
        tabs[active].chat = ChatsModel.shared.open
    }
    func restore() {
        let t = tabs[active]
        lib.showChats = t.mode == 1; lib.showFeed = t.mode == 2; lib.showYouTube = t.mode == 3
        if let f = t.folder, let folder = lib.folders.first(where: { $0.id == f }) { lib.selected = folder; lib.sidebarSel = [f] }
        else if t.mode == 0, let saved = lib.folders.first(where: { $0.isSaved }) { lib.selected = saved; lib.sidebarSel = [saved.id] }
        if t.mode == 1 { ChatsModel.shared.select(t.chat) }
    }
    func go(_ i: Int) { guard i != active, tabs.indices.contains(i) else { return }; capture(); active = i; restore() }

    // Like on the phone: the first tab is always "Dateien"; the second shows a second folder, Chats or Kanäle.
    /// The "Dateien" chip.
    func openFirst() { capture(); if tabs[0].mode != 0 { tabs[0].mode = 0 }; if active != 0 { active = 0 }; restore() }
    /// Chats or Kanäle (from the bar or the sidebar): always in the second tab.
    func setMode(_ m: Int) {
        if m == 0 { openFirst(); return }
        capture()
        if tabs.count < 2 { tabs.append(Tab(mode: m, folder: lib.selected?.id)) }
        tabs[1].mode = m
        active = 1; restore()
    }
    /// The folder icon with + on the right: a second folder next to the first one.
    func openSecondFiles() {
        capture()
        if tabs.count < 2 { tabs.append(Tab(mode: 0, folder: tabs[0].folder ?? lib.selected?.id)) } else { tabs[1].mode = 0 }
        active = 1; restore()
    }
    /// "Im anderen Tab öffnen".
    func openInOther(_ f: Folder) {
        capture()
        if tabs.count < 2 { tabs.append(Tab(mode: 0, folder: f.id)); active = 1; restore(); return }
        let i = active == 0 ? 1 : 0
        tabs[i].mode = 0; tabs[i].folder = f.id
        active = i; restore()
    }
    /// The folder open in the other tab (nil when it shows Chats or Kanäle, or there is none).
    func otherFolder() -> Folder? {
        guard tabs.count > 1 else { return nil }
        let o = tabs[active == 0 ? 1 : 0]
        guard o.mode == 0, let id = o.folder else { return nil }
        return lib.folders.first { $0.id == id }
    }
    /// ⌘T: the second folder.
    func new() { openSecondFiles() }
    func close(_ i: Int) {
        guard tabs.count > 1, i == 1 else { return }
        capture()
        tabs.remove(at: 1)
        active = 0
        restore()
    }
    func title(_ t: Tab, isActive: Bool) -> String {
        let mode = isActive ? (lib.showChats ? 1 : lib.showFeed ? 2 : lib.showYouTube ? 3 : 0) : t.mode
        switch mode {
        case 1: let c = isActive ? ChatsModel.shared.open : t.chat; return c.flatMap { lib.chats[$0]?.s("title") } ?? "Chats"
        case 2: return "Kanäle"
        case 3: return "YouTube"
        default: let f = isActive ? lib.selected?.id : t.folder; return f.flatMap { id in lib.folders.first { $0.id == id }?.title } ?? "Dateien"
        }
    }
    func icon(_ t: Tab, isActive: Bool) -> String {
        let mode = isActive ? (lib.showChats ? 1 : lib.showFeed ? 2 : lib.showYouTube ? 3 : 0) : t.mode
        return mode == 1 ? "bubble.left.and.bubble.right" : mode == 2 ? "dot.radiowaves.left.and.right" : mode == 3 ? "play.rectangle" : "folder"
    }
}

/// The tabs at the bottom (like on the phone): "Dateien" on its own on the left; on the right the second tab – a second folder,
/// Chats or Kanäle. What is open shows its word, the rest only its icon. Files dragged onto a chip switch to that tab after a
/// moment; dropped on a folder chip they are copied into that folder.
struct MacBottomTabs: View {
    @ObservedObject var tabs = MacTabs.shared
    @ObservedObject var library: Library
    @ObservedObject var chats = ChatsModel.shared
    /// At the top of the window (under the toolbar) instead of floating at the bottom.
    var top = false
    @AppStorage("telefiles.hintDragTabs") private var hintDone = false
    @State private var hover: Int?

    private func chip(_ icon: String, _ label: String, on: Bool, named: Bool? = nil, plus: Bool = false, help: String, target: Int?, dropFolder: Int64? = nil, tap: @escaping () -> Void) -> some View {
        let named = named ?? on
        return Button(action: tap) {
            HStack(spacing: 6) {
                ZStack(alignment: .bottomTrailing) {
                    Image(systemName: icon).font(.system(size: 14, weight: .medium))
                    if plus { Image(systemName: "plus.circle.fill").font(.system(size: 9, weight: .bold)).foregroundStyle(Color.accentColor).background(Circle().fill(Color(nsColor: .windowBackgroundColor))).offset(x: 5, y: 4) }
                }
                if named { Text(label).lineLimit(1).truncationMode(.middle).frame(maxWidth: 160) }
            }
            .padding(.horizontal, named ? 14 : 10).frame(height: 30)
            .background(on ? Color.accentColor.opacity(0.18) : named ? Color.primary.opacity(0.07) : (hover == target && target != nil ? Color.primary.opacity(0.1) : Color.clear), in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .help(help)
        .onDrop(of: [.plainText, .fileURL, .telefilesDrag], isTargeted: Binding(get: { hover == target && target != nil }, set: { inside in
            guard let target else { return }
            if inside { hover = target; Task { try? await Task.sleep(nanoseconds: 550_000_000); if hover == target && tabs.active != target && tabs.tabs.indices.contains(target) { tabs.go(target) } } }
            else if hover == target { hover = nil }
        })) { providers in
            guard let id = dropFolder, let f = library.folders.first(where: { $0.id == id }) else { return false }
            return library.acceptDrop(providers, to: f)
        }
    }

    var body: some View {
        let a = tabs.active
        let t1 = tabs.tabs.count > 1 ? tabs.tabs[1] : nil
        let right = a == 1
        let leftFolder = a == 0 ? library.selected?.id : tabs.tabs[0].folder
        let rightFolder = right ? library.selected?.id : t1?.folder
        VStack(spacing: 6) {
            if top { bar(a: a, t1: t1, right: right, leftFolder: leftFolder, rightFolder: rightFolder) }
            if !hintDone && tabs.tabs.count == 2 && t1?.mode == 0 {
                HStack(spacing: 8) {
                    Image(systemName: "rectangle.on.rectangle").foregroundStyle(Color.accentColor)
                    Text("Zwei Ordner offen: zieh eine Datei auf den anderen Ordner in den Tabs – er öffnet sich, loslassen kopiert sie hinein. Oder Rechtsklick → „Nach … kopieren“.").font(.callout)
                    Button("OK") { hintDone = true }
                }
                .padding(.horizontal, 12).padding(.vertical, 8)
                .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 12))
            }
            if !top { bar(a: a, t1: t1, right: right, leftFolder: leftFolder, rightFolder: rightFolder) }
        }
        .padding(.horizontal, 16).padding(.bottom, top ? 6 : 10).padding(.top, top ? 6 : 4)
    }

    @ViewBuilder private func bar(a: Int, t1: MacTabs.Tab?, right: Bool, leftFolder: Int64?, rightFolder: Int64?) -> some View {
            HStack(spacing: 0) {
                chip("folder", tabs.title(tabs.tabs[0], isActive: a == 0), on: a == 0, named: true, help: "Deine Dateien (erster Tab)", target: 0, dropFolder: leftFolder) {
                    if a == 0 { if let s = library.folders.first(where: { $0.isSaved }) { library.selected = s; library.sidebarSel = [s.id] } } else { tabs.openFirst() }
                }
                Spacer(minLength: 10)
                Divider().frame(height: 18)
                Spacer(minLength: 10)
                if let t1, t1.mode == 0 {
                    chip("folder", tabs.title(t1, isActive: right), on: right, named: true, help: "Zweiter Ordner", target: 1, dropFolder: rightFolder) {
                        if right { if let s = library.folders.first(where: { $0.isSaved }) { library.selected = s; library.sidebarSel = [s.id] } } else { tabs.go(1) }
                    }
                } else {
                    chip("folder", "Zweiter Ordner", on: false, plus: true, help: "Einen zweiten Ordner daneben öffnen (⌘T)", target: nil) { tabs.openSecondFiles() }
                }
                Spacer(minLength: 10)
                chip("bubble.left.and.bubble.right", t1?.mode == 1 ? tabs.title(t1!, isActive: right) : "Chats", on: right && t1?.mode == 1, named: t1?.mode == 1, help: "Chats", target: t1 == nil ? nil : 1) {
                    if right && t1?.mode == 1 { chats.select(nil) } else { tabs.setMode(1) }
                }
                Spacer(minLength: 10)
                chip("dot.radiowaves.left.and.right", "Kanäle", on: right && t1?.mode == 2, named: t1?.mode == 2, help: "Kanäle", target: t1 == nil ? nil : 1) {
                    if !(right && t1?.mode == 2) { tabs.setMode(2) }
                }
                Spacer(minLength: 10)
                chip("play.rectangle", "YouTube", on: right && t1?.mode == 3, named: t1?.mode == 3, help: "YouTube", target: t1 == nil ? nil : 1) {
                    if !(right && t1?.mode == 3) { tabs.setMode(3) }
                }
            }
            .padding(4)
            .frame(maxWidth: top ? 640 : 520)
            .background(.regularMaterial, in: Capsule())
            .overlay(Capsule().stroke(Color.primary.opacity(0.08)))
            .shadow(color: .black.opacity(0.12), radius: 6, y: 2)
    }
}


/// The tabs like in the Finder: a flat strip across the window, equally wide tabs separated by thin lines, the open one lighter.
/// The first tab is always your files; the second shows a second folder, Chats or Kanäle. "+" opens one of them in the second tab.
/// Files dragged onto a tab switch to it after a moment; dropped on a folder tab they are copied into that folder.
struct MacTabStrip: View {
    @ObservedObject var tabs = MacTabs.shared
    @ObservedObject var library: Library
    @ObservedObject var chats = ChatsModel.shared
    @AppStorage("telefiles.hintDragTabs") private var hintDone = false
    @State private var hover: Int?
    @State private var hoverClose = false

    private func tab(_ i: Int) -> some View {
        let on = tabs.active == i
        let t = tabs.tabs[i]
        let folderId = on ? library.selected?.id : t.folder
        return HStack(spacing: 6) {
            if i == 1 {
                Button { tabs.close(1) } label: { Image(systemName: "xmark").font(.system(size: 11, weight: .bold)) }
                    .buttonStyle(.plain).foregroundStyle(.secondary).opacity(hoverClose || on ? 1 : 0).help("Tab schließen").accessibilityLabel("Tab schließen")
                    .frame(width: 16)
            }
            Spacer(minLength: 0)
            Text(tabs.title(t, isActive: on)).lineLimit(1).truncationMode(.middle).font(.system(size: 13))
                .foregroundStyle(on ? Color.primary : Color.primary.opacity(0.85))
            Spacer(minLength: 0)
            if i == 1 { Spacer().frame(width: 16) }
        }
        .padding(.horizontal, 8)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        // like the Finder: the open tab has the window's own colour, the others are a shade darker
        // (ignoresSafeAreaEdges: []: the colour stays in the tab and does not reach up under the toolbar)
        .background((on || tabs.splitActive) ? Color(nsColor: .windowBackgroundColor) : (hover == i ? Color.black.opacity(0.13) : Color.black.opacity(0.08)), ignoresSafeAreaEdges: [])
        .contentShape(Rectangle())
        .onTapGesture { if !on { tabs.go(i) } }
        .onHover { if i == 1 { hoverClose = $0 } }
        .onDrop(of: [.plainText, .fileURL, .telefilesDrag], isTargeted: Binding(get: { hover == i }, set: { inside in
            if inside { hover = i; Task { try? await Task.sleep(nanoseconds: 550_000_000); if hover == i && tabs.active != i { tabs.go(i) } } }
            else if hover == i { hover = nil }
        })) { providers in
            guard tabs.tabs[i].mode == 0, let id = folderId, let f = library.folders.first(where: { $0.id == id }) else { return false }
            return library.acceptDrop(providers, to: f)
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                ForEach(tabs.tabs.indices, id: \.self) { i in
                    tab(i)
                    Divider()
                }
                Menu {
                    Button("Zweiter Ordner (⌘T)") { tabs.openSecondFiles() }
                    Button("Chats") { tabs.setMode(1) }
                    Button("Kanäle") { tabs.setMode(2) }
                    Button("YouTube") { tabs.setMode(3) }
                } label: { Image(systemName: "plus").font(.system(size: 12)) }
                .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
                .frame(width: 30).frame(maxHeight: .infinity).background(Color.black.opacity(0.08), ignoresSafeAreaEdges: []).help("Zweiten Ordner, Chats oder Kanäle im zweiten Tab öffnen").accessibilityLabel("Zweiten Ordner, Chats oder Kanäle im zweiten Tab öffnen")
            }
            .frame(height: 28)
            .background(Color(nsColor: .windowBackgroundColor), ignoresSafeAreaEdges: [])
            .background(NoTitlebarLine())
            Divider()
            if !hintDone && tabs.tabs.count == 2 && tabs.tabs[1].mode == 0 {
                HStack(spacing: 8) {
                    Image(systemName: "rectangle.on.rectangle").foregroundStyle(Color.accentColor)
                    Text("Zwei Ordner offen: zieh eine Datei auf den anderen Tab – er öffnet sich, loslassen kopiert sie hinein. Oder Rechtsklick → „Nach … kopieren“.").font(.callout)
                    Spacer()
                    Button("OK") { hintDone = true }
                }
                .padding(.horizontal, 12).padding(.vertical, 6)
                .background(Color.accentColor.opacity(0.08))
                Divider()
            }
        }
    }
}

/// Like the Finder: the tabs join the toolbar without the line macOS draws under it (window and every split column).
struct NoTitlebarLine: NSViewRepresentable {
    final class V: NSView {
        override func viewDidMoveToWindow() { super.viewDidMoveToWindow(); apply(); DispatchQueue.main.async { self.apply() } }
        override func layout() { super.layout(); apply() }
        func apply() {
            guard let w = window else { return }
            if w.titlebarSeparatorStyle != .none { w.titlebarSeparatorStyle = .none }
            func walk(_ vc: NSViewController?) {
                guard let vc else { return }
                if let split = vc as? NSSplitViewController {
                    for item in split.splitViewItems where item.titlebarSeparatorStyle != .none { item.titlebarSeparatorStyle = .none }
                }
                vc.children.forEach(walk)
            }
            walk(w.contentViewController)
        }
    }
    func makeNSView(context: Context) -> V { V() }
    func updateNSView(_ v: V, context: Context) { v.apply() }
}
