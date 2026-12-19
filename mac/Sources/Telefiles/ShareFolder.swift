import SwiftUI

struct ShareContact: Identifiable, Hashable { let id: Int64; let name: String }

extension Library {
    /// Telegram contacts (real people, no bots) for the share sheet.
    func loadShareContacts() async -> [ShareContact] {
        let r = await client.call(["@type": "getContacts"])
        let ids = ((r["user_ids"] as? [Any]) ?? []).compactMap { ($0 as? NSNumber)?.int64Value }
        var out: [ShareContact] = []
        for id in ids.prefix(500) {
            let u = await client.call(["@type": "getUser", "user_id": id])
            if u.type == "error" || u.d("type")?.type != "userTypeRegular" { continue }
            let name = [u.s("first_name") ?? "", u.s("last_name") ?? ""].filter { !$0.trimmingCharacters(in: .whitespaces).isEmpty }.joined(separator: " ")
            let un = ((u.d("usernames")?["active_usernames"] as? [String])?.first).map { "@" + $0 }
            let label = (name.isEmpty ? (un ?? "Unbekannt") : name) + (!name.isEmpty && un != nil ? "  ·  " + un! : "")
            out.append(ShareContact(id: id, name: label))
        }
        return out.sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
    }

    /// The three kinds of access (the same as on the phone): "view" a plain member, "add" an admin who may only post, "full" one who may also edit and delete.
    static let shareRoles: [(key: String, label: String, info: String)] = [
        ("view", "Nur ansehen", "Sieht und öffnet die Dateien, kann aber nichts hinzufügen, ändern oder löschen."),
        ("add", "Hinzufügen", "Kann neue Dateien hinzufügen, aber nichts ändern oder löschen."),
        ("full", "Alles", "Kann Dateien hinzufügen, umbenennen, verschieben und löschen.")]
    private func statusFor(_ role: String) -> JSON {
        if role == "view" { return ["@type": "chatMemberStatusMember", "member_until_date": 0] }
        let full = role == "full"
        let rights: JSON = ["@type": "chatAdministratorRights", "can_manage_chat": true, "can_change_info": false, "can_post_messages": true,
                            "can_edit_messages": full, "can_delete_messages": full, "can_invite_users": false, "can_restrict_members": false,
                            "can_pin_messages": false, "can_manage_topics": false, "can_promote_members": false, "can_manage_video_chats": false,
                            "can_post_stories": false, "can_edit_stories": false, "can_delete_stories": false, "is_anonymous": false]
        return ["@type": "chatMemberStatusAdministrator", "custom_title": "", "can_be_edited": false, "rights": rights]
    }
    /// So that the people you share with recognise the channel as a folder (also when they may only look): the marker in its description.
    private func ensureMarker(_ chatId: Int64) async {
        guard let sg = chats[chatId]?.d("type")?.i("supergroup_id") else { return }
        let d = await client.call(["@type": "getSupergroupFullInfo", "supergroup_id": sg]).s("description") ?? ""
        if !d.contains(Self.marker) { _ = await client.call(["@type": "setChatDescription", "chat_id": chatId, "description": (d.trimmingCharacters(in: .whitespacesAndNewlines) + "\n" + Self.marker).trimmingCharacters(in: .whitespacesAndNewlines)]) }
    }
    struct ShareMember: Identifiable { let id: Int64; let name: String; var role: String }
    /// Who has the folder and with which rights (you yourself are left out).
    func folderMembers(_ chatId: Int64) async -> [ShareMember] {
        guard let sg = chats[chatId]?.d("type")?.i("supergroup_id") else { return [] }
        var ids: [Int64] = []
        for x in (await client.call(["@type": "getChatAdministrators", "chat_id": chatId])).a("administrators") { ids.append(x.i("user_id")) }
        for x in (await client.call(["@type": "getSupergroupMembers", "supergroup_id": sg, "filter": ["@type": "supergroupMembersFilterRecent"] as JSON, "offset": 0, "limit": 200])).a("members") {
            if let who = x.d("member_id"), who.type == "messageSenderUser", !ids.contains(who.i("user_id")) { ids.append(who.i("user_id")) }
        }
        var out: [ShareMember] = []
        for uid in ids where uid != myUserId && uid != 0 {
            let st = await client.call(["@type": "getChatMember", "chat_id": chatId, "member_id": ["@type": "messageSenderUser", "user_id": uid] as JSON]).d("status")
            let role: String
            switch st?.type {
            case "chatMemberStatusCreator": role = "owner"
            case "chatMemberStatusAdministrator": let r = st?.d("rights"); role = (r?["can_delete_messages"] as? Bool == true || r?["can_edit_messages"] as? Bool == true) ? "full" : "add"
            default: role = "view"
            }
            let u = await client.call(["@type": "getUser", "user_id": uid])
            let name = [u.s("first_name") ?? "", u.s("last_name") ?? ""].filter { !$0.isEmpty }.joined(separator: " ")
            out.append(ShareMember(id: uid, name: name.isEmpty ? "Unbekannt" : name, role: role))
        }
        return out
    }
    func setFolderRole(_ chatId: Int64, _ userId: Int64, _ role: String) async -> String? {
        let r = await client.call(["@type": "setChatMemberStatus", "chat_id": chatId, "member_id": ["@type": "messageSenderUser", "user_id": userId] as JSON, "status": role == "none" ? ["@type": "chatMemberStatusLeft"] as JSON : statusFor(role)])
        return r.type == "error" ? (r.s("message") ?? "Fehler") : nil
    }

    /// Shares a folder with the chosen rights. Returns nil on success, otherwise a readable error plus an invite link as fallback.
    func shareFolder(chatId: Int64, userId: Int64, role: String = "full") async -> (String, String?)? {
        await ensureMarker(chatId)
        let add = await client.call(["@type": "addChatMember", "chat_id": chatId, "user_id": userId, "forward_limit": 0])
        let addMsg = add.s("message") ?? ""
        let r: JSON
        if role == "view" {
            if add.type == "error" && addMsg.contains("PARTICIPANT") { r = await client.call(["@type": "setChatMemberStatus", "chat_id": chatId, "member_id": ["@type": "messageSenderUser", "user_id": userId] as JSON, "status": statusFor("view")]) }
            else if add.type == "failedToAddMembers" && !add.a("failed_to_add_members").isEmpty { r = ["@type": "error", "message": "PRIVACY"] }
            else { r = add }
        } else {
            r = await client.call(["@type": "setChatMemberStatus", "chat_id": chatId, "member_id": ["@type": "messageSenderUser", "user_id": userId] as JSON, "status": statusFor(role)])
        }
        if r.type != "error" {
            sharedIds.insert(chatId)
            UserDefaults.standard.set(sharedIds.map { Int($0) }, forKey: "telefiles.shared")
            return nil
        }
        let msg = add.type == "error" && !addMsg.contains("PARTICIPANT") ? addMsg : (r.s("message") ?? "")
        let link = await client.call(["@type": "createChatInviteLink", "chat_id": chatId, "name": "Telefiles", "expiration_date": 0, "member_limit": 0, "creates_join_request": false]).s("invite_link")
        let human: String
        if msg.contains("PRIVACY") { human = "Diese Person erlaubt es nicht, dass man sie zu Kanälen hinzufügt." }
        else if msg.contains("CHAT_ADMIN_REQUIRED") || msg.contains("not enough rights") { human = "Dafür fehlen dir die Rechte in diesem Ordner." }
        else if !msg.isEmpty { human = msg }
        else { human = "Das Hinzufügen hat nicht geklappt." }
        return (human, link)
    }
}

struct ShareFolderSheet: View {
    @ObservedObject var library: Library
    let folder: Folder
    @State private var contacts: [ShareContact]?
    @State private var query = ""
    @State private var pick: ShareContact?
    @State private var busy = false
    @State private var fail: (String, String?)?
    @State private var done = false
    @State private var role = "full"
    @State private var members: [Library.ShareMember]?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Label("„\(folder.title)“ teilen", systemImage: "person.crop.circle.badge.plus").font(.title3.bold())
            // who has access, and with which rights (changeable, like on the phone)
            if let ms = members, !ms.isEmpty {
                Text("Hat Zugriff").font(.headline)
                ForEach(ms) { m in
                    HStack {
                        Image(systemName: "person.crop.circle").foregroundStyle(.secondary)
                        Text(m.name).lineLimit(1)
                        Spacer()
                        if m.role == "owner" { Text("Eigentümer").foregroundStyle(.secondary) }
                        else {
                            Menu(Library.shareRoles.first { $0.key == m.role }?.label ?? "Alles") {
                                ForEach(Library.shareRoles, id: \.key) { r in
                                    Button(r.label) { Task { if await library.setFolderRole(folder.id, m.id, r.key) == nil { members = members?.map { x in var y = x; if y.id == m.id { y.role = r.key }; return y } } } }
                                }
                                Divider()
                                Button("Zugriff entfernen", role: .destructive) { Task { if await library.setFolderRole(folder.id, m.id, "none") == nil { members = members?.filter { $0.id != m.id } } } }
                            }.fixedSize()
                        }
                    }
                }
                Divider()
            }
            if done {
                Text("\(pick?.name.components(separatedBy: "  ·").first ?? "Die Person") hat jetzt Zugriff: \(Library.shareRoles.first { $0.key == role }?.label ?? "").")
                    .fixedSize(horizontal: false, vertical: true)
            } else if let fail {
                Text(fail.0).foregroundStyle(.red).fixedSize(horizontal: false, vertical: true)
                if let link = fail.1 {
                    Text("Schick der Person stattdessen diesen Einladungslink. Nach dem Beitritt kannst du sie in Telegram (Kanal → Verwalter) zum Admin machen.")
                        .font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                    Button("Link kopieren") { NSPasteboard.general.clearContents(); NSPasteboard.general.setString(link, forType: .string) }
                }
            } else {
                Text("Person hinzufügen").font(.headline)
                TextField("Kontakt suchen", text: $query).textFieldStyle(.roundedBorder)
                if let contacts {
                    let shown = contacts.filter { query.isEmpty || $0.name.localizedCaseInsensitiveContains(query) }
                    if shown.isEmpty { Text("Keine Kontakte gefunden.").foregroundStyle(.secondary) }
                    List(shown, selection: Binding(get: { pick?.id }, set: { id in pick = shown.first { $0.id == id } })) { c in
                        Text(c.name).tag(c.id)
                    }
                    .frame(height: 200)
                } else { ProgressView().frame(maxWidth: .infinity).padding(20) }
                Picker("Rechte", selection: $role) { ForEach(Library.shareRoles, id: \.key) { r in Text(r.label).tag(r.key) } }.pickerStyle(.segmented)
                Text(Library.shareRoles.first { $0.key == role }?.info ?? "").font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            }
            HStack {
                Spacer()
                if done || fail != nil {
                    Button("Fertig") { library.shareTarget = nil }.keyboardShortcut(.defaultAction)
                } else {
                    Button("Abbrechen") { library.shareTarget = nil }.keyboardShortcut(.cancelAction).disabled(busy)
                    Button(busy ? "Teile …" : "Teilen") {
                        guard let p = pick else { return }
                        busy = true
                        Task {
                            let r = await library.shareFolder(chatId: folder.id, userId: p.id, role: role)
                            busy = false
                            if let r { fail = r } else { done = true }
                        }
                    }
                    .keyboardShortcut(.defaultAction).disabled(pick == nil || busy)
                }
            }
        }
        .padding(20)
        .frame(width: 440)
        .task { members = await library.folderMembers(folder.id); contacts = await library.loadShareContacts() }
    }
}
