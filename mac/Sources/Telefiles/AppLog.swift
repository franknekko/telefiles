import Foundation
import AppKit
import SwiftUI

/// A log for when the app hangs or crashes: ~/Library/Logs/Telefiles/Telefiles.log.
/// - every important step (start, folder opened, drag and drop, errors) as one line,
/// - a watchdog: when the main thread does not answer for 3 seconds, "HÄNGT" is written together with a sample of all threads
///   (macOS' own `sample` tool) – that shows exactly where it is stuck,
/// - crashes (signals, uncaught exceptions) with the call stack.
/// Hilfe → "Protokoll kopieren" puts the end of it on the clipboard.
enum AppLog {
    static let dir: URL = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Logs/Telefiles", isDirectory: true)
    static let file: URL = dir.appendingPathComponent("Telefiles.log")
    private static let queue = DispatchQueue(label: "telefiles.log")
    private static let stamp: DateFormatter = { let f = DateFormatter(); f.dateFormat = "yyyy-MM-dd HH:mm:ss.SSS"; return f }()
    nonisolated(unsafe) private static var handle: FileHandle?
    nonisolated(unsafe) private static var crashFD: Int32 = -1

    static func write(_ s: String) {
        let line = "\(stamp.string(from: Date()))  \(s)\n"
        queue.async {
            if handle == nil { open() }
            handle?.write(Data(line.utf8))
        }
    }

    private static func open() {
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        // keep it small: over 2 MB the older half goes to Telefiles.1.log
        if let size = (try? FileManager.default.attributesOfItem(atPath: file.path)[.size] as? Int64) ?? nil, size > 2_000_000 {
            let old = dir.appendingPathComponent("Telefiles.1.log")
            try? FileManager.default.removeItem(at: old)
            try? FileManager.default.moveItem(at: file, to: old)
        }
        if !FileManager.default.fileExists(atPath: file.path) { FileManager.default.createFile(atPath: file.path, contents: nil) }
        handle = try? FileHandle(forWritingTo: file)
        handle?.seekToEndOfFile()
        crashFD = handle?.fileDescriptor ?? -1
    }

    /// Called once at start: version, the crash handlers and the watchdog.
    static func start() {
        let v = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "?"
        let b = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "?"
        write("──────── Start Telefiles \(v) (\(b)), macOS \(ProcessInfo.processInfo.operatingSystemVersionString)")
        queue.sync { if handle == nil { open() } }
        NSSetUncaughtExceptionHandler { e in
            AppLog.crashLine("ABSTURZ (Exception) \(e.name.rawValue): \(e.reason ?? "")\n" + e.callStackSymbols.joined(separator: "\n"))
        }
        for sig in [SIGSEGV, SIGBUS, SIGILL, SIGABRT, SIGFPE, SIGTRAP] {
            signal(sig) { s in
                AppLog.crashLine("ABSTURZ (Signal \(s))\n" + Thread.callStackSymbols.joined(separator: "\n"))
                signal(s, SIG_DFL); raise(s)
            }
        }
        startWatchdog()
    }

    /// Written directly (no queue): the process is about to end.
    fileprivate static func crashLine(_ s: String) {
        let line = "\(Date())  \(s)\n"
        if crashFD >= 0 { line.withCString { p in _ = Darwin.write(crashFD, p, strlen(p)) } }
    }

    // ---- watchdog: the main thread must answer within 3 s
    nonisolated(unsafe) private static var lastPong = Date()
    private static func startWatchdog() {
        let t = Thread {
            var reported = false
            while true {
                DispatchQueue.main.async { lastPong = Date() }
                Thread.sleep(forTimeInterval: 1)
                let late = Date().timeIntervalSince(lastPong)
                if late > 2 && !reported {
                    reported = true
                    write("HÄNGT: das Fenster reagiert seit \(Int(late)) s nicht – Aufzeichnung aller Threads folgt")
                    sample()
                } else if late < 1.5 && reported {
                    reported = false
                    write("reagiert wieder")
                }
            }
        }
        t.name = "Telefiles watchdog"
        t.start()
    }

    /// macOS' `sample` tool: 2 seconds of every thread's call stack, appended to the log.
    private static func sample() {
        let out = FileManager.default.temporaryDirectory.appendingPathComponent("telefiles-sample-\(Int(Date().timeIntervalSince1970)).txt")
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/usr/bin/sample")
        p.arguments = [String(ProcessInfo.processInfo.processIdentifier), "2", "-mayDie", "-file", out.path]
        p.standardOutput = FileHandle.nullDevice; p.standardError = FileHandle.nullDevice
        do { try p.run(); p.waitUntilExit() } catch { write("(Aufzeichnung nicht möglich: \(error.localizedDescription))"); return }
        guard let text = try? String(contentsOf: out, encoding: .utf8) else { return }
        // the main thread is what matters; the whole sample stays next to the log
        let keep = dir.appendingPathComponent("Haenger-\(stamp.string(from: Date()).replacingOccurrences(of: ":", with: "-")).txt")
        try? FileManager.default.copyItem(at: out, to: keep)
        let lines = text.components(separatedBy: "\n")
        if let i = lines.firstIndex(where: { $0.contains("Thread_") && $0.contains("main-thread") || $0.contains("com.apple.main-thread") }) {
            write("Hauptthread:\n" + lines[i..<min(lines.count, i + 60)].joined(separator: "\n"))
        }
        write("ganze Aufzeichnung: \(keep.path)")
    }

    /// The log as one file to send: Telefiles-Protokoll-<date>.txt on the Desktop, with the latest hang recording appended.
    static func exportFile() -> URL? {
        queue.sync { handle?.synchronizeFile() }
        let stampF = DateFormatter(); stampF.dateFormat = "yyyy-MM-dd_HH-mm"
        let desk = FileManager.default.urls(for: .desktopDirectory, in: .userDomainMask).first ?? FileManager.default.temporaryDirectory
        let out = desk.appendingPathComponent("Telefiles-Protokoll-\(stampF.string(from: Date())).txt")
        let v = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "?"
        var text = "Telefiles Mac \(v) · macOS \(ProcessInfo.processInfo.operatingSystemVersionString)\n\n"
        text += (try? String(contentsOf: file, encoding: .utf8)) ?? "(leer)"
        let hangs = ((try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [])
            .filter { $0.lastPathComponent.hasPrefix("Haenger-") }
            .sorted { ((try? $0.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast) > ((try? $1.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast) }
        if let h = hangs.first, let t = try? String(contentsOf: h, encoding: .utf8) { text += "\n\n──────── Letzte Hänger-Aufzeichnung (\(h.lastPathComponent))\n" + t }
        do { try text.write(to: out, atomically: true, encoding: .utf8) } catch { return nil }
        return out
    }

    /// The last lines, for the clipboard.
    static func tail(_ n: Int = 400) -> String {
        queue.sync { handle?.synchronizeFile() }
        let text = (try? String(contentsOf: file, encoding: .utf8)) ?? ""
        return text.components(separatedBy: "\n").suffix(n).joined(separator: "\n")
    }
}

/// Hilfe menu: copy the log, show it in the Finder.
struct LogCommands: Commands {
    var body: some Commands {
        CommandGroup(after: .help) {
            Button("Protokoll als Datei …") {
                // on the Desktop, shown in the Finder and on the clipboard (paste it straight into a chat)
                guard let url = AppLog.exportFile() else { return }
                NSPasteboard.general.clearContents()
                NSPasteboard.general.writeObjects([url as NSURL])
                NSWorkspace.shared.activateFileViewerSelecting([url])
            }
            Button("Protokoll kopieren") {
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setString("Telefiles-Protokoll\n" + AppLog.tail(), forType: .string)
            }
            Button("Protokoll im Finder zeigen") { NSWorkspace.shared.activateFileViewerSelecting([AppLog.file]) }
        }
    }
}
