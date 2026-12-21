import Foundation

public struct FolderSource: RemoteSource {
    public let root: URL

    public init(root: URL) { self.root = root }

    public func list() async throws -> [RemoteFile] {
        let fm = FileManager.default
        let names = (try? fm.contentsOfDirectory(atPath: root.path)) ?? []
        let stamp = ISO8601DateFormatter()
        stamp.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return names.filter { $0.hasPrefix("penlens-") }.sorted().map { name in
            let attributes = try? fm.attributesOfItem(atPath: root.appending(path: name).path)
            let size = (attributes?[.size] as? NSNumber)?.int64Value
            let created = (attributes?[.modificationDate] as? Date).map { stamp.string(from: $0) } ?? ""
            let version = attributes.map { "\($0[.systemFileNumber] ?? "")/\(($0[.modificationDate] as? Date)?.timeIntervalSince1970 ?? 0)/\(size ?? 0)" }
            return RemoteFile(id: name, name: name, created: created, size: size, version: version)
        }
    }

    public func download(_ file: RemoteFile, to: URL, limit: Int64) async throws {
        let url = root.appending(path: file.id)
        guard file.id == url.lastPathComponent else { throw RemoteError.notFound }
        let values = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
        guard values.isRegularFile == true, values.isSymbolicLink != true, Int64(values.fileSize ?? 0) <= limit else { throw RemoteError.tooLarge }
        try Task.checkCancellation()
        try FileManager.default.copyItem(at: url, to: to)
    }
    public func download(_ file: RemoteFile, limit: Int64) async throws -> Data {
        let url = root.appending(path: file.id)
        guard file.id == url.lastPathComponent else { throw RemoteError.notFound }
        let values = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
        guard values.isRegularFile == true, values.isSymbolicLink != true else { throw RemoteError.notFound }
        guard Int64(values.fileSize ?? 0) <= limit else { throw RemoteError.tooLarge }
        return try Data(contentsOf: url)
    }
}
