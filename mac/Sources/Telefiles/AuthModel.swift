import Foundation
import SwiftUI

enum AuthStage: Equatable {
    case needsCredentials
    case starting
    case phone
    case code
    case password
    case unsupported(String)
    case ready
}

@MainActor
final class AuthModel: ObservableObject {
    @Published var stage: AuthStage = .needsCredentials
    @Published var error: String?
    @Published var busy = false

    private let client = TDClient.shared
    private var creds: (apiId: Int, apiHash: String)?

    private var dbDir: String {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Telefiles/tdlib", isDirectory: true)
        try? FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
        return base.path
    }

    private var started = false

    init() {
        client.addListener { [weak self] json in
            MainActor.assumeIsolated { self?.handle(json) }
        }
        if let c = Credentials.load() {
            creds = c
            begin()
        }
    }

    func saveCredentials(apiId: String, apiHash: String) {
        guard let id = Int(apiId.trimmingCharacters(in: .whitespaces)) else {
            error = "Die api_id muss eine Zahl sein."; return
        }
        let hash = apiHash.trimmingCharacters(in: .whitespaces)
        guard hash.count >= 16 else { error = "Der api_hash sieht zu kurz aus."; return }
        Credentials.save(apiId: id, apiHash: hash)
        creds = (id, hash)
        error = nil
        begin()
    }

    private func begin() {
        stage = .starting
        guard !started else { return }
        started = true
        client.start()
    }

    func resetCredentials() {
        Credentials.clear(); creds = nil; error = nil; stage = .needsCredentials
    }

    func submitPhone(_ phone: String) {
        busy = true; error = nil
        client.send(["@type": "setAuthenticationPhoneNumber", "phone_number": phone])
    }

    func submitCode(_ code: String) {
        busy = true; error = nil
        client.send(["@type": "checkAuthenticationCode", "code": code])
    }

    func submitPassword(_ pw: String) {
        busy = true; error = nil
        client.send(["@type": "checkAuthenticationPassword", "password": pw])
    }

    private func handle(_ json: JSON) {
        guard let type = json["@type"] as? String else { return }
        switch type {
        case "updateAuthorizationState":
            guard let state = json["authorization_state"] as? [String: Any],
                  let st = state["@type"] as? String else { return }
            busy = false
            error = nil
            switch st {
            case "authorizationStateWaitTdlibParameters":
                guard let creds else { stage = .needsCredentials; return }
                sendParameters(creds, nested: false)
            case "authorizationStateWaitEncryptionKey":
                client.send(["@type": "checkDatabaseEncryptionKey", "encryption_key": ""])
            case "authorizationStateWaitPhoneNumber": stage = .phone
            case "authorizationStateWaitCode": stage = .code
            case "authorizationStateWaitPassword": stage = .password
            case "authorizationStateReady":
                stage = .ready
                // like Telegram X: the server confirms uploads sooner, and TDLib never deletes cached files by itself
                client.send(["@type": "setOption", "name": "use_quick_ack", "value": ["@type": "optionValueBoolean", "value": true]])
                client.send(["@type": "setOption", "name": "storage_max_files_size", "value": ["@type": "optionValueInteger", "value": 2147483647]])
            case "authorizationStateWaitRegistration":
                stage = .unsupported("Für diese Nummer gibt es noch keinen Telegram-Account. Bitte zuerst in der Telegram-App registrieren.")
            case "authorizationStateLoggingOut", "authorizationStateClosing", "authorizationStateClosed":
                break
            default:
                stage = .unsupported("Unbekannter Anmeldeschritt: \(st)")
            }
        case "error":
            busy = false
            FileHandle.standardError.write(Data("TDLib error for request \(json["@extra"] ?? "?"): \(json["message"] ?? "")\n".utf8))
            let msg = json["message"] as? String ?? "Unbekannter Fehler"
            if json["@extra"] as? String == "setTdlibParameters", msg.contains("Parameters aren't specified"), let creds {
                sendParameters(creds, nested: true) // old TDLib
                return
            }
            // Wrong api credentials surface during setTdlibParameters.
            if msg.contains("API_ID") || msg.contains("api_id") || msg.contains("api_hash") {
                Credentials.clear(); creds = nil; stage = .needsCredentials
            }
            error = Self.friendly(msg)
        default:
            break
        }
    }

    /// Current TDLib (>= 1.8.6) takes flat parameters; older versions need them nested in "parameters".
    private func sendParameters(_ creds: (apiId: Int, apiHash: String), nested: Bool) {
        var p: JSON = [
            "use_test_dc": false,
            "database_directory": dbDir,
            "files_directory": CacheSettings.ensureDirectory(),
            "use_file_database": true,
            "use_chat_info_database": true,
            "use_message_database": true,
            "use_secret_chats": false,
            "api_id": creds.apiId,
            "api_hash": creds.apiHash,
            "system_language_code": Locale.current.language.languageCode?.identifier ?? "en",
            "device_model": "Mac",
            "system_version": ProcessInfo.processInfo.operatingSystemVersionString,
            "application_version": "0.1",
        ]
        if nested {
            p["@type"] = "tdlibParameters"
            p["enable_storage_optimizer"] = true
            client.send(["@type": "setTdlibParameters", "parameters": p])
        } else {
            p["@type"] = "setTdlibParameters"
            p["database_encryption_key"] = ""
            client.send(p)
        }
    }

    private static func friendly(_ m: String) -> String {
        if m.contains("UPDATE_APP_TO_LOGIN") { return "Die TDLib-Version ist zu alt für Telegram. Bitte TDLib aktualisieren." }
        if m.contains("PHONE_NUMBER_INVALID") { return "Ungültige Telefonnummer (mit Ländervorwahl, z. B. +49…)." }
        if m.contains("PHONE_CODE_INVALID") { return "Der Code ist falsch." }
        if m.contains("PHONE_CODE_EXPIRED") { return "Der Code ist abgelaufen. Bitte neu anfordern." }
        if m.contains("PASSWORD_HASH_INVALID") { return "Falsches Passwort." }
        return m
    }
}
