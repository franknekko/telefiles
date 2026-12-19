import SwiftUI
import AppKit

/// "Aus dem Web": a link (YouTube, Instagram, TikTok, any page with a video or audio) becomes a file in a folder – like on the phone.
/// yt-dlp does the work: the one from Homebrew when it is there (with ffmpeg for the best quality), otherwise its official
/// macOS build, fetched once from github.com/yt-dlp and kept up to date once a week.
@MainActor
final class WebImport: ObservableObject {
    static let shared = WebImport()
    struct Job: Identifiable { let id = UUID(); var title: String; var phase: String; var progress: Double }
    @Published var dialogURL: String?
    @Published var jobs: [Job] = []
    @Published var browser: String? = WebImport.usableBrowser(UserDefaults.standard.string(forKey: "telefiles.webCookies"))    // "chrome", "safari", "firefox": YouTube login from there
    /// Where the browsers keep their data: a browser that is not on this Mac cannot give cookies (yt-dlp then stops with an error).
    static func installed(_ b: String) -> Bool {
        let lib = NSHomeDirectory() + "/Library/"
        let paths: [String: String] = ["chrome": "Application Support/Google/Chrome", "firefox": "Application Support/Firefox", "safari": "Cookies", "brave": "Application Support/BraveSoftware/Brave-Browser", "edge": "Application Support/Microsoft Edge"]
        return paths[b].map { FileManager.default.fileExists(atPath: lib + $0) } ?? false
    }
    static func usableBrowser(_ b: String?) -> String? { b.flatMap { installed($0) ? $0 : nil } }
    @Published var needsLogin = false
    var lastAudio: Bool { get { UserDefaults.standard.bool(forKey: "telefiles.webAudio") } set { UserDefaults.standard.set(newValue, forKey: "telefiles.webAudio") } }

    private var supportDir: URL { CacheSettings.directory.appendingPathComponent("web", isDirectory: true) }
    private var ownBinary: URL { CacheSettings.directory.appendingPathComponent("yt-dlp") }
    private let brew = ["/opt/homebrew/bin", "/usr/local/bin"]

    func open(_ text: String?) { dialogURL = Self.link(in: text) ?? "" }
    static func link(in text: String?) -> String? {
        guard let t = text, let r = t.range(of: "https?://\\S+", options: .regularExpression) else { return nil }
        return String(t[r]).trimmingCharacters(in: CharacterSet(charactersIn: ".,)\"'"))
    }

    /// yt-dlp to use: Homebrew's, else our own copy (fetched now if needed).
    private func ytdlp() async throws -> URL {
        for d in brew { let u = URL(fileURLWithPath: d).appendingPathComponent("yt-dlp"); if FileManager.default.isExecutableFile(atPath: u.path) { return u } }
        let fm = FileManager.default
        // our own copy is renewed once a day (YouTube changes often, yt-dlp follows quickly)
        let old = (try? ownBinary.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate).map { Date().timeIntervalSince($0) > 86400 } ?? true
        if !fm.isExecutableFile(atPath: ownBinary.path) || old {
            let src = URL(string: "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_macos")!
            let (tmp, resp) = try await URLSession.shared.download(from: src)
            guard (resp as? HTTPURLResponse)?.statusCode == 200 else { if fm.isExecutableFile(atPath: ownBinary.path) { return ownBinary }; throw NSError(domain: "web", code: 1, userInfo: [NSLocalizedDescriptionKey: "yt-dlp konnte nicht geladen werden."]) }
            try? fm.removeItem(at: ownBinary)
            try fm.moveItem(at: tmp, to: ownBinary)
            try fm.setAttributes([.posixPermissions: 0o755], ofItemAtPath: ownBinary.path)
        }
        return ownBinary
    }
    /// The newest yt-dlp right now (our own copy, also when Homebrew has an older one): after something did not work.
    private func freshYtdlp() async -> URL? {
        let src = URL(string: "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_macos")!
        guard let (tmp, resp) = try? await URLSession.shared.download(from: src), (resp as? HTTPURLResponse)?.statusCode == 200 else { return nil }
        try? FileManager.default.removeItem(at: ownBinary)
        guard (try? FileManager.default.moveItem(at: tmp, to: ownBinary)) != nil else { return nil }
        try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: ownBinary.path)
        return ownBinary
    }
    /// The address of a video's file (with sound, up to 720p) for the app's own player – no YouTube player, so no ads.
    /// When it fails, yt-dlp is brought up to date and it is tried once more.
    func streamURL(_ url: String) async -> String? {
        func once(_ bin: URL) async -> String? {
            var args = ["--no-playlist", "-f", "b[height<=720][ext=mp4][protocol^=http]/b[height<=720][protocol^=http]/b[height<=720]/b", "-g"]
            if let b = browser { args += ["--cookies-from-browser", b] }
            args.append(url)
            let (ok, out) = await Self.run(bin, args) { _ in }
            return ok ? out.split(separator: "\n").map(String.init).first { $0.hasPrefix("http") } : nil
        }
        if let bin = try? await ytdlp(), let u = await once(bin) { return u }
        AppLog.write("YouTube: Video nicht geladen – yt-dlp wird aktualisiert")
        if let bin = await freshYtdlp(), let u = await once(bin) { return u }
        return nil
    }
    /// All videos of a channel, newest first, [count] from [start] (1-based) – yt-dlp reads the channel's video list
    /// (with the length and an approximate date). Nil when it did not work.
    func channelVideos(_ ch: YouTube.Chan, start: Int, count: Int) async -> [YouTube.Video]? {
        func once(_ bin: URL) async -> [YouTube.Video]? {
            var args = ["--flat-playlist", "-J", "--playlist-start", String(start), "--playlist-end", String(start + count - 1), "--extractor-args", "youtubetab:approximate_date"]
            if let b = browser { args += ["--cookies-from-browser", b] }
            args.append("https://www.youtube.com/channel/\(ch.id)/videos")
            let (ok, out) = await Self.run(bin, args) { _ in }
            guard ok, let json = out.split(separator: "\n").last(where: { $0.hasPrefix("{") }),
                  let o = try? JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any] else { return nil }
            let es = o["entries"] as? [[String: Any]] ?? []
            return es.compactMap { e in
                guard let id = e["id"] as? String, !id.isEmpty else { return nil }
                let ts = (e["timestamp"] as? NSNumber)?.doubleValue
                return YouTube.Video(id: id, chan: ch.id, chanTitle: ch.title, title: e["title"] as? String ?? "", published: ts.map { Date(timeIntervalSince1970: $0) } ?? .distantPast,
                                     thumb: "https://i.ytimg.com/vi/\(id)/hqdefault.jpg", duration: (e["duration"] as? NSNumber)?.intValue ?? 0)
            }
        }
        if let bin = try? await ytdlp(), let v = await once(bin) { return v }
        AppLog.write("YouTube: Kanal-Videos nicht geladen – yt-dlp wird aktualisiert")
        if let bin = await freshYtdlp(), let v = await once(bin) { return v }
        return nil
    }
    private var hasFFmpeg: Bool { brew.contains { FileManager.default.isExecutableFile(atPath: $0 + "/ffmpeg") } }

    /// The title of a YouTube video in a moment (YouTube's public oEmbed lookup); other sites: none.
    static func quickTitle(_ url: String) async -> String? {
        guard url.contains("youtu"), let q = url.addingPercentEncoding(withAllowedCharacters: .alphanumerics),
              let u = URL(string: "https://www.youtube.com/oembed?format=json&url=\(q)"),
              let (d, _) = try? await URLSession.shared.data(from: u),
              let o = try? JSONSerialization.jsonObject(with: d) as? [String: Any] else { return nil }
        return (o["title"] as? String).flatMap { $0.isEmpty ? nil : $0 }
    }

    /// Downloads and sends the file into [folder]; the progress shows at the bottom.
    func start(url: String, audioOnly: Bool, folder: Folder, title: String?) {
        var job = Job(title: title ?? (URL(string: url)?.host ?? "Download"), phase: "Lade herunter …", progress: 0)
        jobs.append(job)
        let jid = job.id
        func update(_ f: (inout Job) -> Void) { if let i = jobs.firstIndex(where: { $0.id == jid }) { f(&jobs[i]); job = jobs[i] } }
        Task {
            defer { jobs.removeAll { $0.id == jid } }
            do {
                let bin = try await ytdlp()
                let dir = supportDir.appendingPathComponent(UUID().uuidString, isDirectory: true)
                try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                var args = ["--no-playlist", "--no-mtime", "--newline", "--write-info-json", "-o", dir.path + "/%(title).120B.%(ext)s"]
                if let b = browser { args += ["--cookies-from-browser", b] }
                if audioOnly { args += ["-f", "bestaudio[ext=m4a]/bestaudio"]; if hasFFmpeg { args += ["--embed-thumbnail", "--convert-thumbnails", "jpg"] } }   // the video picture becomes the album cover
                else if hasFFmpeg { args += ["-f", "bv*[height<=1080][ext=mp4]+ba[ext=m4a]/b[height<=1080][ext=mp4]/bv*[height<=1080]+ba/b", "--merge-output-format", "mp4"] }
                else { args += ["-f", "b[ext=mp4]/b"] }
                args.append(url)
                let (ok, out) = await Self.run(bin, args) { line in
                    // "[download]  42.3% of ..." → progress
                    if let r = line.range(of: "\\d+(\\.\\d+)?%", options: .regularExpression), let v = Double(line[r].dropLast()) {
                        Task { @MainActor in update { $0.progress = v / 100; $0.phase = "Lade herunter … \(Int(v)) %" } }
                    }
                }
                if !ok {
                    // the chosen browser is not on this Mac (or has no cookies): forget it and try once without
                    if out.contains("cookies database") || out.contains("cookies from browser"), browser != nil {
                        AppLog.write("YouTube: Browser „\(browser ?? "")“ liefert keine Anmeldung – es geht ohne Anmeldung weiter")
                        browser = nil; UserDefaults.standard.removeObject(forKey: "telefiles.webCookies")
                        self.start(url: url, audioOnly: audioOnly, folder: folder, title: title); return
                    }
                    if out.contains("Sign in to confirm") || out.contains("not a bot") { needsLogin = true; dialogURL = url; return }
                    Library.shared.error = "Aus dem Web: " + (out.split(separator: "\n").last { $0.hasPrefix("ERROR") }.map(String.init) ?? "Download fehlgeschlagen")
                    return
                }
                let files = (try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.fileSizeKey])) ?? []
                // the real name, from what yt-dlp found out (Instagram/TikTok: first line of the post and the account)
                var name = title
                if let jf = files.first(where: { $0.lastPathComponent.hasSuffix(".info.json") }), let d = try? Data(contentsOf: jf), let o = try? JSONSerialization.jsonObject(with: d) as? [String: Any] {
                    name = Self.niceTitle(o)
                }
                guard let file = files.filter({ !$0.lastPathComponent.hasSuffix(".json") && !$0.lastPathComponent.hasSuffix(".part") })
                    .max(by: { ((try? $0.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0) < ((try? $1.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0) }) else {
                    Library.shared.error = "Aus dem Web: nichts heruntergeladen."; return
                }
                let clean = (name ?? file.deletingPathExtension().lastPathComponent).replacingOccurrences(of: "[\\\\/:*?\"<>|\\n\\r\\t]", with: " ", options: .regularExpression)
                    .replacingOccurrences(of: " +", with: " ", options: .regularExpression).trimmingCharacters(in: .whitespaces).prefix(120)
                let named = dir.appendingPathComponent("\(clean.isEmpty ? "Download" : String(clean)).\(file.pathExtension)")
                if named != file { try? FileManager.default.moveItem(at: file, to: named) }
                update { $0.phase = "Sende …"; $0.progress = 1 }
                await Library.shared.upload(urls: [named], to: folder)          // into the queue (too big: shrink / ZIP, as always)
            } catch {
                Library.shared.error = "Aus dem Web: \(error.localizedDescription)"
            }
        }
    }

    static func niceTitle(_ o: [String: Any]) -> String {
        func s(_ k: String) -> String? { (o[k] as? String).flatMap { $0.trimmingCharacters(in: .whitespaces).isEmpty ? nil : $0 } }
        let key = (s("extractor_key") ?? "").lowercased()
        let plain = s("fulltitle") ?? s("title") ?? ""
        let first = s("description")?.split(separator: "\n").map { $0.trimmingCharacters(in: .whitespaces) }.first { !$0.isEmpty }.map { String($0.prefix(80)) }
        let who = s("uploader") ?? s("uploader_id")
        if (key.contains("instagram") || key.contains("tiktok")), let f = first { return [f, who].compactMap { $0 }.joined(separator: " – ") }
        if !plain.isEmpty, !plain.hasPrefix("Video by"), Int(plain) == nil { return plain }
        if let f = first { return [f, who].compactMap { $0 }.joined(separator: " – ") }
        if let who { return "Video von \(who)" }
        return "Download"
    }

    /// Runs a program, hands every output line to [line], returns (success, all output).
    nonisolated static func run(_ bin: URL, _ args: [String], line: @escaping @Sendable (String) -> Void) async -> (Bool, String) {
        await withCheckedContinuation { c in
            let p = Process(); p.executableURL = bin; p.arguments = args
            var env = ProcessInfo.processInfo.environment
            env["PATH"] = "/opt/homebrew/bin:/usr/local/bin:" + (env["PATH"] ?? "/usr/bin:/bin")     // ffmpeg for merging
            p.environment = env
            let pipe = Pipe(); p.standardOutput = pipe; p.standardError = pipe
            let all = LockedText()
            pipe.fileHandleForReading.readabilityHandler = { h in
                let d = h.availableData
                guard !d.isEmpty, let s = String(data: d, encoding: .utf8) else { return }
                all.append(s)
                s.split(separator: "\n").forEach { line(String($0)) }
            }
            p.terminationHandler = { pr in
                pipe.fileHandleForReading.readabilityHandler = nil
                c.resume(returning: (pr.terminationStatus == 0, all.text))
            }
            do { try p.run() } catch { c.resume(returning: (false, error.localizedDescription)) }
        }
    }
}

final class LockedText: @unchecked Sendable {
    private let lock = NSLock(); private var buf = ""
    func append(_ s: String) { lock.lock(); buf += s; lock.unlock() }
    var text: String { lock.lock(); defer { lock.unlock() }; return buf }
}

/// Link → (title) → Video / Nur Audio → into the open folder.
struct WebImportSheet: View {
    @ObservedObject var library: Library
    @ObservedObject var web = WebImport.shared
    @State var url: String
    @State private var title: String?
    @State private var audio = WebImport.shared.lastAudio

    var body: some View {
        let link = WebImport.link(in: url)
        let folder = library.selected
        VStack(alignment: .leading, spacing: 12) {
            Label("Aus dem Web", systemImage: "globe").font(.title3.bold())
            TextField("Link (YouTube, Instagram, TikTok, …)", text: $url).textFieldStyle(.roundedBorder)
            if web.needsLogin {
                Text("YouTube möchte sicher sein, dass ein Mensch fragt. Telefiles kann dafür deine YouTube-Anmeldung aus einem Browser auf diesem Mac verwenden:")
                    .font(.callout).fixedSize(horizontal: false, vertical: true)
                HStack {
                    ForEach([("chrome", "Chrome"), ("safari", "Safari"), ("firefox", "Firefox")].filter { WebImport.installed($0.0) }, id: \.0) { b in
                        Button(b.1) { web.browser = b.0; UserDefaults.standard.set(b.0, forKey: "telefiles.webCookies"); web.needsLogin = false }
                    }
                }
                Text("Dort musst du bei YouTube angemeldet sein. macOS fragt eventuell einmal nach dem Schlüsselbund-Passwort.").font(.caption).foregroundStyle(.secondary)
            }
            if let link {
                Text(title ?? URL(string: link)?.host ?? link).font(.headline).lineLimit(2)
                if title == nil { Text("Der Name kommt beim Laden.").font(.caption).foregroundStyle(.secondary) }
                Picker("", selection: $audio) { Text("Video").tag(false); Text("Nur Audio").tag(true) }.pickerStyle(.segmented).labelsHidden()
                if audio { Text("Gut für lange Interviews: viel kleiner, und mit Hörposition wie ein Podcast.").font(.caption).foregroundStyle(.secondary) }
                Text("In: \(folder.map { library.pathName($0) } ?? "–")").foregroundStyle(.secondary)
            }
            HStack {
                Spacer()
                Button("Abbrechen") { web.dialogURL = nil }.keyboardShortcut(.cancelAction)
                Button(audio ? "Audio holen" : "Video holen") {
                    guard let l = link, let f = folder else { return }
                    web.lastAudio = audio
                    web.start(url: l, audioOnly: audio, folder: f, title: title)
                    web.dialogURL = nil
                }
                .keyboardShortcut(.defaultAction).disabled(link == nil || folder == nil)
            }
        }
        .padding(20).frame(width: 460)
        .task(id: link) { title = nil; if let l = link { title = await WebImport.quickTitle(l) } }
    }
}
