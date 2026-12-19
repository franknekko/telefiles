import Foundation
import AVFoundation

/// Where you are in audio and video files – the same store as on the phone ("TELEFILES-WAVES v1" in the settings channel), so you can
/// stop on one device and go on on the other. Per file (its Telegram unique id): position, length, when you last listened, when you
/// finished it. Waveforms and loudness from the phone are kept unchanged and handed on.
@MainActor
final class Listening: ObservableObject {
    static let shared = Listening()
    static let marker = "TELEFILES-WAVES v1"
    @Published private(set) var rev = 0

    struct State { let pos: Int64; let len: Int64; let last: Int64; let done: Int64
        var started: Bool { last > 0 && done == 0 }
        /// What is left, 0…1 (nil when the length is unknown).
        func left(_ lenFallback: Int64) -> Double? { let l = len > 0 ? len : lenFallback; return l > 0 ? max(0, min(1, 1 - Double(pos) / Double(l))) : nil }
    }

    // the whole document, as the phone writes it: v, w (waveforms), u (last used day), l (loudness), p, t, f, d
    private var maps: [String: [String: Any]] = [:]
    private var loaded = false
    private var dirty = false
    private var pushTask: Task<Void, Never>?
    // pinned folders and files, shared with the phone: whoever changed them last wins (keys as on the phone: "f<chat>" and "<chat>-<msg>")
    private var pinsAt: Int64 = 0
    private var pinsList: [String] = []
    // the YouTube channels, shared the same way: the newer list wins
    private var ytAt: Int64 = 0
    private var ytList: [[String: Any]] = []
    func ytChanged(_ l: [[String: Any]]) { load(); ytList = l; ytAt = Self.nowMs(); dirty = true; saveLocal(); schedulePush() }
    func pinsChanged(_ macIds: [String]) {
        load(); pinsList = macIds.map { Self.sharedKey($0) }; pinsAt = Self.nowMs(); dirty = true; saveLocal(); schedulePush()
    }
    static func sharedKey(_ id: String) -> String { id.hasPrefix("i") ? String(id.dropFirst()) : id }
    static func macKey(_ k: String) -> String { k.hasPrefix("f") ? k : "i" + k }
    private var file: URL { CacheSettings.directory.appendingPathComponent("waves.json") }

    private func load() {
        if loaded { return }; loaded = true
        guard let d = try? Data(contentsOf: file), let o = try? JSONSerialization.jsonObject(with: d) as? [String: Any] else { return }
        for k in ["w", "u", "l", "p", "t", "f", "d"] { maps[k] = o[k] as? [String: Any] ?? [:] }
        if let p = o["pins"] as? [String: Any] { pinsAt = (p["at"] as? NSNumber)?.int64Value ?? 0; pinsList = p["list"] as? [String] ?? [] }
        if let p = o["yt"] as? [String: Any] { ytAt = (p["at"] as? NSNumber)?.int64Value ?? 0; ytList = p["list"] as? [[String: Any]] ?? [] }
    }
    private func json() -> [String: Any] {
        var o: [String: Any] = ["v": 1]
        for k in ["w", "u", "l", "p", "t", "f", "d"] { o[k] = maps[k] ?? [:] }
        o["pins"] = ["at": pinsAt, "list": pinsList] as [String: Any]
        o["yt"] = ["at": ytAt, "list": ytList] as [String: Any]
        return o
    }
    private func saveLocal() { if let d = try? JSONSerialization.data(withJSONObject: json()) { try? d.write(to: file) } }
    private func num(_ k: String, _ key: String) -> Int64? { (maps[k]?[key] as? NSNumber)?.int64Value }
    private static func today() -> Int64 { Int64(Date().timeIntervalSince1970 / 86400) }
    nonisolated private static func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
    /// Where to go on: a little before the saved place (like on the phone) – 3 s, 10 s after more than an hour away, 20 s after more than a day.
    nonisolated static func resumeMs(_ st: State) -> Int64 {
        let away = nowMs() - st.last
        let back: Int64 = away > 86_400_000 ? 20_000 : away > 3_600_000 ? 10_000 : 3_000
        return max(5_001, st.pos - back)
    }

    /// The waveform (900 points, 0…1) the phone computed for this file, when known.
    func peaks(_ key: String?) -> [Float]? {
        guard let key else { return nil }
        load()
        guard let b64 = maps["w"]?[key] as? String, let d = Data(base64Encoded: b64) else { return nil }
        return d.map { Float($0) / 255 }
    }
    /// Loudness (LUFS) the phone measured, when known.
    func loudness(_ key: String?) -> Double? { key.flatMap { load(); return (maps["l"]?[$0] as? NSNumber)?.doubleValue } }

    func state(_ key: String?) -> State? {
        guard let key else { return nil }
        load()
        let t = num("t", key), f = num("f", key), p = num("p", key)
        if t == nil && f == nil && p == nil { return nil }
        return State(pos: p ?? 0, len: num("d", key) ?? 0, last: t ?? 1, done: f ?? 0)
    }

    /// Saves where you are. Less than a minute left (short pieces: the last tenth) counts as finished.
    func save(_ key: String, ms: Int64, length: Int64, ended: Bool = false) {
        load()
        if length > 0 { maps["d", default: [:]][key] = length }
        let len = length > 0 ? length : (num("d", key) ?? 0)
        let finished = ended || (len > 0 && ms > len - min(60_000, len / 10))
        if finished { if maps["f"]?[key] == nil { maps["f", default: [:]][key] = Self.nowMs() }; maps["p"]?[key] = nil }
        else if ms > 3000 { maps["p", default: [:]][key] = ms; maps["f"]?[key] = nil }
        maps["t", default: [:]][key] = Self.nowMs()
        maps["u", default: [:]][key] = Self.today()
        dirty = true; saveLocal(); rev += 1
        schedulePush()
    }

    // ---- shared through the settings channel (newest document wins per file: whoever listened last)

    private func settingsChat(_ lib: Library) -> Int64? {
        lib.chats.first(where: { $0.value.s("title") == Library.settingsTitle && lib.isManaged($0.value) })?.key
    }
    private func findDocs(_ lib: Library) async -> [(msg: Int64, file: Int)] {
        guard let sc = settingsChat(lib) else { return [] }
        var out: [(Int64, Int)] = []; var from: Int64 = 0
        for _ in 0..<15 {
            let r = await lib.client.call(["@type": "getChatHistory", "chat_id": sc, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
            let ms = r.a("messages"); if r.type == "error" || ms.isEmpty { break }
            for m in ms {
                guard let c = m.d("content"), (c.d("caption")?.s("text") ?? "").hasPrefix(Self.marker), let fid = c.d("document")?.d("document")?.i("id") else { continue }
                out.append((m.i("id"), Int(fid)))
            }
            from = ms.last!.i("id")
        }
        return out
    }
    private static func gunzip(_ path: String) -> Data? {
        let p = Process(); p.executableURL = URL(fileURLWithPath: "/usr/bin/gunzip"); p.arguments = ["-c", path]
        let pipe = Pipe(); p.standardOutput = pipe
        guard (try? p.run()) != nil else { return nil }
        let d = pipe.fileHandleForReading.readDataToEndOfFile(); p.waitUntilExit()
        return p.terminationStatus == 0 ? d : nil
    }
    private static func gzip(_ data: Data, to url: URL) -> Bool {
        let raw = url.deletingPathExtension()
        guard (try? data.write(to: raw)) != nil else { return false }
        try? FileManager.default.removeItem(at: url)
        let p = Process(); p.executableURL = URL(fileURLWithPath: "/usr/bin/gzip"); p.arguments = ["-f", raw.path]
        guard (try? p.run()) != nil else { return false }
        p.waitUntilExit()
        return p.terminationStatus == 0
    }

    /// Takes over what the other devices saved (called on start and before every upload of our own state).
    func pull(_ lib: Library) async {
        load()
        guard let newest = await findDocs(lib).first, let path = await lib.path(forFile: newest.file),
              let data = Self.gunzip(path), let all = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
        var changed = false
        for k in ["w", "l"] { for (key, v) in (all[k] as? [String: Any] ?? [:]) where maps[k]?[key] == nil { maps[k, default: [:]][key] = v; changed = true } }
        for (key, v) in (all["d"] as? [String: Any] ?? [:]) where maps["d"]?[key] == nil { maps["d", default: [:]][key] = v; changed = true }
        let theirsT = all["t"] as? [String: Any] ?? [:]
        for (key, tv) in theirsT {
            let theirs = (tv as? NSNumber)?.int64Value ?? 0
            if theirs > (num("t", key) ?? 0) {
                maps["t", default: [:]][key] = theirs
                if let p = (all["p"] as? [String: Any])?[key] { maps["p", default: [:]][key] = p } else { maps["p"]?[key] = nil }
                if let f = (all["f"] as? [String: Any])?[key] { maps["f", default: [:]][key] = f } else { maps["f"]?[key] = nil }
                changed = true
            }
        }
        for (key, uv) in (all["u"] as? [String: Any] ?? [:]) { let u = (uv as? NSNumber)?.int64Value ?? 0; if u > (num("u", key) ?? 0) { maps["u", default: [:]][key] = u } }
        // pins: the newer list wins; the very first time both are kept (theirs first, then the ones only this Mac had)
        if let p = all["pins"] as? [String: Any] {
            let theirsAt = (p["at"] as? NSNumber)?.int64Value ?? 0, theirs = p["list"] as? [String] ?? []
            if pinsAt == 0 {
                let mine = Pins.shared.list.map { Self.sharedKey($0) }
                pinsList = theirs + mine.filter { !theirs.contains($0) }
                pinsAt = pinsList == theirs ? max(theirsAt, 1) : Self.nowMs()
                if pinsList != theirs { dirty = true; schedulePush() }
                Pins.shared.apply(pinsList.map { Self.macKey($0) }); changed = true
            } else if theirsAt > pinsAt {
                pinsAt = theirsAt; pinsList = theirs
                Pins.shared.apply(theirs.map { Self.macKey($0) }); changed = true
            }
        } else if pinsAt == 0, !Pins.shared.list.isEmpty {
            pinsList = Pins.shared.list.map { Self.sharedKey($0) }; pinsAt = Self.nowMs(); dirty = true; schedulePush(); changed = true
        }
        // YouTube channels: the newer list wins; the first time both are kept
        if let p = all["yt"] as? [String: Any] {
            let theirsAt = (p["at"] as? NSNumber)?.int64Value ?? 0, theirs = p["list"] as? [[String: Any]] ?? []
            if ytAt == 0 {
                let ids = Set(theirs.compactMap { $0["id"] as? String })
                let mine = YouTube.shared.channels.filter { !ids.contains($0.id) }.map { ["id": $0.id, "title": $0.title] as [String: Any] }
                ytList = theirs + mine
                ytAt = mine.isEmpty ? max(theirsAt, 1) : Self.nowMs()
                if !mine.isEmpty { dirty = true; schedulePush() }
                YouTube.shared.applyShared(ytList); changed = true
            } else if theirsAt > ytAt { ytAt = theirsAt; ytList = theirs; YouTube.shared.applyShared(theirs); changed = true }
        } else if ytAt == 0, !YouTube.shared.channels.isEmpty {
            ytList = YouTube.shared.channels.map { ["id": $0.id, "title": $0.title] }; ytAt = Self.nowMs(); dirty = true; schedulePush(); changed = true
        }
        if changed { saveLocal(); rev += 1 }
    }

    private func schedulePush() {
        if pushTask != nil { return }
        pushTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 60_000_000_000)
            await self?.push()
            self?.pushTask = nil
        }
    }
    /// Writes our state to the settings channel (after taking over the newest one, so nothing of the phone gets lost); older copies go.
    func push() async {
        let lib = Library.shared
        guard dirty, !lib.expensiveNet, let sc = settingsChat(lib) else { return }
        await pull(lib)
        let old = await findDocs(lib)
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("telefiles-waves.json.gz")
        guard let data = try? JSONSerialization.data(withJSONObject: json()), Self.gzip(data, to: url) else { return }
        let r = await lib.client.call(["@type": "sendMessage", "chat_id": sc, "input_message_content": [
            "@type": "inputMessageDocument",
            "document": ["@type": "inputDocument", "document": ["@type": "inputFileLocal", "path": url.path] as JSON, "disable_content_type_detection": true] as JSON,
            "caption": ["@type": "formattedText", "text": "\(Self.marker) t=\(Int(Date().timeIntervalSince1970))"] as JSON] as JSON])
        if r.type == "error" { return }
        dirty = false
        if !old.isEmpty { _ = await lib.client.call(["@type": "deleteMessages", "chat_id": sc, "message_ids": old.map { $0.msg }, "revoke": true]) }
    }
}

extension Item {
    /// The Telegram unique id of an audio or video file (the same on every device) – the key of its listening state.
    var mediaKey: String? {
        guard kind == .file, let c = messages.first?.d("content") else { return nil }
        let f = c.d("audio")?.d("audio") ?? c.d("video")?.d("video") ?? c.d("voice_note")?.d("voice") ?? c.d("video_note")?.d("video") ?? (stream != nil ? c.d("document")?.d("document") : nil)
        return f?.d("remote")?.s("unique_id").flatMap { $0.isEmpty ? nil : $0 }
    }
    /// Length in ms from the message (0 when unknown).
    var mediaLength: Int64 {
        guard let c = messages.first?.d("content") else { return 0 }
        let s = c.d("audio")?.i("duration") ?? c.d("video")?.i("duration") ?? c.d("voice_note")?.i("duration") ?? 0
        return s > 0 ? s * 1000 : 0
    }
    /// Podcast-like: audio of 10 minutes or more (from the message or, sent as a file, 9 MB and more).
    @MainActor var isLongAudio: Bool {
        guard let s = stream, !s.isVideo, mediaKey != nil else { return false }
        let len = mediaLength > 0 ? mediaLength : (Listening.shared.state(mediaKey)?.len ?? 0)
        return len > 0 ? len >= 600_000 : size >= 9 * 1024 * 1024
    }
}
