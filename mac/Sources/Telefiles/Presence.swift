import SwiftUI

/// Who is there in a shared folder: the members with their Telegram status (online, last seen), who is in this very folder right now, and
/// where the others are in a video or a song. "Here" and the play positions come from the other devices over the direct connection
/// (the same messages as on the phone).
@MainActor
final class MacPresence: ObservableObject {
    static let shared = MacPresence()
    struct Person: Identifiable { let id: Int64; let name: String; let photo: Int?; let status: String; let online: Bool; let rank: Int; let here: Bool }
    struct Pos { let uid: Int64; let name: String; let ms: Int64; let dur: Int64; let playing: Bool; let at: Date }
    @Published private(set) var people: [Person] = []
    @Published private(set) var forChat: Int64 = 0
    @Published private(set) var rev = 0
    private var here: [Int64: [Int64: (String, Date)]] = [:]          // chat -> user -> (name, until)
    private var positions: [String: [Int64: Pos]] = [:]                // file -> user -> position
    private var lib: Library { Library.shared }

    func hereIn(_ chat: Int64) -> [(Int64, String)] { (here[chat] ?? [:]).filter { $0.value.1 > Date() && $0.key != lib.myUserId }.map { ($0.key, $0.value.0) } }
    func positionsOf(_ key: String) -> [Pos] { (positions[key] ?? [:]).values.filter { Date().timeIntervalSince($0.at) < 12 && $0.uid != lib.myUserId } }

    /// From another device (Direct).
    func onMessage(_ o: JSON) {
        let uid = o.i("uid"); guard uid != 0, uid != lib.myUserId else { return }
        switch o.s("t") {
        case "here": here[o.i("chat"), default: [:]][uid] = (o.s("name") ?? "", Date().addingTimeInterval(40)); rev += 1
        case "gone": here[o.i("chat")]?[uid] = nil; rev += 1
        case "pos":
            positions[o.s("key") ?? "", default: [:]][uid] = Pos(uid: uid, name: o.s("name") ?? "", ms: o.i("ms"), dur: o.i("dur"), playing: o["play"] as? Bool ?? false, at: Date())
            record(key: o.s("key") ?? "", chat: o.i("chat"), uid: uid, name: o.s("name") ?? "", ms: o.i("ms"), dur: o.i("dur"), at: Int64(Date().timeIntervalSince1970 * 1000))
            rev += 1
        default: break
        }
    }

    // how far everyone got, kept (also when they are offline): every device keeps what it saw and passes it on when it meets another
    struct Seen: Codable { let uid: Int64; let name: String; let ms: Int64; let dur: Int64; let at: Int64; let chat: Int64
        var done: Bool { dur > 0 && ms >= dur - 15_000 } }
    private lazy var seen: [String: [Int64: Seen]] = {
        guard let d = try? Data(contentsOf: Self.seenFile), let l = try? JSONDecoder().decode([String: [Seen]].self, from: d) else { return [:] }
        return l.mapValues { Dictionary($0.map { ($0.uid, $0) }, uniquingKeysWith: { a, b in a.at > b.at ? a : b }) }
    }()
    private static var seenFile: URL { CacheSettings.directory.appendingPathComponent("presence-seen.json") }
    private var saveQueued = false
    func record(key: String, chat: Int64, uid: Int64, name: String, ms: Int64, dur: Int64, at: Int64) {
        guard !key.isEmpty, uid != 0 else { return }
        if let old = seen[key]?[uid], old.at >= at { return }
        let prevName = seen[key]?[uid]?.name ?? ""
        seen[key, default: [:]][uid] = Seen(uid: uid, name: name.isEmpty ? prevName : name, ms: ms, dur: dur, at: at, chat: chat)
        rev += 1
        if !saveQueued { saveQueued = true; Task { try? await Task.sleep(nanoseconds: 5_000_000_000); saveQueued = false; saveSeen() } }
    }
    private func saveSeen() {
        let cut = Int64(Date().timeIntervalSince1970 * 1000) - 90 * 86_400_000
        let l = seen.mapValues { $0.values.filter { $0.at > cut } }.filter { !$0.value.isEmpty }
        if let d = try? JSONEncoder().encode(l) { try? d.write(to: Self.seenFile) }
    }
    func seenOf(_ key: String) -> [Seen] { (seen[key] ?? [:]).values.sorted { $0.at > $1.at } }
    /// What this device knows, for a device it just met (only folders both may see).
    func db(_ allowed: (Int64) -> Bool) -> [[String: Any]] {
        var out: [[String: Any]] = []
        for (k, m) in seen { for x in m.values where allowed(x.chat) { out.append(["k": k, "u": x.uid, "n": x.name, "ms": x.ms, "d": x.dur, "at": x.at, "c": x.chat]) } }
        return out
    }

    private var myName = ""
    private func me() async -> String {
        if myName.isEmpty {
            let u = await lib.client.call(["@type": "getUser", "user_id": lib.myUserId])
            myName = [u.s("first_name") ?? "", u.s("last_name") ?? ""].filter { !$0.isEmpty }.joined(separator: " ")
            if myName.isEmpty { myName = Direct.deviceName }
        }
        return myName
    }

    /// While a shared folder is open: tell the others every 15 s, and read who is online every 30 s.
    func watch(_ chat: Int64) async {
        forChat = chat
        var n = 0
        while !Task.isCancelled {
            Direct.shared.presence(chat, ["t": "here", "chat": chat, "uid": lib.myUserId, "name": await me()])
            if n % 2 == 0 { await load(chat) }
            n += 1
            try? await Task.sleep(nanoseconds: 15_000_000_000)
        }
        Direct.shared.presence(chat, ["t": "gone", "chat": chat, "uid": lib.myUserId])
        if forChat == chat { forChat = 0 }
    }

    private func load(_ chat: Int64) async {
        var ids: [Int64] = (await lib.folderMembers(chat)).map(\.id)
        let hereIds = Set(hereIn(chat).map(\.0))
        for h in hereIds where !ids.contains(h) { ids.append(h) }
        let now = Int64(Date().timeIntervalSince1970)
        var out: [Person] = []
        for id in ids where id != lib.myUserId && id != 0 {
            let u = await lib.client.call(["@type": "getUser", "user_id": id])
            if u.type == "error" { continue }
            let name = [u.s("first_name") ?? "", u.s("last_name") ?? ""].filter { !$0.isEmpty }.joined(separator: " ")
            let st = u.d("status")
            var text = "vor langer Zeit online", online = false, rank = 6
            switch st?.type {
            case "userStatusOnline": text = "online"; online = true; rank = 1
            case "userStatusRecently": text = "kürzlich online"; rank = 2
            case "userStatusOffline": let w = st?.i("was_online") ?? 0; text = "zuletzt " + Self.ago(now - w, w); rank = 3
            case "userStatusLastWeek": text = "in dieser Woche online"; rank = 4
            case "userStatusLastMonth": text = "in diesem Monat online"; rank = 5
            default: break
            }
            let h = hereIds.contains(id)
            let photo: Int? = u.d("profile_photo")?.d("small").map { Int($0.i("id")) }
            out.append(Person(id: id, name: name.isEmpty ? "Unbekannt" : name, photo: photo, status: h ? "gerade in diesem Ordner" : text, online: online || h, rank: h ? 0 : rank, here: h))
        }
        if forChat == chat { people = out.sorted { ($0.rank, $0.name.lowercased()) < ($1.rank, $1.name.lowercased()) } }
    }
    private static func ago(_ sec: Int64, _ at: Int64) -> String {
        let d = Date(timeIntervalSince1970: TimeInterval(at))
        if sec < 60 { return "gerade eben" }
        if sec < 3600 { return "vor \(sec / 60) Min." }
        if sec < 86_400 { return "um " + d.formatted(date: .omitted, time: .shortened) }
        return "am " + d.formatted(date: .numeric, time: .omitted)
    }

    /// Our own play position (every 2 s while something plays), for the others' timelines.
    private var lastSent = Date.distantPast
    func report(key: String?, ms: Int64, dur: Int64, playing: Bool) {
        guard let key, let chat = lib.selected?.id, Direct.shared.isShared(chat), Date().timeIntervalSince(lastSent) >= 2 else { return }
        lastSent = Date()
        Task { record(key: key, chat: chat, uid: lib.myUserId, name: await me(), ms: ms, dur: dur, at: Int64(Date().timeIntervalSince1970 * 1000)) }
        Task { Direct.shared.presence(chat, ["t": "pos", "chat": chat, "key": key, "uid": lib.myUserId, "name": await me(), "ms": ms, "dur": dur, "play": playing]) }
    }
}

/// A round profile picture of a Telegram user (the first letter while it loads).
struct PersonAvatar: View {
    let name: String
    let photo: Int?
    var size: CGFloat = 24
    @State private var img: NSImage?
    var body: some View {
        ZStack {
            Circle().fill(Color.accentColor.opacity(0.25))
            if let img { Image(nsImage: img).resizable().scaledToFill() }
            else { Text(String(name.prefix(1)).uppercased()).font(.system(size: size * 0.45, weight: .semibold)) }
        }
        .frame(width: size, height: size).clipShape(Circle())
        .task(id: photo) { if let photo, let p = await Library.shared.path(forFile: photo) { img = NSImage(contentsOfFile: p) } }
    }
}

/// Above the files of a shared folder: three faces and "Anna und 12 weitere sind online"; a click shows everyone.
struct PresencePill: View {
    @ObservedObject var pr = MacPresence.shared
    let chat: Int64
    @State private var open = false
    var body: some View {
        let people = pr.forChat == chat ? pr.people : []
        let hereN = pr.hereIn(chat).count
        let online = people.filter(\.online)
        let shown = Array((people.filter(\.here) + online.filter { !$0.here } + people.filter { !$0.online }).prefix(3))
        let text: String = {
            if people.isEmpty && hereN == 0 { return "Wer ist da?" }
            if hereN > 0 { return (people.first(where: \.here)?.name ?? "Jemand") + (hereN > 1 ? " und \(hereN - 1) weitere sind gerade hier" : " ist gerade hier") + (online.count > hereN ? " · \(online.count) online" : "") }
            if let f = online.first { return f.name + (online.count > 1 ? " und \(online.count - 1) weitere sind online" : " ist online") }
            return "Gerade niemand online · \(people.count) Mitglieder"
        }()
        Button { open = true } label: {
            HStack(spacing: 8) {
                ZStack(alignment: .leading) {
                    ForEach(Array(shown.enumerated()), id: \.element.id) { i, p in
                        PersonAvatar(name: p.name, photo: p.photo, size: 22)
                            .overlay(Circle().stroke(Color(nsColor: .windowBackgroundColor), lineWidth: 1.5))
                            .overlay(alignment: .bottomTrailing) { if p.online { Circle().fill(p.here ? Color.accentColor : .green).frame(width: 7, height: 7) } }
                            .offset(x: CGFloat(i) * 14)
                    }
                }
                .frame(width: CGFloat(22 + 14 * max(shown.count - 1, 0)), height: 22, alignment: .leading)
                Text(text).font(.callout).foregroundStyle(.secondary).lineLimit(1)
            }
            .padding(.horizontal, 10).padding(.vertical, 5)
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .help("Wer ist da? Mitglieder, wer online ist und wer gerade in diesem Ordner ist")
        .task(id: chat) { await pr.watch(chat) }
        .popover(isPresented: $open, arrowEdge: .bottom) {
            VStack(alignment: .leading, spacing: 0) {
                Text("Wer ist da?").font(.headline).padding(12)
                Divider()
                if people.isEmpty {
                    Text("Die Mitgliederliste eines Kanals zeigt Telegram nur seinen Admins. Wer gerade in diesem Ordner ist, erscheint hier, sobald sein Gerät direkt verbunden ist.")
                        .font(.callout).foregroundStyle(.secondary).padding(12).frame(width: 300, alignment: .leading)
                } else {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 10) {
                            ForEach(people) { p in
                                HStack(spacing: 10) {
                                    PersonAvatar(name: p.name, photo: p.photo, size: 34)
                                        .overlay(alignment: .bottomTrailing) { if p.online { Circle().fill(p.here ? Color.accentColor : .green).frame(width: 10, height: 10).overlay(Circle().stroke(Color(nsColor: .windowBackgroundColor), lineWidth: 2)) } }
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(p.name).font(.callout.weight(.medium)).lineLimit(1)
                                        Text(p.status).font(.caption).foregroundStyle(p.here ? Color.accentColor : .secondary)
                                    }
                                }
                            }
                        }
                        .padding(12)
                    }
                    .frame(width: 300).frame(maxHeight: 420)
                }
            }
        }
    }
}

/// The others on the timeline of a video or song: their face at the place they are, with their name.
struct PlayMarkers: View {
    @ObservedObject var pr = MacPresence.shared
    let key: String?
    var light = false
    @State private var tick = 0
    @State private var showSeen = false
    static func when(_ at: Int64) -> String {
        let s = (Int64(Date().timeIntervalSince1970 * 1000) - at) / 1000
        return s < 60 ? "gerade eben" : s < 3600 ? "vor \(s / 60) Min." : s < 86_400 ? "vor \(s / 3600) Std." : s < 172_800 ? "gestern" : "vor \(s / 86_400) Tagen"
    }
    var body: some View {
        let others = key.map { pr.positionsOf($0) } ?? []
        let seen = key.map { pr.seenOf($0) } ?? []
        let them = seen.filter { $0.uid != Library.shared.myUserId }
        let _ = (pr.rev, tick)
        if !others.isEmpty || !them.isEmpty {
            VStack(alignment: .leading, spacing: 2) {
              if !others.isEmpty {
                GeometryReader { g in
                    ForEach(others, id: \.uid) { p in
                        // when they are playing, their place moves on by itself between two messages
                        let ms = p.playing ? p.ms + Int64(Date().timeIntervalSince(p.at) * 1000) : p.ms
                        let f = p.dur > 0 ? min(1, max(0, Double(ms) / Double(p.dur))) : 0
                        VStack(spacing: 0) {
                            Circle().fill(Color.accentColor).frame(width: 18, height: 18)
                                .overlay(Text(String(p.name.prefix(1)).uppercased()).font(.system(size: 9, weight: .bold)).foregroundStyle(.white))
                                .overlay(Circle().stroke(light ? Color.white : Color(nsColor: .windowBackgroundColor), lineWidth: 1.5))
                            Rectangle().fill(light ? Color.white : Color.accentColor).frame(width: 2, height: 5)
                        }
                        .help(p.name)
                        .offset(x: (g.size.width - 18) * f)
                    }
                }
                .frame(height: 24)
                Text(others.map { "\($0.name.components(separatedBy: " ").first ?? $0.name) \(Self.clock($0.playing ? $0.ms + Int64(Date().timeIntervalSince($0.at) * 1000) : $0.ms))" }.joined(separator: " · "))
                    .font(.caption2).foregroundStyle(light ? Color.white : .secondary).lineLimit(1)
              }
              // who has watched or listened to it, and how far (kept, also while they are offline)
              if let first = them.first {
                Button { showSeen = true } label: {
                    Label((first.name.components(separatedBy: " ").first ?? first.name) + (them.count > 1 ? " und \(them.count - 1) weitere haben reingeschaut" : " hat reingeschaut"), systemImage: "eye")
                        .font(.caption2).foregroundStyle(light ? Color.white : Color.accentColor).lineLimit(1)
                }
                .buttonStyle(.plain)
                .popover(isPresented: $showSeen) {
                    VStack(alignment: .leading, spacing: 0) {
                        Text("Wer hat es gesehen?").font(.headline).padding(12)
                        Divider()
                        ScrollView {
                            VStack(alignment: .leading, spacing: 12) {
                                ForEach(seen, id: \.uid) { p in
                                    VStack(alignment: .leading, spacing: 3) {
                                        HStack {
                                            Text(p.uid == Library.shared.myUserId ? "Du" : p.name).font(.callout.weight(.medium)).lineLimit(1)
                                            Spacer()
                                            Text(p.done ? "fertig" : "\(Self.clock(p.ms)) von \(Self.clock(p.dur))").font(.caption).foregroundStyle(.secondary).monospacedDigit()
                                        }
                                        ProgressView(value: p.done ? 1 : (p.dur > 0 ? min(1, Double(p.ms) / Double(p.dur)) : 0))
                                        Text(Self.when(p.at)).font(.caption2).foregroundStyle(.secondary)
                                    }
                                }
                            }
                            .padding(12)
                        }
                        .frame(width: 300).frame(maxHeight: 420)
                    }
                }
              }
            }
            .task { while !Task.isCancelled { try? await Task.sleep(nanoseconds: 3_000_000_000); tick += 1 } }
        }
    }
    static func clock(_ ms: Int64) -> String { let s = Int(ms / 1000); return s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String(format: "%d:%02d", s / 60, s % 60) }
}
