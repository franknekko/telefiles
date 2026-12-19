import SwiftUI
import AppKit
import Contacts
import CoreLocation
import Lottie
import Compression

/// The newest reactions of messages, as Telegram reports them (so they change on screen at once).
final class ReactionStore: ObservableObject {
    static let shared = ReactionStore()
    @Published var map: [Int64: [JSON]] = [:]
    /// The reactions a chat allows: the ones its settings list, else the usual set.
    @MainActor static func choices(_ library: Library, _ chat: Int64) -> [String] {
        let a = library.chats[chat]?.d("available_reactions")
        if a?.type == "chatAvailableReactionsSome" {
            let l = (a?.a("reactions") ?? []).compactMap { $0.s("emoji") }
            if !l.isEmpty { return l }
        }
        return ["👍", "❤️", "🔥", "🥰", "👏", "😁", "🤔", "🤯", "😱", "🎉", "😢", "🙏", "👌", "🤝", "😂", "😮"]
    }
}

/// The reactions under a message (👍 3 …); click one to give or take back yours.
struct ReactionsRow: View {
    @ObservedObject var library: Library
    let m: JSON
    @State private var list: [JSON] = []
    @State private var loaded = false
    @ObservedObject private var store = ReactionStore.shared

    private static func read(_ x: JSON) -> [JSON] {
        let a = x.d("interaction_info")?.d("reactions")?.a("reactions") ?? []
        return a.isEmpty ? (x.d("reactions")?.a("reactions") ?? []) : a
    }
    var body: some View {
        HStack(spacing: 4) {
            ForEach(Array((store.map[m.i("id")] ?? list).enumerated()), id: \.offset) { _, r in
                let emoji = r.d("type")?.s("emoji") ?? "⭐"
                let chosen = r["is_chosen"] as? Bool == true
                Button { toggle(emoji, chosen) } label: {
                    Text("\(emoji) \(r.i("total_count"))").font(.caption)
                        .padding(.horizontal, 8).padding(.vertical, 3)
                        .background(Color.accentColor.opacity(chosen ? 0.3 : 0.12), in: Capsule())
                }.buttonStyle(.plain)
            }
        }
        .onAppear { if !loaded { list = Self.read(m); loaded = true } }
    }
    private func toggle(_ emoji: String, _ chosen: Bool) {
        let type: JSON = ["@type": "reactionTypeEmoji", "emoji": emoji]
        let cid = m.i("chat_id"), mid = m.i("id")
        Task {
            _ = await library.client.call(chosen ? ["@type": "removeMessageReaction", "chat_id": cid, "message_id": mid, "reaction_type": type]
                                                 : ["@type": "addMessageReaction", "chat_id": cid, "message_id": mid, "reaction_type": type, "is_big": false, "update_recent_reactions": true])
            let nm = await library.client.call(["@type": "getMessage", "chat_id": cid, "message_id": mid])
            if nm.type != "error" { list = Self.read(nm) }
        }
    }
}

/// A sticker: a picture, or moving (.tgs animations through Lottie; video stickers show their preview picture).
struct StickerImage: View {
    @ObservedObject var library: Library
    let sticker: JSON
    @State private var image: NSImage?
    @State private var animation: LottieAnimation?
    var size: CGFloat = 150
    var animate = true
    var body: some View {
        Group {
            if let animation { LottieSticker(animation: animation) }
            else if let image { Image(nsImage: image).resizable().scaledToFit() }
            else { Text(sticker.s("emoji") ?? "").font(.system(size: size / 3)) }
        }
        .frame(width: size, height: size)
        .task(id: sticker.d("sticker")?.i("id")) {
            let fmt = sticker.d("format")?.type
            let full = sticker.d("sticker").map { Int($0.i("id")) }
            let thumb = sticker.d("thumbnail")?.d("file").map { Int($0.i("id")) }
            if fmt == "stickerFormatWebp", let full, let p = await library.path(forFile: full) { image = NSImage(contentsOfFile: p); return }
            if let thumb, let p = await library.thumbPath(forFile: thumb) { image = NSImage(contentsOfFile: p) }
            if animate, fmt == "stickerFormatTgs", let full, let p = await library.path(forFile: full),
               let data = FileManager.default.contents(atPath: p), let json = Self.gunzip(data) { animation = try? LottieAnimation.from(data: json) }
        }
    }
    /// .tgs = gzip-packed Lottie JSON
    static func gunzip(_ d: Data) -> Data? {
        guard d.count > 18, d[0] == 0x1f, d[1] == 0x8b else { return nil }
        var start = 10
        let flags = d[3]
        if flags & 4 != 0 { start += 2 + Int(d[start]) + Int(d[start + 1]) * 256 }
        if flags & 8 != 0 { while start < d.count, d[start] != 0 { start += 1 }; start += 1 }
        if flags & 16 != 0 { while start < d.count, d[start] != 0 { start += 1 }; start += 1 }
        if flags & 2 != 0 { start += 2 }
        guard start < d.count - 8 else { return nil }
        let body = d.subdata(in: start..<(d.count - 8))
        var cap = max(1 << 20, body.count * 20)
        while cap <= 1 << 27 {
            var out = Data(count: cap)
            let n = out.withUnsafeMutableBytes { o in body.withUnsafeBytes { i in
                compression_decode_buffer(o.bindMemory(to: UInt8.self).baseAddress!, cap, i.bindMemory(to: UInt8.self).baseAddress!, body.count, nil, COMPRESSION_ZLIB) } }
            if n > 0 && n < cap { out.count = n; return out }
            cap *= 4
        }
        return nil
    }
}

struct LottieSticker: NSViewRepresentable {
    let animation: LottieAnimation
    func makeNSView(context: Context) -> LottieAnimationView {
        let v = LottieAnimationView(animation: animation)
        v.loopMode = .loop; v.contentMode = .scaleAspectFit; v.play()
        return v
    }
    func updateNSView(_ v: LottieAnimationView, context: Context) {}
}

/// Your stickers and saved GIFs: click one to send it.
struct StickerGifPicker: View {
    @ObservedObject var library: Library
    let chatId: Int64
    let replyTo: JSON?
    let close: () -> Void
    @State private var tab = 0
    @State private var items: [JSON]?
    var body: some View {
        VStack(spacing: 8) {
            Picker("", selection: $tab) { Text("Sticker").tag(0); Text("GIFs").tag(1) }.pickerStyle(.segmented).labelsHidden()
            if let items {
                if items.isEmpty { Text(tab == 0 ? "Keine Sticker gefunden. Füge in Telegram Sticker-Pakete hinzu." : "Keine gespeicherten GIFs. Speichere in Telegram ein GIF.").font(.caption).foregroundStyle(.secondary).frame(maxWidth: .infinity, minHeight: 80) }
                else {
                    ScrollView {
                        LazyVGrid(columns: Array(repeating: GridItem(.fixed(72), spacing: 6), count: 4), spacing: 6) {
                            ForEach(Array(items.enumerated()), id: \.offset) { _, x in
                                Button { send(x) } label: {
                                    if tab == 0 { StickerImage(library: library, sticker: x, size: 72, animate: false) }
                                    else { GifThumb(library: library, animation: x) }
                                }.buttonStyle(.plain)
                            }
                        }
                    }
                }
            } else { ProgressView().frame(maxWidth: .infinity, minHeight: 80) }
        }
        .padding(12).frame(width: 340, height: 360)
        .task(id: tab) {
            items = nil
            let r = tab == 0 ? await library.client.call(["@type": "getStickers", "sticker_type": ["@type": "stickerTypeRegular"] as JSON, "query": "", "limit": 120, "chat_id": chatId])
                             : await library.client.call(["@type": "getSavedAnimations"])
            items = tab == 0 ? r.a("stickers") : r.a("animations")
        }
    }
    private func send(_ x: JSON) {
        close()
        var q: JSON
        if tab == 0 {
            q = ["@type": "sendMessage", "chat_id": chatId, "input_message_content": ["@type": "inputMessageSticker", "sticker": ["@type": "inputFileId", "id": x.d("sticker")?.i("id") ?? 0] as JSON, "width": x.i("width"), "height": x.i("height"), "emoji": x.s("emoji") ?? ""] as JSON]
        } else {
            q = ["@type": "sendMessage", "chat_id": chatId, "input_message_content": ["@type": "inputMessageAnimation", "animation": ["@type": "inputFileId", "id": x.d("animation")?.i("id") ?? 0] as JSON, "duration": x.i("duration"), "width": x.i("width"), "height": x.i("height")] as JSON]
        }
        if let replyTo { q["reply_to"] = ["@type": "inputMessageReplyToMessage", "message_id": replyTo.i("id")] as JSON; ChatCompose.shared.replyTo = nil }
        Task { _ = await library.client.call(q) }
    }
}

struct GifThumb: View {
    @ObservedObject var library: Library
    let animation: JSON
    @State private var image: NSImage?
    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 8).fill(Color.primary.opacity(0.08))
            if let image { Image(nsImage: image).resizable().scaledToFill() } else { Text("GIF").font(.caption) }
        }.frame(width: 72, height: 72).clipShape(RoundedRectangle(cornerRadius: 8))
        .task {
            if let t = animation.d("thumbnail")?.d("file").map({ Int($0.i("id")) }), let p = await library.thumbPath(forFile: t) { image = NSImage(contentsOfFile: p) }
        }
    }
}

/// Link a file you already have in Telefiles into this chat (it is copied there, nothing is uploaded again).
struct LinkFileSheet: View {
    @ObservedObject var library: Library
    let chatId: Int64
    let close: () -> Void
    @State private var folder: Folder?
    @State private var files: [JSON]?
    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                if folder != nil { Button { folder = nil; files = nil } label: { Image(systemName: "chevron.left") }.buttonStyle(.borderless) }
                Text(folder?.title ?? "Ordner wählen").font(.headline)
                Spacer()
                Button("Schließen") { close() }
            }
            if let f = folder {
                if let files {
                    if files.isEmpty { Text("In diesem Ordner liegen keine Dateien.").foregroundStyle(.secondary) }
                    List(Array(files.enumerated()), id: \.offset) { _, msg in
                        let it = Item.make(chatId: f.id, messages: [msg], originName: { _ in nil })
                        Button(it.fileName ?? it.title) { send(msg, from: f.id) }.buttonStyle(.plain)
                    }
                } else { ProgressView().task(id: f.id) {
                    let r = await library.client.call(["@type": "getChatHistory", "chat_id": f.id, "from_message_id": 0, "offset": 0, "limit": 100, "only_local": false])
                    files = r.a("messages").filter { Item.parse($0.d("content") ?? [:]).size > 0 || Item.make(chatId: f.id, messages: [$0], originName: { _ in nil }).mainFileId != nil }
                } }
            } else {
                List(library.folders.filter { !$0.isSaved || true }, id: \.id) { f in Button(f.title) { folder = f }.buttonStyle(.plain) }
            }
        }.padding(16).frame(width: 420, height: 440)
    }
    private func send(_ msg: JSON, from: Int64) {
        close()
        Task { _ = await library.client.call(["@type": "forwardMessages", "chat_id": chatId, "from_chat_id": from, "message_ids": [msg.i("id")], "send_copy": true, "remove_caption": false]) }
    }
}

/// Pick one of your contacts (with a phone number) to send.
struct ContactSheet: View {
    let close: () -> Void
    let pick: (String, String, String) -> Void
    @State private var all: [(String, String, String)] = []
    @State private var query = ""
    @State private var denied = false
    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack { Text("Kontakt senden").font(.headline); Spacer(); Button("Schließen") { close() } }
            TextField("Suchen", text: $query).textFieldStyle(.roundedBorder)
            if denied { Text("Kein Zugriff auf Kontakte. Erlaube ihn in den Systemeinstellungen unter Datenschutz.").font(.caption).foregroundStyle(.secondary) }
            List(all.filter { query.isEmpty || ($0.0 + " " + $0.1).localizedCaseInsensitiveContains(query) }, id: \.2) { c in
                Button("\(c.0) \(c.1)  ·  \(c.2)") { pick(c.0, c.1, c.2); close() }.buttonStyle(.plain)
            }
        }.padding(16).frame(width: 400, height: 440)
        .task {
            let store = CNContactStore()
            guard (try? await store.requestAccess(for: .contacts)) == true else { denied = true; return }
            var out: [(String, String, String)] = []
            let keys = [CNContactGivenNameKey, CNContactFamilyNameKey, CNContactPhoneNumbersKey] as [CNKeyDescriptor]
            try? store.enumerateContacts(with: CNContactFetchRequest(keysToFetch: keys)) { c, _ in
                if let n = c.phoneNumbers.first?.value.stringValue { out.append((c.givenName, c.familyName, n)) }
            }
            all = out.sorted { ($0.0 + $0.1) < ($1.0 + $1.1) }
        }
    }
}

/// One-time position for "send location", and a running one for "live location".
final class OneShotLocation: NSObject, CLLocationManagerDelegate {
    private let mgr = CLLocationManager()
    private var done: ((CLLocation?) -> Void)?
    private var live: ((CLLocation) -> Void)?
    private var lastLive = Date.distantPast
    func startLive(_ cb: @escaping (CLLocation) -> Void) {
        live = cb; mgr.delegate = self
        if mgr.authorizationStatus == .notDetermined { mgr.requestWhenInUseAuthorization() }
        mgr.startUpdatingLocation()
    }
    func stopLive() { live = nil; mgr.stopUpdatingLocation() }
    var isLive: Bool { live != nil }
    func get(_ cb: @escaping (CLLocation?) -> Void) {
        done = cb; mgr.delegate = self
        if mgr.authorizationStatus == .notDetermined { mgr.requestWhenInUseAuthorization() }
        mgr.requestLocation()
    }
    func locationManager(_ m: CLLocationManager, didUpdateLocations l: [CLLocation]) {
        if let live, let x = l.last, Date().timeIntervalSince(lastLive) > 10 { lastLive = Date(); live(x) }
        done?(l.last); done = nil
    }
    func locationManager(_ m: CLLocationManager, didFailWithError e: Error) { done?(nil); done = nil }
}
