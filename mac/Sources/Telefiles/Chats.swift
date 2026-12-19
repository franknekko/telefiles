import SwiftUI
import UniformTypeIdentifiers

/// Your Telegram chats (people, groups, channels that are not Telefiles folders) – like "Chats" on the phone:
/// the files of a chat by kind (a file opens in place with the messages around it), or its messages; search inside a chat;
/// files can be opened, downloaded, copied or dragged into a folder; files dropped on a chat are sent there.
@MainActor
final class ChatsModel: ObservableObject {
    static let shared = ChatsModel()
    @Published var open: Int64?
    @Published var query = "" { didSet { if query != oldValue { searchEverywhere() } } }      // chat list (and files in all chats)
    @Published var everywhere: [Item] = []
    private var everywhereTask: Task<Void, Never>?
    /// From 3 letters on: files in all your chats whose name or text matches (like "Chats und Dateien suchen" on the phone).
    private func searchEverywhere() {
        everywhereTask?.cancel()
        let q = query.trimmingCharacters(in: .whitespaces)
        if q.count < 3 { everywhere = []; return }
        everywhereTask = Task {
            try? await Task.sleep(nanoseconds: 450_000_000)
            if Task.isCancelled { return }
            var out: [Item] = []
            for f in ["searchMessagesFilterDocument", "searchMessagesFilterAudio", "searchMessagesFilterVideo"] {
                let r = await lib.client.call(["@type": "searchMessages", "query": q, "offset": "", "limit": 40, "filter": ["@type": f] as JSON, "min_date": 0, "max_date": 0])
                for m in r.a("messages") {
                    guard let c = lib.chats[m.i("chat_id")], !lib.isFolderChat(c), c.s("title") != Library.settingsTitle else { continue }
                    if out.contains(where: { $0.chatId == m.i("chat_id") && $0.messages.first?.i("id") == m.i("id") }) { continue }
                    out.append(Item.make(chatId: m.i("chat_id"), messages: [m], originName: { _ in nil }))
                }
            }
            if !Task.isCancelled && query.trimmingCharacters(in: .whitespaces) == q { everywhere = out.sorted { $0.date > $1.date } }
        }
    }
    @Published var search = ""                // inside the open chat
    @Published var showMessages = false
    @Published var filter = "all"
    @Published var files: [Item] = []
    @Published var messages: [JSON] = []
    @Published var found: [JSON] = []         // search hits in the messages
    @Published var loading = false
    @Published var more = true
    @Published var newerMore = false          // after a jump into the past: there are newer messages below
    @Published var focus: Int64?              // message to show and light up
    @Published var expanded: Int64?           // file opened in place
    @Published var around: [Int64: [JSON]] = [:]
    @Published var replies: [Int64: JSON] = [:]
    private var next: [String: Int64] = [:]
    private var lib: Library { Library.shared }

    static let filters: [(key: String, label: String)] = [("all", "Alle"), ("photos", "Bilder"), ("videos", "Videos"), ("docs", "Dokumente"), ("audio", "Audio"), ("links", "Links")]
    static let imageExt: Set<String> = ["jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "tif", "tiff", "svg", "dng", "cr2", "cr3", "nef", "arw", "raw", "psd"]
    static let videoExt: Set<String> = ["mp4", "mov", "m4v", "mkv", "avi", "webm", "3gp", "mts", "m2ts", "mxf", "wmv", "flv", "braw", "r3d"]
    static let audioExt: Set<String> = ["mp3", "wav", "m4a", "aac", "flac", "ogg", "oga", "opus", "aif", "aiff", "wma", "amr", "mid", "midi"]
    /** What a message really is (like on the phone): by its type, and for files sent "as file" by their file type. */
    static func kindOf(_ m: JSON) -> String {
        guard let c = m.d("content") else { return "docs" }
        switch c.type {
        case "messagePhoto": return "photos"
        case "messageVideo", "messageAnimation", "messageVideoNote": return "videos"
        case "messageAudio": return "audio"
        case "messageVoiceNote": return "voice"          // voice messages are not files: never in this list
        default: break
        }
        guard let d = c.d("document") else { return "docs" }
        let mime = d.s("mime_type") ?? "", ext = ((d.s("file_name") ?? "") as NSString).pathExtension.lowercased()
        if mime.hasPrefix("image/") || imageExt.contains(ext) { return "photos" }
        if mime.hasPrefix("video/") || videoExt.contains(ext) { return "videos" }
        if mime.hasPrefix("audio/") || audioExt.contains(ext) { return "audio" }
        return "docs"
    }
    /** Everything a file can be found by: its name, the title and artist of a song, the caption (accents and case ignored). */
    static func matches(_ m: JSON, _ q: String) -> Bool {
        guard let c = m.d("content") else { return false }
        var parts: [String] = []
        for k in ["document", "audio", "video", "animation"] { if let d = c.d(k) { parts += [d.s("file_name"), d.s("title"), d.s("performer")].compactMap { $0 } } }
        parts += [c.d("caption")?.s("text"), c.d("text")?.s("text")].compactMap { $0 }
        let t = SearchIndex.fold(parts.joined(separator: " "))
        let tokens = SearchIndex.fold(q).split(whereSeparator: { !$0.isLetter && !$0.isNumber })
        return !tokens.isEmpty && tokens.allSatisfy { t.contains($0) }
    }
    private func tdFilters(_ key: String) -> [String] {
        switch key {
        // pictures, videos and sounds sent "as file" are documents in Telegram: they are asked for here too and sorted by their kind
        case "photos": return ["searchMessagesFilterPhoto", "searchMessagesFilterDocument"]
        case "videos": return ["searchMessagesFilterVideo", "searchMessagesFilterAnimation", "searchMessagesFilterDocument"]
        case "docs": return ["searchMessagesFilterDocument"]
        case "audio": return ["searchMessagesFilterAudio", "searchMessagesFilterDocument"]
        case "links": return ["searchMessagesFilterUrl"]
        default: return ["searchMessagesFilterDocument", "searchMessagesFilterPhotoAndVideo", "searchMessagesFilterAudio"]
        }
    }

    func chats() -> [JSON] {
        let q = query.trimmingCharacters(in: .whitespaces)
        func order(_ c: JSON, _ list: String) -> Int64 { c.a("positions").first { $0.d("list")?.type == list }?.i("order") ?? 0 }
        return lib.chats.values.filter { c in
            let id = c.i("id")
            return !lib.isFolderChat(c) && id != lib.myUserId && c.s("title") != Library.settingsTitle && !c.a("positions").isEmpty
                && (q.isEmpty || (c.s("title") ?? "").localizedCaseInsensitiveContains(q))
        }.sorted { (order($0, "chatListMain"), order($0, "chatListArchive")) > (order($1, "chatListMain"), order($1, "chatListArchive")) }
    }

    private func clear() { files = []; messages = []; found = []; next = [:]; more = true; newerMore = false; expanded = nil }
    func select(_ id: Int64?) {
        if id == open { return }
        open = id; search = ""; focus = nil; clear()
        if id != nil { Task { await load() } }
    }
    func setFilter(_ k: String) { filter = k; files = []; next = [:]; more = true; expanded = nil; Task { await load() } }
    func setMessages(_ on: Bool) { showMessages = on; Task { await load() } }
    func setSearch(_ q: String) { search = q; files = []; found = []; next = [:]; more = true; expanded = nil; Task { try? await Task.sleep(nanoseconds: 350_000_000); while loading { try? await Task.sleep(nanoseconds: 100_000_000) }; if search == q { files = []; next = [:]; more = true; await load() } } }

    /// Shows a message in the conversation (from a file, a search hit or a quote), lit up for a moment.
    func jump(to mid: Int64) {
        guard let chat = open else { return }
        showMessages = true; search = ""; found = []; focus = mid
        Task {
            if !messages.contains(where: { $0.i("id") == mid }) {
                let r = await lib.client.call(["@type": "getChatHistory", "chat_id": chat, "from_message_id": mid, "offset": -20, "limit": 40, "only_local": false])
                messages = r.a("messages").sorted { $0.i("id") < $1.i("id") }
                more = true
                newerMore = (messages.last?.i("id") ?? 0) < (lib.chats[chat]?.d("last_message")?.i("id") ?? 0)
            }
            try? await Task.sleep(nanoseconds: 2_500_000_000)
            if focus == mid { focus = nil }
        }
    }

    /// The next part of the files, messages or search hits of the open chat.
    func load() async {
        guard let chat = open, !loading else { return }
        loading = true; defer { loading = false }
        let q = search.trimmingCharacters(in: .whitespaces)
        if showMessages {
            if !q.isEmpty {
                let r = await lib.client.call(["@type": "searchChatMessages", "chat_id": chat, "query": q, "from_message_id": found.last?.i("id") ?? 0, "offset": 0, "limit": 50])
                let ms = r.a("messages").filter { m in !found.contains { $0.i("id") == m.i("id") } }
                found += ms; more = !ms.isEmpty
                return
            }
            let from = messages.first?.i("id") ?? 0
            let r = await lib.client.call(["@type": "getChatHistory", "chat_id": chat, "from_message_id": from, "offset": 0, "limit": 50, "only_local": false])
            let ms = r.a("messages").filter { m in !messages.contains { $0.i("id") == m.i("id") } }
            if ms.isEmpty { more = false; return }
            messages = ms.sorted { $0.i("id") < $1.i("id") } + messages
            return
        }
        var got: [JSON] = []
        // searching: Telegram's own search misses file names (e.g. "eldorado" in "Eldorado6.mp3") – the files are read and compared here
        for _ in 0..<(q.isEmpty ? 1 : 40) {
        for f in tdFilters(filter) where next[f] != -1 {
            let r = await lib.client.call(["@type": "searchChatMessages", "chat_id": chat, "query": "", "from_message_id": next[f] ?? 0,
                                           "offset": 0, "limit": 50, "filter": ["@type": f] as JSON])
            let ms = q.isEmpty ? r.a("messages") : r.a("messages").filter { Self.matches($0, q) }
            got += ["photos", "videos", "docs", "audio"].contains(filter) ? ms.filter { Self.kindOf($0) == filter } : ms.filter { Self.kindOf($0) != "voice" }
            next[f] = r.a("messages").isEmpty || r.type == "error" ? -1 : r.a("messages").last!.i("id")
        }
        if q.isEmpty || got.count >= 15 || !tdFilters(filter).contains(where: { next[$0] != -1 }) { break }
        }
        let have = Set(files.flatMap { $0.messages.map { $0.i("id") } })
        var seen = Set<Int64>()
        let new = got.filter { !have.contains($0.i("id")) && seen.insert($0.i("id")).inserted }.sorted { $0.i("id") > $1.i("id") }
        files += new.map { Item.make(chatId: chat, messages: [$0], originName: { [weak lib] in lib?.originName($0) }) }
        more = tdFilters(filter).contains { next[$0] != -1 }
    }

    /// A photo or video without a name: the message of the same person right next to it is its name (like on the phone).
    @Published var names: [Int64: String] = [:]
    private var asked = Set<Int64>()
    func loadName(_ m: JSON) async {
        let id = m.i("id"), chat = m.i("chat_id")
        guard !asked.contains(id) else { return }
        asked.insert(id)
        let r = await lib.client.call(["@type": "getChatHistory", "chat_id": chat, "from_message_id": id, "offset": -4, "limit": 9, "only_local": false])
        let ms = r.a("messages").sorted { $0.i("id") < $1.i("id") }
        guard let i = ms.firstIndex(where: { $0.i("id") == id }) else { return }
        func sender(_ x: JSON) -> String { let s = x.d("sender_id"); return "\(s?.type ?? "")\(s?.i("user_id") ?? 0)\(s?.i("chat_id") ?? 0)" }
        func text(_ x: JSON) -> String? {
            let c = x.d("content"); let t = c?.d("text")?.s("text") ?? c?.d("caption")?.s("text")
            return t?.split(separator: "\n").map { $0.trimmingCharacters(in: .whitespaces) }.first { !$0.isEmpty }
        }
        let me = sender(ms[i])
        func walk(_ range: [Int]) -> String? { for k in range { if sender(ms[k]) != me { return nil }; if let t = text(ms[k]) { return t } }; return nil }
        if let t = walk(Array((0..<i).reversed())) ?? walk(Array((i + 1)..<ms.count)) { names[id] = t }
    }

    /// Newer messages after a jump into the past.
    func loadNewer() async {
        guard let chat = open, let last = messages.last?.i("id"), !loading else { return }
        loading = true; defer { loading = false }
        let r = await lib.client.call(["@type": "getChatHistory", "chat_id": chat, "from_message_id": last, "offset": -49, "limit": 50, "only_local": false])
        let ms = r.a("messages").filter { m in m.i("id") > last }
        messages += ms.sorted { $0.i("id") < $1.i("id") }
        newerMore = !ms.isEmpty && (messages.last?.i("id") ?? 0) < (lib.chats[chat]?.d("last_message")?.i("id") ?? 0)
    }

    /// The two messages before and after a file (oldest at the top), for opening it in place.
    func loadAround(_ m: JSON) async {
        let mid = m.i("id")
        if around[mid] != nil { return }
        let r = await lib.client.call(["@type": "getChatHistory", "chat_id": m.i("chat_id"), "from_message_id": mid, "offset": -3, "limit": 6, "only_local": false])
        around[mid] = r.a("messages").sorted { $0.i("id") < $1.i("id") }
    }

    /// The message a quote points to (loaded once).
    func loadReply(_ m: JSON) async {
        let mid = m.i("id")
        guard replies[mid] == nil, let rt = m.d("reply_to"), rt.type == "messageReplyToMessage" else { return }
        let r = await lib.client.call(["@type": "getRepliedMessage", "chat_id": m.i("chat_id"), "message_id": mid])
        if r.type == "message" { replies[mid] = r }
    }

    /// Copies files of a chat into one of your folders (the originals stay in the chat).
    func copy(_ items: [Item], to folder: Int64) async {
        for it in items {
            let r = await lib.client.call(["@type": "forwardMessages", "chat_id": folder, "from_chat_id": it.chatId,
                                           "message_ids": it.messages.map { $0.i("id") }, "send_copy": true, "remove_caption": false])
            if r.type == "error" { lib.error = "Kopieren nicht möglich: \(r.s("message") ?? "")"; return }
        }
    }

    /// Files dropped on a chat: asked once (with an optional message), then sent there.
    func send(urls: [URL], tags: [String], to chat: JSON) {
        let a = NSAlert()
        let n = urls.count + tags.reduce(0) { $0 + max(1, $1.split(separator: ",").count) }
        a.messageText = "An „\(chat.s("title") ?? "Chat")“ senden?"
        a.informativeText = n == 1 ? (urls.first?.lastPathComponent ?? "1 Datei") : "\(n) Dateien"
        let field = NSTextField(frame: NSRect(x: 0, y: 0, width: 300, height: 24)); field.placeholderString = "Nachricht hinzufügen (optional)"
        a.accessoryView = field
        a.addButton(withTitle: "Senden"); a.addButton(withTitle: "Abbrechen")
        guard a.runModal() == .alertFirstButtonReturn else { return }
        let id = chat.i("id"), text = field.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
        Task {
            if !text.isEmpty { _ = await lib.client.call(["@type": "sendMessage", "chat_id": id, "input_message_content": ["@type": "inputMessageText", "text": ["@type": "formattedText", "text": text] as JSON] as JSON]) }
            for t in tags {
                if t.hasPrefix("tfitems:") {          // files of a folder
                    let rows = Set(t.dropFirst(8).split(separator: ",").map(String.init))
                    for it in lib.items where rows.contains("i\(it.id)") {
                        _ = await lib.client.call(["@type": "forwardMessages", "chat_id": id, "from_chat_id": it.chatId, "message_ids": it.messages.map { $0.i("id") }, "send_copy": true])
                    }
                } else if t.hasPrefix("tfcopy:") {    // files of another chat
                    let p = t.split(separator: ":")
                    if p.count == 3, let from = Int64(p[1]) {
                        _ = await lib.client.call(["@type": "forwardMessages", "chat_id": id, "from_chat_id": from, "message_ids": p[2].split(separator: ",").compactMap { Int64($0) }, "send_copy": true])
                    }
                }
            }
            if !urls.isEmpty { await lib.upload(urls: urls, to: Folder(id: id, title: chat.s("title") ?? "Chat")) }
            if open == id { messages = []; files = []; next = [:]; more = true; await load() }
        }
    }
}

struct ChatsView: View {
    @ObservedObject var library: Library
    @ObservedObject var model = ChatsModel.shared

    var body: some View {
        HSplitView {
            VStack(spacing: 0) {
                TextField("Chats und Dateien suchen", text: $model.query).textFieldStyle(.roundedBorder).padding(10)
                List(selection: Binding(get: { model.open }, set: { model.select($0) })) {
                    ForEach(model.chats(), id: \.chatKey) { c in ChatListRow(library: library, model: model, chat: c).tag(c.i("id") as Int64?) }
                    if !model.everywhere.isEmpty {
                        Section("Dateien in allen Chats") {
                            ForEach(model.everywhere) { it in
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(it.fileName ?? it.title).lineLimit(1)
                                    Text("\(library.chats[it.chatId]?.s("title") ?? "Chat") · \(it.date.formatted(date: .abbreviated, time: .omitted))").font(.caption).foregroundStyle(.secondary).lineLimit(1)
                                }
                                .contentShape(Rectangle())
                                .onTapGesture(count: 2) { library.open(it) }
                                .onTapGesture { model.select(it.chatId); if let mid = it.messages.first?.i("id") { model.jump(to: mid) } }
                                .itemProvider { library.dragProvider(tag: "tfcopy:\(it.chatId):\(it.messages.first?.i("id") ?? 0)", name: it.fileName ?? it.title, isDirectory: false, item: it) }
                            }
                        }
                    }
                }
                .listStyle(.sidebar)
            }
            .frame(minWidth: 220, idealWidth: 260, maxWidth: 360)
            Group {
                if let id = model.open, let chat = library.chats[id] { ChatDetail(library: library, model: model, chat: chat) }
                else { Text("Wähle links einen Chat.").foregroundStyle(.secondary).frame(maxWidth: .infinity, maxHeight: .infinity) }
            }
            .frame(minWidth: 380, maxWidth: .infinity, maxHeight: .infinity)
        }
    }
}

/// A chat in the list; files (from the Finder or from Telefiles) dropped on it are sent there.
struct ChatListRow: View {
    @ObservedObject var library: Library
    @ObservedObject var model: ChatsModel
    let chat: JSON
    @State private var targeted = false
    var body: some View {
        HStack(spacing: 10) {
            ChatAvatar(library: library, chat: chat, size: 30)
            Text(chat.s("title") ?? "Chat").lineLimit(1)
            Spacer(minLength: 0)
        }
        .padding(.vertical, 2)
        .background(RoundedRectangle(cornerRadius: 6).fill(Color.accentColor.opacity(targeted ? 0.3 : 0)))
        .contextMenu {
            if Direct.canChatDirect(chat) {
                let id = chat.i("id")
                if Direct.shared.chatDirectOn(id) { Button("Direkt senden ausschalten") { Task { await Direct.shared.setChatDirect(id, on: false) } } }
                else { Button("Direkt senden einschalten …") { askDirect(id) } }
            }
        }
        .onDrop(of: [.fileURL, .plainText, .telefilesDrag], isTargeted: $targeted) { providers in
            Task { @MainActor in
                var urls: [URL] = [], tags: [String] = []
                for p in providers {
                    // our own rows first: their tag (they are forwarded, not uploaded again)
                    if p.hasItemConformingToTypeIdentifier(Library.dragTagType), let d = try? await p.loadItem(forTypeIdentifier: Library.dragTagType) as? Data, let s = String(data: d, encoding: .utf8) { tags.append(s); continue }
                    if p.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier), let u = try? await p.loadItem(forTypeIdentifier: UTType.fileURL.identifier) as? Data, let url = URL(dataRepresentation: u, relativeTo: nil) { urls.append(url) }
                    else if let d = try? await p.loadItem(forTypeIdentifier: UTType.plainText.identifier) as? Data, let s = String(data: d, encoding: .utf8) { tags.append(s) }
                }
                if !urls.isEmpty || !tags.isEmpty { model.send(urls: urls, tags: tags, to: chat) }
            }
            return true
        }
    }
}

/// Switching on direct sending in a chat: what it does, and that the other person sees one message in Telegram.
@MainActor private func askDirect(_ chat: Int64) {
    let a = NSAlert()
    a.messageText = "Direkt senden einschalten?"
    a.informativeText = "Dateien aus diesem Chat gehen dann direkt von Gerät zu Gerät, wenn ihr beide Telefiles habt und im selben WLAN seid – viel schneller als über Telegram. Dafür kommt eine Nachricht mit einem Schlüssel in den Chat. In Telefiles ist sie unsichtbar, in der normalen Telegram-App sieht die andere Person sie einmal."
    a.addButton(withTitle: "Einschalten"); a.addButton(withTitle: "Abbrechen")
    if a.runModal() == .alertFirstButtonReturn { Task { await Direct.shared.setChatDirect(chat, on: true) } }
}

private extension Dictionary where Key == String, Value == Any {
    var chatKey: Int64 { (self["id"] as? NSNumber)?.int64Value ?? 0 }
    var msgKey: Int64 { (self["id"] as? NSNumber)?.int64Value ?? 0 }
}

struct ChatAvatar: View {
    @ObservedObject var library: Library
    let chat: JSON
    var size: CGFloat = 30
    @State private var img: NSImage?
    var body: some View {
        ZStack {
            Circle().fill(Color.accentColor.opacity(0.25))
            if let img { Image(nsImage: img).resizable().scaledToFill() }
            else { Text(String((chat.s("title") ?? "?").prefix(1)).uppercased()).font(.system(size: size * 0.45, weight: .semibold)) }
        }
        .frame(width: size, height: size).clipShape(Circle())
        .task(id: chat.i("id")) {
            if let fid = chat.d("photo")?.d("small")?.i("id"), fid > 0, let p = await library.path(forFile: Int(fid)) { img = NSImage(contentsOfFile: p) }
        }
    }
}

struct ChatDetail: View {
    @ObservedObject var library: Library
    @ObservedObject var model: ChatsModel
    let chat: JSON
    @State private var picked = Set<String>()
    @State private var openPiles = Set<String>()

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                ChatAvatar(library: library, chat: chat, size: 28)
                Text(chat.s("title") ?? "Chat").font(.headline).lineLimit(1)
                Spacer()
                Picker("", selection: Binding(get: { model.showMessages }, set: { model.setMessages($0) })) { Text("Dateien").tag(false); Text("Nachrichten").tag(true) }
                    .pickerStyle(.segmented).fixedSize()
            }
            .padding(10)
            HStack {
                Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                TextField(model.showMessages ? "Nachrichten in diesem Chat suchen" : "Dateien in diesem Chat suchen", text: Binding(get: { model.search }, set: { model.setSearch($0) }))
                    .textFieldStyle(.plain)
                if !model.search.isEmpty { Button { model.setSearch("") } label: { Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary) }.buttonStyle(.plain) }
            }
            .padding(7).background(Color.primary.opacity(0.06), in: RoundedRectangle(cornerRadius: 8)).padding(.horizontal, 10).padding(.bottom, 8)
            if !model.showMessages {
                Picker("", selection: Binding(get: { model.filter }, set: { model.setFilter($0) })) { ForEach(ChatsModel.filters, id: \.key) { Text($0.label).tag($0.key) } }
                    .pickerStyle(.segmented).labelsHidden().padding(.horizontal, 10).padding(.bottom, 8)
            }
            Divider()
            if model.showMessages {
                VStack(spacing: 0) {
                    ChatMessages(library: library, model: model)
                    if model.search.trimmingCharacters(in: .whitespaces).isEmpty { Divider(); MessageInputBar(library: library, chatId: chat.i("id")) }
                }
                .environment(\.openURL, OpenURLAction { url in
                    if url.scheme == "telefiles-tag" { model.setSearch(url.absoluteString.dropFirst("telefiles-tag:".count).removingPercentEncoding ?? ""); return .handled }
                    return .systemAction
                })
                .sheet(item: Binding(get: { ChatCompose.shared.forwarding.map { ForwardItem(m: $0) } }, set: { if $0 == nil { ChatCompose.shared.forwarding = nil } })) { fi in ForwardSheet(library: library, model: model, message: fi.m) }
            } else { files }
        }
    }

    private var files: some View {
        // runs of files whose names differ only in a number become one row (like in the folders)
        let rows = FileRuns.group(model.files.map { Row.from($0) })
        return List(selection: $picked) {
            ForEach(rows) { r in
                if let kids = r.children {
                    // a pile: the arrow sits in the middle of the row (a DisclosureGroup puts it at the first line)
                    let open = openPiles.contains(r.id)
                    HStack(spacing: 8) {
                        Image(systemName: "chevron.right").font(.system(size: 11, weight: .semibold)).foregroundStyle(.secondary)
                            .rotationEffect(.degrees(open ? 90 : 0)).frame(width: 12)
                        RowIcon(library: library, row: r).frame(width: 34, height: 34)
                        VStack(alignment: .leading, spacing: 2) { Text(r.name).lineLimit(1); Text(r.kind).font(.caption).foregroundStyle(.secondary) }
                        Spacer()
                    }
                    .contentShape(Rectangle())
                    .onTapGesture { withAnimation(.easeOut(duration: 0.15)) { if open { openPiles.remove(r.id) } else { openPiles.insert(r.id) } } }
                    if open { ForEach(kids) { k in if let it = k.item { fileRow(it).padding(.leading, 20) } } }
                } else if let it = r.item { fileRow(it) }
            }
            if model.loading { HStack { Spacer(); ProgressView().controlSize(.small); Spacer() } }
            else if model.files.isEmpty && !model.more { Text("Keine Dateien gefunden").foregroundStyle(.secondary) }
        }
        // right click on the picked rows: the menu works on all of them (download all, copy, open …); an empty menu here hid the one of the rows
        .contextMenu(forSelectionType: String.self) { ids in
            let picked: [Item] = rows.flatMap { r -> [Item] in
                if let kids = r.children { return ids.contains(r.id) ? kids.compactMap { $0.item } : kids.compactMap { $0.item }.filter { ids.contains($0.id) } }
                if let it = r.item, ids.contains(it.id) || ids.contains(r.id) { return [it] }
                return []
            }
            if !picked.isEmpty { menu(for: picked) }
        } primaryAction: { ids in
            if let it = model.files.first(where: { ids.contains($0.id) }) { library.open(it) }
        }
        // space: audio plays in the player at the bottom (again: pause / play), like a double click
        // the preview follows when the arrow keys move the selection in the list itself
        .onChange(of: picked) { _, new in
            guard QuickLook.shared.isVisible, library.previewNavigator != nil, new.count == 1, let it = model.files.first(where: { new.contains($0.id) }) else { return }
            library.quickLook([it], toggle: false)
        }
        .onKeyPress(.space) {
            let sel = model.files.filter { picked.contains($0.id) }
            if sel.count == 1, let st = sel[0].stream, !st.isVideo {
                if MacAudio.shared.current?.id == sel[0].id { MacAudio.shared.toggle() } else { library.open(sel[0]) }
                return .handled
            }
            if sel.isEmpty, MacAudio.shared.current != nil { MacAudio.shared.toggle(); return .handled }
            if sel.count == 1, sel[0].stream?.isVideo == true { library.open(sel[0]); return .handled }    // a video: the player
            if !sel.isEmpty {                                                                              // pictures, documents: Quick Look
                // the arrow keys in Quick Look step through this chat's files (not the folder behind)
                let files = model.files, pick = $picked
                library.previewNavigator = { d in
                    guard !files.isEmpty else { return }
                    let cur = files.firstIndex { pick.wrappedValue.contains($0.id) } ?? (d > 0 ? -1 : files.count)
                    let n = max(0, min(files.count - 1, cur + d))
                    pick.wrappedValue = [files[n].id]
                    Library.shared.quickLook([files[n]], toggle: false)
                }
                library.quickLook(sel); return .handled
            }
            return .ignored
        }
    }

    @ViewBuilder private func fileRow(_ it: Item) -> some View {
        let m = it.messages[0]
        let open = model.expanded == m.i("id")
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 10) {
                RowIcon(library: library, row: Row.from(it)).frame(width: 34, height: 34)
                VStack(alignment: .leading, spacing: 2) {
                    // "Foto" / "Video" without a name: the message next to it is the name, "Foto" goes into the second line
                    let generic = ["Foto", "Video", "Audio", "Datei"].contains(it.fileName ?? it.title)
                    let nice = generic ? model.names[m.i("id")] : nil
                    Text(nice ?? it.fileName ?? it.title).lineLimit(1)
                    Text([nice != nil ? (it.fileName ?? it.title) : nil, it.size > 0 ? ByteCountFormatter.string(fromByteCount: it.size, countStyle: .file) : nil, it.date.formatted(date: .abbreviated, time: .shortened),
                          m["is_outgoing"] as? Bool == true ? "von dir" : nil].compactMap { $0 }.joined(separator: " · "))
                        .font(.caption).foregroundStyle(.secondary).lineLimit(1)
                }
                Spacer()
                // open in place: the messages before and after the file
                Button { withAnimation(.easeOut(duration: 0.15)) { model.expanded = open ? nil : m.i("id") }; Task { await model.loadAround(m) } } label: {
                    Image(systemName: open ? "chevron.up.chevron.down" : "arrow.up.and.down.text.horizontal")
                }.buttonStyle(.borderless).focusable(false).help(open ? "Zuklappen" : "Die Nachrichten drumherum zeigen")   // (space must not open it)
            }
            if open {
                VStack(spacing: 4) {
                    if let ms = model.around[m.i("id")] {
                        ForEach(ms, id: \.msgKey) { x in MessageBubble(library: library, model: model, m: x, highlight: x.i("id") == m.i("id")) }
                    } else { ProgressView().controlSize(.small) }
                    HStack { Spacer(); Button("Im Chat zeigen") { model.jump(to: m.i("id")) }.buttonStyle(.link) }
                }
                .padding(8).background(Color.primary.opacity(0.04), in: RoundedRectangle(cornerRadius: 10))
            }
        }
        .tag(it.id)
        // (itemProvider, not onDrag: a drag handler on a list row takes the first click, the row was then only picked on the second)
        .itemProvider { library.dragProvider(tag: "tfcopy:\(it.chatId):\(m.i("id"))", name: it.fileName ?? it.title, isDirectory: false, item: it) }
        .onAppear { if it.id == model.files.last?.id, model.more { Task { await model.load() } } }
        .task(id: m.i("id")) { if ["Foto", "Video", "Audio", "Datei"].contains(it.fileName ?? it.title) { await model.loadName(m) } }
    }

    @ViewBuilder private func menu(for items: [Item]) -> some View {
        Button(items.count == 1 ? "Öffnen" : "\(items.count) öffnen") { items.forEach { library.open($0) } }
        if items.count == 1 { Button("Im Chat zeigen") { model.jump(to: items[0].messages[0].i("id")) } }
        Button(items.count == 1 ? "Herunterladen" : "Alle \(items.count) herunterladen") { Task { await library.downloadItems(items) } }
        Menu("In Ordner kopieren") {
            ForEach(library.allFoldersForDialog, id: \.folder.id) { f in
                Button(f.path) { Task { await model.copy(items, to: f.folder.id) } }
            }
        }
    }
}

/// One message as a speech bubble (yours on the right): a quote it answers (click: jump there), a file in it (double click: open), text, time.
struct MessageBubble: View {
    @ObservedObject var library: Library
    @ObservedObject var model: ChatsModel
    let m: JSON
    var highlight = false
    @State private var askDelete = false
    var body: some View {
        // Telefiles' own hidden message (the direct transfer key of the chat)
        if m.d("content")?.type == "messageText" && Direct.isServiceText(m.d("content")?.d("text")?.s("text")) { EmptyView() } else { bubble }
    }
    @ViewBuilder private var bubble: some View {
        let mine = m["is_outgoing"] as? Bool == true
        let it = Item.make(chatId: m.i("chat_id"), messages: [m], originName: { _ in nil })
        HStack {
            if mine { Spacer(minLength: 60) }
            VStack(alignment: .leading, spacing: 4) {
                if let q = model.replies[m.i("id")] {
                    let qi = Item.make(chatId: q.i("chat_id"), messages: [q], originName: { _ in nil })
                    HStack(spacing: 6) {
                        Rectangle().fill(Color.accentColor).frame(width: 3)
                        Text(qi.text.isEmpty ? (qi.fileName ?? qi.title) : qi.text).lineLimit(2).font(.callout).foregroundStyle(.secondary)
                    }
                    .padding(4).background(Color.primary.opacity(0.06), in: RoundedRectangle(cornerRadius: 6))
                    .onTapGesture { model.jump(to: q.i("id")) }
                }
                if it.mainFileId != nil {
                    HStack(spacing: 8) {
                        RowIcon(library: library, row: Row.from(it)).frame(width: 30, height: 30)
                        Text(it.fileName ?? it.title).lineLimit(2)
                    }
                    .onTapGesture(count: 2) { library.open(it) }
                    .onDrag { library.dragProvider(tag: "tfcopy:\(it.chatId):\(m.i("id"))", name: it.fileName ?? it.title, isDirectory: false, item: it) }
                }
                if m.d("content")?.type == "messageSticker", let st = m.d("content")?.d("sticker") { StickerImage(library: library, sticker: st) }
                else if m.d("content")?.type == "messagePoll" { PollView(library: library, m: m) }
                else if !it.text.isEmpty { Text(ChatText.linked(it.text)).textSelection(.enabled) }
                ReactionsRow(library: library, m: m)
                Text(it.date.formatted(date: .omitted, time: .shortened)).font(.caption2).foregroundStyle(.secondary)
            }
            .padding(.horizontal, 12).padding(.vertical, 8)
            .background(highlight ? Color.yellow.opacity(0.3) : (mine ? Color(nsColor: NSColor(name: nil) { $0.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua ? NSColor(red: 0.169, green: 0.322, blue: 0.471, alpha: 1) : NSColor(red: 0.863, green: 0.922, blue: 0.980, alpha: 1) }) : Color(nsColor: NSColor(name: nil) { $0.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua ? NSColor(red: 0.094, green: 0.145, blue: 0.2, alpha: 1) : .white })), in: RoundedRectangle(cornerRadius: 14))
            .contextMenu {
                if mine, let ct = m.d("content")?.type, ct == "messageText" || m.d("content")?.d("caption") != nil || it.mainFileId != nil { Button("Bearbeiten") { ChatCompose.shared.editing = m } }
                Button("Antworten") { ChatCompose.shared.replyTo = m }
                Button("Weiterleiten …") { ChatCompose.shared.forwarding = m }
                let t = m.d("content")?.type == "messagePoll" ? ChatText.poll(m.d("content")?.d("poll")) : it.text
                if !t.isEmpty { Button("Text kopieren") { NSPasteboard.general.clearContents(); NSPasteboard.general.setString(t, forType: .string) } }
                if let saved = library.folders.first(where: \.isSaved) {
                    Button("In „Meine Dateien“ speichern") { Task { await model.copy([it], to: saved.id) } }
                }
                if m["can_be_deleted_for_all_users"] as? Bool == true || m["can_be_deleted_only_for_self"] as? Bool == true {
                    Divider()
                    Button("Löschen …", role: .destructive) { askDelete = true }
                }
                if m["is_pinned"] as? Bool == true {
                    Button("Pin lösen") { Task { let r = await library.client.call(["@type": "unpinChatMessage", "chat_id": m.i("chat_id"), "message_id": m.i("id")]); if r.type == "error" { library.error = "Pin lösen nicht erlaubt" } } }
                } else {
                    Button("Anpinnen") { Task { let r = await library.client.call(["@type": "pinChatMessage", "chat_id": m.i("chat_id"), "message_id": m.i("id"), "disable_notification": true, "only_for_self": false]); if r.type == "error" { library.error = "Anpinnen nicht erlaubt" } } }
                }
                Button("Link kopieren") {
                    Task {
                        let r = await library.client.call(["@type": "getMessageLink", "chat_id": m.i("chat_id"), "message_id": m.i("id"), "media_timestamp": 0, "for_album": false, "in_message_thread": false])
                        if let l = r.s("link"), !l.isEmpty { NSPasteboard.general.clearContents(); NSPasteboard.general.setString(l, forType: .string) } else { library.error = "Für diesen Chat gibt es keinen Link" }
                    }
                }
                if m.d("content")?.type == "messageSticker" {
                    Button("Zu Favoriten") { Task { _ = await library.client.call(["@type": "addFavoriteSticker", "sticker": ["@type": "inputFileId", "id": m.d("content")?.d("sticker")?.d("sticker")?.i("id") ?? 0] as JSON]) } }
                }
                if m.d("content")?.type == "messageAnimation" {
                    Button("GIF speichern") { Task { _ = await library.client.call(["@type": "addSavedAnimation", "animation": ["@type": "inputFileId", "id": m.d("content")?.d("animation")?.d("animation")?.i("id") ?? 0] as JSON]) } }
                }
                Menu("Reaktion") {
                    ForEach(ReactionStore.choices(library, m.i("chat_id")), id: \.self) { e in
                        Button(e) { Task { _ = await library.client.call(["@type": "addMessageReaction", "chat_id": m.i("chat_id"), "message_id": m.i("id"), "reaction_type": ["@type": "reactionTypeEmoji", "emoji": e] as JSON, "is_big": false, "update_recent_reactions": true]) } }
                    }
                }
            }
            if !mine { Spacer(minLength: 60) }
        }
        .confirmationDialog("Nachricht löschen?", isPresented: $askDelete) {
            Button("Löschen", role: .destructive) {
                let all = m["can_be_deleted_for_all_users"] as? Bool == true
                Task { _ = await library.client.call(["@type": "deleteMessages", "chat_id": m.i("chat_id"), "message_ids": [m.i("id")], "revoke": all]) }
            }
        } message: { Text(m["can_be_deleted_for_all_users"] as? Bool == true ? "Sie wird für alle im Chat gelöscht und kann nicht zurückgeholt werden." : "Sie wird nur bei dir gelöscht.") }
        .task(id: m.i("id")) { await model.loadReply(m) }
    }
}

/// The messages of a chat, oldest at the top; or the search hits (click: jump into the conversation).
struct ChatMessages: View {
    @ObservedObject var library: Library
    @ObservedObject var model: ChatsModel
    var body: some View {
        if !model.search.trimmingCharacters(in: .whitespaces).isEmpty {
            List {
                ForEach(model.found, id: \.msgKey) { m in
                    MessageBubble(library: library, model: model, m: m).contentShape(Rectangle()).onTapGesture { model.jump(to: m.i("id")) }
                        .onAppear { if m.i("id") == model.found.last?.i("id"), model.more { Task { await model.load() } } }
                }
                if model.loading { ProgressView().controlSize(.small) }
                else if model.found.isEmpty { Text("Nichts gefunden").foregroundStyle(.secondary) }
            }
        } else {
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 6) {
                        if model.more { Button(model.loading ? "Lädt …" : "Ältere Nachrichten laden") { Task { await model.load() } }.frame(maxWidth: .infinity).padding(6) }
                        ForEach(model.messages, id: \.msgKey) { m in MessageBubble(library: library, model: model, m: m, highlight: model.focus == m.i("id")).id(m.i("id")) }
                        if model.newerMore { Button(model.loading ? "Lädt …" : "Neuere Nachrichten laden") { Task { await model.loadNewer() } }.frame(maxWidth: .infinity).padding(6) }
                    }
                    .padding(12)
                }
                .onChange(of: model.messages.last?.i("id")) { if model.focus == nil, let l = model.messages.last?.i("id") { proxy.scrollTo(l, anchor: .bottom) } }
                .onChange(of: model.focus) { if let f = model.focus { withAnimation { proxy.scrollTo(f, anchor: .center) } } }
                .onChange(of: model.messages.count) { if let f = model.focus { proxy.scrollTo(f, anchor: .center) } }
            }
        }
    }
}

struct ForwardItem: Identifiable { let m: JSON; var id: Int64 { m.i("id") } }
