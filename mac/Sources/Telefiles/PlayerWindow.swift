import SwiftUI
import AppKit
import AVKit

/// AVPlayerView with the usual YouTube keys: Space/K play-pause, J/L ±10 s, ←/→ ±5 s, F fullscreen, M mute, 0–9 jump, < > speed, , . single frames, Esc.
final class KeyPlayerView: AVPlayerView {
    var grabFocus = false
    var onFullscreen: (() -> Void)?
    private let rates: [Float] = [0.25, 0.5, 0.75, 1, 1.25, 1.5, 1.75, 2]
    private var speed: Float = 1

    override var acceptsFirstResponder: Bool { true }

    override func mouseDown(with event: NSEvent) {
        window?.makeFirstResponder(self)
        super.mouseDown(with: event)
    }

    private var isPlayerWindow: Bool { window?.identifier?.rawValue == "telefiles.player" }

    private func seek(by d: Double) {
        guard let p = player, let item = p.currentItem else { return }
        var t = p.currentTime().seconds + d
        let dur = item.duration.seconds
        if dur.isFinite { t = min(t, dur - 0.05) }
        p.seek(to: CMTime(seconds: max(0, t), preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero)
    }

    private func toggle() {
        guard let p = player else { return }
        if p.rate != 0 { p.pause() } else { p.play(); p.rate = speed }
    }

    func toggleFullscreen() {
        if isPlayerWindow { window?.toggleFullScreen(nil) } else { onFullscreen?() }
    }

    private var monitor: Any?

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        if let m = monitor { NSEvent.removeMonitor(m); monitor = nil }
        guard window != nil else { return }
        if grabFocus { DispatchQueue.main.async { [weak self] in guard let self else { return }; self.window?.makeFirstResponder(self) } }
        // AVPlayerView's own J/K/L (speed shuttle) would win otherwise: take the key first.
        monitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] e in
            guard let self, let w = self.window, e.window === w else { return e }
            let inside = self.isPlayerWindow || ((w.firstResponder as? NSView)?.isDescendant(of: self) ?? false)
            return inside && self.handle(e) ? nil : e
        }
    }

    deinit { if let m = monitor { NSEvent.removeMonitor(m) } }

    override func keyDown(with e: NSEvent) { if !handle(e) { super.keyDown(with: e) } }

    /// Returns true when the key was ours.
    private func handle(_ e: NSEvent) -> Bool {
        let mods = e.modifierFlags.intersection([.command, .option, .control])
        guard mods.isEmpty, let p = player else { return false }
        if let r = window?.firstResponder, r is NSText { return false }
        let ch = e.characters ?? ""
        switch e.keyCode {
        case 49: toggle(); return true                             // space
        case 125, 126:                                             // ↓ / ↑ preview of the next / previous file
            guard isPlayerWindow else { return false }
            MainActor.assumeIsolated { Library.shared.previewMove(e.keyCode == 125 ? 1 : -1) }
            return true
        case 123: seek(by: -5); return true                        // ←
        case 124: seek(by: 5); return true                         // →
        case 53:                                                   // esc
            if let w = window, w.styleMask.contains(.fullScreen) { w.toggleFullScreen(nil); return true }
            if isPlayerWindow { window?.close(); return true }
            return false
        default: break
        }
        switch ch.lowercased() {
        case "k": toggle()
        case "j": seek(by: -10)
        case "l": seek(by: 10)
        case "f": toggleFullscreen()
        case "m": p.isMuted.toggle()
        case "<", ">":
            let i = rates.firstIndex(of: speed) ?? 3
            speed = rates[max(0, min(rates.count - 1, i + (ch == ">" ? 1 : -1)))]
            if p.rate != 0 { p.rate = speed }
        case ",", ".":
            p.pause(); p.currentItem?.step(byCount: ch == "." ? 1 : -1)
        case "0", "1", "2", "3", "4", "5", "6", "7", "8", "9":
            if let d = p.currentItem?.duration.seconds, d.isFinite, let n = Double(ch) {
                p.seek(to: CMTime(seconds: d * n / 10, preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero)
            }
        default: return false
        }
        return true
    }
}

/// Plays a video/audio in its own window: red close dot, green fullscreen button and the usual Mac behavior come for free.
@MainActor
final class PlayerWindowController: NSObject, NSWindowDelegate {
    private static var open: [String: PlayerWindowController] = [:]
    private var window: NSWindow?
    private let library: Library
    private let item: Item?
    private var web: YouTube.Video?
    private var key: String { item?.id ?? "yt-\(web?.id ?? "")" }

    private static var lastFrame: NSRect?
    static var isOpen: Bool { !open.isEmpty }
    static func closeAll() { for c in Array(open.values) { c.window?.close() } }

    static func show(_ library: Library, _ item: Item) {
        if let c = open[item.id] { c.window?.makeKeyAndOrderFront(nil); return }
        closeAll()          // one player at a time: the next file replaces the previous one
        let c = PlayerWindowController(library, item)
        open[item.id] = c
        c.present()
    }

    private init(_ library: Library, _ item: Item?) { self.library = library; self.item = item }

    /// A YouTube video in the same player window as the videos of your files (same keys, full screen, place kept).
    static func show(_ library: Library, youtube v: YouTube.Video) {
        if let c = open["yt-\(v.id)"] { c.window?.makeKeyAndOrderFront(nil); return }
        closeAll()
        let c = PlayerWindowController(library, nil)
        c.web = v
        open["yt-\(v.id)"] = c
        c.present()
    }

    private func present() {
        let info = item?.stream
        guard info != nil || web != nil else { return }
        let video = info?.isVideo ?? true
        let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: video ? 960 : 520, height: video ? 600 : 140),
                         styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
        w.title = item?.title ?? web?.title ?? ""
        w.identifier = NSUserInterfaceItemIdentifier("telefiles.player")
        w.isReleasedWhenClosed = false
        w.collectionBehavior = [.fullScreenPrimary]
        w.backgroundColor = .black
        let content: AnyView = if let item, let info { AnyView(StreamingPlayer(library: library, item: item, info: info, height: nil, autoplay: true)) }
                               else { AnyView(WebVideoPlayer(video: web!)) }
        let host = NSHostingView(rootView: content.frame(maxWidth: .infinity, maxHeight: .infinity).background(Color.black))
        host.sizingOptions = []          // the window decides the size, not the SwiftUI content
        w.contentView = host
        w.contentMinSize = NSSize(width: video ? 480 : 380, height: video ? 300 : 120)
        w.setContentSize(NSSize(width: video ? 960 : 520, height: video ? 600 : 140))
        w.delegate = self
        if let f = Self.lastFrame { w.setFrame(NSRect(x: f.minX, y: f.maxY - w.frame.height, width: w.frame.width, height: w.frame.height), display: false) } else { w.center() }
        w.level = .floating          // stays above all windows
        window = w
        NSApp.activate(ignoringOtherApps: true)
        w.makeKeyAndOrderFront(nil)
    }

    func windowWillClose(_ notification: Notification) {
        if let f = window?.frame { Self.lastFrame = f }
        if let info = item?.stream { library.stopStream(info.fileId) }
        window?.contentView = nil
        PlayerWindowController.open[key] = nil
    }
}


/// A YouTube video's file (its address from yt-dlp, so no ads) in the app's own player view.
struct WebVideoPlayer: View {
    let video: YouTube.Video
    @State private var url: URL?
    @State private var failed = false
    var body: some View {
        ZStack {
            Color.black
            if let url {
                PlayerView(url: url, listenKey: "yt-\(video.id)", autoplay: true, grabFocus: true, onFail: { failed = true })
            } else if failed {
                Text("Dieses Video ließ sich nicht laden. Bitte später noch einmal versuchen.").foregroundStyle(.white)
            } else { ProgressView("Lade Video …").tint(.white).foregroundStyle(.white) }
        }
        .task {
            if let u = await WebImport.shared.streamURL(video.url), let x = URL(string: u) { url = x } else { failed = true }
        }
    }
}
