import Foundation

/// What the streaming server needs to serve a video/audio file in parts.
struct StreamInfo {
    let fileId: Int
    let size: Int64
    let mime: String
    let isVideo: Bool

    var fileExtension: String {
        switch mime {
        case "audio/mpeg": return "mp3"
        case "audio/mp4", "audio/x-m4a", "audio/aac": return "m4a"
        case "video/quicktime": return "mov"
        case "audio/ogg", "audio/opus": return "ogg"
        default: return isVideo ? "mp4" : "m4a"
        }
    }
}

/// One entry in a folder: a plain file, or a Telegram post (forwarded message, text, album) shown like a file.
struct Item: Identifiable {
    enum Kind { case file, post }

    let id: String
    let chatId: Int64
    let messages: [JSON]          // chronological; several for an album
    let kind: Kind
    var title: String
    let subtitle: String
    var origin: String = ""       // channel/user a forwarded post comes from
    let text: String
    let date: Date
    let symbol: String
    let thumbFileId: Int?
    let mainFileId: Int?
    let fileName: String?
    let size: Int64
    let stream: StreamInfo?       // set when the item's first media is a video or audio file
    let formatted: JSON?          // text with entities (bold, links, ...) of the first message that has text

    /// Builds an item from the messages of one album (or a single message).
    static func make(chatId: Int64, messages: [JSON], originName: (JSON) -> String?) -> Item {
        let msgs = messages.sorted { $0.i("id") < $1.i("id") }
        let first = msgs[0]
        let parts = msgs.map { parse($0.d("content") ?? [:]) }
        let p0 = parts[0]

        var texts: [String] = []
        for p in parts where !p.text.isEmpty && !texts.contains(p.text) { texts.append(p.text) }
        let text = texts.joined(separator: "\n\n")

        let forwarded = first["forward_info"] != nil
        // A short one-line caption on a single, non-forwarded media message is the file's display name
        // (this is how renaming works: Telegram cannot change a document's file name without re-uploading).
        let captionName: String? = (msgs.count == 1 && !forwarded && p0.symbol != "text.alignleft" && p0.file != nil
                                    && !p0.text.isEmpty && !p0.text.contains("\n") && p0.text.count <= 200) ? p0.text : nil
        // a forwarded single file without any text is just a file (it only becomes a post with text or several messages)
        let isPost = (forwarded && (!text.isEmpty || p0.file == nil)) || (!text.isEmpty && captionName == nil) || msgs.count > 1 || p0.symbol == "text.alignleft"
        let origin = forwarded ? originName(first) : nil

        var title: String
        if isPost {
            let line = text.split(separator: "\n", omittingEmptySubsequences: true).first.map(String.init) ?? ""
            title = line.isEmpty ? (origin.map { "Post von \($0)" } ?? "Post") : String(line.prefix(80))
        } else {
            title = captionName ?? p0.name ?? "Datei"
        }

        var sub = ""
        if isPost {
            var bits: [String] = []
            if let origin { bits.append(origin) }
            if msgs.count > 1 { bits.append("\(msgs.count) Medien") }
            sub = bits.joined(separator: " · ")
        } else if p0.size > 0 {
            sub = ByteCountFormatter.string(fromByteCount: p0.size, countStyle: .file)
        }

        let symbol = isPost && p0.symbol == "doc" ? "doc.richtext" : p0.symbol
        let thumb = parts.compactMap { $0.thumb }.first
        return Item(id: "\(chatId)-\(first.i("id"))", chatId: chatId, messages: msgs,
                    kind: isPost ? .post : .file, title: title, subtitle: sub, origin: origin ?? "", text: text,
                    date: Date(timeIntervalSince1970: TimeInterval(first.i("date"))),
                    symbol: isPost && p0.symbol == "text.alignleft" ? "doc.richtext" : symbol,
                    thumbFileId: thumb, mainFileId: p0.file, fileName: p0.name, size: p0.size,
                    stream: parts.first { $0.file != nil }?.stream,
                    formatted: parts.first { !$0.text.isEmpty }?.formatted)
    }

    /// File to show in Quick Look: the first message that carries media.
    /// All media files of a post (an album has several), in order.
    var previewFileIds: [Int] {
        messages.compactMap { Item.parse($0.d("content") ?? [:]).file }
    }

    var previewFileId: Int? {
        for m in messages { if let f = Item.parse(m.d("content") ?? [:]).file { return f } }
        return nil
    }

    struct Parsed {
        var text = ""
        var thumb: Int?
        var file: Int?
        var name: String?
        var symbol = "doc"
        var size: Int64 = 0
        var stream: StreamInfo?
        var formatted: JSON?
        var mime = ""
    }

    static func parse(_ c: JSON) -> Parsed {
        var p = Parsed()
        func fid(_ f: JSON?) -> Int? { f.map { Int($0.i("id")) } }
        switch c.type {
        case "messageText":
            p.text = c.d("text")?.s("text") ?? ""
            p.symbol = "text.alignleft"
        case "messagePhoto":
            p.text = c.d("caption")?.s("text") ?? ""
            let sizes = c.d("photo")?.a("sizes") ?? []
            p.thumb = fid(sizes.min { abs($0.i("width") - 320) < abs($1.i("width") - 320) }?.d("photo"))
            let big = sizes.last?.d("photo")
            p.file = fid(big); p.size = big?.i("size") ?? 0
            p.symbol = "photo"; p.name = "Foto"
        case "messageVideo", "messageAnimation":
            p.text = c.d("caption")?.s("text") ?? ""
            let v = c.d(c.type == "messageVideo" ? "video" : "animation")
            p.thumb = fid(v?.d("thumbnail")?.d("file"))
            let f = v?.d(c.type == "messageVideo" ? "video" : "animation")
            p.file = fid(f); p.size = f?.i("size") ?? 0
            p.name = v?.s("file_name").flatMap { $0.isEmpty ? nil : $0 } ?? "Video"
            p.symbol = "film"
            if c.type == "messageVideo", let id = p.file {
                p.stream = StreamInfo(fileId: id, size: p.size, mime: v?.s("mime_type") ?? "video/mp4", isVideo: true)
            }
        case "messageAudio":
            p.text = c.d("caption")?.s("text") ?? ""
            let a = c.d("audio")
            p.thumb = fid(a?.d("album_cover_thumbnail")?.d("file"))
            p.file = fid(a?.d("audio")); p.size = a?.d("audio")?.i("size") ?? 0
            let title = a?.s("title") ?? ""
            p.name = title.isEmpty ? (a?.s("file_name") ?? "Audio") : title
            p.symbol = "waveform"
            if let id = p.file { p.stream = StreamInfo(fileId: id, size: p.size, mime: a?.s("mime_type") ?? "audio/mpeg", isVideo: false) }
        case "messageVoiceNote":
            p.text = c.d("caption")?.s("text") ?? ""
            let v = c.d("voice_note")?.d("voice")
            p.file = fid(v); p.size = v?.i("size") ?? 0
            p.name = "Sprachnachricht"; p.symbol = "waveform"
            if let id = p.file { p.stream = StreamInfo(fileId: id, size: p.size, mime: c.d("voice_note")?.s("mime_type") ?? "audio/ogg", isVideo: false) }
        case "messageDocument":
            p.text = c.d("caption")?.s("text") ?? ""
            let d = c.d("document")
            p.thumb = fid(d?.d("thumbnail")?.d("file"))
            p.file = fid(d?.d("document")); p.size = d?.d("document")?.i("size") ?? 0
            p.name = d?.s("file_name") ?? "Datei"
            p.symbol = "doc"
            p.mime = d?.s("mime_type") ?? ""
            let ext = ((p.name ?? "") as NSString).pathExtension.lowercased()
            let isVid = p.mime.hasPrefix("video/") || ["mp4", "mov", "m4v"].contains(ext)
            let isAud = p.mime.hasPrefix("audio/") || ["mp3", "m4a", "aac", "wav", "ogg", "opus", "flac"].contains(ext)
            if (isVid || isAud), let id = p.file {
                p.symbol = isVid ? "film" : "waveform"
                p.stream = StreamInfo(fileId: id, size: p.size, mime: p.mime.isEmpty ? (isVid ? "video/mp4" : "audio/mpeg") : p.mime, isVideo: isVid)
            }
        default:
            let labels = ["messageSticker": "Sticker", "messageVideoNote": "Videonachricht", "messageLocation": "Standort",
                          "messageVenue": "Ort", "messageContact": "Kontakt", "messagePoll": "Umfrage", "messageDice": "Würfel",
                          "messageStory": "Story", "messageGame": "Spiel", "messageInvoice": "Rechnung"]
            let t = c.type
            p.name = labels[t] ?? "Systemnachricht (" + t.replacingOccurrences(of: "message", with: "") + ")"
        }
        if !p.text.isEmpty { p.formatted = c.d("text") ?? c.d("caption") }
        return p
    }
}
