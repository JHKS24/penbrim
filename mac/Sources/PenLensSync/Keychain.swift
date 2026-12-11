import Foundation
import Security

public final class Keychain: KeyStore, CredentialStore, @unchecked Sendable {
    let service: String
    let vault: SecretVault?

    public convenience init(service: String = "kr.penlens.mac") {
        self.init(service: service, vault: SecretVault.standard(service: service))
    }
    init(service: String, vault: SecretVault?) { self.service = service; self.vault = vault }

    static let accounts = ["drive-key", "google-refresh", "oauth-client", "openai-key", "claude-key", "chatgpt-tokens", "ai-share-state", "ai-share-secret"]

    public var settled: Bool { vault.map { vault in Self.accounts.allSatisfy { vault.entry($0) != nil } } ?? true }

    public func settle() { for account in Self.accounts { _ = read(account) } }

    public func driveKey() -> DriveKey? {
        guard let data = read("drive-key"), let json = try? JSONSerialization.jsonObject(with: data) as? [String: String],
              let id = json["id"], id.isLowerHex(count: 32),
              let key = json["key"].flatMap({ Data(base64Encoded: $0) }), key.count == 32 else { return nil }
        return DriveKey(id: id, keyData: key)
    }

    public func save(_ key: DriveKey) throws {
        let json = ["id": key.id, "key": key.keyData.base64EncodedString()]
        try write("drive-key", try JSONSerialization.data(withJSONObject: json))
    }

    public func forgetKey() { delete("drive-key") }

    public func refreshToken() -> String? { read("google-refresh").flatMap { String(data: $0, encoding: .utf8) } }

    public func setRefreshToken(_ token: String?) throws {
        if let token { try write("google-refresh", Data(token.utf8)) } else { delete("google-refresh") }
        if token == nil, service == "kr.penlens.mac" { Task { @MainActor in AISharing.shared.disconnect() } }
    }

    public func client() -> OAuthClient? { read("oauth-client").flatMap { try? JSONDecoder().decode(OAuthClient.self, from: $0) } }

    public func setClient(_ client: OAuthClient?) throws {
        if let client { try write("oauth-client", try JSONEncoder().encode(client)) } else { delete("oauth-client") }
    }

    public func forgetAll() {
        for account in ["drive-key", "google-refresh", "oauth-client"] { delete(account) }
        if service == "kr.penlens.mac" { Task { @MainActor in AISharing.shared.disconnect() } }
    }

    func read(_ account: String) -> Data? {
        guard let vault else { return legacyRead(account).data }
        if let entry = vault.entry(account) { return entry.data }
        let (status, data) = legacyRead(account)
        switch status {
        case errSecSuccess:
            if let data, (try? vault.set(account, .value(data))) != nil { legacyDelete(account) }
            return data
        case errSecItemNotFound:
            try? vault.set(account, .gone)
            return nil
        default:
            return nil
        }
    }

    func write(_ account: String, _ data: Data) throws {
        guard let vault else { return try legacyWrite(account, data) }
        let unsettled = vault.entry(account) == nil
        do { try vault.set(account, .value(data)) } catch { throw KeychainError(status: errSecIO) }
        if unsettled { legacyDelete(account) }
    }

    func delete(_ account: String) { try? erase(account) }

    func erase(_ account: String) throws {
        if let vault {
            do { try vault.set(account, .gone) } catch { throw KeychainError(status: errSecIO) }
        }
        let status = legacyDelete(account)
        guard vault != nil || status == errSecSuccess || status == errSecItemNotFound else { throw KeychainError(status: status) }
    }

    private func base(_ account: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: account]
    }

    private func legacyRead(_ account: String) -> (status: OSStatus, data: Data?) {
        var query = base(account)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &out)
        return (status, status == errSecSuccess ? out as? Data : nil)
    }

    private func legacyWrite(_ account: String, _ data: Data) throws {
        let update = SecItemUpdate(base(account) as CFDictionary, [kSecValueData as String: data] as CFDictionary)
        if update == errSecSuccess { return }
        guard update == errSecItemNotFound else { throw KeychainError(status: update) }
        var item = base(account)
        item[kSecValueData as String] = data
        item[kSecAttrLabel as String] = "PenLens (\(account))"
        let add = SecItemAdd(item as CFDictionary, nil)
        guard add == errSecSuccess else { throw KeychainError(status: add) }
    }

    @discardableResult private func legacyDelete(_ account: String) -> OSStatus { SecItemDelete(base(account) as CFDictionary) }
}

public struct KeychainError: Error, CustomStringConvertible {
    public let status: OSStatus
    public var description: String {
        let why = SecCopyErrorMessageString(status, nil) as String? ?? "\(status)"
        return "이 맥에 저장하지 못했어요. \(why)"
    }
}

extension Keychain {
    public func driveSealed() -> Bool? { refreshToken() == nil ? nil : driveKey() != nil }
}
