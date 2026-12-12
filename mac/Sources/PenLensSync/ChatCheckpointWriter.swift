import Foundation

final class ChatCheckpointWriter: @unchecked Sendable {
    private let queue = DispatchQueue(label: "kr.penlens.chat-writer", qos: .utility)
    private var failure: Error?

    func checkpoint(_ value: ChatSpace, to url: URL) {
        queue.async {
            do { try Self.write(value, to: url) }
            catch { self.failure = error }
        }
    }

    func commit(_ value: ChatSpace, to url: URL) throws {
        try queue.sync {
            try Self.write(value, to: url)
            failure = nil
        }
    }

    func flush() throws {
        try queue.sync { if let failure { throw failure } }
    }

    private static func write(_ value: ChatSpace, to url: URL) throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true,
                                                attributes: [.posixPermissions: 0o700])
        try JSONEncoder().encode(value).write(to: url, options: .atomic)
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
    }
}
