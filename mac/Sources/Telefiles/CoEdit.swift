import SwiftUI
import AppKit

/// Writing together in a text file, live, without a server (the same as CoEdit.kt on the phone).
///
/// Every character has an id of its own (a counter and the device). Typing sends only "these characters after that one" and "these are
/// gone" to the others over the direct connection; every device puts them in the same order (of two characters inserted at the same
/// place, the one with the higher id comes first), so all end with the same text – also when two type at the same spot. Everyone starts
/// from the text of the file (its characters get the same ids everywhere); who comes later gets the others' state.
@MainActor
final class CoEdit: ObservableObject {
    static let shared = CoEdit()
    struct Id: Hashable, Comparable {
        let c: Int64; let s: String
        static func < (a: Id, b: Id) -> Bool { a.c != b.c ? a.c < b.c : a.s < b.s }
        var json: [Any] { [c, s] }
    }
    /// One UTF-16 unit per element – the same counting as on the phone (Java strings) and in the Mac's text view.
    final class El { let id: Id; let after: Id?; let ch: UInt16; var del: Bool
        init(_ id: Id, _ after: Id?, _ ch: UInt16, _ del: Bool) { self.id = id; self.after = after; self.ch = ch; self.del = del } }

    final class Doc {
        let key: String, chat: Int64
        let site = String(Direct.myId.prefix(12))
        private var els: [El] = []
        private var byId: [Id: El] = [:]
        private var pendingDel = Set<Id>()
        private var clock: Int64 = 0
        init(key: String, chat: Int64, base: String) {
            self.key = key; self.chat = chat
            var prev: Id?
            for (i, ch) in base.utf16.enumerated() { let id = Id(c: Int64(i + 1), s: "0"); let e = El(id, prev, ch, false); els.append(e); byId[id] = e; prev = id }
            clock = Int64(base.utf16.count)
        }
        var text: String { String(decoding: els.filter { !$0.del }.map(\.ch), as: UTF16.self) }
        private func visible(_ pos: Int) -> El? { var n = 0; for e in els where !e.del { if n == pos { return e }; n += 1 }; return nil }
        /// Inserts [e] at its place; false when it is known already.
        @discardableResult func integrate(_ e: El) -> Bool {
            if byId[e.id] != nil { return false }
            var i = 0
            if let a = e.after { guard let ae = byId[a], let ix = els.firstIndex(where: { $0 === ae }) else { return false }; i = ix + 1 }
            while i < els.count && els[i].id > e.id { i += 1 }
            els.insert(e, at: i); byId[e.id] = e
            if pendingDel.remove(e.id) != nil { e.del = true }
            if e.id.c > clock { clock = e.id.c }
            return true
        }
        func localInsert(_ pos: Int, _ s: String) -> [String: Any] {
            var after = pos > 0 ? visible(pos - 1)?.id : nil
            let start = after, c0 = clock + 1
            for ch in s.utf16 { clock += 1; let id = Id(c: clock, s: site); integrate(El(id, after, ch, false)); after = id }
            return ["t": "co-ins", "key": key, "chat": chat, "site": site, "c0": c0, "after": start?.json ?? NSNull(), "s": s]
        }
        func localDelete(_ pos: Int, _ len: Int) -> [String: Any] {
            var ids: [[Any]] = []; var n = 0
            for e in els where !e.del { if n >= pos && n < pos + len { e.del = true; ids.append(e.id.json) }; n += 1; if n >= pos + len { break } }
            return ["t": "co-del", "key": key, "chat": chat, "ids": ids]
        }
        private static func id(_ x: Any?) -> Id? {
            guard let a = x as? [Any], a.count >= 2, let s = a[1] as? String else { return nil }
            let c = (a[0] as? Int64) ?? (a[0] as? NSNumber)?.int64Value ?? 0
            return Id(c: c, s: s)
        }
        func remote(_ o: JSON) {
            switch o.s("t") {
            case "co-ins":
                let site = o.s("site") ?? "", c0 = o.i("c0"), s = o.s("s") ?? ""
                var after = Self.id(o["after"])
                for (k, ch) in s.utf16.enumerated() { let id = Id(c: c0 + Int64(k), s: site); integrate(El(id, after, ch, false)); after = id }
            case "co-del":
                for x in (o["ids"] as? [Any]) ?? [] { if let id = Self.id(x) { if let e = byId[id] { e.del = true } else { pendingDel.insert(id) } } }
            case "co-state":
                for x in (o["els"] as? [[Any]]) ?? [] where x.count >= 6 {
                    let num = { (v: Any) -> Int64 in (v as? Int64) ?? (v as? NSNumber)?.int64Value ?? 0 }
                    let id = Id(c: num(x[0]), s: x[1] as? String ?? "")
                    let after: Id? = x[2] is NSNull ? nil : Id(c: num(x[2]), s: x[3] as? String ?? "")
                    let del = num(x[5]) == 1
                    if !integrate(El(id, after, UInt16(truncatingIfNeeded: num(x[4])), del)) && del { byId[id]?.del = true }
                }
            default: break
            }
        }
        /// Everything, in order (for a device that joins). Base characters are left out: everyone has them.
        func state() -> [[Any]] {
            els.filter { $0.id.s != "0" || $0.del }.map { e in
                [e.id.c, e.id.s, e.after.map { $0.c as Any } ?? NSNull(), e.after?.s ?? "", Int(e.ch), e.del ? 1 : 0]
            }
        }
        /// The character before the cursor, so the cursor stays at its place when others type before it.
        func anchor(_ pos: Int) -> Id? { pos <= 0 ? nil : visible(pos - 1)?.id }
        func pos(after anchor: Id?) -> Int {
            guard let anchor else { return 0 }
            var n = 0
            for e in els { if e.id == anchor { return e.del ? n : n + 1 }; if !e.del { n += 1 } }
            return n
        }
    }

    @Published var doc: Doc?
    @Published var rev = 0
    @Published var editors: [Int64: (String, Date)] = [:]
    @Published var note: String?

    /// From another device (Direct).
    func onMessage(_ o: JSON) {
        guard let d = doc, o.s("key") == d.key else { return }
        switch o.s("t") {
        case "co-ins", "co-del", "co-state": d.remote(o); rev += 1
        case "co-join": Direct.shared.presence(d.chat, ["t": "co-state", "key": d.key, "chat": d.chat, "els": d.state()])
        case "co-here": let uid = o.i("uid"); if uid != Library.shared.myUserId { editors[uid] = (o.s("name") ?? "", Date().addingTimeInterval(10)) }
        case "co-saved": note = "\(o.s("name") ?? "Jemand") hat eine neue Version gespeichert"
        default: break
        }
    }
    func send(_ o: [String: Any]) { if let d = doc { Direct.shared.presence(d.chat, o) } }
}

/// The text of a file, editable together with everyone who has it open right now.
struct CoEditorView: View {
    @ObservedObject var library: Library
    @ObservedObject var co = CoEdit.shared
    let item: Item
    let base: String
    let onClose: () -> Void
    @State private var dirty = false
    @State private var saving = false
    @State private var myName = ""

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                let ed = co.editors.values.map(\.0)
                ZStack(alignment: .leading) {
                    ForEach(Array(ed.prefix(3).enumerated()), id: \.offset) { i, n in
                        Circle().fill(Color.accentColor).frame(width: 22, height: 22)
                            .overlay(Text(String(n.prefix(1)).uppercased()).font(.system(size: 10, weight: .bold)).foregroundStyle(.white))
                            .overlay(Circle().stroke(Color(nsColor: .windowBackgroundColor), lineWidth: 1.5)).offset(x: CGFloat(i) * 14)
                    }
                }
                .frame(width: CGFloat(22 + 14 * max(min(ed.count, 3) - 1, 0)), height: 22, alignment: .leading)
                Text(co.note ?? (ed.isEmpty ? "Bearbeiten · wer die Datei jetzt öffnet, schreibt mit" : ed.count == 1 ? "\(ed[0]) schreibt mit" : "\(ed[0]) und \(ed.count - 1) weitere schreiben mit"))
                    .font(.callout).foregroundStyle(.secondary).lineLimit(1)
                Spacer()
                Button("Fertig") { onClose() }
                Button(saving ? "Speichert …" : "Speichern") { save() }.keyboardShortcut("s").disabled(!dirty || saving).buttonStyle(.borderedProminent)
            }
            .padding(.horizontal).padding(.vertical, 8)
            Divider()
            if let d = co.doc { CoTextView(doc: d, rev: co.rev, mono: Self.mono(item), onEdit: { dirty = true }) }
        }
        .task(id: item.id) {
            guard let key = item.mediaKeyAny else { return }
            co.doc = CoEdit.Doc(key: key, chat: item.chatId, base: base); co.editors = [:]; co.note = nil
            let u = await library.client.call(["@type": "getUser", "user_id": library.myUserId])
            myName = [u.s("first_name") ?? "", u.s("last_name") ?? ""].filter { !$0.isEmpty }.joined(separator: " ")
            if myName.isEmpty { myName = Direct.deviceName }
            co.send(["t": "co-join", "key": key, "chat": item.chatId])
            while !Task.isCancelled {
                co.send(["t": "co-here", "key": key, "chat": item.chatId, "uid": library.myUserId, "name": myName])
                co.editors = co.editors.filter { $0.value.1 > Date() }
                try? await Task.sleep(nanoseconds: 3_000_000_000)
            }
        }
        .onDisappear { co.doc = nil }
        .onChange(of: co.rev) { dirty = true }
    }

    private static func mono(_ item: Item) -> Bool { ["json", "xml", "yml", "yaml", "ini", "html", "htm", "css", "js", "ts", "py", "sh", "csv", "tsv", "log"].contains(((item.fileName ?? "") as NSString).pathExtension.lowercased()) }

    /// The text as a new version of the file in its folder; the old one goes (when you may delete there).
    private func save() {
        guard let d = co.doc else { return }
        saving = true
        let text = d.text, name = item.fileName ?? item.title
        Task {
            let dir = FileManager.default.temporaryDirectory.appendingPathComponent("telefiles-coedit", isDirectory: true).appendingPathComponent(UUID().uuidString, isDirectory: true)
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let f = dir.appendingPathComponent(name)
            var ok = (try? text.write(to: f, atomically: true, encoding: .utf8)) != nil
            if ok {
                let r = await library.client.call(["@type": "sendMessage", "chat_id": item.chatId, "input_message_content": [
                    "@type": "inputMessageDocument",
                    "document": ["@type": "inputDocument", "document": ["@type": "inputFileLocal", "path": f.path] as JSON, "disable_content_type_detection": true] as JSON] as JSON])
                ok = r.type != "error"
                if ok { _ = await library.client.call(["@type": "deleteMessages", "chat_id": item.chatId, "message_ids": item.messages.map { $0.i("id") }, "revoke": true]) }
            }
            saving = false
            if ok { dirty = false; co.note = "Als neue Version gespeichert"; co.send(["t": "co-saved", "key": d.key, "chat": item.chatId, "name": myName]) }
            else { co.note = "Speichern nicht möglich (darfst du in diesem Ordner etwas hinzufügen?)" }
        }
    }
}

extension Item {
    /// Telegram's unique id of the file (the same on every device), for any kind of file.
    var mediaKeyAny: String? {
        guard let c = messages.first?.d("content") else { return nil }
        let f = c.d("document")?.d("document") ?? c.d("audio")?.d("audio") ?? c.d("video")?.d("video")
        return f?.d("remote")?.s("unique_id").flatMap { $0.isEmpty ? nil : $0 }
    }
}

/// A plain text view: what you type goes to the others; what they type comes in without moving your cursor.
struct CoTextView: NSViewRepresentable {
    let doc: CoEdit.Doc
    let rev: Int
    let mono: Bool
    let onEdit: () -> Void

    func makeCoordinator() -> Coord { Coord(self) }
    final class Coord: NSObject, NSTextViewDelegate {
        var parent: CoTextView
        var old = ""
        var applying = false
        init(_ p: CoTextView) { parent = p }
        func textDidChange(_ n: Notification) {
            guard !applying, let tv = n.object as? NSTextView else { return }
            let new = tv.string
            let o = Array(old.utf16), w = Array(new.utf16)
            var p = 0; while p < o.count && p < w.count && o[p] == w[p] { p += 1 }
            var e = 0; while e < o.count - p && e < w.count - p && o[o.count - 1 - e] == w[w.count - 1 - e] { e += 1 }
            let delLen = o.count - p - e, ins = String(decoding: w[p..<(w.count - e)], as: UTF16.self)
            MainActor.assumeIsolated {
                if delLen > 0 { CoEdit.shared.send(parent.doc.localDelete(p, delLen)) }
                if !ins.isEmpty { CoEdit.shared.send(parent.doc.localInsert(p, ins)) }
            }
            old = new
            parent.onEdit()
        }
    }

    func makeNSView(context: Context) -> NSScrollView {
        let sv = NSTextView.scrollableTextView()
        let tv = sv.documentView as! NSTextView
        tv.delegate = context.coordinator
        tv.isRichText = false; tv.allowsUndo = true
        tv.isAutomaticQuoteSubstitutionEnabled = false; tv.isAutomaticDashSubstitutionEnabled = false; tv.isAutomaticTextReplacementEnabled = false
        tv.font = mono ? .monospacedSystemFont(ofSize: 13, weight: .regular) : .systemFont(ofSize: 15)
        tv.textContainerInset = NSSize(width: 14, height: 12)
        tv.string = doc.text
        context.coordinator.old = tv.string
        return sv
    }
    func updateNSView(_ sv: NSScrollView, context: Context) {
        context.coordinator.parent = self
        guard let tv = sv.documentView as? NSTextView else { return }
        let t = doc.text
        if t == tv.string { return }
        // the others typed: keep the cursor behind the same character (counted in characters, as the document does)
        let a = doc.anchor(tv.selectedRange().location)
        context.coordinator.applying = true
        tv.string = t
        context.coordinator.old = t
        context.coordinator.applying = false
        tv.setSelectedRange(NSRange(location: min(doc.pos(after: a), t.utf16.count), length: 0))
    }
}
