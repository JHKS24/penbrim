import Foundation

public protocol TranscriptDestination: RemoteSource {
    func uploadTranscript(_ result: TranscriptionResult, key: DriveKey?) async throws
}

extension BackupReader {
    public func transcriptionRequests() async throws -> [TranscriptionRequest] {
        try await ReaderGate.run(scope: library.root.path, background: false) { try await self.readTranscriptionRequests() }
    }
    private func readTranscriptionRequests() async throws -> [TranscriptionRequest] {
        let folder = try await open()
        try requireTranscriptionAccess(folder.state)
        guard let (data, _) = try await read(TranscriptionProtocol.requestsName, in: folder, limit: TranscriptionProtocol.maxBytes) else { return [] }
        let ids = try await transcriptionIDs(folder)
        return try TranscriptionProtocol.requests(data).filter { ids.contains($0.id) }
    }
    public func uploadTranscript(_ result: TranscriptionResult) async throws {
        try await ReaderGate.run(scope: library.root.path, background: false) { try await self.sendTranscript(result) }
    }
    private func sendTranscript(_ result: TranscriptionResult) async throws {
        let folder = try await open()
        try requireTranscriptionAccess(folder.state)
        guard try await transcriptionIDs(folder).contains(result.id) else { throw TranscriptionError.missingRecording }
        guard let destination = source as? any TranscriptDestination else { throw TranscriptionError.readOnly }
        try await destination.uploadTranscript(result, key: folder.state == .sealed ? keys.driveKey() : nil)
    }
    private func transcriptionIDs(_ folder: Folder) async throws -> Set<String> {
        guard let format = folder.delta else { return Set(folder.shown.keys) }
        let rows = try await deltaRows(folder)
        var ids = Set(rows.filter { a in !a.deleted && !rows.contains { $0.id == a.id && DeltaFormat.before(a.clock, $0.clock) } }.map(\.id))
        if let ref = format.legacyCatalog {
            let catalog = try Catalog.latest(Catalog.parse(await deltaData(ref, folder: folder)))
            let tombs: [String: String]
            if let deletion = format.legacyDeletions { tombs = try Deletions.parse(await deltaData(deletion, folder: folder)) } else { tombs = [:] }
            let old = Deletions.visible(catalog, erased: tombs)
            ids.formUnion(old.keys.filter { id in !rows.contains { $0.id == id } })
        }
        return ids
    }
    public func transcriptionNote(id: String) -> LocalNote? { library.note(id: id) }
    private func requireTranscriptionAccess(_ state: BackupState) throws {
        switch state {
        case .locked: throw DriveOnlyError.locked
        case .encryptionRemoved: throw DriveOnlyError.encryptionRemoved
        case .plain, .sealed, .empty: break
        }
    }
}
