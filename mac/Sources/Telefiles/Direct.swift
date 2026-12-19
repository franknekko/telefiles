import Foundation
import Network
import CryptoKit
import AppKit

/// Direct transfer between devices, like a torrent (protocol v2, the same as Direct.kt on the phone).
///
/// - Keys: every connection runs under one key – the key of your account (all folders; in the private settings channel) or the key of a
///   shared folder (only that folder and the ones below it; a hidden message in the folder). Same key = may talk.
/// - Swarm: a file is cut into 1 MB pieces. Every device that wants it asks every connected device that has pieces for up to 8 of them at
///   once (in order, so a video can be played early) and tells everyone about each new piece, so pieces spread from all to all.
/// - Telegram: only the device the file came from uploads it; the others see its progress. When it goes away, one device that has the
///   whole file (the one with the lowest id) uploads it instead, and the first one cancels.
/// - Finding each other: Bonjour in the same network; beyond it, every device leaves its addresses in a hidden message (your settings
///   channel; in a shared folder only while a file is moving) and the devices try to connect directly – and in the first 10 seconds of every
///   minute both at once from a fixed port, which gets through many routers.
@MainActor
final class Direct: ObservableObject {
    static let shared = Direct()
    @Published private(set) var peers = 0
    @Published var status: String?
    @Published var fraction: Double?
    nonisolated static let PS = 1 << 20
    private static let window = 8
    private static let maxSessions = 24
    private static let service = "_tfdirect2._tcp"
    private static let marker = "TELEFILES-DIRECT v1"
    private static let folderMarker = "TELEFILES-DIRECT-FOLDER v2"
    private static let addrMarker = "TELEFILES-DIRECT-ADDR v2"
    private static let chatMarker = "TELEFILES-DIRECT-CHAT v2"
    /// Telefiles' own hidden messages (keys, addresses): never shown as files.
    nonisolated static func isServiceText(_ t: String?) -> Bool { t?.hasPrefix("TELEFILES-DIRECT") ?? false }
    nonisolated static let deviceName = Host.current().localizedName ?? "Mac"
    nonisolated static let myId: String = {
        if let s = UserDefaults.standard.string(forKey: "telefiles.directId") { return s.lowercased() }
        let s = UUID().uuidString.lowercased(); UserDefaults.standard.set(s, forKey: "telefiles.directId"); return s
    }()
    private var myId: String { Self.myId }
    private var lib: Library { Library.shared }
    var enabled: Bool { UserDefaults.standard.object(forKey: "telefiles.direct") as? Bool ?? true }

    // MARK: keys

    private func settingsChatId() async -> Int64? { await lib.ensureSettingsChat() }

    private func loadAccountKey() async -> Data? {
        if let s = UserDefaults.standard.string(forKey: "telefiles.directKey"), let d = Data(base64Encoded: s), d.count == 32 { return d }
        guard let sc = await settingsChatId() else { return nil }
        var found = await scanKey(sc, Self.marker)
        if found == nil {
            _ = await postKey(sc, Self.marker, "Dieser Schlüssel verbindet deine Geräte direkt miteinander. Bitte nicht löschen.")
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            found = await scanKey(sc, Self.marker)
        }
        if let found { UserDefaults.standard.set(found.base64EncodedString(), forKey: "telefiles.directKey") }
        return found
    }
    /// The oldest key message in [chat] wins (two devices may have made one at the same time).
    private func scanKey(_ chat: Int64, _ marker: String) async -> Data? {
        let r = await lib.client.call(["@type": "searchChatMessages", "chat_id": chat, "query": marker, "from_message_id": 0, "offset": 0, "limit": 50])
        var best: (Int64, Data)?
        for m in r.a("messages") {
            guard let t = m.d("content")?.d("text")?.s("text"), t.hasPrefix(marker),
                  let b64 = t.split(separator: "\n").last, let d = Data(base64Encoded: String(b64)), d.count == 32 else { continue }
            if best == nil || m.i("id") < best!.0 { best = (m.i("id"), d) }
        }
        return best?.1
    }
    private func postKey(_ chat: Int64, _ marker: String, _ note: String) async -> Bool {
        var bytes = [UInt8](repeating: 0, count: 32)
        _ = SecRandomCopyBytes(kSecRandomDefault, 32, &bytes)
        let r = await lib.client.call(["@type": "sendMessage", "chat_id": chat, "input_message_content": [
            "@type": "inputMessageText", "text": ["@type": "formattedText", "text": "\(marker)\n\(note)\n" + Data(bytes).base64EncodedString()] as JSON,
            "link_preview_options": ["@type": "linkPreviewOptions", "is_disabled": true] as JSON] as JSON])
        return r.type != "error"
    }
    /// Shared folders (more than one member) get a key of their own; who may post there makes it when there is none.
    private func loadFolderKeys() async {
        let cached = (UserDefaults.standard.dictionary(forKey: "telefiles.directFolderKeys") as? [String: String]) ?? [:]
        var out: [String: String] = [:]
        // hidden roots first, even if they are not in the folder list
        for id in lib.hidden where !lib.folders.contains(where: { $0.id == id }) { await forgetFolder(id) }
        for f in lib.folders where !f.isSaved {
            // hidden in Telefiles (or in the Papierkorb): a channel used for something else – nothing of Telefiles goes there, ever
            if lib.isHidden(f.id) { await forgetFolder(f.id); continue }
            var cleaned = Set(UserDefaults.standard.stringArray(forKey: "telefiles.directCleaned") ?? [])
            if cleaned.remove(String(f.id)) != nil { UserDefaults.standard.set(Array(cleaned), forKey: "telefiles.directCleaned") }      // shown again: hiding it later cleans again
            guard let sg = lib.chats[f.id]?.d("type")?.i("supergroup_id"), sg != 0 else { continue }
            let g = await lib.client.call(["@type": "getSupergroup", "supergroup_id": sg])
            if g.type == "error" { continue }
            var members = g.i("member_count")
            if members == 0 { members = await lib.client.call(["@type": "getSupergroupFullInfo", "supergroup_id": sg]).i("member_count") }
            if members <= 1 { continue }
            var key = cached[String(f.id)].flatMap { Data(base64Encoded: $0) }
            if key?.count != 32 { key = await scanKey(f.id, Self.folderMarker) }
            if key == nil, canPost(g) {
                if await postKey(f.id, Self.folderMarker, "Dieser Schlüssel lässt die Geräte aller Mitglieder dieses Ordners Dateien direkt austauschen. Bitte nicht löschen.") {
                    try? await Task.sleep(nanoseconds: 1_500_000_000); key = await scanKey(f.id, Self.folderMarker)
                }
            }
            guard let key else { continue }
            out[String(f.id)] = key.base64EncodedString()
            KeyRing.shared.add(DKey(bytes: key, scope: f.id))
        }
        UserDefaults.standard.set(out, forKey: "telefiles.directFolderKeys")
    }
    /// Shown / hidden changed: the folder keys are looked at again now (a hidden folder is cleaned at once).
    func foldersChanged() { guard started else { return }; Task { await loadFolderKeys(); listener?.service = bonjourService() } }
    /// A hidden folder: its key is forgotten, and Telefiles' messages there (keys, addresses) are removed – once.
    private func forgetFolder(_ chat: Int64) async {
        for k in KeyRing.shared.all() where !k.chat && k.scope == chat {
            KeyRing.shared.remove(k.id)
            for (key, s) in sessions where s.key?.id == k.id { s.close(); sessions[key] = nil }
        }
        rendezvousMsgs[chat] = nil
        var done = Set(UserDefaults.standard.stringArray(forKey: "telefiles.directCleaned") ?? [])
        if done.contains(String(chat)) { return }
        var ids: [Int64] = []
        func take(_ msgs: [JSON]) { for m in msgs where Self.isServiceText(m.d("content")?.d("text")?.s("text")) && !ids.contains(m.i("id")) { ids.append(m.i("id")) } }
        for q in [Self.folderMarker, Self.addrMarker, "TELEFILES-DIRECT", "TELEFILES"] {
            take(await lib.client.call(["@type": "searchChatMessages", "chat_id": chat, "query": q, "from_message_id": 0, "offset": 0, "limit": 100]).a("messages"))
        }
        // the search can miss: look through the latest messages as well
        var from: Int64 = 0
        for _ in 0..<5 {
            let h = await lib.client.call(["@type": "getChatHistory", "chat_id": chat, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
            let ms = h.a("messages"); take(ms)
            guard let last = ms.last, ms.count > 1 else { break }
            from = last.i("id")
        }
        var ok = true
        if !ids.isEmpty {
            let r = await lib.client.call(["@type": "deleteMessages", "chat_id": chat, "message_ids": ids, "revoke": true])
            ok = r.type != "error"
            AppLog.write("Direkt: ausgeblendeter Ordner „\(lib.chats[chat]?.s("title") ?? String(chat))“ – \(ids.count) Telefiles-Nachricht(en) " + (ok ? "entfernt" : "NICHT entfernt: \(r.s("message") ?? "") – nächster Versuch beim nächsten Start"))
        }
        if !ok { return }
        done.insert(String(chat)); UserDefaults.standard.set(Array(done), forKey: "telefiles.directCleaned")
    }
    private func canPost(_ g: JSON) -> Bool {
        guard let st = g.d("status") else { return false }
        return st.type == "chatMemberStatusCreator" || (st.type == "chatMemberStatusAdministrator" && st.d("rights")?["can_post_messages"] as? Bool == true)
    }
    private func ancestors(_ chat: Int64) -> [Int64] {
        var out = [chat]; var c = chat
        while out.count < 40, let p = lib.parent(of: c) { out.append(p); c = p }
        return out
    }
    private func covers(_ k: DKey?, _ chat: Int64) -> Bool { guard let k else { return false }; return k.scope == nil || (k.chat ? chat == k.scope! : ancestors(chat).contains(k.scope!)) }
    /// The key of a shared folder [chat] lies in (not chat keys: nothing about addresses or presence goes into chats with people).
    private func folderKeyFor(_ chat: Int64) -> DKey? { if lib.isHidden(chat) { return nil }; return KeyRing.shared.all().first { $0.scope != nil && !$0.chat && ancestors(chat).contains($0.scope!) } }

    // MARK: chats with other people (switched on by hand: a key message in the chat; people without Telefiles see it once)

    /// Private chats and groups (not channels) can send directly.
    nonisolated static func canChatDirect(_ c: JSON) -> Bool {
        guard let t = c.d("type") else { return false }
        return t.type == "chatTypePrivate" || t.type == "chatTypeBasicGroup" || (t.type == "chatTypeSupergroup" && t["is_channel"] as? Bool != true)
    }
    func chatDirectOn(_ chat: Int64) -> Bool { KeyRing.shared.all().contains { $0.chat && $0.scope == chat } }
    private func saveChatKeys() {
        var d: [String: String] = [:]; for k in KeyRing.shared.all() where k.chat { d[String(k.scope!)] = k.bytes.base64EncodedString() }
        UserDefaults.standard.set(d, forKey: "telefiles.directChatKeys")
    }
    private func loadChatKeys() {
        for (c, b) in (UserDefaults.standard.dictionary(forKey: "telefiles.directChatKeys") as? [String: String]) ?? [:] {
            if let chat = Int64(c), let d = Data(base64Encoded: b), d.count == 32 { KeyRing.shared.add(DKey(bytes: d, scope: chat, chat: true)) }
        }
    }
    private func addChatKey(_ chat: Int64, _ b: Data) {
        for k in KeyRing.shared.all() where k.chat && k.scope == chat { KeyRing.shared.remove(k.id) }
        KeyRing.shared.add(DKey(bytes: b, scope: chat, chat: true))
        saveChatKeys(); listener?.service = bonjourService(); objectWillChange.send()
    }
    /// On: a key message goes into the chat (or the one the other person made is taken). Off: the key messages go again.
    @discardableResult func setChatDirect(_ chat: Int64, on: Bool) async -> Bool {
        if on {
            var k = await scanKey(chat, Self.chatMarker)
            if k == nil {
                guard await postKey(chat, Self.chatMarker, "📎 Telefiles: Direktübertragung eingeschaltet. Wer Telefiles hat, bekommt Dateien aus diesem Chat direkt von Gerät zu Gerät, wenn ihr im selben WLAN seid.") else { return false }
                try? await Task.sleep(nanoseconds: 1_500_000_000); k = await scanKey(chat, Self.chatMarker)
            }
            guard let k else { return false }
            addChatKey(chat, k)
            AppLog.write("Direkt: im Chat „\(lib.chats[chat]?.s("title") ?? String(chat))“ eingeschaltet")
        } else {
            for k in KeyRing.shared.all() where k.chat && k.scope == chat {
                KeyRing.shared.remove(k.id)
                for (key, s) in sessions where s.key?.id == k.id { s.close(); sessions[key] = nil }
            }
            saveChatKeys(); listener?.service = bonjourService(); objectWillChange.send()
            let r = await lib.client.call(["@type": "searchChatMessages", "chat_id": chat, "query": Self.chatMarker, "from_message_id": 0, "offset": 0, "limit": 50])
            let ids = r.a("messages").filter { $0.d("content")?.d("text")?.s("text")?.hasPrefix(Self.chatMarker) == true }.map { $0.i("id") }
            if !ids.isEmpty { _ = await lib.client.call(["@type": "deleteMessages", "chat_id": chat, "message_ids": ids, "revoke": true]) }
        }
        return true
    }

    // MARK: connections

    private var started = false
    private var listener: NWListener?
    private var browser: NWBrowser?
    private var listenPort: UInt16 = 0
    private lazy var punchPort: UInt16 = UInt16(20000 + abs(myId.hashValueStable) % 20000)
    private var sessions: [String: Session] = [:]          // "device/key"
    private var connecting = Set<String>()
    private var lastResults: Set<NWBrowser.Result> = []
    private func sk(_ dev: String, _ key: String) -> String { "\(dev)/\(key)" }
    private func refreshPeers() { peers = Set(sessions.values.map(\.peerId)).count }

    func start() async {
        guard !started, enabled else { return }
        started = true
        guard let k = await loadAccountKey() else { started = false; return }
        KeyRing.shared.add(DKey(bytes: k, scope: nil))
        await loadFolderKeys()
        loadChatKeys()
        cleanStale()
        do {
            let l = try NWListener(using: .tcp)
            l.service = bonjourService()
            l.newConnectionHandler = { [weak self] c in Task { @MainActor in self?.run(Session(conn: c, initiator: false), expecting: nil) } }
            l.stateUpdateHandler = { [weak self] st in if case .ready = st { Task { @MainActor in self?.listenPort = l.port?.rawValue ?? 0 } } }
            l.start(queue: .main)
            listener = l
        } catch { AppLog.write("Direkt: Empfang nicht möglich: \(error.localizedDescription)") }
        let b = NWBrowser(for: .bonjourWithTXTRecord(type: Self.service, domain: nil), using: .tcp)
        b.browseResultsChangedHandler = { [weak self] results, _ in Task { @MainActor in self?.lastResults = results; self?.found(results) } }
        b.start(queue: .main)
        browser = b
        AppLog.write("Direkt: bereit (Gerät \(myId.prefix(8)), \(KeyRing.shared.all().count) Schlüssel)")
        // every second a sign of life; every 2 s a new try in the network
        Task { [weak self] in
            var tick = 0
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                guard let self else { return }
                tick += 1
                if tick % 2 == 0 { self.found(self.lastResults) }
                for s in self.sessions.values { if s.idle > 15 { AppLog.write("Direkt: Verbindung zu \(s.peerName) antwortet nicht mehr"); s.close() } else { s.postJSON(["t": "ping"]) } }
                self.tickSwarms()
                if tick % 4 == 0 { await self.reportUploads(); self.watchTakeOver() }
                if tick % 600 == 0 { await self.loadFolderKeys(); self.listener?.service = self.bonjourService() }
            }
        }
        // beyond the network: addresses through Telegram, every minute (shortly before the full minute, so the "both at once" tries meet)
        Task { [weak self] in
            while !Task.isCancelled {
                await self?.internetRound()
                let s = Int(Date().timeIntervalSince1970) % 60
                try? await Task.sleep(nanoseconds: UInt64(((110 - s) % 60 + 1)) * 1_000_000_000)
            }
        }
    }

    private func bonjourService() -> NWListener.Service {
        var txt: [String: String] = [:]
        let ids = KeyRing.shared.all().map(\.id)
        for (i, s) in stride(from: 0, to: ids.count, by: 18).enumerated() { txt["k\(i)"] = ids[s..<min(s + 18, ids.count)].joined(separator: ",") }
        return NWListener.Service(name: myId, type: Self.service, domain: nil, txtRecord: NWTXTRecord(txt))
    }

    private func found(_ results: Set<NWBrowser.Result>) {
        for r in results {
            guard case let .service(rawName, _, _, _) = r.endpoint else { continue }
            let dev = rawName.lowercased()
            guard dev != myId, sessions.count < Self.maxSessions else { continue }
            var theirs: [String] = []
            if case let .bonjour(txt) = r.metadata { for (k, v) in txt.dictionary where k.hasPrefix("k") { theirs += v.split(separator: ",").map(String.init) } }
            for k in theirs.compactMap({ KeyRing.shared.get($0) }) where sessions[sk(dev, k.id)] == nil && !connecting.contains(sk(dev, k.id)) {
                connecting.insert(sk(dev, k.id))
                run(Session(conn: NWConnection(to: r.endpoint, using: .tcp), initiator: true, key: k), expecting: sk(dev, k.id))
            }
        }
    }

    private func run(_ s: Session, expecting: String?) {
        Task.detached { [weak self] in
            do {
                try await s.handshake()
                guard let self else { return }
                guard await self.up(s, expecting: expecting) else { s.close(); return }
                try await s.readLoop(onJSON: { o in await self.handle(s, o) }, onPiece: { id, p, len in await self.gotPiece(s, id, p, len) })
            } catch { }
            s.close()
            await self?.down(s, expecting: expecting)
        }
    }

    /// Both devices may connect at the same time: both keep the connection that the device with the lower id started.
    private func up(_ s: Session, expecting: String?) -> Bool {
        if let e = expecting { connecting.remove(e) }
        guard let k = s.key, s.peerId != myId else { return false }
        func preferred(_ x: Session) -> Bool { (x.initiator ? myId : x.peerId) == min(myId, x.peerId) }
        let key = sk(s.peerId, k.id)
        if let old = sessions[key] {
            if preferred(old) && !preferred(s) && old.idle < 15 { return false }
            old.close()
        }
        sessions[key] = s; refreshPeers()
        AppLog.write("Direkt: verbunden mit \(s.peerName) (\(k.scope == nil ? "eigenes Gerät" : "geteilter Ordner")\(s.remote ? ", übers Internet" : ""))")
        joinSwarms(s)
        sendTook()
        // how far everyone got in videos and songs: what each side knows (only folders both may see)
        let all = MacPresence.shared.db { [weak self] c in self?.covers(k, c) ?? false }
        for start in stride(from: 0, to: all.count, by: 800) { s.postJSON(["t": "posdb", "e": Array(all[start..<min(start + 800, all.count)])]) }
        return true
    }
    private func down(_ s: Session, expecting: String?) {
        if let e = expecting { connecting.remove(e) }
        if let k = s.key, sessions[sk(s.peerId, k.id)] === s { sessions[sk(s.peerId, k.id)] = nil; AppLog.write("Direkt: Verbindung zu \(s.peerName) getrennt") }
        for sw in swarms.values { sw.members[s.tag] = nil; sw.inflight = sw.inflight.filter { $0.value.0 != s.tag } }
        refreshPeers()
    }

    // MARK: swarm

    final class Swarm {
        let id: String, chat: Int64, name: String, size: Int64, origin: String, originName: String, receiving: Bool
        var only = false          // too big for Telegram: only sent directly, never comes from Telegram
        var url: URL
        let n: Int
        var have: Bits
        var members: [String: Bits] = [:]                    // session tag -> its pieces
        var inflight: [Int: (String, Date)] = [:]           // piece -> (session tag, asked at)
        let t0 = Date()
        var bytesIn: Int64 = 0, bytesOut: Int64 = 0, lastActive = Date()
        // Telegram side (for a device that receives)
        var final: URL?
        var inChat = false
        var msg: JSON?
        var msgSeen = false
        var lastUp = Date(), upFrac: Double?, upT0: Date?, upF0 = 0.0
        var took = false, tookMsg: Int64 = 0, tookBy: String?, tookLink: URL?
        var tookSeen = Set<String>()
        var placed = false
        var complete: Bool { have.count >= n }
        init(id: String, chat: Int64, name: String, size: Int64, origin: String, originName: String, url: URL, receiving: Bool) {
            self.id = id; self.chat = chat; self.name = name; self.size = size; self.origin = origin; self.originName = originName; self.url = url; self.receiving = receiving
            n = max(1, Int((size + Int64(Direct.PS) - 1) / Int64(Direct.PS)))
            have = Bits(n: n)
        }
    }
    private var swarms: [String: Swarm] = [:]

    /// Sessions that may carry files of [chat]: one per device, the account key first.
    private func sessionsFor(_ chat: Int64) -> [Session] {
        let ok = sessions.values.filter { covers($0.key, chat) }
        return Dictionary(grouping: ok, by: \.peerId).values.map { l in l.first { $0.key?.scope == nil } ?? l[0] }
    }
    private func offerMsg(_ sw: Swarm) -> [String: Any] { ["t": "offer", "id": sw.id, "chat": sw.chat, "name": sw.name, "size": sw.size, "origin": sw.origin, "oname": sw.originName, "only": sw.only] }
    private func announce(_ sw: Swarm, _ s: Session) { s.postJSON(offerMsg(sw)); s.postJSON(["t": "have", "id": sw.id, "bits": sw.have.base64]) }
    /// A new connection hears about every file that is moving right now (and that it may see).
    private func joinSwarms(_ s: Session) {
        for sw in swarms.values where Date().timeIntervalSince(sw.lastActive) < 1800 && covers(s.key, sw.chat) && (sw.have.count > 0 || sw.receiving) { announce(sw, s) }
    }

    private func handle(_ s: Session, _ o0: JSON) async {
        var o = o0
        // a chat with another person has another id on each side: the key says which chat it is here
        if let k = s.key, k.chat {
            if o["chat"] != nil { o["chat"] = k.scope! }
            if ["posdb", "here", "gone", "pos"].contains(o.s("t") ?? "") { return }
        }
        let id = o.s("id") ?? ""
        switch o.s("t") {
        case "offer":
            let chat = o.i("chat"), name = (o.s("name") ?? "").replacingOccurrences(of: "/", with: "-"), size = o.i("size")
            if let sw = swarms[id] { s.postJSON(["t": "have", "id": id, "bits": sw.have.base64]); return }
            guard !id.isEmpty, !name.isEmpty, size > 0, covers(s.key, chat) else { return }
            let inChat = s.key?.chat == true
            let folder = lib.folders.first(where: { $0.id == chat })
            if o["only"] as? Bool == true { receiveOnly(s, o, id: id, chat: chat, name: name, size: size); return }
            guard inChat || (folder != nil && lib.isOffline(chat)) else { return }
            // a folder: into its offline copy (hidden until the message is there); a chat: into the store of single offline files
            let dir = inChat ? OfflineFiles.dir.appendingPathComponent("incoming/\(id)", isDirectory: true) : lib.offlineDir(folder!)
            let final: URL? = inChat ? nil : dir.appendingPathComponent(name)
            if let final, FileManager.default.fileExists(atPath: final.path) { return }
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let hidden = dir.appendingPathComponent(inChat ? name : ".tfdirect-" + name)       // hidden: the offline sync must not upload it as a new file
            guard PieceStore.shared.open(id: id, url: hidden, size: size) else { return }
            let sw = Swarm(id: id, chat: chat, name: name, size: size, origin: o.s("origin") ?? "", originName: o.s("oname") ?? s.peerName, url: hidden, receiving: true)
            sw.final = final
            sw.inChat = inChat
            swarms[id] = sw
            AppLog.write("Direkt: empfange „\(name)“ (\(ByteCountFormatter.string(fromByteCount: size, countStyle: .file)))")
            ghost(sw)
            for x in sessionsFor(chat) { announce(sw, x) }      // everyone else that may see it can join and help
        case "have":
            guard let sw = swarms[id] else { return }
            let first = sw.members[s.tag] == nil
            sw.members[s.tag] = Bits(base64: o.s("bits") ?? "", n: sw.n)
            if first { s.postJSON(["t": "have", "id": id, "bits": sw.have.base64]) }
            schedule(sw)
        case "got":
            guard let sw = swarms[id] else { return }
            var b = sw.members[s.tag] ?? Bits(n: sw.n); b.set(Int(o.i("p"))); sw.members[s.tag] = b
            schedule(sw)
        case "req":
            guard let sw = swarms[id] else { return }
            let p = Int(o.i("p"))
            guard p >= 0, p < sw.n, sw.have.get(p) else { s.postJSON(["t": "nope", "id": id, "p": p]); return }
            let len = Int(min(Int64(Self.PS), sw.size - Int64(p) * Int64(Self.PS)))
            s.postPiece(id: id, url: sw.url, p: p, len: len) { [weak self] sent in Task { @MainActor in if let sw = self?.swarms[id] { sw.bytesOut += Int64(sent); sw.lastActive = Date() } } }
        case "nope":
            guard let sw = swarms[id] else { return }
            let p = Int(o.i("p")); sw.inflight[p] = nil; sw.members[s.tag]?.clear(p); schedule(sw)
        case "up":
            guard let sw = swarms[id] else { return }
            sw.lastUp = Date()
            let f = (o["f"] as? Double) ?? (o["f"] as? NSNumber)?.doubleValue ?? 0
            if sw.upFrac == nil || f > sw.upFrac! || f < sw.upF0 {
                if sw.upT0 == nil || f < sw.upF0 { sw.upT0 = Date(); sw.upF0 = f }
                sw.upFrac = f
                for x in sessionsFor(sw.chat) where x !== s { x.postJSON(["t": "up", "id": id, "f": f]) }    // passed on: not everyone is connected to the sender
            }
            if sw.complete && !sw.took { ghost(sw) }
        case "took":
            took(id, by: o.s("by") ?? "", from: s)
        case "posdb":
            for x in (o["e"] as? [[String: Any]]) ?? [] where covers(s.key, x.i("c")) {
                MacPresence.shared.record(key: x.s("k") ?? "", chat: x.i("c"), uid: x.i("u"), name: x.s("n") ?? "", ms: x.i("ms"), dur: x.i("d"), at: x.i("at"))
            }
        case "here", "gone", "pos":
            if covers(s.key, o.i("chat")) { MacPresence.shared.onMessage(o) }
        case "co-ins", "co-del", "co-state", "co-join", "co-here", "co-saved":
            if covers(s.key, o.i("chat")) { CoEdit.shared.onMessage(o) }
        default: break
        }
    }

    private func schedule(_ sw: Swarm) {
        guard sw.receiving, !sw.complete else { return }
        for (tag, theirs) in sw.members {
            guard let s = sessions.values.first(where: { $0.tag == tag }) else { continue }
            var count = sw.inflight.values.filter { $0.0 == tag }.count
            var i = sw.have.firstClear(from: 0)
            while count < Self.window && i < sw.n {
                if sw.inflight[i] == nil && theirs.get(i) {
                    sw.inflight[i] = (tag, Date()); s.postJSON(["t": "req", "id": sw.id, "p": i]); count += 1
                }
                i = sw.have.firstClear(from: i + 1)
            }
        }
    }

    /// A piece was written to disk by the connection (off the main thread): note it, tell everyone, ask for more.
    private func gotPiece(_ s: Session, _ id: String, _ p: Int, _ len: Int) {
        guard let sw = swarms[id], sw.receiving else { return }
        sw.inflight[p] = nil
        if sw.have.get(p) { return }
        sw.have.set(p); sw.bytesIn += Int64(len); sw.lastActive = Date()
        for x in sessionsFor(sw.chat) where sw.members[x.tag] != nil { x.postJSON(["t": "got", "id": id, "p": p]) }
        if sw.complete { finish(sw) } else { schedule(sw) }
    }

    /// Too big for Telegram, only sent directly: there is no other way to get it, so it is taken when there is room (into Downloads/Telefiles).
    private func receiveOnly(_ s: Session, _ o: JSON, id: String, chat: Int64, name: String, size: Int64) {
        let dir = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0].appendingPathComponent("Telefiles", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let free = (try? dir.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage) ?? Int64.max
        if free < size + 1_000_000_000 { AppLog.write("Direkt: „\(name)“ (\(ByteCountFormatter.string(fromByteCount: size, countStyle: .file))) passt nicht mehr auf den Mac"); return }
        var url = dir.appendingPathComponent(name); var n = 2
        while FileManager.default.fileExists(atPath: url.path) { let b = (name as NSString).deletingPathExtension, e = (name as NSString).pathExtension; url = dir.appendingPathComponent(e.isEmpty ? "\(b) \(n)" : "\(b) \(n).\(e)"); n += 1 }
        guard PieceStore.shared.open(id: id, url: url, size: size) else { return }
        let sw = Swarm(id: id, chat: chat, name: name, size: size, origin: o.s("origin") ?? "", originName: o.s("oname") ?? s.peerName, url: url, receiving: true)
        sw.only = true; sw.inChat = s.key?.chat == true
        swarms[id] = sw
        AppLog.write("Direkt: empfange „\(name)“ (\(ByteCountFormatter.string(fromByteCount: size, countStyle: .file)), nur direkt – zu groß für Telegram)")
        for x in sessionsFor(chat) { announce(sw, x) }
    }

    private func finish(_ sw: Swarm) {
        PieceStore.shared.close(id: sw.id)
        PieceStore.shared.setPath(id: sw.id, url: sw.url)
        sw.lastUp = Date()
        if sw.only {
            // nothing comes from Telegram: it stays in Downloads/Telefiles; in the folder a row opens it
            sw.placed = true
            AppLog.write("Direkt: „\(sw.name)“ angekommen (nur direkt, nicht in Telegram) – gespeichert in \(sw.url.deletingLastPathComponent().path)")
            if !sw.inChat { lib.directGhost(sw.chat, name: sw.name, size: sw.size, add: true, path: sw.url.path, note: "Nur direkt · nicht in Telegram · in Downloads/Telefiles") }
            NSWorkspace.shared.activateFileViewerSelecting([sw.url])
            return
        }
        AppLog.write("Direkt: „\(sw.name)“ angekommen (\(ByteCountFormatter.string(fromByteCount: sw.size, countStyle: .file)) in \(Int(Date().timeIntervalSince(sw.t0))) s, von \(sw.members.count) Gerät(en))")
        if sw.msgSeen { place(sw) } else { ghost(sw) }
    }

    /// Every second: progress, asking again for pieces that did not come, the sender's status, tidying up.
    private func tickSwarms() {
        var line: String?, frac: Double?
        for sw in Array(swarms.values) {
            if sw.receiving && !sw.complete {
                sw.inflight = sw.inflight.filter { Date().timeIntervalSince($0.value.1) < 20 }
                schedule(sw)
                let done = min(Int64(sw.have.count) * Int64(Self.PS), sw.size)
                let t = "Empfange · " + Self.rateText(done, sw.size, sw.bytesIn, sw.t0) + " · von \(sw.members.count) Gerät(en)"
                if !sw.inChat { lib.directGhost(sw.chat, name: sw.name, size: sw.size, add: true, path: nil, note: (sw.only ? "Nur direkt · " : "") + t) }
                line = "\(sw.name): \(t)"; frac = Double(sw.have.count) / Double(sw.n)
            }
            if !sw.receiving, sw.only, sw.bytesOut == 0 { line = line ?? "„\(sw.name)“ nur direkt (zu groß für Telegram) · wartet auf verbundene Geräte" }
            if !sw.receiving, Date().timeIntervalSince(sw.lastActive) < 10, sw.bytesOut > 0 {
                let el = max(Date().timeIntervalSince(sw.t0), 0.5)
                line = line ?? "Verteile „\(sw.name)“ direkt an \(sw.members.count) Gerät(e) · " + ByteCountFormatter.string(fromByteCount: Int64(Double(sw.bytesOut) / el), countStyle: .file) + "/s"
            }
            if Date().timeIntervalSince(sw.lastActive) > 1800 && (sw.placed || !sw.receiving || !sw.complete) {
                swarms[sw.id] = nil
                if sw.receiving && !sw.placed {
                    // nobody had the rest any more: given up, Telegram brings it
                    PieceStore.shared.close(id: sw.id); try? FileManager.default.removeItem(at: sw.url)
                    lib.directGhost(sw.chat, name: sw.name, size: 0, add: false); lib.requestOfflineSync(after: 1)
                }
                PieceStore.shared.forget(id: sw.id)
            }
        }
        if status != line { status = line }
        if fraction != frac { fraction = frac }
    }

    // MARK: presence

    /// A folder with members of other accounts (it has a folder key).
    func isShared(_ chat: Int64) -> Bool { folderKeyFor(chat) != nil }
    /// "I am in this folder" / "I am at 1:23 in this video" – to the devices of the others in the folder.
    func presence(_ chat: Int64, _ o: [String: Any]) { for s in sessionsFor(chat) { s.postJSON(o) } }

    // MARK: sending

    /// A file that is being uploaded into [chat]: every device that may see the folder can fetch it from here at once.
    func offer(url: URL, chat: Int64, msgId: Int64 = 0) {
        guard enabled else { return }
        let size = Int64((try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0)
        guard size > 0 else { return }
        let id = UUID().uuidString.lowercased()
        let sw = Swarm(id: id, chat: chat, name: url.lastPathComponent, size: size, origin: myId, originName: Self.deviceName, url: url, receiving: false)
        sw.have.setAll()
        swarms[id] = sw
        PieceStore.shared.setPath(id: id, url: url)
        if msgId != 0 { outs[id] = Out(chat: chat, msg: msgId, name: url.lastPathComponent) }
        let to = sessionsFor(chat)
        if to.isEmpty { found(lastResults); AppLog.write("Direkt: noch kein Gerät verbunden – „\(url.lastPathComponent)“ geht los, sobald eins da ist (30 Min.)") }
        for s in to { announce(sw, s) }
        Task { await rendezvous(chat) }
    }

    /// Too big for Telegram: only sent directly – to your other devices, and in shared folders / chats with direct sending to the others' devices.
    func offerDirectOnly(url: URL, chat: Int64) {
        let size = Int64((try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0)
        guard size > 0 else { return }
        let id = UUID().uuidString.lowercased()
        let sw = Swarm(id: id, chat: chat, name: url.lastPathComponent, size: size, origin: myId, originName: Self.deviceName, url: url, receiving: false)
        sw.only = true
        sw.have.setAll()
        swarms[id] = sw
        PieceStore.shared.setPath(id: id, url: url)
        let to = sessionsFor(chat)
        AppLog.write("Direkt: „\(url.lastPathComponent)“ (\(ByteCountFormatter.string(fromByteCount: size, countStyle: .file))) nur direkt angeboten – \(to.count) Gerät(e) verbunden")
        if to.isEmpty { found(lastResults) }
        for s in to { announce(sw, s) }
        Task { await rendezvous(chat) }
    }

    // MARK: Telegram side

    /// What this device offered and is uploading to Telegram: its progress goes to the others; kept across restarts.
    private struct Out: Codable { let chat: Int64; let msg: Int64; let name: String }
    private var outs: [String: Out] = (UserDefaults.standard.data(forKey: "telefiles.directOuts2").flatMap { try? JSONDecoder().decode([String: Out].self, from: $0) }) ?? [:] {
        didSet { UserDefaults.standard.set(try? JSONEncoder().encode(outs), forKey: "telefiles.directOuts2") }
    }
    private var tookDone: [(chat: Int64, name: String, size: Int64, msg: Int64, at: Date)] = []
    private var tookQueue: [String: (Int64, String)] = [:]          // file id -> (chat, by): told to everyone as soon as possible

    private func broadcast(_ chat: Int64, _ o: [String: Any]) { for s in sessionsFor(chat) { s.postJSON(o) } }

    private func reportUploads() async {
        for (id, o) in outs {
            var f = 0.0
            if let u = lib.uploads.first(where: { $0.id == o.msg }) { f = u.progress }
            else {
                let r = await lib.client.call(["@type": "getMessage", "chat_id": o.chat, "message_id": o.msg])
                if r.type == "error" || r["sending_state"] == nil { outs[id] = nil; f = 1 }
            }
            broadcast(o.chat, ["t": "up", "id": id, "f": f])
        }
    }

    private func ghost(_ sw: Swarm) {
        guard sw.receiving, !sw.placed, !sw.inChat else { return }
        if !sw.complete { lib.directGhost(sw.chat, name: sw.name, size: sw.size, add: true, path: nil, note: "Empfange …"); return }
        var note = "Schon da · wartet auf den Upload von \(sw.originName)"
        if sw.tookBy != nil { note = "Schon da · ein anderes Gerät lädt es zu Telegram hoch" }
        else if let f = sw.upFrac {
            // speed of the sender's upload, from the progress it reports
            let el = Date().timeIntervalSince(sw.upT0 ?? Date())
            let bytes = (f - sw.upF0) * Double(sw.size)
            let speed = el > 3 && bytes > 0 ? bytes / el : 0
            note = "Schon da · Telegram-Upload \(Int(f * 100)) %"
            if speed > 0 { note += " · " + ByteCountFormatter.string(fromByteCount: Int64(speed), countStyle: .file) + "/s · noch " + Self.etaText((1 - f) * Double(sw.size) / speed) }
            note += " · \(sw.originName)"
        }
        lib.directGhost(sw.chat, name: sw.name, size: sw.size, add: true, path: sw.url.path, note: note)
    }

    /// No word about the Telegram upload for a while (the sender went away) and the message is not there: one device that has the whole
    /// file uploads it – the one with the lowest id among those connected (not via hotspot).
    private func watchTakeOver() {
        for sw in swarms.values where !sw.only && sw.receiving && sw.complete && !sw.placed && !sw.took && sw.tookBy == nil && Date().timeIntervalSince(sw.lastUp) > 90 {
            if lib.offlineNow || lib.expensiveNet || !FileManager.default.fileExists(atPath: sw.url.path) { continue }
            let others = sw.members.filter { $0.value.count >= sw.n }.keys.compactMap { t in sessions.values.first { $0.tag == t }?.peerId }
            if others.contains(where: { $0 < myId }) { continue }
            takeOver(sw)
        }
    }
    private func takeOver(_ sw: Swarm) {
        sw.took = true
        // Telegram takes the name of the file: a link under the real name (the hidden copy has a dot name)
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("telefiles-direct-up", isDirectory: true).appendingPathComponent(UUID().uuidString, isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let link = dir.appendingPathComponent(sw.name)
        if (try? FileManager.default.linkItem(at: sw.url, to: link)) == nil { try? FileManager.default.copyItem(at: sw.url, to: link) }
        sw.tookLink = link
        Task {
            let r = await lib.client.call(["@type": "sendMessage", "chat_id": sw.chat, "input_message_content": [
                "@type": "inputMessageDocument",
                "document": ["@type": "inputDocument", "document": ["@type": "inputFileLocal", "path": link.path] as JSON, "disable_content_type_detection": true] as JSON] as JSON])
            if r.type == "error" { sw.took = false; sw.lastUp = Date(); AppLog.write("Direkt: Hochladen von „\(sw.name)“ nicht möglich: \(r.s("message") ?? "")"); return }
            sw.tookMsg = r.i("id")
            let fid = Int(r.d("content")?.d("document")?.d("document")?.i("id") ?? 0)
            lib.uploads.append(Upload(id: r.i("id"), name: sw.name, fileId: fid, chatId: sw.chat, size: sw.size, path: link.path))
            lib.directGhost(sw.chat, name: sw.name, size: 0, add: false)
            AppLog.write("Direkt: vom Absender nichts mehr gehört – „\(sw.name)“ wird von hier zu Telegram hochgeladen")
            tookQueue[sw.id] = (sw.chat, myId)
            sendTook()
        }
    }
    private func sendTook() { for (id, v) in tookQueue { broadcast(v.0, ["t": "took", "id": id, "by": v.1]) } }

    /// Someone else uploads it now: the sender cancels its own upload; everyone passes the news on once.
    private func took(_ id: String, by: String, from: Session) {
        if let sw = swarms[id] {
            if sw.tookSeen.contains(by) { return }
            sw.tookSeen.insert(by)
            if by != myId { sw.tookBy = by; ghost(sw); broadcast(sw.chat, ["t": "took", "id": id, "by": by]) }
        }
        guard let o = outs.removeValue(forKey: id) else { return }
        Task {
            let r = await lib.client.call(["@type": "getMessage", "chat_id": o.chat, "message_id": o.msg])
            guard r.type != "error", r["sending_state"] != nil else { return }
            _ = await lib.client.call(["@type": "deleteMessages", "chat_id": o.chat, "message_ids": [o.msg], "revoke": true])
            lib.uploads.removeAll { $0.id == o.msg }
            AppLog.write("Direkt: \(from.peerName) hat das Hochladen von „\(o.name)“ übernommen – hier abgebrochen")
        }
    }

    /// TDLib finished sending a message.
    func sendSucceeded(old: Int64, new: Int64) {
        if let k = outs.first(where: { $0.value.msg == old })?.key, let o = outs.removeValue(forKey: k) { broadcast(o.chat, ["t": "up", "id": k, "f": 1.0]) }
        guard let sw = swarms.values.first(where: { $0.took && $0.tookMsg == old }) else { return }
        tookQueue[sw.id] = nil
        tookDone.append((sw.chat, sw.name, sw.size, new, Date())); tookDone.removeAll { Date().timeIntervalSince($0.at) > 86_400 }
        AppLog.write("Direkt: „\(sw.name)“ von hier zu Telegram hochgeladen")
        place(sw)
    }

    /// A message arrived in a folder: when its file came here directly already, it takes the place the offline sync expects it at.
    func messageArrived(_ m: JSON) {
        if m["sending_state"] != nil { return }         // a message this device is sending itself
        let chat = m.i("chat_id")
        if m.d("content")?.type == "messageText" {
            guard let t = m.d("content")?.d("text")?.s("text") else { return }
            if t.hasPrefix(Self.chatMarker) {
                // the other person switched it on: taken here too (the oldest key message of the chat counts)
                Task {
                    guard let k = await scanKey(chat, Self.chatMarker), !KeyRing.shared.all().contains(where: { $0.chat && $0.scope == chat && $0.bytes == k }) else { return }
                    addChatKey(chat, k); AppLog.write("Direkt: im Chat „\(lib.chats[chat]?.s("title") ?? String(chat))“ eingeschaltet (von der anderen Seite)")
                }
            } else if Self.isServiceText(t) { addrMessage(t) }
            return
        }
        guard !swarms.isEmpty || !tookDone.isEmpty else { return }
        let p = Item.parse(m.d("content") ?? [:])
        guard let name = p.name?.replacingOccurrences(of: "/", with: "-") else { return }
        // uploaded from here after taking over, and now the sender's message came after all: ours goes again (same file twice)
        if let k = tookDone.firstIndex(where: { $0.chat == chat && $0.name == name && ($0.size == p.size || p.size == 0) && $0.msg != m.i("id") }) {
            let t = tookDone.remove(at: k)
            Task { _ = await lib.client.call(["@type": "deleteMessages", "chat_id": t.chat, "message_ids": [t.msg], "revoke": true]) }
            AppLog.write("Direkt: „\(name)“ kam doch noch vom Absender – die eigene Kopie wird entfernt")
            return
        }
        guard let sw = swarms.values.first(where: { $0.receiving && !$0.placed && $0.chat == chat && $0.name == name && ($0.size == p.size || p.size == 0) }) else { return }
        if sw.took && sw.tookMsg != 0 {
            let own = sw.tookMsg
            Task { _ = await lib.client.call(["@type": "deleteMessages", "chat_id": chat, "message_ids": [own], "revoke": true]) }
            lib.uploads.removeAll { $0.id == own }
        }
        sw.msg = m
        // still coming in: placed as soon as it is complete (the offline sync leaves it alone until then)
        if !sw.complete { sw.msgSeen = true; return }
        place(sw)
    }

    private func place(_ sw: Swarm) {
        guard !sw.placed else { return }
        sw.placed = true
        if let l = sw.tookLink { try? FileManager.default.removeItem(at: l.deletingLastPathComponent()) }
        lib.directGhost(sw.chat, name: sw.name, size: 0, add: false)
        if sw.inChat {
            // a chat: kept as the copy of the Telegram file, so opening it does not download it again
            guard let m = sw.msg, let fid = Item.parse(m.d("content") ?? [:]).file else { sw.placed = false; return }
            Task {
                let uid = await lib.client.call(["@type": "getFile", "file_id": fid]).d("remote")?.s("unique_id") ?? ""
                if !uid.isEmpty, let t = OfflineFiles.shared.adopt(uid: uid, name: sw.name, from: sw.url) {
                    sw.url = t; PieceStore.shared.setPath(id: sw.id, url: t)
                    AppLog.write("Direkt: „\(sw.name)“ war schon da, wird nicht noch einmal geladen")
                }
            }
            return
        }
        if let final = sw.final, (try? FileManager.default.moveItem(at: sw.url, to: final)) != nil {
            sw.url = final; PieceStore.shared.setPath(id: sw.id, url: final)       // it is still handed on from its new place
            AppLog.write("Direkt: „\(sw.name)“ war schon da, wird nicht noch einmal geladen")
        }
        lib.requestOfflineSync(after: 1)
    }

    /// The offline sync does not download a file that is coming in directly right now (or is complete and waits for its message).
    func expects(chat: Int64, name: String) -> Bool {
        swarms.values.contains { $0.receiving && !$0.placed && $0.chat == chat && $0.name == name && ($0.took || $0.complete || Date().timeIntervalSince($0.lastActive) < 120) && FileManager.default.fileExists(atPath: $0.url.path) }
    }

    private func cleanStale() {
        let fm = FileManager.default
        for f in lib.folders where lib.isOfflineRoot(f.id) {
            let dir = lib.offlineDir(f)
            for n in (try? fm.contentsOfDirectory(atPath: dir.path)) ?? [] where n.hasPrefix(".tfdirect-") {
                let u = dir.appendingPathComponent(n)
                if let d = (try? u.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate, Date().timeIntervalSince(d) > 86_400 { try? fm.removeItem(at: u) }
            }
        }
    }

    // MARK: beyond the network

    private struct Cand { let host: String; let port: UInt16 }
    private struct Remote { let dev: String; let name: String; let keys: [String]; let cands: [Cand]; let punch: [Cand]; let at: Date }
    private var remotes: [String: Remote] = [:]
    private var publicV4: String?
    private var lastPosted = ""
    private var rendezvousMsgs: [Int64: Int64] = [:]          // shared folder -> our address message there

    /// Our addresses: the network ones, global IPv6, and the public IPv4 (asked from a STUN server).
    private func myAddr() -> [String: Any] {
        var c: [[String: Any]] = []
        for a in Self.interfaceAddresses() { c.append(["h": a, "p": Int(listenPort)]) }
        var q: [[String: Any]] = []
        if let p = publicV4 { c.append(["h": p, "p": Int(listenPort)]); q.append(["h": p, "p": Int(punchPort)]) }
        return ["dev": myId, "name": Self.deviceName, "keys": KeyRing.shared.all().map(\.id), "c": c, "q": q]
    }
    nonisolated static func interfaceAddresses() -> [String] {
        var out: [String] = []
        var ifa: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifa) == 0, let first = ifa else { return out }
        defer { freeifaddrs(ifa) }
        for p in sequence(first: first, next: { $0.pointee.ifa_next }) {
            guard let sa = p.pointee.ifa_addr, (Int32(p.pointee.ifa_flags) & IFF_UP) != 0, (Int32(p.pointee.ifa_flags) & IFF_LOOPBACK) == 0 else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let fam = sa.pointee.sa_family
            guard fam == UInt8(AF_INET) || fam == UInt8(AF_INET6) else { continue }
            let len = socklen_t(fam == UInt8(AF_INET) ? MemoryLayout<sockaddr_in>.size : MemoryLayout<sockaddr_in6>.size)
            guard getnameinfo(sa, len, &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 else { continue }
            let h = String(cString: host).components(separatedBy: "%")[0]
            if fam == UInt8(AF_INET) {
                if h.hasPrefix("10.") || h.hasPrefix("192.168.") || (h.hasPrefix("172.") && (16...31).contains(Int(h.split(separator: ".")[1]) ?? 0)) { out.append(h) }
            } else {
                let l = h.lowercased()
                if !l.hasPrefix("fe80") && !l.hasPrefix("fd") && !l.hasPrefix("fc") && l != "::1" { out.append(h) }
            }
        }
        return Array(Set(out))
    }

    /// Once a minute: refresh our public address, leave our addresses in the settings channel, read the others', connect.
    private func internetRound() async {
        guard started, listenPort != 0 else { return }
        if let ip = await Self.stun(port: punchPort) { publicV4 = ip }
        guard let sc = await settingsChatId() else { return }
        let a = myAddr()
        let body = String(data: (try? JSONSerialization.data(withJSONObject: a, options: .sortedKeys)) ?? Data(), encoding: .utf8) ?? ""
        let stale = Date().timeIntervalSince1970 - UserDefaults.standard.double(forKey: "telefiles.directAddrAt") > 15 * 60
        if body != lastPosted || stale {
            let id = await postAddr(sc, a, old: Int64(UserDefaults.standard.integer(forKey: "telefiles.directAddrMsg")))
            if id != 0 { UserDefaults.standard.set(Int(id), forKey: "telefiles.directAddrMsg"); UserDefaults.standard.set(Date().timeIntervalSince1970, forKey: "telefiles.directAddrAt") }
            lastPosted = body
        }
        await readAddrs(sc)
        for chat in Set(swarms.values.filter { Date().timeIntervalSince($0.lastActive) < 1800 }.map(\.chat)) {
            if let k = folderKeyFor(chat) { await readAddrs(k.scope!) }
        }
        // remove our address from shared folders where nothing moves any more
        for (chat, msg) in rendezvousMsgs where !swarms.values.contains(where: { $0.chat == chat && Date().timeIntervalSince($0.lastActive) < 600 }) {
            _ = await lib.client.call(["@type": "deleteMessages", "chat_id": chat, "message_ids": [msg], "revoke": true]); rendezvousMsgs[chat] = nil
        }
        connectRemotes()
    }
    /// A file moves in a shared folder: our addresses go there too, so members elsewhere can reach us (removed again afterwards).
    private func rendezvous(_ chat: Int64) async {
        guard let k = folderKeyFor(chat), let folder = k.scope, rendezvousMsgs[folder] == nil else { return }
        let id = await postAddr(folder, myAddr(), old: 0)
        if id != 0 { rendezvousMsgs[folder] = id }
    }
    private func postAddr(_ chat: Int64, _ a: [String: Any], old: Int64) async -> Int64 {
        var a = a; a["t"] = Int(Date().timeIntervalSince1970)
        let json = String(data: (try? JSONSerialization.data(withJSONObject: a)) ?? Data(), encoding: .utf8) ?? "{}"
        let content: JSON = ["@type": "inputMessageText", "text": ["@type": "formattedText", "text": Self.addrMarker + "\n" + json] as JSON,
                             "link_preview_options": ["@type": "linkPreviewOptions", "is_disabled": true] as JSON]
        if old != 0 {
            let r = await lib.client.call(["@type": "editMessageText", "chat_id": chat, "message_id": old, "input_message_content": content])
            if r.type != "error" { return old }
        }
        let r = await lib.client.call(["@type": "sendMessage", "chat_id": chat, "input_message_content": content])
        return r.type == "error" ? 0 : r.i("id")
    }
    private func readAddrs(_ chat: Int64) async {
        let r = await lib.client.call(["@type": "searchChatMessages", "chat_id": chat, "query": Self.addrMarker, "from_message_id": 0, "offset": 0, "limit": 100])
        for m in r.a("messages") { if let t = m.d("content")?.d("text")?.s("text") { addrMessage(t) } }
    }
    private func addrMessage(_ text: String) {
        guard text.hasPrefix(Self.addrMarker), let nl = text.firstIndex(of: "\n"),
              let o = try? JSONSerialization.jsonObject(with: Data(text[text.index(after: nl)...].utf8)) as? [String: Any],
              let dev = o["dev"] as? String, dev != myId else { return }
        let at = Date(timeIntervalSince1970: (o["t"] as? Double) ?? Double((o["t"] as? Int) ?? 0))
        if Date().timeIntervalSince(at) > 3600 { return }
        if let old = remotes[dev], old.at > at { return }
        func cands(_ x: Any?) -> [Cand] { ((x as? [[String: Any]]) ?? []).compactMap { c in
            guard let h = c["h"] as? String, let p = (c["p"] as? Int) ?? (c["p"] as? NSNumber)?.intValue, p > 0, p < 65536 else { return nil }
            return Cand(host: h, port: UInt16(p)) } }
        remotes[dev] = Remote(dev: dev, name: o["name"] as? String ?? "Gerät", keys: o["keys"] as? [String] ?? [], cands: cands(o["c"]), punch: cands(o["q"]), at: at)
    }
    /// Direct tries to every address; in the first 10 s of the minute also the "both at once" way through the routers.
    private func connectRemotes() {
        for r in remotes.values {
            if Date().timeIntervalSince(r.at) > 3600 { remotes[r.dev] = nil; continue }
            guard let k = r.keys.compactMap({ KeyRing.shared.get($0) }).first(where: { sessions[sk(r.dev, $0.id)] == nil }), !connecting.contains("net:" + r.dev) else { continue }
            connecting.insert("net:" + r.dev)
            let myId = self.myId, punchPort = self.punchPort
            Task {
                defer { connecting.remove("net:" + r.dev) }
                for c in r.cands {
                    if let conn = await Self.connect(c.host, c.port, local: nil, timeout: 3) {
                        let lan = c.host.hasPrefix("192.168.") || c.host.hasPrefix("10.")
                        run(Session(conn: conn, initiator: true, key: k, remote: !lan, ready: true), expecting: nil); return
                    }
                }
                guard !r.punch.isEmpty else { return }
                let start = Date()
                while Date().timeIntervalSince(start) < 11 {
                    for c in r.punch {
                        if let conn = await Self.connect(c.host, c.port, local: punchPort, timeout: 1) {
                            AppLog.write("Direkt: Verbindung zu \(r.name) durch den Router geöffnet")
                            // both started: the device with the lower id leads the greeting
                            let lead = myId < r.dev
                            run(Session(conn: conn, initiator: lead, key: lead ? k : nil, remote: true, ready: true), expecting: nil); return
                        }
                    }
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                }
            }
        }
    }
    /// A TCP connection that is ready, or nil (optionally from a fixed local port, for the "both at once" way).
    nonisolated static func connect(_ host: String, _ port: UInt16, local: UInt16?, timeout: Int) async -> NWConnection? {
        let tcp = NWProtocolTCP.Options(); tcp.connectionTimeout = timeout
        let params = NWParameters(tls: nil, tcp: tcp)
        if let local, let lp = NWEndpoint.Port(rawValue: local) { params.requiredLocalEndpoint = .hostPort(host: .ipv4(.any), port: lp); params.allowLocalEndpointReuse = true }
        guard let p = NWEndpoint.Port(rawValue: port) else { return nil }
        let c = NWConnection(host: NWEndpoint.Host(host), port: p, using: params)
        let ok: Bool = await withCheckedContinuation { cont in
            let once = OnceFlag()
            c.stateUpdateHandler = { st in
                switch st {
                case .ready: if once.take() { cont.resume(returning: true) }
                case .failed, .cancelled, .waiting: if once.take() { cont.resume(returning: false) }
                default: break
                }
            }
            c.start(queue: DispatchQueue(label: "telefiles.direct.connect"))
            DispatchQueue.global().asyncAfter(deadline: .now() + .seconds(timeout + 1)) { if once.take() { cont.resume(returning: false) } }
        }
        if !ok { c.cancel(); return nil }
        c.stateUpdateHandler = nil
        return c
    }
    /// The public IPv4 as a STUN server sees it (from our punch port).
    nonisolated static func stun(port: UInt16) async -> String? {
        let params = NWParameters.udp
        if let lp = NWEndpoint.Port(rawValue: port) { params.requiredLocalEndpoint = .hostPort(host: .ipv4(.any), port: lp); params.allowLocalEndpointReuse = true }
        let c = NWConnection(host: "stun.l.google.com", port: 19302, using: params)
        c.start(queue: DispatchQueue(label: "telefiles.direct.stun"))
        defer { c.cancel() }
        var q = Data([0, 1, 0, 0, 0x21, 0x12, 0xA4, 0x42])
        var tx = [UInt8](repeating: 0, count: 12); _ = SecRandomCopyBytes(kSecRandomDefault, 12, &tx); q.append(contentsOf: tx)
        c.send(content: q, completion: .contentProcessed { _ in })
        let d: Data? = await withCheckedContinuation { cont in
            let once = OnceFlag()
            c.receiveMessage { d, _, _, _ in if once.take() { cont.resume(returning: d) } }
            DispatchQueue.global().asyncAfter(deadline: .now() + 2.5) { if once.take() { cont.resume(returning: nil) } }
        }
        guard let d, d.count > 20 else { return nil }
        let b = [UInt8](d); var i = 20
        while i + 4 <= b.count {
            let t = Int(b[i]) << 8 | Int(b[i + 1]), len = Int(b[i + 2]) << 8 | Int(b[i + 3])
            let v = i + 4
            if (t == 0x20 || t == 1), len >= 8, v + 8 <= b.count, b[v + 1] == 1 {
                let cookie: [UInt8] = [0x21, 0x12, 0xA4, 0x42]
                var parts: [String] = []
                for k in 0..<4 {
                    let raw: UInt8 = b[v + 4 + k]
                    let x: UInt8 = t == 0x20 ? raw ^ cookie[k] : raw
                    parts.append(String(x))
                }
                return parts.joined(separator: ".")
            }
            i = v + len + (len % 4 == 0 ? 0 : 4 - len % 4)
        }
        return nil
    }

    // MARK: text

    nonisolated static func etaText(_ sec: Double) -> String {
        let s = Int(sec.rounded(.up))
        return s < 60 ? "\(s) s" : s < 3600 ? "\(s / 60) min \(s % 60) s" : "\(s / 3600) h \((s % 3600) / 60) min"
    }
    /// "45 % · 12,4 MB/s · noch 8 s"
    nonisolated static func rateText(_ done: Int64, _ total: Int64, _ moved: Int64, _ since: Date) -> String {
        let el = max(Date().timeIntervalSince(since), 0.2)
        let speed = Double(moved) / el
        var t = "\(total > 0 ? Int(Double(done) / Double(total) * 100) : 0) %"
        if moved > 0 { t += " · " + ByteCountFormatter.string(fromByteCount: Int64(speed), countStyle: .file) + "/s" }
        if speed > 1000, done < total { t += " · noch " + etaText(Double(total - done) / speed) }
        return t
    }
}

// MARK: - helpers (usable off the main thread)

struct DKey: Sendable {
    let id: String, bytes: Data, scope: Int64?, chat: Bool      // scope nil: your account – every folder; chat: a chat with other people
    init(bytes: Data, scope: Int64?, chat: Bool = false) { self.bytes = bytes; self.scope = scope; self.chat = chat; id = SHA256.hash(data: bytes).prefix(6).map { String(format: "%02x", $0) }.joined() }
}
final class KeyRing: @unchecked Sendable {
    static let shared = KeyRing()
    private let lock = NSLock(); private var keys: [String: DKey] = [:]
    func add(_ k: DKey) { lock.lock(); keys[k.id] = k; lock.unlock() }
    func get(_ id: String) -> DKey? { lock.lock(); defer { lock.unlock() }; return keys[id] }
    func all() -> [DKey] { lock.lock(); defer { lock.unlock() }; return Array(keys.values) }
    func remove(_ id: String) { lock.lock(); keys[id] = nil; lock.unlock() }
}
/// Where the pieces of each file are written and read from (the connections do the disk work, not the main thread).
final class PieceStore: @unchecked Sendable {
    static let shared = PieceStore()
    private let lock = NSLock()
    private var handles: [String: FileHandle] = [:]
    private var paths: [String: URL] = [:]
    func open(id: String, url: URL, size: Int64) -> Bool {
        try? FileManager.default.removeItem(at: url)
        guard FileManager.default.createFile(atPath: url.path, contents: nil), let h = try? FileHandle(forWritingTo: url) else { return false }
        try? h.truncate(atOffset: UInt64(size))
        lock.lock(); handles[id] = h; paths[id] = url; lock.unlock()
        return true
    }
    func write(id: String, p: Int, data: Data) -> Bool {
        lock.lock(); defer { lock.unlock() }
        guard let h = handles[id] else { return false }
        do { try h.seek(toOffset: UInt64(p) * UInt64(Direct.PS)); try h.write(contentsOf: data); return true } catch { return false }
    }
    func read(id: String, url: URL, p: Int, len: Int) -> Data? {
        lock.lock(); let u = paths[id] ?? url; lock.unlock()
        guard let h = try? FileHandle(forReadingFrom: u) else { return nil }
        defer { try? h.close() }
        try? h.seek(toOffset: UInt64(p) * UInt64(Direct.PS))
        return try? h.read(upToCount: len)
    }
    func close(id: String) { lock.lock(); let h = handles.removeValue(forKey: id); lock.unlock(); try? h?.close() }
    func setPath(id: String, url: URL) { lock.lock(); paths[id] = url; lock.unlock() }
    func forget(id: String) { lock.lock(); paths[id] = nil; let h = handles.removeValue(forKey: id); lock.unlock(); try? h?.close() }
}
/// Pieces as bits, in the same order as Java's BitSet (bit i = byte i/8, bit i%8 from the lowest).
struct Bits {
    var b: [UInt8]; let n: Int
    init(n: Int) { self.n = n; b = [UInt8](repeating: 0, count: (n + 7) / 8) }
    init(base64: String, n: Int) { self.init(n: n); let d = [UInt8](Data(base64Encoded: base64) ?? Data()); for i in 0..<min(d.count, b.count) { b[i] = d[i] } }
    func get(_ i: Int) -> Bool { i >= 0 && i < n && b[i >> 3] & (1 << UInt8(i & 7)) != 0 }
    mutating func set(_ i: Int) { if i >= 0 && i < n { b[i >> 3] |= 1 << UInt8(i & 7) } }
    mutating func clear(_ i: Int) { if i >= 0 && i < n { b[i >> 3] &= ~(1 << UInt8(i & 7)) } }
    mutating func setAll() { for i in 0..<n { set(i) } }
    var count: Int { b.reduce(0) { $0 + $1.nonzeroBitCount } }
    func firstClear(from: Int) -> Int { var i = max(from, 0); while i < n && get(i) { i += 1 }; return i }
    var base64: String { var d = b; while let l = d.last, l == 0 { d.removeLast() }; return Data(d).base64EncodedString() }
}
final class OnceFlag: @unchecked Sendable {
    private let lock = NSLock(); private var done = false
    func take() -> Bool { lock.lock(); defer { lock.unlock() }; if done { return false }; done = true; return true }
}
extension String {
    /// The same number on every start (Swift's hashValue changes per run).
    var hashValueStable: Int { utf8.reduce(5381) { ($0 &* 33) &+ Int($1) } }
}

/// One encrypted connection: 4-byte length, then AES-GCM (nonce = direction + counter). First byte inside: 1 = JSON, 3 = a piece
/// ([id length][id][piece no.][data]). Everything that is sent goes through one queue, so frames leave in the order of their counters.
final class Session: @unchecked Sendable {
    let conn: NWConnection
    let initiator: Bool
    let remote: Bool
    private(set) var key: DKey?
    private(set) var peerId = ""
    private(set) var peerName = "Gerät"
    let tag = UUID().uuidString
    private var aes: SymmetricKey?
    private var sendCtr: UInt64 = 0, recvCtr: UInt64 = 0
    private let lock = NSLock()
    private var tail: Task<Void, Never>?
    private var closed = false
    private let q = DispatchQueue(label: "telefiles.direct")
    private var lastRecv = Date()
    var idle: TimeInterval { lock.lock(); defer { lock.unlock() }; return Date().timeIntervalSince(lastRecv) }

    init(conn: NWConnection, initiator: Bool, key: DKey? = nil, remote: Bool = false, ready: Bool = false) {
        self.conn = conn; self.initiator = initiator; self.key = key; self.remote = remote
        if !ready {
            conn.stateUpdateHandler = { [weak conn] st in
                switch st { case .failed, .waiting: conn?.cancel(); default: break }
            }
            conn.start(queue: q)
        }
    }
    func close() {
        lock.lock(); closed = true; lock.unlock()
        conn.cancel()
    }

    private func read(_ n: Int) async throws -> Data {
        try await withCheckedThrowingContinuation { c in
            conn.receive(minimumIncompleteLength: n, maximumLength: n) { d, _, _, e in
                if let d, d.count == n { c.resume(returning: d) } else { c.resume(throwing: e ?? NSError(domain: "direct", code: 1)) }
            }
        }
    }
    private func write(_ d: Data) async -> Bool {
        await withCheckedContinuation { (c: CheckedContinuation<Bool, Never>) in conn.send(content: d, completion: .contentProcessed { e in c.resume(returning: e == nil) }) }
    }

    func handshake() async throws {
        let magic = Data("TFD2".utf8)
        var mine = Data(count: 16)
        _ = mine.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 16, $0.baseAddress!) }
        let theirs: Data
        if initiator {
            guard let key else { throw NSError(domain: "direct", code: 5) }
            let hex = Array(key.id)
            let kid = Data(stride(from: 0, to: hex.count - 1, by: 2).map { UInt8(String(hex[$0...$0 + 1]), radix: 16) ?? 0 })
            _ = await write(magic + kid + mine)
            guard try await read(4) == magic else { throw NSError(domain: "direct", code: 2) }
            theirs = try await read(16)
        } else {
            guard try await read(4) == magic else { throw NSError(domain: "direct", code: 2) }
            let kid = try await read(6).map { String(format: "%02x", $0) }.joined()
            theirs = try await read(16)
            guard let k = KeyRing.shared.get(kid) else { throw NSError(domain: "direct", code: 6) }
            key = k
            _ = await write(magic + mine)
        }
        let salt = initiator ? mine + theirs : theirs + mine
        aes = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: key!.bytes), salt: salt, info: Data("tfdirect v2".utf8), outputByteCount: 32)
        try await sendFrameNow(1, try JSONSerialization.data(withJSONObject: ["t": "hello", "dev": Direct.myId, "name": Direct.deviceName]))
        let (type, body) = try await readFrame()          // fails when the other side has another key
        guard type == 1, let o = try JSONSerialization.jsonObject(with: body) as? [String: Any], o["t"] as? String == "hello", let id = o["dev"] as? String else { throw NSError(domain: "direct", code: 3) }
        peerId = id.lowercased()
        if let n = o["name"] as? String, !n.isEmpty { peerName = n }
    }

    private func nonce(_ dirInit: Bool, _ ctr: UInt64) -> AES.GCM.Nonce {
        var b = Data([dirInit ? 0 : 1, 0, 0, 0]); withUnsafeBytes(of: ctr.bigEndian) { b.append(contentsOf: $0) }
        return try! AES.GCM.Nonce(data: b)
    }
    /// Only from the send queue (or before it starts): the counter and the order on the wire must match.
    private func sendFrameNow(_ type: UInt8, _ payload: Data) async throws {
        guard let aes else { throw NSError(domain: "direct", code: 4) }
        let box = try AES.GCM.seal(Data([type]) + payload, using: aes, nonce: nonce(initiator, sendCtr)); sendCtr += 1
        var len = UInt32(box.ciphertext.count + 16).bigEndian
        var f = Data(bytes: &len, count: 4); f.append(box.ciphertext); f.append(box.tag)
        if !(await write(f)) { throw NSError(domain: "direct", code: 7) }
    }
    private func readFrame() async throws -> (UInt8, Data) {
        guard let aes else { throw NSError(domain: "direct", code: 4) }
        let len = Int(try await read(4).withUnsafeBytes { $0.loadUnaligned(as: UInt32.self).bigEndian })
        guard len >= 17, len < Direct.PS + 4096 else { throw NSError(domain: "direct", code: 4) }
        let body = try await read(len)
        let ctr = recvCtr; recvCtr += 1
        let box = try AES.GCM.SealedBox(nonce: nonce(!initiator, ctr), ciphertext: body.prefix(len - 16), tag: body.suffix(16))
        let plain = try AES.GCM.open(box, using: aes)
        return (plain[plain.startIndex], plain.dropFirst())
    }

    private func enqueue(_ job: @escaping @Sendable () async -> Void) {
        lock.lock(); if closed { lock.unlock(); return }
        let prev = tail; tail = Task { await prev?.value; await job() }; lock.unlock()
    }
    func postJSON(_ o: [String: Any]) {
        guard let d = try? JSONSerialization.data(withJSONObject: o) else { return }
        enqueue { [weak self] in do { try await self?.sendFrameNow(1, d) } catch { self?.close() } }
    }
    func postPiece(id: String, url: URL, p: Int, len: Int, sent: @escaping @Sendable (Int) -> Void) {
        enqueue { [weak self] in
            guard let self, let data = PieceStore.shared.read(id: id, url: url, p: p, len: len) else { return }
            var buf = Data([UInt8(id.utf8.count)]); buf.append(Data(id.utf8))
            var pp = UInt32(p).bigEndian; buf.append(Data(bytes: &pp, count: 4)); buf.append(data)
            do { try await self.sendFrameNow(3, buf); sent(data.count) } catch { self.close() }
        }
    }

    func readLoop(onJSON: @escaping @Sendable (JSON) async -> Void, onPiece: @escaping @Sendable (String, Int, Int) async -> Void) async throws {
        while true {
            let (type, body) = try await readFrame()
            lock.lock(); lastRecv = Date(); lock.unlock()
            if type == 1 {
                guard let o = try JSONSerialization.jsonObject(with: body) as? [String: Any] else { continue }
                if o["t"] as? String == "ping" { continue }
                await onJSON(o)
            } else if type == 3 {
                let b = [UInt8](body)
                guard b.count > 5 else { continue }
                let il = Int(b[0]); guard b.count > 1 + il + 4 else { continue }
                let id = String(decoding: b[1..<(1 + il)], as: UTF8.self)
                var pv: UInt32 = 0
                for k in 0..<4 { pv = (pv << 8) | UInt32(b[1 + il + k]) }
                let p = Int(pv)
                let data = Data(b[(5 + il)...])
                if PieceStore.shared.write(id: id, p: p, data: data) { await onPiece(id, p, data.count) }
            }
        }
    }
}
