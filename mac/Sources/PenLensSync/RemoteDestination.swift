import Foundation

public protocol RemoteDestination: RemoteSource {
    func writerScope() async throws -> String
    func putImmutable(name: String, file: URL, properties: [String: String], journal: URL) async throws -> RemoteFile?
    func putControl(name: String, data: Data, replacing: RemoteFile?) async throws -> Bool
}

protocol RemoteRemoval: RemoteDestination {
    func removeObject(_ file: RemoteFile) async throws -> Bool
}
