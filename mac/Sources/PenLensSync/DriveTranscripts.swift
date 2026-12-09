import Foundation

public protocol TranscriptDestination: RemoteSource {
    func uploadTranscript(_ result: TranscriptionResult, key: DriveKey?) async throws
}

extension DriveSource: TranscriptDestination {
    public func uploadTranscript(_ result: TranscriptionResult, key: DriveKey?) async throws {
        let plain = try result.encoded()
        let seal = key.map(SealedBackup.init)
        let name = seal?.remoteName(result.logicalName) ?? result.logicalName
        let files = try await list()
        if let ringFile = BackupReader.pick(Keyring.name, in: files) {
            let ring = try Keyring(json: try await download(ringFile, limit: Int64(Keyring.maxBytes)))
            guard key?.id == ring.id else { throw DriveOnlyError.locked }
        } else if key != nil { throw DriveOnlyError.encryptionRemoved }
        if let existing = BackupReader.pick(name, in: files) {
            let raw = try await download(existing, limit: seal == nil ? TranscriptionProtocol.maxBytes : SealedBackup.sealedSize(plain: TranscriptionProtocol.maxBytes))
            let data = try seal?.open(raw, remote: name, limit: TranscriptionProtocol.maxBytes) ?? raw
            let old = try TranscriptionProtocol.result(data, expectedName: result.logicalName)
            if try old.encoded() == plain { return }
            throw TranscriptionError.resultWaiting
        }
        let body = try seal?.sealTranscript(plain, remote: name) ?? plain
        let boundary = "penlens-\(UUID().uuidString)"
        let metadata = try JSONSerialization.data(withJSONObject: ["name": name, "parents": ["appDataFolder"]])
        var multipart = Data("--\(boundary)\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n".utf8)
        multipart.append(metadata)
        multipart.append(Data("\r\n--\(boundary)\r\nContent-Type: application/octet-stream\r\n\r\n".utf8))
        multipart.append(body); multipart.append(Data("\r\n--\(boundary)--\r\n".utf8))
        try await createTranscript(multipart, boundary: boundary)
    }

    private func createTranscript(_ body: Data, boundary: String) async throws {
        guard api.scheme == "https", api.user == nil, api.password == nil else { throw TranscriptionError.readOnly }
        var parts = URLComponents(url: api.appending(path: "/upload/drive/v3/files"), resolvingAgainstBaseURL: false)!
        parts.queryItems = [.init(name: "uploadType", value: "multipart"), .init(name: "fields", value: "id")]
        var token = try await auth.token()
        for attempt in 0...1 {
            var request = URLRequest(url: parts.url!, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 60)
            request.httpMethod = "POST"
            request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
            request.setValue("multipart/related; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")
            let (data, response) = try await session.upload(for: request, from: body, delegate: NoRedirects())
            guard let http = response as? HTTPURLResponse else { throw RemoteError.http(0, "") }
            if (200...299).contains(http.statusCode) { return }
            if http.statusCode == 401 && attempt == 0 { await auth.refused(token); token = try await auth.token(); continue }
            if http.statusCode == 401 { throw RemoteError.signedOut }
            throw RemoteError.http(http.statusCode, Self.explain(Data(data.prefix(65536))))
        }
    }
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
