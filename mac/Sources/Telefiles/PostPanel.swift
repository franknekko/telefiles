import SwiftUI
import AppKit

/// Floating window with a post shown as one scrollable page (opened with the space bar).
final class PreviewPanel: NSPanel {
    override var canBecomeKey: Bool { true }
    override func keyDown(with event: NSEvent) {
        let cmd = event.modifierFlags.intersection(.deviceIndependentFlagsMask) == .command
        if event.keyCode == 53 || event.keyCode == 49 { close() }   // Esc, Space
        else if cmd && (event.keyCode == 51 || event.keyCode == 117) {   // ⌘⌫ deletes the previewed entry
            MainActor.assumeIsolated { Library.shared.requestDeleteSelection() }
        } else if event.keyCode == 125 || event.keyCode == 126 {          // ↓ / ↑ show the next / previous entry
            MainActor.assumeIsolated { Library.shared.previewMove(event.keyCode == 125 ? 1 : -1) }
        } else { super.keyDown(with: event) }
    }
}

@MainActor
final class PostPanel {
    static let shared = PostPanel()
    private var panel: PreviewPanel?

    var isVisible: Bool { panel?.isVisible ?? false }

    func show(library: Library, item: Item) {
        let view = PostBody(library: library, item: item, autoplay: true).id(item.id)
        if let panel {
            panel.contentView = NSHostingView(rootView: view)
            panel.title = item.title
            panel.makeKeyAndOrderFront(nil)
            return
        }
        let p = PreviewPanel(contentRect: NSRect(x: 0, y: 0, width: 720, height: 900),
                             styleMask: [.titled, .closable, .resizable, .utilityWindow],
                             backing: .buffered, defer: false)
        p.title = item.title
        p.isReleasedWhenClosed = false
        p.hidesOnDeactivate = false
        p.level = .floating
        p.contentView = NSHostingView(rootView: view)
        p.center()
        p.setFrameAutosaveName("PostPanel")
        panel = p
        p.makeKeyAndOrderFront(nil)
    }

    func hide() { panel?.close() }
}

/// The post editor as a normal, resizable document window (like a text document) instead of a dialog.
@MainActor
final class ComposerWindow: NSObject, NSWindowDelegate {
    static let shared = ComposerWindow()
    private var window: NSWindow?
    private var modelId: UUID?

    func show(library: Library, model: ComposerModel) {
        close(clearing: false)
        let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 820, height: 760),
                         styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
        w.title = model.title
        w.isReleasedWhenClosed = false
        w.delegate = self
        let host = NSHostingView(rootView: ComposerSheet(library: library, model: model))
        host.sizingOptions = []
        w.contentView = host
        w.center()
        w.setFrameAutosaveName("ComposerWindow")
        window = w; modelId = model.id
        w.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    /// Closes the window; `clearing` also ends the editing session in the library.
    func close(clearing: Bool = true) {
        guard let w = window else { return }
        window = nil; modelId = nil
        w.delegate = nil
        w.close()
    }

    func windowWillClose(_ notification: Notification) {
        window = nil; modelId = nil
        Task { @MainActor in Library.shared.composing = nil }
    }
}
