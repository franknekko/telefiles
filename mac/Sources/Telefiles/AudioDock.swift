import SwiftUI
import AppKit
import AVFoundation
import MediaPlayer

/// The audio player at the bottom of the window (like the one on the phone): the list it came from is the queue, a finished piece
/// goes on with the next one (pieces you have heard are left out), long ones (podcasts, mixes over 4 min) get ±15/30 s and a speed,
/// songs get previous/next. Media keys, headphones and Control Center steer it; the place is remembered on every device.
@MainActor
final class MacAudio: ObservableObject {
    static let shared = MacAudio()
    @Published private(set) var current: Item?
    @Published private(set) var queue: [Item] = []
    @Published var playing = false
    @Published var pos: Double = 0
    @Published var dur: Double = 0
    @Published var speed: Float = Float(UserDefaults.standard.object(forKey: "telefiles.podcastSpeed") as? Double ?? 1)
    private var player: AVPlayer?
    private var timeObs: Any?
    private var endObs: Any?
    private var lastSave = Date.distantPast
    private var lib: Library { Library.shared }
    static let speeds: [Float] = [1, 1.25, 1.5, 1.75, 2, 0.75]

    var isLong: Bool { dur > 240 || (current?.mediaLength ?? 0) > 240_000 }
    var index: Int? { current.flatMap { c in queue.firstIndex { $0.id == c.id } } }
    var hasPrev: Bool { (index ?? 0) > 0 }
    var hasNext: Bool { (index.map { $0 + 1 } ?? queue.count) < queue.count }

    /// Plays [item]; [list] (the folder or chat it came from) becomes the queue, without the pieces already heard.
    func play(_ item: Item, list: [Item]) {
        let audio = list.filter { $0.stream != nil && $0.stream?.isVideo == false }
        queue = audio.filter { $0.id == item.id || (Listening.shared.state($0.mediaKey)?.done ?? 0) == 0 }
        if !queue.contains(where: { $0.id == item.id }) { queue = [item] }
        start(item)
        setupRemote()
        installKeys()
    }

    private func start(_ item: Item) {
        AppLog.write("Audio: \(item.title)")
        saveNow()
        if let old = current?.stream { lib.stopStream(old.fileId) }
        teardown()
        current = item; pos = 0; dur = Double(item.mediaLength) / 1000
        guard let info = item.stream else { return }
        lib.prefetchStream(info)
        Task {
            guard let url = await lib.streamURL(info), current?.id == item.id else { AppLog.write("Audio: keine Adresse für \(item.title)"); return }
            let p = AVPlayer(url: url)
            player = p
            // the same loudness for everything (as on the phone, about -14 LUFS): only quieter, never louder
            if let l = Listening.shared.loudness(item.mediaKey) { p.volume = Float(min(1, pow(10, (-14 - l) / 20))) }
            if let st = Listening.shared.state(item.mediaKey), st.done == 0, st.pos > 5000 {
                await p.seek(to: CMTime(value: Listening.resumeMs(st), timescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero)
            }
            timeObs = p.addPeriodicTimeObserver(forInterval: CMTime(seconds: 0.5, preferredTimescale: 10), queue: .main) { [weak self] t in
                MainActor.assumeIsolated {
                    guard let self, let p = self.player else { return }
                    self.pos = t.seconds
                    if let d = p.currentItem?.duration.seconds, d.isFinite, d > 0 { self.dur = d }
                    self.playing = p.rate != 0
                    MacPresence.shared.report(key: self.current?.mediaKey, ms: Int64(self.pos * 1000), dur: Int64(self.dur * 1000), playing: self.playing)
                    if Date().timeIntervalSince(self.lastSave) > 10, self.playing { self.saveNow() }
                    self.updateNowPlaying()
                }
            }
            endObs = NotificationCenter.default.addObserver(forName: .AVPlayerItemDidPlayToEndTime, object: p.currentItem, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.finished() }
            }
            p.play()
            p.rate = isLong ? speed : 1
            playing = true
            updateNowPlaying()
        }
    }

    private func teardown() {
        if let t = timeObs { player?.removeTimeObserver(t) }; timeObs = nil
        if let e = endObs { NotificationCenter.default.removeObserver(e) }; endObs = nil
        player?.pause(); player = nil; playing = false
    }

    private func saveNow() {
        guard let it = current, let key = it.mediaKey, let p = player else { return }
        lastSave = Date()
        let ms = Int64(max(0, p.currentTime().seconds) * 1000)
        Listening.shared.save(key, ms: ms, length: Int64(max(0, dur) * 1000))
    }

    /// The end of a piece: it counts as heard, the next one in the list starts.
    private func finished() {
        if let key = current?.mediaKey { Listening.shared.save(key, ms: Int64(dur * 1000), length: Int64(dur * 1000), ended: true) }
        if hasNext, let i = index { start(queue[i + 1]) } else { playing = false; updateNowPlaying() }
    }

    func toggle() {
        guard let p = player else { if let c = current { start(c) }; return }
        if p.rate != 0 { p.pause(); playing = false; saveNow() } else { p.play(); p.rate = isLong ? speed : 1; playing = true }
        updateNowPlaying()
    }
    func seek(to f: Double) { guard let p = player, dur > 0 else { return }; p.seek(to: CMTime(seconds: max(0, min(dur, f * dur)), preferredTimescale: 600)); pos = f * dur }
    // ---- keys like on YouTube, while something is in the player and no text is being typed:
    // K / space: pause – play, J / L: 10 s back / forward, ← / →: 5 s back / forward
    private var keyMonitor: Any?
    func installKeys() {
        if keyMonitor != nil { return }
        keyMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { e in
            MainActor.assumeIsolated { MacAudio.shared.handleKey(e) ? nil : e }
        }
    }
    private func handleKey(_ e: NSEvent) -> Bool {
        guard current != nil, player != nil else { return false }
        if !e.modifierFlags.intersection([.command, .control, .option]).isEmpty { return false }
        // typing somewhere (search, rename, a message): the keys belong to the text
        if let r = e.window?.firstResponder, r is NSText || r is NSTextField || (r as? NSView)?.className.contains("TextField") == true { return false }
        switch e.keyCode {
        case 40: toggle(); return true                   // K
        case 38: skip(-10); return true                  // J
        case 37: skip(10); return true                   // L
        case 123: skip(-5); return true                  // ←
        case 124: skip(5); return true                   // →
        case 49:                                         // space: a different audio picked in the list is started by the list itself
            let lib = Library.shared
            if lib.showChats { return false }
            let picked = lib.selectedRows.compactMap(\.item)
            if picked.count == 1, picked[0].stream != nil, picked[0].id != current?.id { return false }
            if !picked.isEmpty && picked.allSatisfy({ $0.stream == nil }) { return false }   // a picture or document: Quick Look
            toggle(); return true
        default: return false
        }
    }

    func skip(_ s: Double) { guard let p = player else { return }; let t = max(0, min(dur, p.currentTime().seconds + s)); p.seek(to: CMTime(seconds: t, preferredTimescale: 600)); pos = t }
    func next() { if hasNext, let i = index { start(queue[i + 1]) } }
    func prev() { if pos > 5 { skip(-pos) } else if hasPrev, let i = index { start(queue[i - 1]) } }
    func setSpeed(_ v: Float) { speed = v; UserDefaults.standard.set(Double(v), forKey: "telefiles.podcastSpeed"); if playing, isLong { player?.rate = v } }
    func close() {
        saveNow()
        if let s = current?.stream { lib.stopStream(s.fileId) }
        teardown(); current = nil; queue = []
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
    }

    // ---- media keys, headphones, Control Center
    private var remoteReady = false
    private func setupRemote() {
        if remoteReady { return }; remoteReady = true
        let c = MPRemoteCommandCenter.shared()
        c.togglePlayPauseCommand.addTarget { _ in MainActor.assumeIsolated { MacAudio.shared.toggle() }; return .success }
        c.playCommand.addTarget { _ in MainActor.assumeIsolated { if !MacAudio.shared.playing { MacAudio.shared.toggle() } }; return .success }
        c.pauseCommand.addTarget { _ in MainActor.assumeIsolated { if MacAudio.shared.playing { MacAudio.shared.toggle() } }; return .success }
        // "next / previous": within a long piece they jump (30 s / 15 s), with songs they change the file – like the steering wheel on the phone
        c.nextTrackCommand.addTarget { _ in MainActor.assumeIsolated { let a = MacAudio.shared; if a.isLong { a.skip(30) } else { a.next() } }; return .success }
        c.previousTrackCommand.addTarget { _ in MainActor.assumeIsolated { let a = MacAudio.shared; if a.isLong { a.skip(-15) } else { a.prev() } }; return .success }
        c.changePlaybackPositionCommand.addTarget { e in
            guard let e = e as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
            MainActor.assumeIsolated { let a = MacAudio.shared; if a.dur > 0 { a.seek(to: e.positionTime / a.dur) } }
            return .success
        }
    }
    private func updateNowPlaying() {
        guard let it = current else { return }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = [
            MPMediaItemPropertyTitle: it.fileName.map { ($0 as NSString).deletingPathExtension } ?? it.title,
            MPMediaItemPropertyPlaybackDuration: dur,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: pos,
            MPNowPlayingInfoPropertyPlaybackRate: playing ? Double(isLong ? speed : 1) : 0,
        ]
        MPNowPlayingInfoCenter.default().playbackState = playing ? .playing : .paused
    }
}

/// The bar at the bottom: title, waveform (from the phone, when it is known; tap to jump), times, the buttons, speed, close.
struct AudioDockBar: View {
    @ObservedObject var a = MacAudio.shared
    var body: some View {
        if let it = a.current {
            VStack(spacing: 6) {
                HStack(spacing: 10) {
                    Image(systemName: "waveform").foregroundStyle(Color.accentColor)
                    Text(it.fileName.map { ($0 as NSString).deletingPathExtension } ?? it.title).lineLimit(1).font(.callout.weight(.medium))
                    if a.queue.count > 1, let i = a.index { Text("\(i + 1) von \(a.queue.count)").font(.caption).foregroundStyle(.secondary).monospacedDigit() }
                    Spacer()
                    Button { a.close() } label: { Image(systemName: "xmark") }.buttonStyle(.borderless).help("Player schließen").accessibilityLabel("Player schließen")
                }
                PlayMarkers(key: it.mediaKey)          // the others in a shared folder who listen to it right now
                Waveform(peaks: Listening.shared.peaks(it.mediaKey), progress: a.dur > 0 ? a.pos / a.dur : 0) { a.seek(to: $0) }
                    .frame(height: 34)
                HStack(spacing: 14) {
                    Text(Self.clock(a.pos)).font(.caption).monospacedDigit().foregroundStyle(.secondary)
                    Spacer()
                    if a.isLong {
                        Button { a.skip(-15) } label: { Image(systemName: "gobackward.15") }.help("15 s zurück").accessibilityLabel("15 s zurück")
                    } else {
                        Button { a.prev() } label: { Image(systemName: "backward.end.fill") }.help("Vorheriges").accessibilityLabel("Vorheriges")
                    }
                    Button { a.toggle() } label: { Image(systemName: a.playing ? "pause.circle.fill" : "play.circle.fill").font(.system(size: 30)) }
                        .keyboardShortcut(.space, modifiers: [.option]).help("Abspielen / Pause (⌥Leertaste)").accessibilityLabel("Abspielen / Pause (⌥Leertaste)")
                    if a.isLong {
                        Button { a.skip(30) } label: { Image(systemName: "goforward.30") }.help("30 s vor").accessibilityLabel("30 s vor")
                    } else {
                        Button { a.next() } label: { Image(systemName: "forward.end.fill") }.disabled(!a.hasNext).help("Nächstes").accessibilityLabel("Nächstes")
                    }
                    Spacer()
                    if a.isLong {
                        Menu(Self.speedLabel(a.speed)) { ForEach(MacAudio.speeds, id: \.self) { v in Button(Self.speedLabel(v)) { a.setSpeed(v) } } }
                            .menuStyle(.borderlessButton).fixedSize().help("Tempo (gilt für lange Audios)").accessibilityLabel("Tempo (gilt für lange Audios)")
                    }
                    Text(Self.clock(a.dur)).font(.caption).monospacedDigit().foregroundStyle(.secondary)
                }
                .buttonStyle(.borderless).font(.title3)
            }
            .padding(.horizontal, 14).padding(.vertical, 10)
            .background(.regularMaterial)
        }
    }
    static func clock(_ s: Double) -> String {
        guard s.isFinite, s > 0 else { return "0:00" }
        let t = Int(s); return t >= 3600 ? String(format: "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60) : String(format: "%d:%02d", t / 60, t % 60)
    }
    static func speedLabel(_ v: Float) -> String { (v.truncatingRemainder(dividingBy: 1) == 0 ? String(Int(v)) : String(v).replacingOccurrences(of: ".", with: ",")) + "×" }
}

/// Thin rounded bars; the played part in the accent colour. Without known peaks: a plain line with the progress.
struct Waveform: View {
    let peaks: [Float]?
    let progress: Double
    let seek: (Double) -> Void
    var body: some View {
        GeometryReader { g in
            Canvas { ctx, size in
                let n = max(8, Int(size.width / 3))
                let src = peaks ?? []
                for i in 0..<n {
                    let v: CGFloat = src.isEmpty ? 0.12 : CGFloat(src[min(src.count - 1, i * src.count / n)])
                    let h = max(2, v * size.height)
                    let x = CGFloat(i) * size.width / CGFloat(n)
                    let r = CGRect(x: x, y: (size.height - h) / 2, width: max(1.5, size.width / CGFloat(n) - 1), height: h)
                    ctx.fill(Path(roundedRect: r, cornerRadius: 1), with: .color(Double(i) / Double(n) <= progress ? Color.accentColor : Color.secondary.opacity(0.35)))
                }
            }
            .contentShape(Rectangle())
            .onTapGesture { p in seek(Double(p.x / max(1, g.size.width))) }
        }
    }
}
