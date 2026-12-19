import AppKit
import Quartz

/// Wraps the system Quick Look panel (the Finder's space-bar preview).
final class QuickLook: NSObject, QLPreviewPanelDataSource, QLPreviewPanelDelegate {
    static let shared = QuickLook()
    private var urls: [URL] = []
    /// Called with -1 / +1 when the user presses an arrow key while the panel is open.
    var onNavigate: ((Int) -> Void)?

    var isVisible: Bool { QLPreviewPanel.shared()?.isVisible ?? false }

    func show(_ urls: [URL]) {
        guard !urls.isEmpty, let panel = QLPreviewPanel.shared() else { return }
        self.urls = urls
        panel.dataSource = self
        panel.delegate = self
        panel.level = .floating          // stays above all windows
        panel.hidesOnDeactivate = false
        panel.reloadData()
        // The panel is shown without taking the keyboard focus: the arrow keys stay with the file list
        // (audio/video previews swallow them), and the preview follows the selection.
        let main = NSApp.keyWindow === panel ? nil : NSApp.keyWindow
        panel.orderFront(nil)
        panel.level = .floating
        panel.isFloatingPanel = true
        panel.hidesOnDeactivate = false
        if let main { main.makeKey() }
        installMonitor()
    }

    private var monitor: Any?
    /// Audio/video previews swallow the arrow keys (scrubbing), so they are caught before the panel sees them.
    private func installMonitor() {
        guard monitor == nil else { return }
        monitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] e in
            guard let self, let panel = QLPreviewPanel.shared(), panel.isVisible, panel.isKeyWindow,
                  e.modifierFlags.intersection([.command, .option, .control, .shift]).isEmpty else { return e }
            return self.previewPanel(panel, handle: e) ? nil : e
        }
    }

    func hide() { QLPreviewPanel.shared()?.orderOut(nil) }

    func numberOfPreviewItems(in panel: QLPreviewPanel!) -> Int { urls.count }
    func previewPanel(_ panel: QLPreviewPanel!, previewItemAt index: Int) -> QLPreviewItem! { urls[index] as NSURL }
}

extension QuickLook {
    func previewPanel(_ panel: QLPreviewPanel!, handle event: NSEvent!) -> Bool {
        guard event.type == .keyDown else { return false }
        // With several files in the panel (a post with many photos), left/right browse them natively.
        if urls.count > 1 && (event.keyCode == 123 || event.keyCode == 124) { return false }
        switch event.keyCode {
        case 125, 124: onNavigate?(+1); return true    // down, right
        case 126, 123: onNavigate?(-1); return true    // up, left
        default: return false
        }
    }
}
