import SwiftUI
import AppKit
import AVFoundation
import CoreLocation

/// What the chat's message view shares between its parts: the message an answer is written to, a message that is being
/// forwarded, and a hashtag that was tapped (starts a search in the chat).
@MainActor
final class ChatCompose: ObservableObject {
    static let shared = ChatCompose()
    @Published var replyTo: JSON?
    /// One of your own messages that is being changed (its text is in the input line).
    @Published var editing: JSON?
    @Published var forwarding: JSON?
    @Published var tag: String?
}

enum ChatText {
    /// A poll as text: the question, the answers with their share (read only).
    static func poll(_ poll: JSON?) -> String {
        guard let poll else { return "📊 Umfrage" }
        let total = poll.i("total_voter_count")
        let opts = poll.a("options").map { o -> String in
            let pct = total > 0 ? " · \(o.i("vote_percentage")) %" : ""
            return (o["is_chosen"] as? Bool == true ? "✔ " : "○ ") + (o.d("text")?.s("text") ?? "") + pct
        }.joined(separator: "\n")
        return "📊 \(poll.d("question")?.s("text") ?? "")\n\(opts)\n\(total) \(total == 1 ? "Stimme" : "Stimmen")"
    }

    /// Links, #hashtags and @names: a tap opens the page, searches the hashtag in the chat, or opens the person in Telegram.
    static func linked(_ s: String) -> AttributedString {
        var a = AttributedString(s)
        guard let re = try? NSRegularExpression(pattern: "(https?://|www\\.|t\\.me/)[^\\s<>\"]+|#[\\p{L}\\p{N}_]+|@[A-Za-z0-9_]{4,}") else { return a }
        let ns = s as NSString
        for m in re.matches(in: s, range: NSRange(location: 0, length: ns.length)) {
            var v = ns.substring(with: m.range)
            while let l = v.last, ".,;:!?)»”\"'".contains(l) { v.removeLast() }
            guard v.count > 1, let r = Range(NSRange(location: m.range.location, length: (v as NSString).length), in: s), let ar = Range(r, in: a) else { continue }
            let url: URL?
            if v.hasPrefix("#") { url = URL(string: "telefiles-tag:" + (v.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? "")) }
            else if v.hasPrefix("@") { url = URL(string: "https://t.me/" + v.dropFirst()) }
            else { url = URL(string: v.hasPrefix("http") ? v : "https://" + v) }
            if let url { a[ar].link = url }
        }
        return a
    }
}

/// The line at the bottom of a chat: text, answer to a message, draft (kept in Telegram), send now or later, voice message.
struct MessageInputBar: View {
    @ObservedObject var library: Library
    let chatId: Int64
    @ObservedObject private var compose = ChatCompose.shared
    @State private var text = ""
    @State private var recorder: AVAudioRecorder?
    @State private var recURL: URL?
    @State private var recStart = Date()
    @State private var note: String?

    private var editing: JSON? { compose.editing.flatMap { $0.i("chat_id") == chatId ? $0 : nil } }
    @State private var datePick = false
    @State private var scheduled: [JSON] = []
    @State private var showScheduled = false
    @State private var pickedDate = Date().addingTimeInterval(3600)
    @State private var stickers = false
    @State private var linkFile = false
    @State private var contactSheet = false
    @State private var locator = OneShotLocation()

    private var reply: JSON? { compose.replyTo.flatMap { $0.i("chat_id") == chatId ? $0 : nil } }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            if let reply {
                HStack(spacing: 8) {
                    Rectangle().fill(Color.accentColor).frame(width: 3, height: 28)
                    VStack(alignment: .leading, spacing: 0) {
                        Text("Antwort").font(.caption.bold()).foregroundStyle(Color.accentColor)
                        Text(Item.make(chatId: chatId, messages: [reply], originName: { _ in nil }).text.split(separator: "\n").first.map(String.init) ?? "Datei").font(.caption).foregroundStyle(.secondary).lineLimit(1)
                    }
                    Spacer()
                    Button { compose.replyTo = nil } label: { Image(systemName: "xmark.circle.fill") }.buttonStyle(.borderless)
                }
            }
            if !scheduled.isEmpty {
                Button { showScheduled = true } label: {
                    Label("\(scheduled.count) geplante \(scheduled.count == 1 ? "Nachricht" : "Nachrichten") anzeigen", systemImage: "clock")
                }.buttonStyle(.link).font(.caption)
            }
            if editing != nil {
                HStack {
                    Image(systemName: "pencil").foregroundStyle(Color.accentColor)
                    Text("Nachricht ändern").font(.caption.bold()).foregroundStyle(Color.accentColor)
                    Spacer()
                    Button { compose.editing = nil; text = "" } label: { Image(systemName: "xmark.circle.fill") }.buttonStyle(.borderless)
                }
            }
            if let note { Text(note).font(.caption).foregroundStyle(.secondary) }
            HStack(alignment: .bottom, spacing: 8) {
                if recorder != nil {
                    Image(systemName: "record.circle.fill").foregroundStyle(.red)
                    TimelineView(.periodic(from: .now, by: 0.5)) { _ in
                        let s = Int(Date().timeIntervalSince(recStart))
                        Text(String(format: "%d:%02d", s / 60, s % 60)).monospacedDigit()
                    }
                    Spacer()
                    Button { stopRecording(send: false) } label: { Image(systemName: "trash") }.buttonStyle(.borderless).help("Verwerfen").accessibilityLabel("Verwerfen")
                    Button { stopRecording(send: true) } label: { Image(systemName: "paperplane.fill") }.buttonStyle(.borderless).help("Senden").accessibilityLabel("Senden")
                } else {
                    Menu {
                        Button("Datei …") {
                            let op = NSOpenPanel(); op.allowsMultipleSelection = true; op.canChooseDirectories = false; op.message = "Dateien an den Chat senden"
                            guard op.runModal() == .OK else { return }
                            let urls = op.urls
                            Task { await library.upload(urls: urls, to: Folder(id: chatId, title: "Chat")) }
                        }
                        Button("Aus Telefiles …") { linkFile = true }
                        Button("Kontakt …") { contactSheet = true }
                        Button("Standort") { sendLocation() }
                        if locator.isLive { Button("Live-Standort beenden") { locator.stopLive() } } else { Button("Live-Standort (1 Std.)") { sendLive() } }
                        Button("Videonachricht aus Datei …") { sendVideoNote() }
                    } label: { Image(systemName: "paperclip") }.menuStyle(.borderlessButton).fixedSize().help("Anhängen").accessibilityLabel("Anhängen")
                    Button { stickers = true } label: { Image(systemName: "face.smiling") }.buttonStyle(.borderless).help("Sticker und GIFs").accessibilityLabel("Sticker und GIFs")
                        .popover(isPresented: $stickers) { StickerGifPicker(library: library, chatId: chatId, replyTo: reply) { stickers = false } }
                    TextField("Nachricht", text: $text, axis: .vertical).lineLimit(1...6).textFieldStyle(.roundedBorder)
                        .onSubmit { send() }
                    if text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        Button { startRecording() } label: { Image(systemName: "mic.fill") }.buttonStyle(.borderless).help("Sprachnachricht aufnehmen").accessibilityLabel("Sprachnachricht aufnehmen")
                    } else {
                        Menu {
                            Button("Jetzt senden") { send() }
                            Divider()
                            Button("In einer Stunde") { send(at: Date().addingTimeInterval(3600)) }
                            Button("Heute Abend, 20:00") { send(at: Self.when(20, 0, 0)) }
                            Button("Morgen früh, 9:00") { send(at: Self.when(9, 0, 1)) }
                            Button("Datum und Uhrzeit wählen …") { pickedDate = Date().addingTimeInterval(3600); datePick = true }
                        } label: { Image(systemName: "paperplane.fill") } primaryAction: { send() }
                            .menuStyle(.borderlessButton).fixedSize().help("Senden (Pfeil daneben: später senden)").accessibilityLabel("Senden (Pfeil daneben: später senden)")
                    }
                }
            }
        }
        .padding(10)
        .background(.bar)
        .popover(isPresented: $datePick) {
            VStack(spacing: 10) {
                DatePicker("Senden am", selection: $pickedDate, in: Date().addingTimeInterval(60)..., displayedComponents: [.date, .hourAndMinute])
                HStack { Button("Abbrechen") { datePick = false }; Button("Planen") { datePick = false; send(at: pickedDate) }.keyboardShortcut(.defaultAction) }
            }.padding(14).frame(width: 300)
        }
        .onChange(of: compose.editing?.i("id")) {
            if let e = editing { let c = e.d("content"); text = (c?.d("text") ?? c?.d("caption"))?.s("text") ?? "" }
        }
        .sheet(isPresented: $linkFile) { LinkFileSheet(library: library, chatId: chatId) { linkFile = false } }
        .sheet(isPresented: $contactSheet) { ContactSheet(close: { contactSheet = false }) { first, last, phone in
            sendContent(["@type": "inputMessageContact", "contact": ["@type": "contact", "phone_number": phone, "first_name": first, "last_name": last, "vcard": "", "user_id": 0] as JSON])
        } }
        .sheet(isPresented: $showScheduled, onDismiss: { Task { await loadScheduled() } }) { ScheduledSheet(library: library, chatId: chatId, messages: $scheduled) }
        .task(id: chatId) { await loadScheduled() }
        .onAppear { text = library.chats[chatId]?.d("draft_message")?.d("input_message_text")?.d("text")?.s("text") ?? "" }
        // the draft is stored in Telegram a moment after typing stops
        .task(id: text) {
            try? await Task.sleep(nanoseconds: 800_000_000)
            if Task.isCancelled { return }
            var q: JSON = ["@type": "setChatDraftMessage", "chat_id": chatId]
            if !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                q["draft_message"] = ["@type": "draftMessage", "input_message_text": ["@type": "inputMessageText", "text": ["@type": "formattedText", "text": text] as JSON] as JSON] as JSON
            }
            _ = await library.client.call(q)
        }
        .onChange(of: chatId) { text = library.chats[chatId]?.d("draft_message")?.d("input_message_text")?.d("text")?.s("text") ?? "" }
    }

    private func sendContent(_ content: JSON) {
        var q: JSON = ["@type": "sendMessage", "chat_id": chatId, "input_message_content": content]
        if let r = replyField() { q["reply_to"] = r; compose.replyTo = nil }
        Task { let r = await library.client.call(q); if r.type == "error" { note = "Senden nicht möglich: \(r.s("message") ?? "")" } }
    }
    private func sendLocation() {
        note = "Standort wird ermittelt …"
        locator.get { loc in
            guard let loc else { note = "Kein Standort verfügbar (Zugriff erlauben: Systemeinstellungen › Datenschutz › Ortungsdienste)"; return }
            note = nil
            sendContent(["@type": "inputMessageLocation", "location": ["@type": "location", "latitude": loc.coordinate.latitude, "longitude": loc.coordinate.longitude, "horizontal_accuracy": loc.horizontalAccuracy] as JSON,
                         "live_period": 0, "heading": 0, "proximity_alert_radius": 0])
        }
    }
    private func sendLive() {
        note = "Standort wird ermittelt …"
        locator.get { loc in
            guard let loc else { note = "Kein Standort verfügbar (Zugriff erlauben: Systemeinstellungen › Datenschutz › Ortungsdienste)"; return }
            note = nil
            let chat = chatId
            Task {
                var q: JSON = ["@type": "sendMessage", "chat_id": chat, "input_message_content": ["@type": "inputMessageLocation", "location": ["@type": "location", "latitude": loc.coordinate.latitude, "longitude": loc.coordinate.longitude, "horizontal_accuracy": loc.horizontalAccuracy] as JSON, "live_period": 3600, "heading": 0, "proximity_alert_radius": 0] as JSON]
                if let r = replyField() { q["reply_to"] = r; compose.replyTo = nil }
                let sent = await library.client.call(q)
                if sent.type == "error" { note = "Senden nicht möglich"; return }
                try? await Task.sleep(nanoseconds: 2_500_000_000)     // until Telegram has given the message its real number
                let h = await library.client.call(["@type": "getChatHistory", "chat_id": chat, "from_message_id": 0, "offset": 0, "limit": 8, "only_local": false])
                guard let mine = h.a("messages").first(where: { ($0["is_outgoing"] as? Bool) == true && $0.d("content")?.type == "messageLocation" && ($0.d("content")?.i("live_period") ?? 0) > 0 }) else { return }
                let mid = mine.i("id")
                note = "Live-Standort läuft (1 Stunde, solange die App offen ist)"
                locator.startLive { x in
                    Task { _ = await library.client.call(["@type": "editMessageLiveLocation", "chat_id": chat, "message_id": mid, "location": ["@type": "location", "latitude": x.coordinate.latitude, "longitude": x.coordinate.longitude, "horizontal_accuracy": x.horizontalAccuracy] as JSON, "live_period": 0, "heading": 0, "proximity_alert_radius": 0]) }
                }
                try? await Task.sleep(nanoseconds: 3_600_000_000_000)
                locator.stopLive()
            }
        }
    }
    private func sendVideoNote() {
        let op = NSOpenPanel(); op.allowedContentTypes = [.movie]; op.message = "Video für die Videonachricht (am besten quadratisch, bis 60 Sekunden)"
        guard op.runModal() == .OK, let url = op.url else { return }
        Task {
            let asset = AVURLAsset(url: url)
            let dur = Int(((try? await asset.load(.duration))?.seconds ?? 1).rounded(.up))
            let size = (try? await asset.loadTracks(withMediaType: .video).first?.load(.naturalSize)) ?? CGSize(width: 384, height: 384)
            sendContent(["@type": "inputMessageVideoNote", "video_note": ["@type": "inputFileLocal", "path": url.path] as JSON, "duration": max(1, dur), "length": Int(min(size.width, size.height))])
        }
    }

    private func loadScheduled() async {
        let r = await library.client.call(["@type": "getChatScheduledMessages", "chat_id": chatId])
        scheduled = r.type == "messages" ? r.a("messages") : []
    }

    private static func when(_ h: Int, _ m: Int, _ plusDays: Int) -> Date {
        let c = Calendar.current
        let d = c.date(byAdding: .day, value: plusDays, to: Date()) ?? Date()
        return c.date(bySettingHour: h, minute: m, second: 0, of: d) ?? d
    }

    private func replyField() -> JSON? { reply.map { ["@type": "inputMessageReplyToMessage", "message_id": $0.i("id")] as JSON } }

    private func send(at date: Date? = nil) {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.isEmpty else { return }
        if let e = editing {
            text = ""; compose.editing = nil
            Task {
                let txt: JSON = ["@type": "formattedText", "text": t]
                let r = e.d("content")?.type == "messageText"
                    ? await library.client.call(["@type": "editMessageText", "chat_id": chatId, "message_id": e.i("id"), "input_message_content": ["@type": "inputMessageText", "text": txt] as JSON])
                    : await library.client.call(["@type": "editMessageCaption", "chat_id": chatId, "message_id": e.i("id"), "caption": txt])
                if r.type == "error" { note = "Ändern nicht möglich: \(r.s("message") ?? "")"; text = t }
            }
            return
        }
        let r0 = replyField()
        text = ""; compose.replyTo = nil
        Task {
            var q: JSON = ["@type": "sendMessage", "chat_id": chatId,
                           "input_message_content": ["@type": "inputMessageText", "text": ["@type": "formattedText", "text": t] as JSON] as JSON]
            if let r0 { q["reply_to"] = r0 }
            if let date { q["options"] = ["@type": "messageSendOptions", "scheduling_state": ["@type": "messageSchedulingStateSendAtDate", "send_date": Int(date.timeIntervalSince1970)] as JSON] as JSON }
            let r = await library.client.call(q)
            if r.type == "error" { note = "Senden nicht möglich: \(r.s("message") ?? "")"; text = t }
            else if let date { note = "Geplant für " + date.formatted(date: .abbreviated, time: .shortened); await loadScheduled() }
            else { note = nil }
        }
    }

    private func startRecording() {
        AVCaptureDevice.requestAccess(for: .audio) { ok in
            DispatchQueue.main.async {
                guard ok else { note = "Ohne Mikrofon-Erlaubnis keine Sprachnachricht (Systemeinstellungen → Datenschutz)."; return }
                let stamp = Int(Date().timeIntervalSince1970)
                // Opus (like the phone): becomes a real voice message; AAC only as a fallback (then it is an audio file)
                let opus = FileManager.default.temporaryDirectory.appendingPathComponent("voice-\(stamp).caf")
                let opusSettings: [String: Any] = [AVFormatIDKey: kAudioFormatOpus, AVSampleRateKey: 48000, AVNumberOfChannelsKey: 1, AVEncoderBitRateKey: 32000]
                if let r = try? AVAudioRecorder(url: opus, settings: opusSettings), r.record() { recorder = r; recURL = opus; recStart = Date(); note = nil; return }
                let url = FileManager.default.temporaryDirectory.appendingPathComponent("voice-\(stamp).m4a")
                let settings: [String: Any] = [AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 44100, AVNumberOfChannelsKey: 1, AVEncoderBitRateKey: 48000]
                if let r = try? AVAudioRecorder(url: url, settings: settings), r.record() { recorder = r; recURL = url; recStart = Date(); note = nil }
                else { note = "Aufnahme nicht möglich" }
            }
        }
    }

    private func stopRecording(send: Bool) {
        guard let r = recorder, let url = recURL else { return }
        let secs = Int(r.currentTime)
        r.stop(); recorder = nil
        guard send, secs >= 1 else { try? FileManager.default.removeItem(at: url); return }
        let r0 = replyField(); compose.replyTo = nil
        Task {
            var content: JSON
            if url.pathExtension == "caf", let ogg = OpusOgg.fromCAF(url) {
                let out = url.deletingPathExtension().appendingPathExtension("ogg")
                try? ogg.data.write(to: out)
                content = ["@type": "inputMessageVoiceNote", "voice_note": ["@type": "inputFileLocal", "path": out.path] as JSON, "duration": max(1, ogg.seconds)]
            } else {
                content = ["@type": "inputMessageAudio", "audio": ["@type": "inputFileLocal", "path": url.path] as JSON, "duration": secs, "title": "Sprachnachricht"]
            }
            var q: JSON = ["@type": "sendMessage", "chat_id": chatId, "input_message_content": content]
            if let r0 { q["reply_to"] = r0 }
            let res = await library.client.call(q)
            if res.type == "error" { note = "Senden nicht möglich: \(res.s("message") ?? "")" }
        }
    }
}

/// Pick a chat to forward a message to.
struct ForwardSheet: View {
    @ObservedObject var library: Library
    @ObservedObject var model: ChatsModel
    let message: JSON
    @Environment(\.dismiss) private var dismiss
    @State private var failed: String?
    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Weiterleiten an …").font(.headline)
            List(model.chats(), id: \.forwardKey) { c in
                Button {
                    Task {
                        let r = await library.client.call(["@type": "forwardMessages", "chat_id": c.i("id"), "from_chat_id": message.i("chat_id"), "message_ids": [message.i("id")], "send_copy": false, "remove_caption": false])
                        if r.type == "error" { failed = "Weiterleiten nicht möglich: \(r.s("message") ?? "")" } else { dismiss() }
                    }
                } label: { HStack { ChatAvatar(library: library, chat: c, size: 26); Text(c.s("title") ?? "Chat"); Spacer() } }.buttonStyle(.plain)
            }
            if let failed { Text(failed).foregroundStyle(.red).font(.caption) }
            HStack { Spacer(); Button("Abbrechen") { dismiss() } }
        }
        .padding(16).frame(width: 360, height: 440)
    }
}

private extension Dictionary where Key == String, Value == Any {
    var forwardKey: Int64 { (self["id"] as? NSNumber)?.int64Value ?? 0 }
}

/// A poll you can vote in: click an answer (several, when the poll allows it).
struct PollView: View {
    @ObservedObject var library: Library
    let m: JSON
    @State private var poll: JSON?
    var body: some View {
        let p = poll ?? m.d("content")?.d("poll") ?? [:]
        let multi = p.d("type")?["allow_multiple_answers"] as? Bool == true
        let closed = p["is_closed"] as? Bool == true
        let total = p.i("total_voter_count")
        let opts = p.a("options")
        let answered = opts.contains { $0["is_chosen"] as? Bool == true }
        let quiz = p.d("type")?.type == "pollTypeQuiz"
        let correct = p.d("type")?.i("correct_option_id") ?? -1
        VStack(alignment: .leading, spacing: 6) {
            Text("📊 " + (p.d("question")?.s("text") ?? "")).fontWeight(.semibold)
            ForEach(Array(opts.enumerated()), id: \.offset) { i, o in
                let chosen = o["is_chosen"] as? Bool == true
                Button {
                    let now = opts.enumerated().compactMap { $0.element["is_chosen"] as? Bool == true ? $0.offset : nil }
                    let ids = !multi ? [i] : (chosen ? now.filter { $0 != i } : now + [i])
                    Task {
                        _ = await library.client.call(["@type": "setPollAnswer", "chat_id": m.i("chat_id"), "message_id": m.i("id"), "option_ids": ids])
                        let nm = await library.client.call(["@type": "getMessage", "chat_id": m.i("chat_id"), "message_id": m.i("id")])
                        if let np = nm.d("content")?.d("poll") { poll = np }
                    }
                } label: {
                    HStack {
                        if quiz && answered && Int64(i) == correct { Image(systemName: "checkmark.circle.fill").foregroundStyle(.green) }
                        else if quiz && answered && chosen { Image(systemName: "xmark.circle.fill").foregroundStyle(.red) }
                        else { Image(systemName: chosen ? "checkmark.circle.fill" : "circle").foregroundStyle(Color.accentColor) }
                        Text(o.d("text")?.s("text") ?? "")
                        Spacer()
                        if answered || closed { Text("\(o.i("vote_percentage")) %").font(.caption).foregroundStyle(.secondary) }
                    }
                    .padding(.horizontal, 8).padding(.vertical, 5)
                    .background(Color.accentColor.opacity(chosen ? 0.18 : 0.08), in: RoundedRectangle(cornerRadius: 8))
                }
                .buttonStyle(.plain).disabled(closed || (quiz && answered))
            }
            HStack {
                if answered && !closed && !quiz { Button("Stimme zurückziehen") { Task { _ = await library.client.call(["@type": "setPollAnswer", "chat_id": m.i("chat_id"), "message_id": m.i("id"), "option_ids": [Int]()]); let nm = await library.client.call(["@type": "getMessage", "chat_id": m.i("chat_id"), "message_id": m.i("id")]); poll = nm.d("content")?.d("poll") } }.buttonStyle(.link).font(.caption) }
                if !closed && m["is_outgoing"] as? Bool == true { Button("Umfrage beenden") { Task { _ = await library.client.call(["@type": "stopPoll", "chat_id": m.i("chat_id"), "message_id": m.i("id")]); let nm = await library.client.call(["@type": "getMessage", "chat_id": m.i("chat_id"), "message_id": m.i("id")]); poll = nm.d("content")?.d("poll") } }.buttonStyle(.link).font(.caption) }
            }
            Text("\(total) \(total == 1 ? "Stimme" : "Stimmen")" + (closed ? " · beendet" : (p["is_anonymous"] as? Bool == true ? " · anonym" : ""))).font(.caption2).foregroundStyle(.secondary)
        }
    }
}

/// The messages waiting to be sent later: send one now, or delete it.
struct ScheduledSheet: View {
    @ObservedObject var library: Library
    let chatId: Int64
    @Binding var messages: [JSON]
    @Environment(\.dismiss) private var dismiss
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Geplante Nachrichten").font(.headline)
            if messages.isEmpty { Text("Keine.").foregroundStyle(.secondary) }
            List(messages, id: \.sKey) { m in
                let c = m.d("content")
                let t = (c?.d("text") ?? c?.d("caption"))?.s("text") ?? Item.make(chatId: chatId, messages: [m], originName: { _ in nil }).title
                let when = m.d("scheduling_state")?.i("send_date") ?? 0
                VStack(alignment: .leading, spacing: 4) {
                    Text(t).lineLimit(3)
                    Text(when > 0 ? Date(timeIntervalSince1970: TimeInterval(when)).formatted(date: .abbreviated, time: .shortened) : "").font(.caption).foregroundStyle(.secondary)
                    HStack {
                        Button("Jetzt senden") { Task { _ = await library.client.call(["@type": "editMessageSchedulingState", "chat_id": chatId, "message_id": m.i("id")]); messages.removeAll { $0.i("id") == m.i("id") } } }
                        Button("Löschen", role: .destructive) { Task { _ = await library.client.call(["@type": "deleteMessages", "chat_id": chatId, "message_ids": [m.i("id")], "revoke": true]); messages.removeAll { $0.i("id") == m.i("id") } } }
                    }.controlSize(.small)
                }
            }
            HStack { Spacer(); Button("Fertig") { dismiss() }.keyboardShortcut(.defaultAction) }
        }
        .padding(16).frame(width: 400, height: 380)
    }
}

private extension Dictionary where Key == String, Value == Any {
    var sKey: Int64 { (self["id"] as? NSNumber)?.int64Value ?? 0 }
}
