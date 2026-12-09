import Foundation

struct AIShareRecord: Sendable { let file: RemoteFile; let data: Data }
protocol AIShareRemote: Sendable {
    func records(_ name: String) async throws -> [AIShareRecord]
    func put(_ name: String, data: Data, previous: RemoteFile?) async throws -> Bool
    func delete(_ file: RemoteFile) async throws
}

struct AIShareDrive: AIShareRemote {
    let source: DriveSource
    let key: DriveKey?
    private var seal: SealedBackup? { key.map(SealedBackup.init) }
    private func name(_ logical: String) throws -> String {
        guard AIShareFormat.names.contains(logical) else { throw AIShareFormat.bad }
        return seal?.remoteName(logical) ?? logical
    }
    func checkMode() async throws {
        if let file = try await source.lookup(Keyring.name) {
            let ring = try Keyring(json: try await source.download(file, limit: Int64(Keyring.maxBytes)))
            guard key?.id == ring.id else { throw DriveOnlyError.locked }
        } else if key != nil { throw DriveOnlyError.encryptionRemoved }
    }
    func records(_ logical: String) async throws -> [AIShareRecord] {
        try await checkMode()
        let name = try name(logical)
        let files = try await source.fullList(query: "name = '\(name)' and trashed = false")
            .sorted { $0.created == $1.created ? $0.id < $1.id : $0.created < $1.created }
        guard files.count <= 64 else { throw AIShareFormat.bad }
        var records: [AIShareRecord] = []
        for file in files {
            let (raw, _) = try await send("GET", path: "/drive/v3/files/\(file.id)", query: ["alt": "media"])
            let data = try seal?.open(raw, remote: name, limit: Int64(AIShareFormat.limit)) ?? raw
            guard data.count <= AIShareFormat.limit else { throw AIShareFormat.bad }
            records.append(AIShareRecord(file: file, data: data))
        }
        return records
    }
    func put(_ logical: String, data: Data, previous: RemoteFile?) async throws -> Bool {
        try await checkMode()
        let name = try name(logical)
        guard data.count <= AIShareFormat.limit else { throw AIShareFormat.bad }
        let current = try await source.fullList(query: "name = '\(name)' and trashed = false")
            .sorted { $0.created == $1.created ? $0.id < $1.id : $0.created < $1.created }.first
        guard current?.id == previous?.id, current?.version == previous?.version else { return false }
        let raw = try seal?.sealTranscript(data, remote: name) ?? data
        if let current {
            let (body, _) = try await send("GET", path: "/drive/v3/files/\(current.id)", query: ["fields": "id,version"])
            guard (try AIShareFormat.parse(body))["version"]?.string == current.version else { return false }
            let (_, status) = try await send("PATCH", path: "/upload/drive/v3/files/\(current.id)", query: ["uploadType": "media", "fields": "id"], body: raw)
            return (200...299).contains(status)
        }
        let boundary = "penlens-ai-" + UUID().uuidString
        let metadata = try JSONSerialization.data(withJSONObject: ["name": name, "parents": ["appDataFolder"]])
        var multipart = Data("--\(boundary)\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n".utf8)
        multipart += metadata
        multipart += Data("\r\n--\(boundary)\r\nContent-Type: application/octet-stream\r\n\r\n".utf8) + raw
        multipart += Data("\r\n--\(boundary)--\r\n".utf8)
        let (_, status) = try await send("POST", path: "/upload/drive/v3/files", query: ["uploadType": "multipart", "fields": "id"],
                                       body: multipart, type: "multipart/related; boundary=\(boundary)")
        return (200...299).contains(status)
    }
    func delete(_ file: RemoteFile) async throws {
        let (data, status) = try await send("GET", path: "/drive/v3/files/\(file.id)", query: ["fields": "id,version"])
        if status == 404 { return }
        guard (try AIShareFormat.parse(data))["version"]?.string == file.version else { return }
        _ = try await send("DELETE", path: "/drive/v3/files/\(file.id)", query: [:])
    }
    private func send(_ method: String, path: String, query: [String: String], body: Data? = nil, type: String = "application/octet-stream") async throws -> (Data, Int) {
        guard source.api.scheme == "https", source.api.user == nil, source.api.password == nil else { throw AIShareFormat.bad }
        var parts = URLComponents(url: source.api.appending(path: path), resolvingAgainstBaseURL: false)!
        parts.queryItems = query.sorted { $0.key < $1.key }.map { .init(name: $0.key, value: $0.value) }
        var token = try await source.auth.token()
        for attempt in 0...1 {
            var request = URLRequest(url: parts.url!, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 30)
            request.httpMethod = method; request.httpBody = body
            request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
            if body != nil { request.setValue(type, forHTTPHeaderField: "Content-Type") }
            let (bytes, response) = try await source.session.bytes(for: request, delegate: NoRedirects())
            defer { bytes.task.cancel() }
            var data = Data()
            for try await byte in bytes {
                try Task.checkCancellation()
                guard data.count < AIShareFormat.limit + 1024 else { throw AIShareFormat.bad }
                data.append(byte)
            }
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            if status == 401 && attempt == 0 { await source.auth.refused(token); token = try await source.auth.token(); continue }
            guard (200...299).contains(status) || status == 404 else { throw ChatProblem("AI 연결을 동기화하지 못했어요 (HTTP \(status)).") }
            return (data, status)
        }
        throw ChatProblem("Google Drive 연결을 다시 확인해 주세요.")
    }
}
