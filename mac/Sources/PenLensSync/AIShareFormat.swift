import Foundation
import CryptoKit
import Security

enum AIValue: Codable, Sendable, Equatable {
    case string(String), number(Int64), bool(Bool), object([String: AIValue]), array([AIValue]), null
    init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        if c.decodeNil() { self = .null }
        else if let value = try? c.decode(Bool.self) { self = .bool(value) }
        else if let value = try? c.decode(Int64.self) { self = .number(value) }
        else if let value = try? c.decode(String.self) { self = .string(value) }
        else if let value = try? c.decode([String: AIValue].self) { self = .object(value) }
        else { self = .array(try c.decode([AIValue].self)) }
    }
    func encode(to encoder: Encoder) throws {
        var c = encoder.singleValueContainer()
        switch self {
        case .string(let value): try c.encode(value)
        case .number(let value): try c.encode(value)
        case .bool(let value): try c.encode(value)
        case .object(let value): try c.encode(value)
        case .array(let value): try c.encode(value)
        case .null: try c.encodeNil()
        }
    }
    var string: String? { if case .string(let value) = self { value } else { nil } }
    var number: Int64? { if case .number(let value) = self { value } else { nil } }
    var bool: Bool? { if case .bool(let value) = self { value } else { nil } }
    var object: [String: AIValue]? { if case .object(let value) = self { value } else { nil } }
    subscript(_ key: String) -> AIValue? { object?[key] }
}

enum AIShareFormat {
    static let secretName = "penlens-ai-secret.json"
    static let connectionsName = "penlens-ai-connections.json"
    static let names = Set([secretName, connectionsName])
    static let limit = 262144
    static let fields = Set(["openai", "claude", "chatgpt", "models.OPENAI", "models.CHATGPT", "models.CLAUDE", "openaiStore", "openaiKeepLength"])
    static var bad: ChatProblem { ChatProblem("AI 연결 정보를 읽지 못했어요.") }
    static func bytes<T: Encodable>(_ value: T) throws -> Data {
        let encoder = JSONEncoder(); encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        let data = try encoder.encode(value)
        guard data.count <= limit else { throw bad }; return data
    }
    static func parse(_ data: Data) throws -> AIValue {
        guard !data.isEmpty, data.count <= limit else { throw bad }
        do { return try JSONDecoder().decode(AIValue.self, from: data) } catch { throw bad }
    }
    static func validSecret(_ value: String) -> Bool { value.chatMatches("[A-Za-z0-9]{16}") }
    static func secret() throws -> String {
        let alphabet = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".utf8)
        var result = [UInt8]()
        while result.count < 16 {
            var bytes = [UInt8](repeating: 0, count: 32)
            guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else { throw bad }
            for byte in bytes where byte < 248 {
                result.append(alphabet[Int(byte) % 62]); if result.count == 16 { break }
            }
        }
        return String(decoding: result, as: UTF8.self)
    }
    static func validTime(_ value: Int64) -> Bool { (1...9007199254740991).contains(value) }
    struct Field: Codable, Sendable, Equatable, CustomStringConvertible {
        let updatedAt: Int64
        let removed: Bool
        let value: AIValue?
        var description: String { "AI connection field" }
    }
    struct Document: Sendable, Equatable, CustomStringConvertible {
        var device: String
        var fields: [String: Field]
        var description: String { "AI connections" }
        func json() throws -> Data {
            var root: [String: AIValue] = ["updatedAt": .number(fields.values.map(\.updatedAt).max() ?? 1), "device": .string(device)]
            var models: [String: AIValue] = [:]
            for (key, field) in fields {
                let value = try AIShareFormat.parse(AIShareFormat.bytes(field))
                if key.hasPrefix("models.") { models[String(key.dropFirst(7))] = value } else { root[key] = value }
            }
            root["models"] = .object(models); return try AIShareFormat.bytes(AIValue.object(root))
        }
    }
    static func document(_ data: Data) throws -> Document {
        let root = try parse(data)
        guard let updated = root["updatedAt"]?.number, validTime(updated), let device = root["device"]?.string,
              !device.chatBlank, device.utf16.count <= 80, !device.unicodeScalars.contains(where: CharacterSet.controlCharacters.contains) else { throw bad }
        var fields: [String: Field] = [:]
        for key in Self.fields {
            let value = key.hasPrefix("models.") ? root["models"]?[String(key.dropFirst(7))] : root[key]
            guard let value else { continue }
            guard let stamp = value["updatedAt"]?.number, validTime(stamp), let removed = value["removed"]?.bool,
                  !removed || value["value"] == nil else { throw bad }
            let field = Field(updatedAt: stamp, removed: removed, value: value["value"])
            try validate(key, field); fields[key] = field
        }
        return Document(device: device, fields: fields)
    }
    static func validate(_ key: String, _ field: Field) throws {
        guard fields.contains(key), validTime(field.updatedAt) else { throw bad }
        if field.removed { return }
        guard let value = field.value else { throw bad }
        switch key {
        case "openai", "claude":
            guard let key = value.string, (8...600).contains(key.utf16.count), !key.unicodeScalars.contains(where: { CharacterSet.whitespacesAndNewlines.contains($0) || CharacterSet.controlCharacters.contains($0) }) else { throw bad }
        case "chatgpt": _ = try ChatGPTTokens.shared(value)
        case "openaiStore": guard value.bool != nil else { throw bad }
        case "openaiKeepLength": guard let text = value.string, OpenAIKeepLength(rawValue: text) != nil else { throw bad }
        default:
            guard let model = value["model"]?.string, model.isEmpty || ChatCapabilities.validID(model),
                  let effort = value["effort"]?.string, ["auto", "none", "minimal", "low", "medium", "high", "xhigh", "max"].contains(effort) else { throw bad }
        }
    }
    static func winner(_ a: Field?, _ b: Field) -> Field {
        guard let a else { return b }
        if a.updatedAt != b.updatedAt { return a.updatedAt > b.updatedAt ? a : b }
        if a.removed != b.removed { return a.removed ? a : b }
        let aa = (try? bytes(a)) ?? Data(), bb = (try? bytes(b)) ?? Data()
        return aa.lexicographicallyPrecedes(bb) ? b : a
    }
    static func merge(_ a: [String: Field], _ b: [String: Field]) -> [String: Field] {
        a.merging(b) { winner($0, $1) }
    }
    static func encrypt(_ plain: Data, secret: String, nonce: Data? = nil) throws -> Data {
        guard validSecret(secret), plain.count <= limit - 256 else { throw bad }
        let key = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: Data(secret.utf8)), salt: Data("penlens-ai-share-v1".utf8), info: Data("connections".utf8), outputByteCount: 32)
        let box = try AES.GCM.seal(plain, using: key, nonce: nonce.map { try AES.GCM.Nonce(data: $0) }, authenticating: Data("penlens-ai-connections-v1".utf8))
        return try bytes(AIValue.object(["version": .number(1), "nonce": .string(Data(box.nonce).base64EncodedString()), "data": .string((box.ciphertext + box.tag).base64EncodedString())]))
    }
    static func decrypt(_ data: Data, secret: String) throws -> Data {
        do {
            guard validSecret(secret) else { throw bad }
            let root = try parse(data)
            guard root["version"]?.number == 1, let encoded = root["nonce"]?.string, let nonce = Data(base64Encoded: encoded), nonce.count == 12,
                  let content = root["data"]?.string, let encrypted = Data(base64Encoded: content), encrypted.count >= 16 else { throw bad }
            let key = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: Data(secret.utf8)), salt: Data("penlens-ai-share-v1".utf8), info: Data("connections".utf8), outputByteCount: 32)
            let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: nonce), ciphertext: encrypted.dropLast(16), tag: encrypted.suffix(16))
            return try AES.GCM.open(box, using: key, authenticating: Data("penlens-ai-connections-v1".utf8))
        } catch { throw ChatProblem("공유 AI 연결의 암호화를 확인하지 못했어요.") }
    }
}

extension ChatGPTTokens {
    func shared() -> AIValue {
        var fields: [String: AIValue] = ["access_token": .string(access), "refresh_token": .string(refresh), "id_token": .string(idToken),
            "expires_at": .number(Int64((expires.timeIntervalSince1970 * 1000).rounded())), "client_id": .string(client), "sub": .string(subject),
            "host_id": .string(host), "scope": .string(scopes.sorted().joined(separator: " "))]
        if let email { fields["email"] = .string(email) }
        if let earliestRefresh { fields["earliest_refresh_at"] = .number(Int64((earliestRefresh.timeIntervalSince1970 * 1000).rounded())) }
        return .object(fields)
    }
    static func shared(_ value: AIValue) throws -> ChatGPTTokens {
        guard let access = value["access_token"]?.string, let refresh = value["refresh_token"]?.string, let id = value["id_token"]?.string,
              let expires = value["expires_at"]?.number, AIShareFormat.validTime(expires), let client = value["client_id"]?.string,
              let subject = value["sub"]?.string, let host = value["host_id"]?.string, let scopes = value["scope"]?.string else { throw AIShareFormat.bad }
        let result = ChatGPTTokens(access: access, refresh: refresh, idToken: id, expires: Date(timeIntervalSince1970: Double(expires) / 1000), client: client,
            subject: subject, email: value["email"]?.string, host: host, scopes: Set(scopes.split(whereSeparator: \.isWhitespace).map(String.init)),
            earliestRefresh: value["earliest_refresh_at"]?.number.map { Date(timeIntervalSince1970: Double($0) / 1000) })
        guard result.valid else { throw AIShareFormat.bad }; return result
    }
}
