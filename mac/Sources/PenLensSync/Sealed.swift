import CommonCrypto
import CryptoKit
import Foundation

public enum SealError: Error, Equatable, CustomStringConvertible, CodedError {
    case damagedKeyring
    case emptyPassphrase
    case wrongPassphrase
    case badSize
    case notSealed
    case damaged

    public var errorCode: ErrorCode {
        switch self {
        case .damagedKeyring: .enc001
        case .emptyPassphrase: .enc002
        case .wrongPassphrase: .enc003
        case .badSize: .enc004
        case .notSealed: .enc005
        case .damaged: .enc006
        }
    }
    public var description: String { errorText() }
}

public struct DriveKey: Sendable {
    public let id: String
    let key: SymmetricKey

    public init(id: String, keyData: Data) {
        self.id = id
        key = SymmetricKey(data: keyData)
    }

    public var keyData: Data { key.withUnsafeBytes { Data($0) } }
}

public struct Keyring: Sendable {
    public static let name = "penlens-keyring-v1.json"
    public static let maxBytes = 64 * 1024

    public let id: String
    let iterations: Int
    let salt: Data
    let nonce: Data
    let wrapped: Data

    public init(json: Data) throws {
        guard json.count <= Self.maxBytes,
              let object = try? JSONSerialization.jsonObject(with: json) as? [String: Any],
              (object["version"] as? NSNumber)?.intValue == 1,
              object["kdf"] as? String == "pbkdf2-sha256",
              let id = object["id"] as? String, id.isLowerHex(count: 32),
              let iterations = (object["iterations"] as? NSNumber)?.intValue,
              (100_000...10_000_000).contains(iterations),
              let salt = (object["salt"] as? String).flatMap({ Data(base64Encoded: $0) }), (16...64).contains(salt.count),
              let nonce = (object["nonce"] as? String).flatMap({ Data(base64Encoded: $0) }), nonce.count == 12,
              let wrapped = (object["key"] as? String).flatMap({ Data(base64Encoded: $0) }), wrapped.count == 48
        else { throw SealError.damagedKeyring }
        self.id = id
        self.iterations = iterations
        self.salt = salt
        self.nonce = nonce
        self.wrapped = wrapped
    }

    public func unlock(passphrase: String) throws -> DriveKey {
        let password = Data(passphrase.precomposedStringWithCanonicalMapping.utf8)
        guard !password.isEmpty else { throw SealError.emptyPassphrase }
        let kek = try pbkdf2(password: password, salt: salt, rounds: iterations)
        do {
            let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: nonce),
                                            ciphertext: wrapped.prefix(32), tag: wrapped.suffix(16))
            let key = try AES.GCM.open(box, using: SymmetricKey(data: kek),
                                       authenticating: Data("penlens-keyring-v1:\(id)".utf8))
            return DriveKey(id: id, keyData: key)
        } catch {
            throw SealError.wrongPassphrase
        }
    }
}

public struct SealedBackup: Sendable {
    public static let chunk = 1 << 20
    static let tag = 16
    static let header = 4 + 16
    static let magic = Data("PLE1".utf8)

    let key: SymmetricKey
    let nameKey: SymmetricKey

    public init(_ driveKey: DriveKey) {
        key = driveKey.key
        nameKey = hkdf(driveKey.key, salt: nil, info: "penlens names v1")
    }

    public func remoteName(_ logical: String) -> String {
        "penlens-e1-" + HMAC<SHA256>.authenticationCode(for: Data(logical.utf8), using: nameKey).hex
    }

    public static func sealedSize(plain: Int64) -> Int64 {
        Int64(header) + plain + Int64(tag) * max(1, (plain + Int64(chunk) - 1) / Int64(chunk))
    }

    public func open(_ sealed: Data, remote: String, limit: Int64) throws -> Data {
        let length = Int64(sealed.count)
        guard length >= Int64(Self.header + Self.tag), length <= Self.sealedSize(plain: limit) else { throw SealError.badSize }
        let bytes = [UInt8](sealed)
        guard Data(bytes[0..<4]) == Self.magic else { throw SealError.notSealed }
        let fileKey = hkdf(key, salt: Data(bytes[4..<Self.header]), info: "penlens file v1")
        var out = Data()
        out.reserveCapacity(Int(length))
        var offset = Self.header
        var index: UInt64 = 0
        while true {
            let left = bytes.count - offset
            let last = left <= Self.chunk + Self.tag
            let size = last ? left : Self.chunk + Self.tag
            guard size >= Self.tag else { throw SealError.damaged }
            let body = bytes[offset..<(offset + size)]
            do {
                let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: Self.nonce(index)),
                                                ciphertext: body.prefix(size - Self.tag), tag: body.suffix(Self.tag))
                out.append(try AES.GCM.open(box, using: fileKey, authenticating: Self.aad(remote, index, last)))
            } catch {
                throw SealError.damaged
            }
            offset += size
            index += 1
            if last { break }
        }
        return out
    }

    static func nonce(_ index: UInt64) -> Data { Data(count: 4) + index.bigEndianBytes }

    func sealTranscript(_ plain: Data, remote: String) throws -> Data {
        var salt = Data(count: 16)
        let status = salt.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 16, $0.baseAddress!) }
        guard status == errSecSuccess else { throw SealError.damaged }
        let fileKey = hkdf(key, salt: salt, info: "penlens file v1")
        var output = Self.magic + salt
        let chunks = max(1, (plain.count + Self.chunk - 1) / Self.chunk)
        for index in 0..<chunks {
            let begin = index * Self.chunk, end = min(plain.count, begin + Self.chunk)
            let box = try AES.GCM.seal(plain[begin..<end], using: fileKey,
                nonce: AES.GCM.Nonce(data: Self.nonce(UInt64(index))),
                authenticating: Self.aad(remote, UInt64(index), index == chunks - 1))
            output.append(box.ciphertext); output.append(box.tag)
        }
        return output
    }

    func seal(file: URL, to output: URL, remote: String) throws {
        var salt = Data(count: 16)
        guard salt.withUnsafeMutableBytes({ SecRandomCopyBytes(kSecRandomDefault, 16, $0.baseAddress!) }) == errSecSuccess else { throw SealError.damaged }
        let fileKey = hkdf(key, salt: salt, info: "penlens file v1")
        let input = try FileHandle(forReadingFrom: file); defer { try? input.close() }
        let size = Int64(try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0)
        try (Self.magic + salt).write(to: output, options: .withoutOverwriting)
        let target = try FileHandle(forWritingTo: output); defer { try? target.close() }
        try target.seekToEnd()
        let count = max(1, (size + Int64(Self.chunk) - 1) / Int64(Self.chunk))
        for index in 0..<count {
            try Task.checkCancellation()
            let bytes = try input.read(upToCount: Self.chunk) ?? Data()
            let box = try AES.GCM.seal(bytes, using: fileKey, nonce: AES.GCM.Nonce(data: Self.nonce(UInt64(index))), authenticating: Self.aad(remote, UInt64(index), index == count - 1))
            try target.write(contentsOf: box.ciphertext); try target.write(contentsOf: box.tag)
        }
        try target.synchronize()
    }

    static func aad(_ remote: String, _ index: UInt64, _ last: Bool) -> Data {
        Data("penlens-e1".utf8) + [0] + Data(remote.utf8) + [0] + index.bigEndianBytes + [last ? 1 : 0]
    }
}

func hkdf(_ key: SymmetricKey, salt: Data?, info: String) -> SymmetricKey {
    HKDF<SHA256>.deriveKey(inputKeyMaterial: key, salt: salt ?? Data(count: 32),
                           info: Data(info.utf8), outputByteCount: 32)
}

func pbkdf2(password: Data, salt: Data, rounds: Int) throws -> Data {
    var out = Data(count: 32)
    let status = out.withUnsafeMutableBytes { derived in
        password.withUnsafeBytes { pass in
            salt.withUnsafeBytes { saltBytes in
                CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2),
                                     pass.baseAddress!.assumingMemoryBound(to: CChar.self), password.count,
                                     saltBytes.baseAddress!.assumingMemoryBound(to: UInt8.self), salt.count,
                                     CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), UInt32(rounds),
                                     derived.baseAddress!.assumingMemoryBound(to: UInt8.self), 32)
            }
        }
    }
    guard status == kCCSuccess else { throw SealError.damagedKeyring }
    return out
}

extension UInt64 {
    var bigEndianBytes: Data { withUnsafeBytes(of: bigEndian) { Data($0) } }
}

extension Sequence where Element == UInt8 {
    var hex: String {
        let digits = Array("0123456789abcdef".utf8)
        var result = [UInt8]()
        result.reserveCapacity(underestimatedCount * 2)
        for byte in self {
            result.append(digits[Int(byte >> 4)])
            result.append(digits[Int(byte & 15)])
        }
        return String(decoding: result, as: UTF8.self)
    }
}

extension String {
    func isLowerHex(count: Int) -> Bool {
        utf8.count == count && utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }
}

extension SealedBackup {
    func open(file: URL, to output: URL, remote: String, limit: Int64) throws {
        let size = Int64(try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0)
        guard size >= Int64(Self.header + Self.tag), size <= Self.sealedSize(plain: limit) else { throw SealError.badSize }
        let input = try FileHandle(forReadingFrom: file); defer { try? input.close() }
        guard let header = try input.read(upToCount: Self.header), header.count == Self.header, header.prefix(4) == Self.magic else { throw SealError.notSealed }
        let fileKey = hkdf(key, salt: header.suffix(16), info: "penlens file v1")
        FileManager.default.createFile(atPath: output.path, contents: nil)
        let out = try FileHandle(forWritingTo: output); defer { try? out.close() }
        var remaining = size - Int64(Self.header), index: UInt64 = 0, written: Int64 = 0
        while remaining > 0 {
            try Task.checkCancellation()
            let count = Int(min(remaining, Int64(Self.chunk + Self.tag))), last = remaining <= Int64(Self.chunk + Self.tag)
            guard let body = try input.read(upToCount: count), body.count == count, count >= Self.tag else { throw SealError.damaged }
            do {
                let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: Self.nonce(index)), ciphertext: body.dropLast(Self.tag), tag: body.suffix(Self.tag))
                let plain = try AES.GCM.open(box, using: fileKey, authenticating: Self.aad(remote, index, last))
                written += Int64(plain.count); guard written <= limit else { throw SealError.badSize }
                try out.write(contentsOf: plain)
            } catch { throw SealError.damaged }
            remaining -= Int64(count); index += 1
        }
        try out.synchronize()
    }
}
