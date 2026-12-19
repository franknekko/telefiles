import Foundation
import SwiftUI
import AppKit

/// One file of a merged post. Files are re-sent by their remote id, so nothing is uploaded again.
struct MediaPart: Identifiable {
    enum Kind { case photo, video, audio, document }
    let id = UUID()
    let kind: Kind
    let remoteId: String
    let name: String
    let thumbFileId: Int?
    var width = 0, height = 0, duration = 0
    var title = "", performer = ""
    /// The file on this Mac (TDLib id): a photo / video / audio sent as a document in a mixed post is loaded and sent again.
    var fileId = 0

    var symbol: String {
        switch kind { case .photo: "photo"; case .video: "film"; case .audio: "waveform"; case .document: "doc" }
    }

    static func from(_ m: JSON) -> MediaPart? {
        guard var p = fromRaw(m), let c = m.d("content") else { return nil }
        let f: JSON?
        switch c.type {
        case "messagePhoto": f = c.d("photo")?.a("sizes").last?.d("photo")
        case "messageVideo": f = c.d("video")?.d("video")
        case "messageAudio": f = c.d("audio")?.d("audio")
        case "messageDocument": f = c.d("document")?.d("document")
        case "messageAnimation": f = c.d("animation")?.d("animation")
        case "messageVoiceNote": f = c.d("voice_note")?.d("voice")
        default: f = nil
        }
        p.fileId = Int(f?.i("id") ?? 0)
        return p
    }

    private static func fromRaw(_ m: JSON) -> MediaPart? {
        guard let c = m.d("content") else { return nil }
        func remote(_ f: JSON?) -> String { f?.d("remote")?.s("id") ?? "" }
        func fid(_ f: JSON?) -> Int? { f.map { Int($0.i("id")) } }
        switch c.type {
        case "messagePhoto":
            let sizes = c.d("photo")?.a("sizes") ?? []
            guard let big = sizes.last, !remote(big.d("photo")).isEmpty else { return nil }
            let thumb = sizes.min { abs($0.i("width") - 320) < abs($1.i("width") - 320) }
            var p = MediaPart(kind: .photo, remoteId: remote(big.d("photo")), name: "Foto", thumbFileId: fid(thumb?.d("photo")))
            p.width = Int(big.i("width")); p.height = Int(big.i("height"))
            return p
        case "messageVideo":
            let v = c.d("video")
            guard !remote(v?.d("video")).isEmpty else { return nil }
            var p = MediaPart(kind: .video, remoteId: remote(v?.d("video")), name: v?.s("file_name") ?? "Video",
                              thumbFileId: fid(v?.d("thumbnail")?.d("file")))
            p.width = Int(v?.i("width") ?? 0); p.height = Int(v?.i("height") ?? 0); p.duration = Int(v?.i("duration") ?? 0)
            return p
        case "messageAudio":
            let a = c.d("audio")
            guard !remote(a?.d("audio")).isEmpty else { return nil }
            var p = MediaPart(kind: .audio, remoteId: remote(a?.d("audio")),
                              name: a?.s("file_name") ?? a?.s("title") ?? "Audio", thumbFileId: fid(a?.d("album_cover_thumbnail")?.d("file")))
            p.duration = Int(a?.i("duration") ?? 0); p.title = a?.s("title") ?? ""; p.performer = a?.s("performer") ?? ""
            return p
        case "messageDocument":
            let d = c.d("document")
            guard !remote(d?.d("document")).isEmpty else { return nil }
            return MediaPart(kind: .document, remoteId: remote(d?.d("document")), name: d?.s("file_name") ?? "Datei",
                             thumbFileId: fid(d?.d("thumbnail")?.d("file")))
        case "messageAnimation", "messageVoiceNote":
            // not allowed in albums; sent as plain documents
            let f = c.type == "messageAnimation" ? c.d("animation")?.d("animation") : c.d("voice_note")?.d("voice")
            guard !remote(f).isEmpty else { return nil }
            return MediaPart(kind: .document, remoteId: remote(f), name: c.type == "messageAnimation" ? "Animation" : "Sprachnachricht", thumbFileId: nil)
        default: return nil
        }
    }
}

/// State of the post editor: files, rich text, and which messages to delete after saving.
@MainActor
final class ComposerModel: ObservableObject, Identifiable {
    let id = UUID()
    let chatId: Int64
    let title: String
    @Published var parts: [MediaPart]
    @Published var name: String
    let initialText: NSAttributedString
    let deleteIds: [Int64]
    let limit: Int
    @Published var deleteOriginals = true
    @Published var busy = false
    @Published var error: String?
    let controller = RichTextController()

    static let maxFiles = 10

    init(chatId: Int64, title: String, parts: [MediaPart], initialText: NSAttributedString, deleteIds: [Int64], limit: Int, name: String = "") {
        self.name = name
        self.chatId = chatId; self.title = title; self.parts = parts
        self.initialText = initialText; self.deleteIds = deleteIds; self.limit = limit
    }

    var overLimit: Bool { controller.characterCount + (name.trimmingCharacters(in: .whitespaces).isEmpty ? 0 : name.utf16.count + 2) > (parts.isEmpty ? 4096 : limit) }
    var effectiveLimit: Int { parts.isEmpty ? 4096 : limit }
    var tooManyFiles: Bool { parts.count > Self.maxFiles }

    /// Telegram albums are either photos/videos, only audio, or only documents.
    var mixedNote: String? {
        guard parts.count > 1 else { return nil }
        let media = parts.allSatisfy { $0.kind == .photo || $0.kind == .video }
        let audio = parts.allSatisfy { $0.kind == .audio }
        return (media || audio) ? nil : "Gemischte Dateiarten: alle Dateien werden als Dokumente gesendet."
    }
}

struct ComposerSheet: View {
    @ObservedObject var library: Library
    @ObservedObject var model: ComposerModel
    @ObservedObject private var controller: RichTextController
    @Environment(\.dismiss) private var dismiss
    @State private var showLink = false
    @State private var linkText = ""

    init(library: Library, model: ComposerModel) {
        self.library = library
        self.model = model
        self.controller = model.controller
    }

    var body: some View {
        VStack(spacing: 0) {
            // Header: name on the left, save as an icon on the right. Close with the red button or Esc.
            HStack(spacing: 12) {
                TextField(model.title, text: $model.name)
                    .textFieldStyle(.plain).font(.title2.bold())
                if model.busy { ProgressView().controlSize(.small) }
                Button(action: save) {
                    Image(systemName: "paperplane.circle.fill").font(.system(size: 28))
                        .foregroundStyle(canSave ? Color.accentColor : Color.secondary.opacity(0.5))
                }
                .buttonStyle(.plain)
                .help("Speichern (⌘↩)").accessibilityLabel("Speichern (⌘↩)")
                .keyboardShortcut(.return, modifiers: .command)
                .disabled(!canSave)
                // invisible: Esc closes the window
                Button("") { library.composing = nil }.keyboardShortcut(.cancelAction).opacity(0).frame(width: 0, height: 0)
            }
            .padding(.horizontal, 24).padding(.top, 16).padding(.bottom, 10)
            toolbar.padding(.horizontal, 20).padding(.bottom, 8)
            Divider()
            RichTextEditor(initial: model.initialText, controller: model.controller)
                .padding(.horizontal, 12).padding(.vertical, 8)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(Color(nsColor: .textBackgroundColor))
            Divider()
            VStack(alignment: .leading, spacing: 8) {
                if !model.parts.isEmpty {
                    Text("Dateien · Reihenfolge per Ziehen ändern").font(.subheadline.weight(.semibold)).foregroundStyle(.secondary)
                    List {
                        ForEach(model.parts) { part in
                            HStack {
                                PartThumb(library: library, part: part)
                                Text(part.name).lineLimit(1).truncationMode(.middle)
                                Spacer()
                                Button { model.parts.removeAll { $0.id == part.id } } label: { Image(systemName: "xmark.circle.fill") }
                                    .buttonStyle(.borderless).foregroundStyle(.secondary)
                            }
                        }
                        .onMove { model.parts.move(fromOffsets: $0, toOffset: $1) }
                    }
                    .listStyle(.plain)
                    .frame(minHeight: 60, maxHeight: 180)
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    if let n = model.mixedNote { Text(n).font(.caption).foregroundStyle(.secondary) }
                    if model.tooManyFiles { Text("Telegram erlaubt höchstens \(ComposerModel.maxFiles) Dateien pro Post.").font(.caption).foregroundStyle(.red) }
                }
                if let e = model.error { Text(e).foregroundStyle(.red).font(.callout) }
                HStack {
                    if !model.deleteIds.isEmpty {
                        Toggle("Originale danach löschen (\(model.deleteIds.count))", isOn: $model.deleteOriginals)
                            .toggleStyle(.checkbox).font(.callout)
                    }
                    Spacer()
                    Text("\(controller.characterCount) / \(model.effectiveLimit)")
                        .font(.caption.monospacedDigit()).foregroundStyle(model.overLimit ? Color.red : Color.secondary)
                    if model.overLimit { Text("zu lang").font(.caption).foregroundStyle(.red) }
                }
            }
            .padding(.horizontal, 24).padding(.vertical, 12)
        }
        .frame(minWidth: 520, idealWidth: 760, minHeight: 340, idealHeight: 680)
        .alert("Link einfügen", isPresented: $showLink) {
            TextField("https://…", text: $linkText)
            Button("Einfügen") { controller.setLink(linkText); linkText = "" }
            Button("Link entfernen", role: .destructive) { controller.setLink(nil) }
            Button("Abbrechen", role: .cancel) { linkText = "" }
        } message: { Text("Markiere zuerst den Text, der zum Link werden soll.") }
    }

    @State private var aiBusy = false

    private var canSave: Bool { !(model.busy || model.overLimit || model.tooManyFiles) }

    private func save() {
        model.busy = true; model.error = nil
        Task {
            let ok = await library.publish(model)
            model.busy = false
            if ok { library.composing = nil }
        }
    }

    private var toolbar: some View {
        HStack(spacing: 4) {
            fmt("bold", "Fett (⌘B)") { controller.toggleBold() }.keyboardShortcut("b", modifiers: .command)
            fmt("italic", "Kursiv (⌘I)") { controller.toggleItalic() }.keyboardShortcut("i", modifiers: .command)
            fmt("underline", "Unterstrichen (⌘U)") { controller.toggleUnderline() }.keyboardShortcut("u", modifiers: .command)
            fmt("strikethrough", "Durchgestrichen") { controller.toggleStrikethrough() }.keyboardShortcut("x", modifiers: [.command, .shift])
            fmt("chevron.left.forwardslash.chevron.right", "Code") { controller.toggleCode() }
            fmt("eye.slash", "Spoiler") { controller.toggleSpoiler() }
            fmt("text.quote", "Zitat") { controller.toggleQuote() }
            fmt("link", "Link (⌘K)") { showLink = true }.keyboardShortcut("k", modifiers: .command)
            Divider().frame(height: 16)
            Menu {
                Button("Korrigieren") { runAI("fix") }
                Menu("Übersetzen") {
                    Button("Deutsch") { runAI("translate", "de") }
                    Button("Englisch") { runAI("translate", "en") }
                    Button("Ukrainisch") { runAI("translate", "uk") }
                    Button("Russisch") { runAI("translate", "ru") }
                }
                Button("Emojis hinzufügen") { runAI("emojis") }
                if !library.aiStyles.isEmpty {
                    Menu("Umformulieren") {
                        ForEach(library.aiStyles, id: \.name) { st in Button(st.title) { runAI("compose", style: st.name) } }
                    }
                }
            } label: {
                if aiBusy { ProgressView().controlSize(.small) } else { Label("KI", systemImage: "sparkles") }
            }
            .menuStyle(.borderlessButton).fixedSize().disabled(aiBusy)
            .help("Telegram-KI: wirkt auf die Auswahl, ohne Auswahl auf den ganzen Text").accessibilityLabel("Telegram-KI: wirkt auf die Auswahl, ohne Auswahl auf den ganzen Text")
            Spacer()
        }
    }

    private func runAI(_ action: String, _ language: String = "", style: String = "") {
        guard let (text, range) = controller.aiSource() else { model.error = "Kein Text für die KI vorhanden."; return }
        aiBusy = true; model.error = nil
        Task {
            let (result, err) = await library.aiText(action, text, language: language, style: style)
            aiBusy = false
            if let result { controller.replace(range, with: result) }
            else { model.error = "KI nicht möglich: \(err ?? "")" }
        }
    }

    private func fmt(_ symbol: String, _ help: String, _ action: @escaping () -> Void) -> some View {
        Button(action: action) { Image(systemName: symbol).frame(width: 26, height: 22) }.buttonStyle(FlatToolButton()).help(help)
    }
}

struct PartThumb: View {
    @ObservedObject var library: Library
    let part: MediaPart
    @State private var image: NSImage?

    var body: some View {
        Group {
            if let image { Image(nsImage: image).resizable().scaledToFill() }
            else { Image(systemName: part.symbol).foregroundStyle(.secondary) }
        }
        .frame(width: 34, height: 34)
        .clipShape(RoundedRectangle(cornerRadius: 5))
        .task { if let f = part.thumbFileId, let p = await library.path(forFile: f) { image = NSImage(contentsOfFile: p) } }
    }
}


/// Flat toolbar button with a soft hover/pressed background.
struct FlatToolButton: ButtonStyle {
    @State private var hover = false
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .background(RoundedRectangle(cornerRadius: 5).fill(Color.primary.opacity(configuration.isPressed ? 0.16 : hover ? 0.08 : 0)))
            .onHover { hover = $0 }
    }
}
