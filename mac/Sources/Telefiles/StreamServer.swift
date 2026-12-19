import Foundation
import Network

/// A tiny HTTP server on 127.0.0.1 that serves Telegram files with Range support,
/// so AVPlayer can start playing and seek without downloading the whole file first.
final class StreamServer {
    static let shared = StreamServer()

    /// Returns up to `count` bytes of the file starting at `offset`, waiting until they are downloaded.
    var reader: (@Sendable (Int, Int64, Int) async -> Data?)?

    private let queue = DispatchQueue(label: "telefiles.stream-server")
    private let lock = NSLock()
    private var listener: NWListener?
    private var port: UInt16 = 0
    private var entries: [Int: StreamInfo] = [:]
    private let token = UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16).lowercased()

    func url(for info: StreamInfo) async -> URL? {
        lock.withLock { entries[info.fileId] = info }
        guard await ensureStarted() != 0 else { return nil }
        return URL(string: "http://127.0.0.1:\(currentPort())/s/\(token)/\(info.fileId)/media.\(info.fileExtension)")
    }

    private func currentPort() -> UInt16 { lock.withLock { port } }
    private func entry(_ id: Int) -> StreamInfo? { lock.withLock { entries[id] } }

    private func startListenerIfNeeded() {
        lock.withLock {
            guard listener == nil else { return }
            let params = NWParameters.tcp
            params.requiredLocalEndpoint = NWEndpoint.hostPort(host: "127.0.0.1", port: .any)   // loopback only
            guard let l = try? NWListener(using: params) else { return }
            l.stateUpdateHandler = { [weak self, weak l] state in
                if case .ready = state, let p = l?.port?.rawValue { self?.lock.withLock { self?.port = p } }
            }
            l.newConnectionHandler = { [weak self] conn in self?.accept(conn) }
            listener = l
            l.start(queue: queue)
        }
    }

    private func ensureStarted() async -> UInt16 {
        startListenerIfNeeded()
        for _ in 0..<100 {
            let p = currentPort()
            if p != 0 { return p }
            try? await Task.sleep(nanoseconds: 50_000_000)
        }
        return 0
    }

    // MARK: HTTP

    private func accept(_ conn: NWConnection) {
        conn.start(queue: queue)
        receive(conn, buffer: Data())
    }

    private func receive(_ conn: NWConnection, buffer: Data) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 16 * 1024) { [weak self] data, _, done, error in
            guard let self else { return }
            var buf = buffer
            if let data { buf.append(data) }
            if let r = buf.range(of: Data("\r\n\r\n".utf8)) {
                let head = String(decoding: buf[..<r.lowerBound], as: UTF8.self)
                Task { await self.respond(conn, head: head) }
            } else if error != nil || done || buf.count > 64 * 1024 {
                conn.cancel()
            } else {
                self.receive(conn, buffer: buf)
            }
        }
    }

    private func respond(_ conn: NWConnection, head: String) async {
        let lines = head.components(separatedBy: "\r\n")
        let parts = (lines.first ?? "").split(separator: " ")
        guard parts.count >= 2 else { return conn.cancel() }
        let method = String(parts[0])
        let comps = parts[1].split(separator: "/").map(String.init)   // s / token / fileId / media.ext
        guard comps.count >= 3, comps[0] == "s", comps[1] == token, let id = Int(comps[2]), let info = entry(id) else {
            _ = await send(conn, Data("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
            return conn.cancel()
        }
        let size = info.size
        var start: Int64 = 0
        var end: Int64 = size - 1
        var partial = false
        if let rangeLine = lines.first(where: { $0.lowercased().hasPrefix("range:") }),
           let eq = rangeLine.firstIndex(of: "=") {
            let spec = rangeLine[rangeLine.index(after: eq)...].trimmingCharacters(in: .whitespaces)
            let bounds = spec.split(separator: "-", maxSplits: 1, omittingEmptySubsequences: false).map(String.init)
            if bounds.count == 2 {
                if bounds[0].isEmpty, let n = Int64(bounds[1]) { start = max(0, size - n) }          // bytes=-N
                else if let a = Int64(bounds[0]) { start = a; if let b = Int64(bounds[1]) { end = min(b, size - 1) } }
                partial = true
            }
        }
        guard start < size, start <= end else {
            _ = await send(conn, Data("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */\(size)\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
            return conn.cancel()
        }
        let length = end - start + 1
        var header = partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n"
        header += "Content-Type: \(info.mime)\r\nContent-Length: \(length)\r\nAccept-Ranges: bytes\r\nConnection: close\r\n"
        if partial { header += "Content-Range: bytes \(start)-\(end)/\(size)\r\n" }
        header += "\r\n"
        guard await send(conn, Data(header.utf8)) else { return conn.cancel() }

        if method != "HEAD" {
            var pos = start
            while pos <= end {
                let want = Int(min(Int64(1 << 20), end - pos + 1))
                guard let chunk = await reader?(id, pos, want), !chunk.isEmpty else { break }
                guard await send(conn, chunk) else { break }   // client went away (seek / close)
                pos += Int64(chunk.count)
            }
        }
        conn.cancel()
    }

    private func send(_ conn: NWConnection, _ data: Data) async -> Bool {
        await withCheckedContinuation { c in
            conn.send(content: data, completion: .contentProcessed { c.resume(returning: $0 == nil) })
        }
    }
}
