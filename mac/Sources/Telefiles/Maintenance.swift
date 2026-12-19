import Foundation

/// Housekeeping: keeps the settings channel and the local caches free of leftovers.
extension Library {
    private static let lastCleanKey = "telefiles.lastCleanup"

    /// Runs at most every 12 hours (and never while uploads or an optimization are running).
    func maintainIfDue() async {
        let last = UserDefaults.standard.double(forKey: Self.lastCleanKey)
        guard Date().timeIntervalSince1970 - last > 12 * 3600 else { return }
        guard uploads.isEmpty, packing == nil, zipOpt == nil, zipPrefetched.isEmpty else { return }
        await purgeTrashedFolders()
        await cleanSettingsChannel()
        await reconcileSearchIndex()
        pruneSettings()
        cleanLocalLeftovers()
        UserDefaults.standard.set(Date().timeIntervalSince1970, forKey: Self.lastCleanKey)
    }

    /// Settings channel: one settings message, one snapshot, one table of contents per ZIP that still exists.
    func cleanSettingsChannel() async {
        guard let sc = chats.first(where: { $0.value.s("title") == Self.settingsTitle && isManaged($0.value) })?.key else { return }
        var all: [JSON] = []
        var from: Int64 = 0
        for _ in 0..<100 {
            let r = await client.call(["@type": "getChatHistory", "chat_id": sc, "from_message_id": from, "offset": 0, "limit": 100, "only_local": false])
            let msgs = r.a("messages")
            if r.type == "error" { return }          // incomplete picture: do not delete anything
            if msgs.isEmpty { break }
            all += msgs
            from = msgs.last!.i("id")
        }
        var doomed: [Int64] = []
        var keptSettings = false, keptSnapshot = false, keptTrashMap = false
        var keptIndex = Set<String>()
        // an index whose ZIP is gone from its folder but exists under the same name in another one: the ZIP was moved, the index is taken over on the next scan
        let liveNames = Set(zipLiveKeys.compactMap { $0.split(separator: "|", maxSplits: 1).last.map(String.init) })
        let dayAgo = Int64(Date().timeIntervalSince1970) - 86400
        for m in all {                                 // newest first
            let id = m.i("id")
            let c = m.d("content")
            if let t = c?.d("text")?.s("text"), t.hasPrefix(Self.settingsMarker) {
                if keptSettings { doomed.append(id) } else { keptSettings = true }
                continue
            }
            guard let cap = c?.d("caption")?.s("text") else { continue }
            if cap.hasPrefix("TELEFILES-TRASHMAP") { if keptTrashMap { doomed.append(id) } else { keptTrashMap = true } }
            else if cap.hasPrefix("TELEFILES-INDEX") {
                if keptSnapshot { doomed.append(id) } else { keptSnapshot = true }
            } else if cap.hasPrefix(Self.zipIndexMarker + "|") {
                let key = String(cap.dropFirst(Self.zipIndexMarker.count + 1))
                if !keptIndex.insert(key).inserted { doomed.append(id); continue }       // older copy of the same table of contents
                let chat = Int64(key.split(separator: "|").first ?? "") ?? 0
                // the ZIP is gone (deleted, moved, renamed): only judged for folders that were read completely, and not for brand-new ones
                let name = key.split(separator: "|", maxSplits: 1).last.map(String.init) ?? ""
                if zipScannedChats.contains(chat), !zipLiveKeys.isEmpty, !zipLiveKeys.contains(key), zipTrashComplete, !liveNames.contains(name), !zipTrashKeys.contains(key), !zipTrashKeys.contains("?|" + name), m.i("date") < dayAgo {
                    doomed.append(id)
                    if let k = key.split(separator: "|", maxSplits: 1).last { try? FileManager.default.removeItem(at: zipIndexFileURL(chatId: chat, key: String(k))) }
                }
            }
        }
        for chunk in stride(from: 0, to: doomed.count, by: 100) {
            _ = await client.call(["@type": "deleteMessages", "chat_id": sc, "message_ids": Array(doomed[chunk..<min(chunk + 100, doomed.count)]), "revoke": true])
        }
    }

    /// Search index: entries of messages that were deleted on another device or while the app was closed.
    func reconcileSearchIndex() async {
        var byChat: [Int64: [Int64]] = [:]
        for (_, e) in searchIndex.entries { byChat[e.chat, default: []].append(e.msg) }
        var removed = false
        for (chat, ids) in byChat {
            if chats[chat] == nil { if folders.count > 1 { searchIndex.removeChat(chat); removed = true }; continue }
            for chunk in stride(from: 0, to: ids.count, by: 100) {
                let part = Array(ids[chunk..<min(chunk + 100, ids.count)])
                let r = await client.call(["@type": "getMessages", "chat_id": chat, "message_ids": part])
                if r.type == "error" { continue }
                let found = Set(r.a("messages").map { $0.i("id") })
                let missing = part.filter { !found.contains($0) }
                if r.type == "messages", !missing.isEmpty {
                    searchIndex.remove(chat: chat, msgs: missing); removed = true
                }
                try? await Task.sleep(nanoseconds: 150_000_000)
            }
        }
        if removed { searchIndex.scheduleSave() }
    }

    /// Hidden/color settings of folders that no longer exist.
    func pruneSettings() {
        guard folders.count > 1, !chats.isEmpty else { return }
        let gone = settingsT.keys.filter { id in chats[id] == nil && !folders.contains(where: { $0.id == id }) }
        guard !gone.isEmpty else { return }
        for id in gone { settingsT[id] = nil; hidden.remove(id); folderColorIdx[id] = nil; trashedFolders[id] = nil }
        saveHidden(); saveColors()
        UserDefaults.standard.set(settingsT.map { "\($0.key):\($0.value)" }, forKey: "telefiles.settingsT")
    }

    /// Temporary folders that a crash or quit left behind.
    func cleanLocalLeftovers() {
        let fm = FileManager.default
        let base = CacheSettings.directory
        for dir in (try? fm.contentsOfDirectory(at: base, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [] {
            let n = dir.lastPathComponent
            guard n.hasPrefix("unzip-") || n.hasPrefix("optimize-") || n == "upload-zips" else { continue }
            if n.hasPrefix("optimize-"), zipOpt != nil || !zipPrefetched.isEmpty || isRegisteredWorkDir(dir) { continue }
            if n == "upload-zips" {
                if zipOpt != nil || !packedStash.isEmpty || uploads.contains(where: { $0.uploaded < $0.size }) { continue }
                for f in (try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [] {
                    if let d = (try? f.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate, Date().timeIntervalSince(d) > 3600 { try? fm.removeItem(at: f) }
                }
            } else if let d = (try? dir.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate, Date().timeIntervalSince(d) > 86400 {
                try? fm.removeItem(at: dir)
            }
        }
    }
}
