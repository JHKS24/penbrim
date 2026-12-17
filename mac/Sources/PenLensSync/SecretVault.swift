import CryptoKit
import Foundation

final class SecretVault: @unchecked Sendable {
    enum Entry: Codable, Equatable {
        case value(Data)
        case gone
        var data: Data? { if case .value(let data) = self { return data }; return nil }
    }
    private struct KeyFile: Codable { var enclave: Data; var peer: Data }
    private struct Contents: Codable { var entries: [String: Entry] }

    let file: URL
    let keyFile: URL
    private let service: String
    private let lock = NSLock()
    private var key: SymmetricKey?
    private var entries: [String: Entry] = [:]
    private var stamp: [FileAttributeKey: AnyHashable]?

    private static let registryLock = NSLock()
    nonisolated(unsafe) private static var registry: [String: SecretVault] = [:]

    static func standard(service: String) -> SecretVault? {
        guard SecureEnclave.isAvailable,
              let base = try? FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        else { return nil }
        return shared(directory: base.appending(path: "PenLens/Vault"), service: service)
    }
    static func shared(directory: URL, service: String) -> SecretVault {
        registryLock.lock(); defer { registryLock.unlock() }
        let id = directory.standardizedFileURL.path + "\n" + service
        if let vault = registry[id] { return vault }
        let vault = SecretVault(directory: directory, service: service)
        registry[id] = vault
        return vault
    }
    init(directory: URL, service: String) {
        let name = DeltaFormat.hash(Data(service.utf8))
        self.service = service
        file = directory.appending(path: name + ".sealed")
        keyFile = directory.appending(path: name + ".key")
    }

    func entry(_ account: String) -> Entry? {
        lock.lock(); defer { lock.unlock() }
        guard (try? reload()) != nil else { return nil }
        return entries[account]
    }

    func set(_ account: String, _ entry: Entry) throws {
        lock.lock(); defer { lock.unlock() }
        try reload()
        guard entries[account] != entry else { return }
        var next = entries
        next[account] = entry
        let plain = try JSONEncoder().encode(Contents(entries: next))
        let box = try AES.GCM.seal(plain, using: try symmetricKey(), authenticating: Data(service.utf8))
        guard let sealed = box.combined else { throw CocoaError(.fileWriteUnknown) }
        try Self.store(sealed, at: file)
        entries = next
        stamp = Self.stamp(of: file)
    }

    private func reload() throws {
        let now = Self.stamp(of: file)
        if let now, now == stamp { return }
        guard now != nil, let sealed = try? Data(contentsOf: file) else {
            entries = [:]; stamp = now; return
        }
        do {
            let box = try AES.GCM.SealedBox(combined: sealed)
            let plain = try AES.GCM.open(box, using: try symmetricKey(), authenticating: Data(service.utf8))
            entries = try JSONDecoder().decode(Contents.self, from: plain).entries
        } catch {
            setAside(file)
            entries = [:]
        }
        stamp = Self.stamp(of: file)
    }

    private func symmetricKey() throws -> SymmetricKey {
        if let key { return key }
        var made: SymmetricKey?
        if let data = try? Data(contentsOf: keyFile) {
            if let saved = try? JSONDecoder().decode(KeyFile.self, from: data),
               let enclave = try? SecureEnclave.P256.KeyAgreement.PrivateKey(dataRepresentation: saved.enclave),
               let peer = try? P256.KeyAgreement.PublicKey(rawRepresentation: saved.peer) {
                made = try derive(enclave, peer)
            } else {
                setAside(keyFile); setAside(file)
            }
        }
        if made == nil {
            let enclave = try SecureEnclave.P256.KeyAgreement.PrivateKey()
            let peer = P256.KeyAgreement.PrivateKey().publicKey
            try Self.store(try JSONEncoder().encode(KeyFile(enclave: enclave.dataRepresentation, peer: peer.rawRepresentation)), at: keyFile)
            made = try derive(enclave, peer)
        }
        key = made
        return made!
    }

    private func derive(_ enclave: SecureEnclave.P256.KeyAgreement.PrivateKey, _ peer: P256.KeyAgreement.PublicKey) throws -> SymmetricKey {
        try enclave.sharedSecretFromKeyAgreement(with: peer)
            .hkdfDerivedSymmetricKey(using: SHA256.self, salt: Data("PenLens secret vault v1".utf8), sharedInfo: Data(service.utf8), outputByteCount: 32)
    }

    private func setAside(_ url: URL) {
        guard FileManager.default.fileExists(atPath: url.path) else { return }
        let stamp = Int(Date().timeIntervalSince1970)
        ErrorLog.attempt("vault.set.aside") { try FileManager.default.moveItem(at: url, to: url.appendingPathExtension("unreadable-\(stamp)")) }
    }

    private static func stamp(of url: URL) -> [FileAttributeKey: AnyHashable]? {
        guard let attributes = try? FileManager.default.attributesOfItem(atPath: url.path) else { return nil }
        var stamp: [FileAttributeKey: AnyHashable] = [:]
        for key in [FileAttributeKey.modificationDate, .size, .systemFileNumber] {
            if let value = attributes[key] as? AnyHashable { stamp[key] = value }
        }
        return stamp
    }

    private static func store(_ data: Data, at url: URL) throws {
        let directory = url.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        let temp = directory.appending(path: "." + url.lastPathComponent + "." + UUID().uuidString)
        guard FileManager.default.createFile(atPath: temp.path, contents: data, attributes: [.posixPermissions: 0o600]) else {
            throw CocoaError(.fileWriteUnknown)
        }
        guard rename(temp.path, url.path) == 0 else {
            ErrorLog.attempt("vault.write") { try FileManager.default.removeItem(at: temp) }
            throw CocoaError(.fileWriteUnknown)
        }
    }
}
