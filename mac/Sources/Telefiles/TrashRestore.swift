import Foundation
import AppKit

/// Papierkorb: remembers each entry's original folder, so "Wiederherstellen" puts it back where it was.
extension Library {
    private static let trashMapMarker = "TELEFILES-TRASHMAP v1"

    func recordTrashOrigin(_ trashMsg: Int64, _ origin: Int64) {
        guard trashMsg != 0, trashOrigins[trashMsg] != origin else { return }
        trashOrigins[trashMsg] = origin
        saveTrashOrigins()
        scheduleTrashMapUpload()
    }

    private func saveTrashOrigins() {
        UserDefaults.standard.set(Dictionary(uniqueKeysWithValues: trashOrigins.map { (String($0.key), String($0.value)) }), forKey: "telefiles.trashOrigins")
    }

    /// Forgets entries that are no longer in the Papierkorb (restored, deleted or older than 30 days).
    func pruneTrashOrigins(existing: Set<Int64>) {
        let before = trashOrigins.count
        trashOrigins = trashOrigins.filter { existing.contains($0.key) }
        if trashOrigins.count != before { saveTrashOrigins(); scheduleTrashMapUpload() }
    }

    private func trashMapMessages(in sc: Int64) async -> [JSON] {
        var out: [JSON] = []
        var from: Int64 = 0
        for _ in 0..<60 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": sc, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
            let msgs = r.a("messages")
            if r.type == "error" || msgs.isEmpty { break }
            out += msgs.filter { ($0.d("content")?.d("caption")?.s("text") ?? "").hasPrefix(Self.trashMapMarker) }
            from = msgs.last!.i("id")
        }
        return out
    }

    private func scheduleTrashMapUpload() {
        trashMapTask?.cancel()
        trashMapTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 6_000_000_000)
            guard let self, !Task.isCancelled else { return }
            await self.uploadTrashMap()
        }
    }

    func uploadTrashMap() async {
        guard let sc = await ensureSettingsChat() else { return }
        let old = await trashMapMessages(in: sc)
        let obj = ["m": Dictionary(uniqueKeysWithValues: trashOrigins.map { (String($0.key), String($0.value)) })]
        guard let data = try? JSONSerialization.data(withJSONObject: obj) else { return }
        let file = CacheSettings.directory.appendingPathComponent("trash-map.json")
        try? data.write(to: file)
        let r = await client.call(["@type": "sendMessage", "chat_id": sc, "input_message_content": [
            "@type": "inputMessageDocument",
            "document": ["@type": "inputDocument", "document": ["@type": "inputFileLocal", "path": file.path] as JSON, "disable_content_type_detection": true] as JSON,
            "caption": ["@type": "formattedText", "text": Self.trashMapMarker] as JSON] as JSON])
        if r.type != "error", !old.isEmpty {
            _ = await client.call(["@type": "deleteMessages", "chat_id": sc, "message_ids": old.map { $0.i("id") }, "revoke": true])
        }
    }

    /// At start: takes over what other devices remembered about the Papierkorb.
    func loadTrashMap() async {
        guard let sc = chats.first(where: { $0.value.s("title") == Self.settingsTitle && isManaged($0.value) })?.key,
              let newest = await trashMapMessages(in: sc).first,
              let fid = newest.d("content")?.d("document")?.d("document")?.i("id"), let p = await path(forFile: Int(fid)),
              let d = try? Data(contentsOf: URL(fileURLWithPath: p)),
              let obj = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any], let m = obj["m"] as? [String: String] else { return }
        var changed = false
        for (k, v) in m { if let a = Int64(k), let b = Int64(v), trashOrigins[a] == nil { trashOrigins[a] = b; changed = true } }
        if changed { saveTrashOrigins() }
    }

    /// Where an entry in the Papierkorb will go on restore.
    func trashOrigin(of item: Item) -> Folder? {
        for m in item.messages { if let o = trashOrigins[m.i("id")], let f = folders.first(where: { $0.id == o }) { return f } }
        return nil
    }

    /// Puts entries from the Papierkorb back into their original folders (unknown or deleted folders: Gespeicherte Nachrichten).
    func restoreFromTrash(_ list: [Item]) async {
        guard let trash = trashChatId(), !list.isEmpty else { return }
        loading = true
        defer { loading = false }
        let root = folders.first(where: \.isSaved)
        var fallback = 0
        var landed: [Folder] = []
        for item in list where item.chatId == trash {
            let target = trashOrigin(of: item) ?? { fallback += 1; return root }()
            guard let target else { continue }
            landed.append(target)
            let ids = item.messages.map { $0.i("id") }
            let forwarded = item.messages.first?["forward_info"] != nil
            let r = await client.call(["@type": "forwardMessages", "chat_id": target.id, "from_chat_id": trash,
                                       "message_ids": ids, "send_copy": !forwarded, "remove_caption": false])
            let msgs = r.a("messages").filter { $0.i("id") != 0 }
            if r.type == "error" || msgs.count < ids.count { error = "Wiederherstellen nicht möglich: \(r.s("message") ?? "Telegram hat nicht alles kopiert")"; continue }
            shiftBytes(Self.bytesOf(msgs), from: trash, to: target.id)
            let pending = msgs.filter { $0["sending_state"] != nil }.map { $0.i("id") }
            await deleteAfterSend(temps: pending, chatId: trash, deleteIds: ids)
            for id in ids { trashOrigins[id] = nil }
        }
        saveTrashOrigins(); scheduleTrashMapUpload()
        if fallback > 0 { error = "\(fallback) Eintrag/Einträge: Ursprungsordner unbekannt oder gelöscht, in „Meine Dateien“ wiederhergestellt." }
        selection = []
        if let first = landed.first {
            let where_ = Set(landed.map(\.id)).count == 1 ? "„\(pathName(first))“" : "\(Set(landed.map(\.id)).count) Ordnern"
            let what = list.count == 1 ? "„\(list[0].title)“" : "\(list.count) Einträge"
            restoredNote = ("\(what) wiederhergestellt in \(where_)", first)
        }
        if let s = selected { await loadItems(for: s) }
    }
}
