import SwiftUI
import AppKit
import Quartz

/// System preview (same engine as the Finder's Quick Look) embedded in the side panel.
struct QLView: NSViewRepresentable {
    let url: URL

    func makeNSView(context: Context) -> QLPreviewView {
        let v = QLPreviewView(frame: .zero, style: .normal)!
        v.previewItem = url as NSURL
        return v
    }

    func updateNSView(_ v: QLPreviewView, context: Context) {
        if (v.previewItem as? NSURL) as URL? != url { v.previewItem = url as NSURL }
    }
}

/// Side panel for a single file: photo, video, audio, PDF, documents, or the contents of a ZIP archive.
struct FilePreviewView: View {
    @ObservedObject var library: Library
    let item: Item

    @State private var path: String?
    @State private var tooBig = false
    @State private var failed = false
    @State private var zipEntries: [String]?
    @State private var editing: String?          // the text, while it is edited together
    private static let editable: Set<String> = ["txt", "md", "markdown", "csv", "tsv", "json", "xml", "yml", "yaml", "ini", "html", "htm", "css", "js", "ts", "py", "sh", "srt", "vtt", "tex", "log"]

    private static let autoLimit: Int64 = 150_000_000   // bigger files are downloaded only on request
    private var ext: String { ((item.fileName ?? "") as NSString).pathExtension.lowercased() }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                MacCloseButton { library.autoPreview = false; library.postToShow = nil }
                VStack(alignment: .leading, spacing: 2) {
                    Text(item.fileName ?? item.title).font(.headline).lineLimit(2)
                    Text((item.size > 0 ? ByteCountFormatter.string(fromByteCount: item.size, countStyle: .file) + " · " : "")
                         + item.date.formatted(date: .long, time: .shortened))
                        .font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                // write in it – together with everyone who has it open right now
                if editing == nil, let path, Self.editable.contains(ext), item.size < 2_000_000 {
                    Button { editing = (try? String(contentsOfFile: path, encoding: .utf8)) ?? "" } label: { Label("Gemeinsam bearbeiten", systemImage: "pencil") }
                        .help("Bearbeiten – wer die Datei gerade offen hat, schreibt live mit")
                }
                Button("Öffnen") { library.open(item) }
            }
            .padding()
            Divider()
            content
        }
        .task { await load(force: false) }
    }

    @ViewBuilder private var content: some View {
        if let text = editing {
            CoEditorView(library: library, item: item, base: text.hasPrefix("\u{FEFF}") ? String(text.dropFirst()) : text) { editing = nil }
        } else if let info = item.stream {
            StreamingPlayer(library: library, item: item, info: info, height: 360).padding()
            Spacer(minLength: 0)
        } else if let path, let entries = zipEntries, ext == "zip" {
            VStack(alignment: .leading, spacing: 0) {
                Text("\(entries.count) Einträge im Archiv").font(.caption).foregroundStyle(.secondary).padding([.horizontal, .top])
                List(entries, id: \.self) { name in
                    Label(name, systemImage: name.hasSuffix("/") ? "folder" : "doc").lineLimit(1)
                }
            }
            .id(path)
        } else if let path {
            QLView(url: URL(fileURLWithPath: path))
        } else if failed {
            Label("Vorschau nicht möglich", systemImage: "exclamationmark.triangle").foregroundStyle(.secondary).frame(maxWidth: .infinity, minHeight: 120)
        } else if tooBig {
            VStack(spacing: 10) {
                Text("Große Datei (\(ByteCountFormatter.string(fromByteCount: item.size, countStyle: .file)))").foregroundStyle(.secondary)
                Button("Herunterladen und anzeigen") { Task { await load(force: true) } }
            }
            .frame(maxWidth: .infinity, minHeight: 160)
        } else {
            ProgressView().frame(maxWidth: .infinity, minHeight: 160)
        }
    }

    private func load(force: Bool) async {
        guard item.stream == nil, let fid = item.mainFileId else { return }
        if !force && item.size > Self.autoLimit { tooBig = true; return }
        tooBig = false
        guard let p = await library.path(forFile: fid) else { failed = true; return }
        if ext == "zip" {
            zipEntries = await Self.zipList(p)
        }
        path = p
    }

    /// File names inside a ZIP archive, via the system's zipinfo.
    private static func zipList(_ path: String) async -> [String] {
        await Task.detached {
            let proc = Process()
            proc.executableURL = URL(fileURLWithPath: "/usr/bin/zipinfo")
            proc.arguments = ["-1", path]
            let pipe = Pipe()
            proc.standardOutput = pipe
            proc.standardError = Pipe()
            guard (try? proc.run()) != nil else { return [] }
            let data = pipe.fileHandleForReading.readDataToEndOfFile()
            proc.waitUntilExit()
            return (String(data: data, encoding: .utf8) ?? "").split(separator: "\n").map(String.init)
        }.value
    }
}
