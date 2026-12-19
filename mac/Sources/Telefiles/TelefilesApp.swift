import SwiftUI
import AppKit

@main
struct TelefilesApp: App {
    @StateObject private var auth = AuthModel()

    init() {
        // Needed so the window gets focus when started without an app bundle (swift run).
        NSApplication.shared.setActivationPolicy(.regular)
        NSApplication.shared.activate(ignoringOtherApps: true)
        AppLog.start()
    }

    var body: some Scene {
        WindowGroup("Telefiles") { ContentView(auth: auth) }
        .commands { AppCommands(); LogCommands() }
        Settings { SettingsView(library: Library.shared) }
    }
}
