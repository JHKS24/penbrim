import CryptoKit
import Foundation

public struct AppUpdateError: Error, CustomStringConvertible, Sendable, CodedError {
    public let errorCode: ErrorCode
    public let errorArguments: [String]
    public var description: String { ErrorText.text(errorCode, errorArguments) }
    public init(_ errorCode: ErrorCode, _ arguments: String...) { self.errorCode = errorCode; errorArguments = arguments }
}

enum UpdateLimits {
    static let manifest: Int64 = 16 * 1024
    static let mac: Int64 = 256 * 1024 * 1024
    static let bundleID = "kr.penlens.mac"
    static func bad() -> AppUpdateError { AppUpdateError(.upd020) }
    static func integer(_ value: Any?) throws -> Int64 {
        guard let number = value as? NSNumber, ["q", "i", "s", "l"].contains(String(cString: number.objCType)),
              number.int64Value > 0 else { throw bad() }
        return number.int64Value
    }
    static func version(_ value: Any?) throws -> String {
        guard let text = value as? String, text.range(of: "^[A-Za-z0-9._+\\-]{1,50}$", options: .regularExpression) != nil else { throw bad() }
        return text
    }
    static func hash(_ value: Any?) throws -> String {
        guard let text = value as? String, text.range(of: "^[A-Fa-f0-9]{64}$", options: .regularExpression) != nil else { throw bad() }
        return text.lowercased()
    }
    static func json(_ data: Data, limit: Int64 = manifest) throws -> [String: Any] {
        guard data.count <= limit, let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { throw bad() }
        return json
    }
}

struct MacUpdateEntry: Sendable, Equatable {
    let version: String
    let build: Int64
    let size: Int64
    let sha256: String
    static let file = "Penbrim-Mac.zip"

    init(json: [String: Any]) throws {
        guard json["bundleId"] as? String == UpdateLimits.bundleID, json["file"] as? String == Self.file else { throw UpdateLimits.bad() }
        version = try UpdateLimits.version(json["version"])
        build = try UpdateLimits.integer(json["build"])
        size = try UpdateLimits.integer(json["size"])
        sha256 = try UpdateLimits.hash(json["sha256"])
        guard size <= UpdateLimits.mac else { throw UpdateLimits.bad() }
    }

    static func parse(_ data: Data) throws -> MacUpdateEntry? {
        let root = try UpdateLimits.json(data)
        guard let value = root["mac"] else { return nil }
        guard let row = value as? [String: Any] else { throw UpdateLimits.bad() }
        return try Self(json: row)
    }
}

enum UpdateDigest {
    static func inspect(_ file: URL, cap: Int64) throws -> (size: Int64, sha256: String) {
        let input = try FileHandle(forReadingFrom: file); defer { try? input.close() }
        var sha = SHA256(), total: Int64 = 0
        while let bytes = try input.read(upToCount: 64 * 1024), !bytes.isEmpty {
            total += Int64(bytes.count)
            guard total <= cap else { throw AppUpdateError(.upd019) }
            sha.update(data: bytes)
        }
        guard total > 0 else { throw UpdateLimits.bad() }
        return (total, sha.finalize().map { String(format: "%02x", $0) }.joined())
    }
    static func verify(_ file: URL, size: Int64, sha256: String) throws {
        guard size > 0, size <= UpdateLimits.mac else { throw UpdateLimits.bad() }
        let actual = try inspect(file, cap: size)
        guard actual.size == size, actual.sha256 == sha256 else { throw AppUpdateError(.upd018) }
    }
}
