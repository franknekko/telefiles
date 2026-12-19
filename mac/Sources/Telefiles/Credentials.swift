import Foundation
import Security

/// Stores the Telegram API credentials in a private file (only the current user can read it).
/// The Keychain asked for the password after every new build of the app, so it is used only once,
/// to move credentials saved by older versions into the file.
enum Credentials {
    private static let service = "com.telefiles.api"

    private static var fileURL: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Telefiles", isDirectory: true)
        try? FileManager.default.createDirectory(at: base, withIntermediateDirectories: true,
                                                 attributes: [.posixPermissions: 0o700])
        return base.appendingPathComponent("credentials.json")
    }

    static func save(apiId: Int, apiHash: String) {
        let data = try? JSONSerialization.data(withJSONObject: ["api_id": apiId, "api_hash": apiHash])
        guard let data else { return }
        try? data.write(to: fileURL, options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: fileURL.path)
    }

    static func load() -> (apiId: Int, apiHash: String)? {
        if let data = try? Data(contentsOf: fileURL),
           let o = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let id = o["api_id"] as? Int, let hash = o["api_hash"] as? String, !hash.isEmpty {
            return (id, hash)
        }
        // One-time move from the Keychain (older versions). May ask for the password a last time.
        if let id = keychainGet("api_id"), let apiId = Int(id), let hash = keychainGet("api_hash"), !hash.isEmpty {
            save(apiId: apiId, apiHash: hash)
            return (apiId, hash)
        }
        return nil
    }

    static func clear() {
        try? FileManager.default.removeItem(at: fileURL)
        for k in ["api_id", "api_hash"] {
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service, kSecAttrAccount: k] as CFDictionary)
        }
    }

    private static func keychainGet(_ key: String) -> String? {
        let query: [CFString: Any] = [kSecClass: kSecClassGenericPassword, kSecAttrService: service,
                                      kSecAttrAccount: key, kSecReturnData: true, kSecMatchLimit: kSecMatchLimitOne]
        var out: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &out) == errSecSuccess, let d = out as? Data else { return nil }
        return String(data: d, encoding: .utf8)
    }
}
