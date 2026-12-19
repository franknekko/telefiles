import Foundation
import AppKit
import CTDLib

typealias JSON = [String: Any]

extension Dictionary where Key == String, Value == Any {
    func s(_ k: String) -> String? { self[k] as? String }
    func d(_ k: String) -> JSON? { self[k] as? JSON }
    func a(_ k: String) -> [JSON] { (self[k] as? [JSON]) ?? [] }
    /// TDLib sends int64 values as strings and smaller ones as numbers; accept both.
    func i(_ k: String) -> Int64 {
        if let n = self[k] as? NSNumber { return n.int64Value }
        if let s = self[k] as? String { return Int64(s) ?? 0 }
        return 0
    }
    var type: String { s("@type") ?? "" }
}

/// Thin wrapper around TDLib's JSON interface.
/// Sends JSON requests, receives updates on a background thread and delivers everything on the main queue.
/// Must only be used from the main thread.
final class TDClient {
    typealias JSON = [String: Any]

    /// There must be exactly one client and one receive thread: td_receive returns updates of ALL clients.
    static let shared = TDClient()

    private var clientId: Int32 = 0
    private var running = false
    private var listeners: [(JSON) -> Void] = []
    private var callbacks: [String: (JSON) -> Void] = [:]

    private init() {
        // Silence TDLib's console logging.
        _ = td_execute("{\"@type\":\"setLogVerbosityLevel\",\"new_verbosity_level\":0}")
        clientId = td_create_client_id()
    }

    /// Receives all updates and responses that were not claimed by a `completion`/`call`.
    @MainActor func addListener(_ f: @escaping (JSON) -> Void) { listeners.append(f) }

    private let receiveFinished = DispatchSemaphore(value: 0)

    @MainActor func start() {
        guard !running else { return }
        running = true
        // TDLib crashes if td_receive runs before the first request was sent.
        send(["@type": "getOption", "name": "version"]) // also kicks off the update stream
        let finished = receiveFinished
        let thread = Thread { [weak self] in
            while let self, self.running {
                guard let cstr = td_receive(1.0) else { continue }
                let data = Data(bytes: cstr, count: strlen(cstr))
                if let obj = try? JSONSerialization.jsonObject(with: data) as? JSON {
                    // answers to off-main requests go straight back (a drag into another app waits on the main thread)
                    if let extra = obj["@extra"] as? String, extra.hasPrefix("off-"), let cb = self.takeOff(extra) { cb(obj); continue }
                    DispatchQueue.main.async { MainActor.assumeIsolated { self.dispatch(obj) } }
                }
            }
            finished.signal()
        }
        // Quitting while the receive thread is still inside td_receive crashes in TDLib's exit handlers ("quit unexpectedly"):
        // stop the thread first and wait for it.
        NotificationCenter.default.addObserver(forName: NSApplication.willTerminateNotification, object: nil, queue: .main) { [weak self] _ in
            self?.running = false
            _ = finished.wait(timeout: .now() + 1.5)
        }
        thread.name = "TDLib receive"
        thread.start()
    }

    @MainActor private func dispatch(_ obj: JSON) {
        if ProcessInfo.processInfo.environment["TELEFILES_DEBUG"] != nil {
            let t = obj["@type"] as? String ?? "?"
            let st = (obj["authorization_state"] as? JSON)?["@type"] as? String ?? (obj["message"] as? String ?? "")
            FileHandle.standardError.write(Data("[td] \(t) \(st)\n".utf8))
        }
        if let extra = obj["@extra"] as? String, let cb = callbacks.removeValue(forKey: extra) {
            cb(obj)
        } else {
            for l in listeners { l(obj) }
        }
    }

    /// Fire and forget; the response (if any) goes to the listeners, tagged with `@extra` = request type.
    @MainActor func send(_ request: JSON, completion: ((JSON) -> Void)? = nil) {
        var request = request
        if let completion {
            let id = UUID().uuidString
            callbacks[id] = completion
            request["@extra"] = id
        } else {
            request["@extra"] = request["@type"] as? String ?? "?"
        }
        guard let data = try? JSONSerialization.data(withJSONObject: request),
              let str = String(data: data, encoding: .utf8) else { return }
        td_send(clientId, str)
    }

    // ---- requests that must not need the main thread (files handed to another app while the main thread waits for them)
    private let offLock = NSLock()
    private var offCallbacks: [String: (JSON) -> Void] = [:]
    fileprivate func takeOff(_ k: String) -> ((JSON) -> Void)? { offLock.lock(); defer { offLock.unlock() }; return offCallbacks.removeValue(forKey: k) }
    /// Like `call`, but sent and answered without the main thread.
    nonisolated func callOffMain(_ request: JSON) async -> JSON {
        await withCheckedContinuation { cont in
            var request = request
            let id = "off-" + UUID().uuidString
            request["@extra"] = id
            offLock.lock(); offCallbacks[id] = { cont.resume(returning: $0) }; offLock.unlock()
            guard let data = try? JSONSerialization.data(withJSONObject: request), let str = String(data: data, encoding: .utf8) else {
                _ = takeOff(id); cont.resume(returning: ["@type": "error", "message": "bad request"]); return
            }
            td_send(clientId, str)
        }
    }

    /// Sends a request and awaits its response (an object with "@type" == "error" on failure).
    @MainActor func call(_ request: JSON) async -> JSON {
        await withCheckedContinuation { cont in
            send(request) { cont.resume(returning: $0) }
        }
    }
}
