import SwiftUI
import UniformTypeIdentifiers

/// A thin progress line with a label at the top of the window whenever the app is working (loading, downloading, searching, unpacking).
struct GlobalBusyBar: View {
    @ObservedObject var library: Library
    @ObservedObject var direct = Direct.shared

    private var label: String? {
        if let d = direct.status { return d }
        if let z = library.zipDl, !z.finished { return z.phase }
        if let o = library.zipOpt { return "\(o.phase) · \(Int(o.fraction * 100)) %" }
        if let d = library.downloadingName { return "Lädt „\(d)“ …" + (library.fileFractions.isEmpty ? "" : " · \(Int(library.fileFractions.values.reduce(0, +) / Double(library.fileFractions.count) * 100)) %") }
        if library.searching && !library.searchText.isEmpty { return "Suche läuft …" }
        if !library.fileFractions.isEmpty { return "Lädt Datei · \(Int((fraction ?? 0) * 100)) %" }
        // (opening a folder is not shown here: only real work – downloads, uploads, unpacking, searching – gets the line and the label)
        return nil
    }
    private var fraction: Double? {
        if direct.status != nil { return direct.fraction }
        if let z = library.zipDl, !z.finished, let f = z.fraction, f > 0 { return f }
        if let o = library.zipOpt { return o.fraction }
        if !library.fileFractions.isEmpty { return library.fileFractions.values.reduce(0, +) / Double(library.fileFractions.count) }
        return nil
    }

    var body: some View {
        if let label {
            ZStack {
                VStack {
                    Group {
                        if let f = fraction { ProgressView(value: f) } else { ProgressView() }
                    }
                    .progressViewStyle(.linear).controlSize(.small).frame(height: 3).clipped()
                    Spacer()
                }
                VStack {
                    Spacer()
                    Text(label).font(.caption).lineLimit(1).padding(.horizontal, 10).padding(.vertical, 4)
                        .background(.regularMaterial, in: Capsule()).padding(.bottom, 10)
                }
            }
            .allowsHitTesting(false)
            .transition(.opacity)
        }
    }
}

/// Files dragged out of the ZIP preview: unpacked on demand (only the needed ZIP parts are downloaded), folder structure kept.
struct ZipDrag: Transferable {
    let view: ZipView
    let entries: [ZipEntry]
    let name: String

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(exportedContentType: .data) { d in
            guard let url = await Library.shared.exportZipForDrag(d) else { throw CocoaError(.fileNoSuchFile) }
            return SentTransferredFile(url, allowAccessingOriginalFile: false)
        }
        .suggestedFileName { $0.name.isEmpty ? nil : $0.name }
    }
}

extension Library {
    func exportZipForDrag(_ d: ZipDrag) async -> URL? {
        guard !d.entries.isEmpty else { return nil }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("telefiles-drag-\(UUID().uuidString)", isDirectory: true)
        let base = d.view.title.replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-")
        let dest = dir.appendingPathComponent(d.entries.count == 1 ? "x" : base, isDirectory: true)
        try? FileManager.default.createDirectory(at: dest, withIntermediateDirectories: true)
        await downloadZipEntries(d.view, entries: d.entries, into: dest)
        let got = lastZipExtracted
        if d.entries.count == 1, let f = got.first { return f }
        return got.isEmpty ? nil : dest
    }
}

/// Errors appear as a card in the bottom right corner (not in the middle of the list); closes by itself after a while.
struct ErrorToast: View {
    @ObservedObject var library: Library

    var body: some View {
        if let e = library.error {
            HStack(alignment: .top, spacing: 10) {
                Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.red).font(.title3)
                Text(e).font(.callout).fixedSize(horizontal: false, vertical: true).textSelection(.enabled)
                Button { library.error = nil } label: { Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary) }
                    .buttonStyle(.plain).help("Schließen")
            }
            .padding(12)
            .frame(maxWidth: 380, alignment: .leading)
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Color.red.opacity(0.35)))
            .shadow(color: .black.opacity(0.2), radius: 10, y: 3)
            .padding(16)
            .transition(.move(edge: .trailing).combined(with: .opacity))
            .task(id: e) {
                try? await Task.sleep(nanoseconds: 15_000_000_000)
                if library.error == e { library.error = nil }
            }
        }
    }
}
