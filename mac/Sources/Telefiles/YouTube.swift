import SwiftUI
import AVKit

/// The YouTube feed (like on the phone): channels you add by a link, their new videos as one list – from YouTube's open channel
/// feed (videos.xml, no account, no key). Videos play in the app's own player (the file itself, so no ads); "Als Audio speichern"
/// puts the sound into a folder (through the web import). The channel list is shared with the phone (settings channel).
@MainActor
final class YouTube: ObservableObject {
    static let shared = YouTube()
    struct Chan: Codable, Identifiable, Equatable { let id: String; var title: String }
    struct Video: Identifiable, Equatable { let id: String; let chan: String; let chanTitle: String; let title: String; let published: Date; let thumb: String; var duration: Int = 0
        var url: String { "https://www.youtube.com/watch?v=\(id)" } }

    @Published private(set) var channels: [Chan] = (try? JSONDecoder().decode([Chan].self, from: UserDefaults.standard.data(forKey: "telefiles.ytChannels") ?? Data())) ?? []
    @Published private(set) var videos: [Video] = []
    @Published var loading = false
    @Published private(set) var seen: Set<String> = Set(UserDefaults.standard.stringArray(forKey: "telefiles.ytSeen") ?? [])
    private var hidden: Set<String> = Set(UserDefaults.standard.stringArray(forKey: "telefiles.ytHidden") ?? [])
    var unread: Int { videos.filter { !seen.contains($0.id) }.count }

    private func store(_ l: [Chan], share: Bool = true) {
        channels = l
        UserDefaults.standard.set(try? JSONEncoder().encode(l), forKey: "telefiles.ytChannels")
        if share { Listening.shared.ytChanged(l.map { ["id": $0.id, "title": $0.title] }) }
    }
    /// The list as the phone saved it (no new upload).
    func applyShared(_ l: [[String: Any]]) {
        store(l.compactMap { d in (d["id"] as? String).map { Chan(id: $0, title: d["title"] as? String ?? "Kanal") } }, share: false)
        Task { await refresh() }
    }
    func remove(_ id: String) { store(channels.filter { $0.id != id }); videos.removeAll { $0.chan == id } }
    func markSeen(_ id: String) { if seen.insert(id).inserted { UserDefaults.standard.set(Array(seen.suffix(3000)), forKey: "telefiles.ytSeen") } }
    func markAllSeen() { for v in videos { seen.insert(v.id) }; UserDefaults.standard.set(Array(seen.suffix(3000)), forKey: "telefiles.ytSeen") }
    func hide(_ id: String) { hidden.insert(id); UserDefaults.standard.set(Array(hidden), forKey: "telefiles.ytHidden"); videos.removeAll { $0.id == id } }
    func pos(_ id: String) -> Double { UserDefaults.standard.double(forKey: "telefiles.ytpos.\(id)") }
    func savePos(_ id: String, _ s: Double) { UserDefaults.standard.set(s, forKey: "telefiles.ytpos.\(id)") }

    nonisolated private static func get(_ url: String) async throws -> String {
        var r = URLRequest(url: URL(string: url)!)
        r.setValue("Mozilla/5.0 (Macintosh; Intel Mac OS X 14_0) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15", forHTTPHeaderField: "User-Agent")
        r.setValue("de,en;q=0.8", forHTTPHeaderField: "Accept-Language")
        r.setValue("SOCS=CAI; CONSENT=YES+cb", forHTTPHeaderField: "Cookie")      // skips the cookie question in the EU
        let (d, _) = try await URLSession.shared.data(for: r)
        return String(decoding: d, as: UTF8.self)
    }
    /// The newest videos of one channel (shorts left out).
    nonisolated private static func feed(_ ch: Chan) async throws -> (String?, [Video]) {
        let xml = try await get("https://www.youtube.com/feeds/videos.xml?channel_id=\(ch.id)")
        func tag(_ name: String, in s: Substring) -> String? {
            guard let a = s.range(of: "<\(name)>"), let b = s.range(of: "</\(name)>", range: a.upperBound..<s.endIndex) else { return nil }
            return String(s[a.upperBound..<b.lowerBound])
        }
        func unescape(_ s: String) -> String { s.replacingOccurrences(of: "&amp;", with: "&").replacingOccurrences(of: "&quot;", with: "\"").replacingOccurrences(of: "&#39;", with: "'").replacingOccurrences(of: "&lt;", with: "<").replacingOccurrences(of: "&gt;", with: ">") }
        let head = xml.components(separatedBy: "<entry>").first.map { Substring($0) } ?? ""
        let chanTitle = tag("title", in: head).map(unescape)
        let iso = ISO8601DateFormatter()
        var out: [Video] = []
        for e in xml.components(separatedBy: "<entry>").dropFirst() {
            let s = Substring(e)
            guard let id = tag("yt:videoId", in: s) else { continue }
            if e.contains("/shorts/") { continue }
            let thumb = e.range(of: "<media:thumbnail url=\"").flatMap { r in e[r.upperBound...].firstIndex(of: "\"").map { String(e[r.upperBound..<$0]) } } ?? "https://i.ytimg.com/vi/\(id)/hqdefault.jpg"
            out.append(Video(id: id, chan: ch.id, chanTitle: chanTitle ?? ch.title, title: unescape(tag("title", in: s) ?? ""), published: tag("published", in: s).flatMap { iso.date(from: $0) } ?? .distantPast, thumb: thumb))
        }
        return (chanTitle, out)
    }

    func refresh() async {
        if loading || channels.isEmpty { return }
        loading = true; defer { loading = false }
        var all: [Video] = []; var list = channels; var renamed = false
        await withTaskGroup(of: (Int, String?, [Video]).self) { g in
            for (i, c) in list.enumerated() { g.addTask { let r = try? await Self.feed(c); return (i, r?.0, r?.1 ?? []) } }
            for await (i, t, vs) in g { all += vs; if let t, t != list[i].title { list[i].title = t; renamed = true } }
        }
        if renamed { store(list) }
        var ids = Set<String>()
        videos = all.filter { !hidden.contains($0.id) && ids.insert($0.id).inserted }.sorted { $0.published > $1.published }
    }

    /// A channel from a link: youtube.com/@name, /channel/UC…, or any video of it. Returns an error text, or nil when added.
    func add(_ link: String) async -> String? {
        var l = link.trimmingCharacters(in: .whitespacesAndNewlines)
        if !l.hasPrefix("http") { l = "https://www.youtube.com/" + (l.hasPrefix("@") ? l : "@" + l) }
        var id: String?
        if let r = l.range(of: #"/channel/(UC[\w-]{22})"#, options: .regularExpression) { id = String(l[r].dropFirst(9)) }
        if id == nil, let html = try? await Self.get(l) {
            for p in [#""externalId":"(UC[\w-]{22})""#, #"itemprop="identifier" content="(UC[\w-]{22})""#, #""channelId":"(UC[\w-]{22})""#] {
                if let re = try? NSRegularExpression(pattern: p), let m = re.firstMatch(in: html, range: NSRange(html.startIndex..., in: html)), let r = Range(m.range(at: 1), in: html) { id = String(html[r]); break }
            }
        }
        guard let id else { return "Kein YouTube-Kanal unter diesem Link gefunden." }
        if channels.contains(where: { $0.id == id }) { return "Diesen Kanal hast du schon." }
        guard let (title, vs) = try? await Self.feed(Chan(id: id, title: "Kanal")) else { return "Der Kanal ließ sich nicht laden." }
        store(channels + [Chan(id: id, title: title ?? "Kanal")])
        for v in vs { seen.insert(v.id) }                      // only what comes from now on is "new"
        UserDefaults.standard.set(Array(seen.suffix(3000)), forKey: "telefiles.ytSeen")
        await refresh()
        return nil
    }

    private var bg: Task<Void, Never>?
    func startBackground() {
        if bg != nil { return }
        bg = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 10_000_000_000)
            while !Task.isCancelled {
                if !Library.shared.expensiveNet && !Library.shared.offlineNow { await self?.refresh() }
                try? await Task.sleep(nanoseconds: 30 * 60 * 1_000_000_000)
            }
        }
    }
}

struct YouTubeView: View {
    @ObservedObject var library: Library
    @ObservedObject var yt = YouTube.shared
    @State private var showAll = false
    @State private var adding = false
    @State private var manage = false
    @State private var playing: YouTube.Video?
    @State private var saveOf: YouTube.Video?
    @State private var saveAudio = true
    // a channel's own page: all its videos (not only the newest from the feed)
    @State private var openChan: YouTube.Chan?
    @State private var chanVideos: [YouTube.Video] = []
    @State private var chanMore = true
    @State private var chanLoading = false
    @State private var chanFailed = false

    private func loadChan() {
        guard let c = openChan, !chanLoading, chanMore else { return }
        chanLoading = true
        Task {
            let got = await WebImport.shared.channelVideos(c, start: chanVideos.count + 1, count: 50)
            if openChan?.id == c.id {
                if let got { let have = Set(chanVideos.map(\.id)); chanVideos += got.filter { !have.contains($0.id) }; chanMore = got.count >= 50 } else { chanFailed = true }
            }
            chanLoading = false
        }
    }
    private func openChannel(_ id: String) {
        guard let c = yt.channels.first(where: { $0.id == id }) else { return }
        openChan = c; chanVideos = []; chanMore = true; chanFailed = false; loadChan()
    }

    var body: some View {
        let list = openChan != nil ? chanVideos : showAll ? yt.videos : yt.videos.filter { !yt.seen.contains($0.id) }
        VStack(spacing: 0) {
            if let c = openChan {
                HStack(spacing: 10) {
                    Button { openChan = nil } label: { Label("Zurück", systemImage: "chevron.left") }.keyboardShortcut("[", modifiers: .command)
                    VStack(alignment: .leading, spacing: 0) {
                        Text(c.title).font(.headline).lineLimit(1)
                        Text("Alle Videos des Kanals").font(.caption).foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button { if let u = URL(string: "https://www.youtube.com/channel/\(c.id)/videos") { NSWorkspace.shared.open(u) } } label: { Image(systemName: "safari") }.help("Auf YouTube öffnen")
                }
                .padding(.horizontal, 14).padding(.vertical, 8)
            } else {
            HStack(spacing: 10) {
                Picker("", selection: $showAll) { Text(yt.unread > 0 ? "Neu · \(yt.unread)" : "Neu").tag(false); Text("Alle").tag(true) }.pickerStyle(.segmented).fixedSize()
                Spacer()
                Button { adding = true } label: { Label("Kanal hinzufügen", systemImage: "plus") }
                Menu {
                    Button("Alle als gesehen markieren") { yt.markAllSeen() }
                    Button("Kanäle (\(yt.channels.count)) …") { manage = true }
                    Button("Aktualisieren") { Task { await yt.refresh() } }
                } label: { Image(systemName: "ellipsis.circle") }.menuStyle(.borderlessButton).fixedSize()
            }
            .padding(.horizontal, 14).padding(.vertical, 8)
            }
            Divider()
            if yt.channels.isEmpty && openChan == nil {
                VStack(spacing: 10) {
                    Image(systemName: "play.rectangle.on.rectangle").font(.system(size: 40)).foregroundStyle(Color.accentColor)
                    Text("Füge YouTube-Kanäle hinzu").font(.headline)
                    Text("Ihre neuen Videos erscheinen dann hier – ohne Werbung. Rechtsklick → „Als Audio speichern“ legt ein Video z. B. in deinen Podcast-Ordner.").foregroundStyle(.secondary).multilineTextAlignment(.center).frame(maxWidth: 420)
                    Button("Kanal hinzufügen") { adding = true }.buttonStyle(.borderedProminent)
                }.frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                ScrollView {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 260, maximum: 360), spacing: 16)], spacing: 18) {
                        ForEach(list) { v in
                            card(v)
                                .onTapGesture { PlayerWindowController.show(library, youtube: v); yt.markSeen(v.id) }
                                .contextMenu {
                                    Button("Abspielen") { PlayerWindowController.show(library, youtube: v); yt.markSeen(v.id) }
                                    Button("Als Video speichern …") { saveAudio = false; saveOf = v }
                                    Button("Als Audio speichern …") { saveAudio = true; saveOf = v }
                                    Button("Auf YouTube öffnen") { if let u = URL(string: v.url) { NSWorkspace.shared.open(u) } }
                                    Divider()
                                    if openChan == nil { Button("Alle Videos von „\(v.chanTitle)“") { openChannel(v.chan) } }
                                    Divider()
                                    Button("Ausblenden") { yt.hide(v.id); chanVideos.removeAll { $0.id == v.id } }
                                }
                                .task(id: v.id) { if openChan == nil { try? await Task.sleep(nanoseconds: 2_500_000_000); yt.markSeen(v.id) } }
                        }
                    }.padding(16)
                    if openChan != nil {
                        Group {
                            if chanLoading { VStack(spacing: 6) { ProgressView().controlSize(.small); Text("Lade Videos des Kanals …").font(.caption).foregroundStyle(.secondary) } }
                            else if chanFailed { VStack { Text("Die Videos ließen sich nicht laden.").foregroundStyle(.secondary); Button("Nochmal") { chanFailed = false; loadChan() } } }
                            else if chanMore { Button("Mehr laden") { loadChan() }.onAppear { if !chanVideos.isEmpty { loadChan() } } }
                            else { Text("Das waren alle Videos.").foregroundStyle(.secondary) }
                        }.padding(.bottom, 20)
                    } else if list.isEmpty && !yt.loading { Text(showAll ? "Noch keine Videos" : "Nichts Neues – „Alle“ zeigt auch die gesehenen.").foregroundStyle(.secondary).padding(24) }
                    if yt.loading && openChan == nil { ProgressView().controlSize(.small).padding() }
                }.id(openChan?.id ?? "feed")
            }
        }
        .task { await yt.refresh() }
        .sheet(item: $playing) { v in YouTubePlayerView(video: v) }
        .sheet(isPresented: $adding) { AddChannelSheet() }
        .sheet(isPresented: $manage) {
            VStack(alignment: .leading, spacing: 10) {
                Text("YouTube-Kanäle").font(.title3.bold())
                if yt.channels.isEmpty { Text("Noch keine.").foregroundStyle(.secondary) }
                ForEach(yt.channels) { c in HStack { Text(c.title).lineLimit(1); Spacer(); Button("Entfernen") { yt.remove(c.id) } } }
                HStack { Button("Hinzufügen …") { manage = false; adding = true }; Spacer(); Button("Fertig") { manage = false }.keyboardShortcut(.defaultAction) }
            }.padding(20).frame(width: 420)
        }
        .sheet(item: $saveOf) { v in
            // the sound into a folder (the podcast folder you used last time is offered first)
            SaveAudioSheet(library: library, video: v, audio: saveAudio) { saveOf = nil }
        }
    }

    @ViewBuilder private func card(_ v: YouTube.Video) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            ZStack(alignment: .topLeading) {
                Color.black.aspectRatio(16 / 9, contentMode: .fit)
                    .overlay {
                        if !library.expensiveNet { AsyncImage(url: URL(string: v.thumb)) { $0.resizable().scaledToFill() } placeholder: { Color.black } }
                    }
                    .overlay { Image(systemName: "play.circle.fill").font(.system(size: 40)).foregroundStyle(.white.opacity(0.85)) }
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                    .overlay(alignment: .bottomTrailing) {
                        if v.duration > 0 {
                            Text(v.duration >= 3600 ? String(format: "%d:%02d:%02d", v.duration / 3600, v.duration / 60 % 60, v.duration % 60) : String(format: "%d:%02d", v.duration / 60, v.duration % 60))
                                .font(.caption2.monospacedDigit().bold()).foregroundStyle(.white).padding(.horizontal, 6).padding(.vertical, 2)
                                .background(.black.opacity(0.7), in: RoundedRectangle(cornerRadius: 5)).padding(8)
                        }
                    }
                if openChan == nil && !yt.seen.contains(v.id) { Text("Neu").font(.caption2.bold()).padding(.horizontal, 7).padding(.vertical, 2).background(Color.accentColor, in: Capsule()).foregroundStyle(.white).padding(8) }
            }
            Text(v.title).font(.headline).lineLimit(2)
            // the channel's name opens its page with all of its videos
            HStack(spacing: 0) {
                if openChan == nil {
                    Button { openChannel(v.chan) } label: { Text(v.chanTitle).foregroundStyle(Color.accentColor) }.buttonStyle(.plain).help("Alle Videos dieses Kanals")
                } else { Text(v.chanTitle).foregroundStyle(.secondary) }
                if v.published > .distantPast { Text(" · " + (openChan == nil ? v.published.formatted(date: .abbreviated, time: .shortened) : v.published.formatted(date: .abbreviated, time: .omitted))).foregroundStyle(.secondary) }
            }.font(.caption).lineLimit(1)
        }
        .contentShape(Rectangle())
    }
}

/// The video in the app's own player (its file itself: no YouTube player, so no ads); goes on where you stopped.
struct YouTubePlayerView: View {
    let video: YouTube.Video
    @Environment(\.dismiss) private var dismiss
    @State private var player: AVPlayer?
    @State private var failed = false
    var body: some View {
        VStack(spacing: 0) {
            HStack { Text(video.title).font(.headline).lineLimit(1); Spacer(); Button("Schließen") { dismiss() }.keyboardShortcut(.cancelAction) }.padding(10)
            ZStack {
                Color.black
                if let player { VideoPlayer(player: player) }
                else if failed { Text("Dieses Video ließ sich nicht laden. Bitte später noch einmal versuchen.").foregroundStyle(.white) }
                else { ProgressView("Lade Video …").tint(.white).foregroundStyle(.white) }
            }
        }
        .frame(minWidth: 860, minHeight: 540)
        .task {
            guard let u = await WebImport.shared.streamURL(video.url), let url = URL(string: u) else { failed = true; return }
            let p = AVPlayer(url: url)
            let at = YouTube.shared.pos(video.id)
            if at > 5 { await p.seek(to: CMTime(seconds: at - 3, preferredTimescale: 600)) }
            player = p; p.play()
        }
        .onDisappear { if let p = player { YouTube.shared.savePos(video.id, p.currentTime().seconds); p.pause() } }
    }
}

private struct AddChannelSheet: View {
    @Environment(\.dismiss) private var dismiss
    @State private var link = (NSPasteboard.general.string(forType: .string) ?? "").contains("youtu") ? (NSPasteboard.general.string(forType: .string) ?? "") : ""
    @State private var busy = false
    @State private var err: String?
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("YouTube-Kanal hinzufügen").font(.title3.bold())
            Text("Link zum Kanal (youtube.com/@name) oder zu irgendeinem Video des Kanals.").foregroundStyle(.secondary)
            TextField("https://www.youtube.com/@…", text: $link).textFieldStyle(.roundedBorder)
            if let err { Text(err).foregroundStyle(.red).font(.caption) }
            HStack { Spacer(); Button("Abbrechen") { dismiss() }
                Button(busy ? "Suche …" : "Hinzufügen") { busy = true; Task { let e = await YouTube.shared.add(link); busy = false; if e == nil { dismiss() } else { err = e } } }
                    .keyboardShortcut(.defaultAction).disabled(link.trimmingCharacters(in: .whitespaces).isEmpty || busy) }
        }.padding(20).frame(width: 460)
    }
}

private struct SaveAudioSheet: View {
    @ObservedObject var library: Library
    let video: YouTube.Video
    let audio: Bool
    let close: () -> Void
    @State private var target: Int64 = 0
    private var key: String { audio ? "telefiles.ytFolder" : "telefiles.ytFolderVideo" }
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(audio ? "Als Audio speichern" : "Als Video speichern").font(.title3.bold())
            Text(video.title).foregroundStyle(.secondary).lineLimit(2)
            Picker("In Ordner", selection: $target) {
                ForEach(library.allFoldersForDialog, id: \.folder.id) { f in Text(f.path).tag(f.folder.id) }
            }
            HStack { Spacer(); Button("Abbrechen") { close() }
                Button("Speichern") {
                    guard let f = library.folders.first(where: { $0.id == target }) else { return }
                    UserDefaults.standard.set(Int(target), forKey: key)
                    WebImport.shared.start(url: video.url, audioOnly: audio, folder: f, title: video.title)
                    YouTube.shared.markSeen(video.id); close()
                }.keyboardShortcut(.defaultAction).disabled(!library.folders.contains { $0.id == target })
            }
        }.padding(20).frame(width: 480)
        .onAppear { target = Int64(UserDefaults.standard.integer(forKey: key)) }
    }
}
