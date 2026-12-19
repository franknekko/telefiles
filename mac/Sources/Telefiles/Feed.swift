import SwiftUI

/// The channels you follow (not your Telefiles folders) as one feed, newest first – like "Kanäle" on the phone.
/// By default only what you have not read yet: the list ends where the read posts begin, so there is no endless scrolling.
@MainActor
final class Feed: ObservableObject {
    static let shared = Feed()
    private final class Src { let chatId: Int64; let lastRead: Int64; var from: Int64 = 0; var done = false; var buf: [JSON] = []; var oldest: Int64 = .max
        init(_ c: Int64, _ r: Int64) { chatId = c; lastRead = r } }
    @Published var items: [Item] = []
    @Published var loading = false
    @Published var end = false
    @Published var unreadOnly = true
    @Published var unreadTotal: Int64 = 0
    @Published var unreadChannels = 0
    @Published var hidden: Set<Int64> = Set((UserDefaults.standard.array(forKey: "telefiles.feedHidden") as? [NSNumber] ?? []).map { $0.int64Value })
    private var srcs: [Src]?
    private var marked = Set<String>()

    private var lib: Library { Library.shared }
    func allChannels() -> [JSON] {
        lib.chats.values.filter { c in
            c.d("type")?.type == "chatTypeSupergroup" && (c.d("type")?["is_channel"] as? Bool ?? false)
                && !lib.isFolderChat(c) && c.s("title") != Library.settingsTitle && !c.a("positions").isEmpty
        }
    }
    func channels() -> [JSON] { allChannels().filter { !hidden.contains($0.i("id")) } }
    private func saveHidden() { UserDefaults.standard.set(hidden.map { NSNumber(value: $0) }, forKey: "telefiles.feedHidden") }
    func hide(_ chatId: Int64) { hidden.insert(chatId); saveHidden(); items.removeAll { $0.chatId == chatId } }
    func unhide(_ chatId: Int64) { hidden.remove(chatId); saveHidden(); reset() }
    func reset() { items = []; srcs = nil; end = false }
    func showAll(_ all: Bool) { if unreadOnly == !all { return }; unreadOnly = !all; reset(); Task { await more() } }

    private func fetch(_ s: Src) async {
        let r = await lib.client.call(["@type": "getChatHistory", "chat_id": s.chatId, "from_message_id": s.from, "offset": 0, "limit": 20, "only_local": false])
        let ms0 = r.a("messages")
        if r.type == "error" || ms0.isEmpty { s.done = true; return }
        let ms = unreadOnly ? ms0.filter { $0.i("id") > s.lastRead } : ms0
        if unreadOnly && ms.count < ms0.count { s.done = true }
        if ms.isEmpty { s.done = true; return }
        s.buf += ms; s.from = ms.last!.i("id"); s.oldest = ms.last!.i("date")
    }

    /// The next part: the newest posts of all channels merged by time (a channel is asked again only when its posts are needed).
    func more() async {
        if loading || end { return }
        loading = true; defer { loading = false }
        if srcs == nil {
            var total: Int64 = 0, chans = 0, list: [Src] = []
            for c in channels() {
                let fresh = await lib.client.call(["@type": "getChat", "chat_id": c.i("id")])
                let n = fresh.type == "error" ? 0 : fresh.i("unread_count")
                if n > 0 { total += n; chans += 1 }
                if unreadOnly { if n > 0 { list.append(Src(c.i("id"), fresh.i("last_read_inbox_message_id"))) } } else { list.append(Src(c.i("id"), 0)) }
            }
            unreadTotal = total; unreadChannels = chans; srcs = list
        }
        guard let list = srcs else { return }
        for s in list where s.from == 0 && !s.done { await fetch(s) }
        var out: [JSON] = []
        for _ in 0..<12 {
            let active = list.filter { !$0.done }
            let boundary = active.map(\.oldest).max() ?? .min
            let ready = list.flatMap { s in s.buf.filter { $0.i("date") >= boundary } }
            if ready.count >= 20 || active.isEmpty {
                out = ready
                let ids = Set(ready.map { "\($0.i("chat_id"))_\($0.i("id"))" })
                for s in list { s.buf.removeAll { ids.contains("\($0.i("chat_id"))_\($0.i("id"))") } }
                break
            }
            if let next = active.max(by: { $0.oldest < $1.oldest }) { await fetch(next) }
        }
        if list.allSatisfy({ $0.done && $0.buf.isEmpty }) { end = true }
        // an album is one post
        let sorted = out.sorted { ($0.i("date"), $0.i("id")) > ($1.i("date"), $1.i("id")) }
        var groups: [[JSON]] = []; var albums: [String: Int] = [:]
        for m in sorted {
            let a = m.i("media_album_id"), key = "\(m.i("chat_id"))_\(a)"
            if a != 0, let gi = albums[key] { groups[gi].append(m); continue }
            if a != 0 { albums[key] = groups.count }
            groups.append([m])
        }
        items += groups.map { g in Item.make(chatId: g[0].i("chat_id"), messages: g, originName: { [weak lib] in lib?.originName($0) }) }
    }

    // ---- kept up to date in the background: opening Kanäle shows the new posts at once
    /// New posts put on top while you were further down (the "↑ 5 neue Posts" bubble).
    @Published var arrived = 0
    private var bg: Task<Void, Never>?
    private var poke: Task<Void, Never>?
    func startBackground() {
        if bg != nil { return }
        bg = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 8_000_000_000)
            while !Task.isCancelled {
                guard let self else { return }
                if !Library.shared.expensiveNet { if self.items.isEmpty { if !self.loading { self.reset(); await self.more() } } else { await self.refreshNew() } }
                try? await Task.sleep(nanoseconds: 120_000_000_000)
            }
        }
    }
    func onNewMessage(_ m: JSON) {
        let cid = m.i("chat_id")
        guard !hidden.contains(cid), !lib.expensiveNet, channels().contains(where: { $0.i("id") == cid }) else { return }
        poke?.cancel()
        poke = Task { [weak self] in try? await Task.sleep(nanoseconds: 2_500_000_000); if !Task.isCancelled { await self?.refreshNew() } }
    }
    /// Puts posts that came after the newest one in the list on top (without reloading what is there).
    func refreshNew() async {
        if loading || items.isEmpty { return }
        loading = true; defer { loading = false }
        let have = Set(items.flatMap { it in it.messages.map { "\(it.chatId)_\($0.i("id"))" } })
        var newest: [Int64: Int64] = [:]
        for it in items { if let m = it.messages.map({ $0.i("id") }).max(), m > (newest[it.chatId] ?? 0) { newest[it.chatId] = m } }
        var fresh: [JSON] = []; var total: Int64 = 0; var chans = 0
        for c in channels() {
            let id = c.i("id")
            let chat = await lib.client.call(["@type": "getChat", "chat_id": id])
            if chat.type == "error" { continue }
            let n = chat.i("unread_count"); if n > 0 { total += n; chans += 1 }
            guard let last = chat.d("last_message")?.i("id") else { continue }
            let since = max(newest[id] ?? 0, unreadOnly ? chat.i("last_read_inbox_message_id") : 0)
            if last <= since || (newest[id] == nil && !unreadOnly) { continue }
            let r = await lib.client.call(["@type": "getChatHistory", "chat_id": id, "from_message_id": 0, "offset": 0, "limit": 20, "only_local": false])
            fresh += r.a("messages").filter { $0.i("id") > since && !have.contains("\(id)_\($0.i("id"))") }
        }
        unreadTotal = total; unreadChannels = chans
        if fresh.isEmpty { return }
        let sorted = fresh.sorted { ($0.i("date"), $0.i("id")) > ($1.i("date"), $1.i("id")) }
        var groups: [[JSON]] = []; var albums: [String: Int] = [:]
        for m in sorted {
            let a = m.i("media_album_id"), key = "\(m.i("chat_id"))_\(a)"
            if a != 0, let gi = albums[key] { groups[gi].append(m); continue }
            if a != 0 { albums[key] = groups.count }
            groups.append([m])
        }
        items.insert(contentsOf: groups.map { g in Item.make(chatId: g[0].i("chat_id"), messages: g.sorted { $0.i("id") < $1.i("id") }, originName: { [weak lib] in lib?.originName($0) }) }, at: 0)
        arrived += groups.count
    }

    /// On the screen for a moment = read (also in Telegram).
    func markRead(_ item: Item) {
        if marked.contains(item.id) { return }
        marked.insert(item.id)
        if unreadOnly { unreadTotal = max(0, unreadTotal - Int64(item.messages.count)) }
        Task { _ = await lib.client.call(["@type": "viewMessages", "chat_id": item.chatId, "message_ids": item.messages.map { $0.i("id") }, "force_read": true]) }
    }
    /// Every followed channel up to its newest post counts as read (here and in Telegram).
    func markAllRead() async {
        for c in channels() {
            let fresh = await lib.client.call(["@type": "getChat", "chat_id": c.i("id")])
            guard fresh.type != "error", fresh.i("unread_count") > 0, let last = fresh.d("last_message")?.i("id") else { continue }
            _ = await lib.client.call(["@type": "viewMessages", "chat_id": c.i("id"), "message_ids": [last], "force_read": true])
        }
        unreadTotal = 0; unreadChannels = 0
        reset(); await more()
    }
}

struct FeedView: View {
    @ObservedObject var library: Library
    @ObservedObject var feed = Feed.shared
    @State private var confirmAll = false
    @State private var showHidden = false
    @State private var atTop = true
    @ObservedObject var tr = Translate.shared

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                Picker("", selection: Binding(get: { feed.unreadOnly ? 0 : 1 }, set: { feed.showAll($0 == 1) })) {
                    Text(feed.unreadTotal > 0 ? "Neu · \(feed.unreadTotal)" : "Neu").tag(0)
                    Text("Alle").tag(1)
                }
                .pickerStyle(.segmented).fixedSize()
                Spacer()
                Button { confirmAll = true } label: { Label("Alle als gelesen", systemImage: "checkmark.circle") }.disabled(feed.unreadTotal == 0)
                Menu {
                    Button("Ausgeblendete Kanäle" + (feed.hidden.isEmpty ? "" : " (\(feed.hidden.count))")) { showHidden = true }
                    TranslateMenu()
                    Button("Aktualisieren") { feed.reset(); Task { await feed.more() } }
                } label: { Image(systemName: "ellipsis.circle") }.menuStyle(.borderlessButton).fixedSize()
            }
            .padding(.horizontal, 14).padding(.vertical, 8)
            Divider()
            ScrollViewReader { proxy in
            List {
                Color.clear.frame(height: 0).id("feedTop").onAppear { feed.arrived = 0; atTop = true }.onDisappear { atTop = false }
                ForEach(feed.items) { item in
                    FeedRow(library: library, item: item)
                        .contentShape(Rectangle())
                        .onTapGesture { library.postToShow = item }
                        .contextMenu {
                            Button("Öffnen") { library.postToShow = item }
                            Button("Kanal ausblenden") { feed.hide(item.chatId) }
                        }
                        .task(id: item.id) { try? await Task.sleep(nanoseconds: 1_500_000_000); feed.markRead(item) }
                        .onAppear { if item.id == feed.items.last?.id { Task { await feed.more() } } }
                }
                if feed.loading { HStack { Spacer(); ProgressView().controlSize(.small); Spacer() }.padding(8) }
                else if feed.unreadOnly && feed.end {
                    // the end of what is new: older ones only when you ask for them
                    VStack(spacing: 8) {
                        Image(systemName: "checkmark.circle.fill").font(.largeTitle).foregroundStyle(.green)
                        Text(feed.items.isEmpty ? "Nichts Neues in deinen Kanälen" : "Alles gelesen").font(.headline)
                        Button("Ältere Beiträge anzeigen") { feed.showAll(true) }
                    }.frame(maxWidth: .infinity).padding(24)
                } else if feed.items.isEmpty {
                    Text(feed.channels().isEmpty ? "Du folgst noch keinen Kanälen." : "Keine Beiträge").foregroundStyle(.secondary).padding(24)
                }
            }
            .listStyle(.inset)
            // new posts came in on top while you read further down: a bubble like in Telegram, a click goes up to them
            .overlay(alignment: .top) {
                if feed.arrived > 0 && !atTop {
                    Button { withAnimation { proxy.scrollTo("feedTop", anchor: .top) }; feed.arrived = 0 } label: {
                        Label(feed.arrived == 1 ? "1 neuer Post" : "\(feed.arrived) neue Posts", systemImage: "arrow.up")
                            .padding(.horizontal, 14).padding(.vertical, 7).background(Color.accentColor, in: Capsule()).foregroundStyle(.white)
                    }.buttonStyle(.plain).padding(.top, 10).transition(.move(edge: .top).combined(with: .opacity))
                }
            }
            }
        }
        .task { if feed.items.isEmpty && !feed.end { await feed.more() } else { await feed.refreshNew() } }
        .alert("Alles als gelesen markieren?", isPresented: $confirmAll) {
            Button("Abbrechen", role: .cancel) {}
            Button("Als gelesen markieren") { Task { await feed.markAllRead() } }
        } message: { Text("\(feed.unreadTotal) neue Beiträge in \(feed.unreadChannels) \(feed.unreadChannels == 1 ? "Kanal" : "Kanälen") gelten danach als gelesen – auch in Telegram.") }
        .sheet(isPresented: $showHidden) {
            VStack(alignment: .leading, spacing: 10) {
                Text("Ausgeblendete Kanäle").font(.title3.bold())
                let list = feed.allChannels().filter { feed.hidden.contains($0.i("id")) }
                if list.isEmpty { Text("Keine.").foregroundStyle(.secondary) }
                ForEach(list, id: \.self.idKey) { c in
                    HStack { Text(c.s("title") ?? "Kanal").lineLimit(1); Spacer(); Button("Einblenden") { feed.unhide(c.i("id")); Task { await feed.more() } } }
                }
                HStack { Spacer(); Button("Fertig") { showHidden = false }.keyboardShortcut(.defaultAction) }
            }
            .padding(20).frame(width: 420)
        }
    }
}

private extension Dictionary where Key == String, Value == Any {
    var idKey: Int64 { (self["id"] as? NSNumber)?.int64Value ?? 0 }
}

/// One post: a small picture when it has one, two lines of its text, the channel and time.
struct FeedRow: View {
    @ObservedObject var library: Library
    let item: Item
    @ObservedObject var tr = Translate.shared
    @State private var translated: String?
    @State private var original = false
    @State private var hs: (h: Double, s: Double)?
    @Environment(\.colorScheme) private var scheme

    /// The colour that shows most in the picture (same idea as the post page), as hue and saturation.
    private func dominantHue() async {
        guard hs == nil, let fid = item.thumbFileId ?? item.mainFileId, item.symbol == "photo" || item.stream?.isVideo == true || item.thumbFileId != nil,
              let path = await library.path(forFile: fid), let img = NSImage(contentsOfFile: path),
              let cg = img.cgImage(forProposedRect: nil, context: nil, hints: nil) else { return }
        var big = [UInt8](repeating: 0, count: 32 * 32 * 4)
        let c2 = CGContext(data: &big, width: 32, height: 32, bitsPerComponent: 8, bytesPerRow: 32 * 4, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        c2?.interpolationQuality = .medium
        c2?.draw(cg, in: CGRect(x: 0, y: 0, width: 32, height: 32))
        var w = [Double](repeating: 0, count: 36), sS = w, hS = w
        for i in 0..<(32 * 32) {
            let n = NSColor(red: CGFloat(big[i * 4]) / 255, green: CGFloat(big[i * 4 + 1]) / 255, blue: CGFloat(big[i * 4 + 2]) / 255, alpha: 1)
            let h = Double(n.hueComponent), sa = Double(n.saturationComponent), v = Double(n.brightnessComponent)
            if v < 0.15 || sa < 0.12 { continue }
            let wt = sa * sa * v, b = min(35, Int(h * 36))
            w[b] += wt; sS[b] += sa * wt; hS[b] += h * wt
        }
        var best = 0, bw = 0.0
        for b in 0..<36 { let v = w[(b + 35) % 36] * 0.5 + w[b] + w[(b + 1) % 36] * 0.5; if v > bw { bw = v; best = b } }
        hs = (bw < 0.8 || w[best] <= 0) ? nil : (hS[best] / w[best], min(0.2, max(0.06, sS[best] / w[best] * 0.5)))
    }
    private var tint: Color? {
        guard let p = hs else { return nil }
        return scheme == .dark ? Color(hue: p.h, saturation: min(0.28, p.s * 0.9), brightness: 0.17) : Color(hue: p.h, saturation: p.s, brightness: 0.96)
    }

    var body: some View {
        let chat = library.chats[item.chatId]
        HStack(alignment: .top, spacing: 12) {
            if item.thumbFileId != nil || item.mainFileId != nil && (item.symbol == "photo" || item.stream?.isVideo == true) {
                RowIcon(library: library, row: Row.from(item)).frame(width: 44, height: 44)
            }
            VStack(alignment: .leading, spacing: 3) {
                let shown = (translated != nil && !original) ? translated! : item.text
                Text(shown.isEmpty ? item.title : shown.replacingOccurrences(of: "\n", with: " ")).lineLimit(2)
                if translated != nil {
                    Button(original ? "Übersetzung zeigen (\(Translate.name(tr.target)))" : "Übersetzt aus \(Translate.fromName(Translate.detect(item.text) ?? "")) · Original") { original.toggle() }
                        .buttonStyle(.link).font(.caption)
                }
                Text("\(chat?.s("title") ?? "Kanal") · \(item.date.formatted(date: .abbreviated, time: .shortened))").font(.caption).foregroundStyle(.secondary).lineLimit(1)
            }
        }
        .padding(.vertical, 4)
        .task(id: item.id) { await dominantHue() }
        .listRowBackground(tint)
        .task(id: "\(item.id)|\(tr.target)|\(tr.from.sorted().joined())") { translated = tr.cached(item); if translated == nil { translated = await tr.of(item, text: item.text) } }
    }
}
