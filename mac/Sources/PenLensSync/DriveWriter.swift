import Foundation
import CryptoKit

public protocol RemoteDestination: RemoteSource {
    func writerScope() async throws -> String
    func putImmutable(name: String, file: URL, properties: [String: String], journal: URL) async throws -> RemoteFile?
    func putControl(name: String, data: Data, replacing: RemoteFile?) async throws -> Bool
}

protocol RemoteRemoval: RemoteDestination {
    func removeObject(_ file: RemoteFile) async throws -> Bool
}

extension DriveSource: RemoteRemoval {
    func removeObject(_ file: RemoteFile) async throws -> Bool {
        guard Self.isDriveId(file.id), let version = file.version else { return false }
        let live: Data
        do { live = try await get("/drive/v3/files/\(file.id)", ["fields":"id,version"]).0 }
        catch RemoteError.notFound { return true }
        guard let value = try JSONSerialization.jsonObject(with: live) as? [String:Any], value["id"] as? String == file.id, value["version"] as? String == version else { return false }
        _ = try await writeRequest("DELETE", path: "/drive/v3/files/\(file.id)", data: Data(), headers: [:], accepting: [200,204,404])
        return true
    }
}

extension DriveSource: RemoteDestination {
    public func writerScope() async throws -> String { try await indexScope() }

    public func putImmutable(name: String, file: URL, properties: [String: String], journal: URL) async throws -> RemoteFile? {
        guard Self.writeName(name) else { throw DeltaFormat.bad }
        let size = Int64(try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0)
        var state: [String: String] = (try? Data(contentsOf: journal)).flatMap { try? JSONDecoder().decode([String: String].self, from: $0) } ?? ["name": name, "size": String(size)]
        guard state["name"] == name, state["size"] == String(size) else { throw DeltaFormat.bad }
        func save() throws { try NoteFiles.atomic(JSONEncoder().encode(state), to: journal) }
        try save()
        let fields = "id,name,size,version,createdTime,md5Checksum,sha256Checksum"
        func created(_ data: Data) async throws -> RemoteFile? {
            guard let response = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let id = response["id"] as? String, Self.isDriveId(id),
                  let length = (response["size"] as? String).flatMap(Int64.init) ?? (response["size"] as? NSNumber)?.int64Value else { return nil }
            guard length == size, (response["name"] as? String ?? name) == name else { throw BackupFormatError.hashMismatch }
            if properties["plType"] == "row-v2" {
                let bytes = try Data(contentsOf: file)
                if let sha = response["sha256Checksum"] as? String, sha.lowercased() != DeltaFormat.hash(bytes) { throw BackupFormatError.hashMismatch }
                if let md5 = response["md5Checksum"] as? String, md5.lowercased() != Insecure.MD5.hash(data: bytes).hex { throw BackupFormatError.hashMismatch }
            }
            let item = RemoteFile(id: id, name: name, created: response["createdTime"] as? String ?? "",
                                  size: length, version: response["version"] as? String, properties: properties)
            try await DriveChanges.shared.confirm(self, name: name, files: [item])
            return item
        }
        let meta = try JSONSerialization.data(withJSONObject: ["name": name, "parents": ["appDataFolder"], "properties": properties])
        if size <= 5_000_000 {
            let boundary = "penlens-\(UUID().uuidString)"
            var data = Data("--\(boundary)\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n".utf8)
            data.append(meta); data.append(Data("\r\n--\(boundary)\r\nContent-Type: application/octet-stream\r\n\r\n".utf8))
            data.append(try Data(contentsOf: file)); data.append(Data("\r\n--\(boundary)--\r\n".utf8))
            let (reply, _) = try await writeRequest("POST", path: "/upload/drive/v3/files?uploadType=multipart&fields=\(fields)", data: data,
                                       headers: ["Content-Type": "multipart/related; boundary=\(boundary)"])
            return try await created(reply)
        }
        var offset: Int64 = 0
        if let sessionPath = state["session"] {
            let (data, response) = try await writeRequest("PUT", path: sessionPath, data: Data(), headers: ["Content-Range": "bytes */\(size)"], accepting: [200,201,308,404,410])
            if [200,201].contains(response.statusCode) { return try await created(data) }
            if response.statusCode == 308 { offset = try Self.offset(response, size: size) }
            else { state["session"] = nil; try save() }
        }
        if state["session"] == nil {
            let (_, response) = try await writeRequest("POST", path: "/upload/drive/v3/files?uploadType=resumable&fields=\(fields)", data: meta,
                headers: ["Content-Type": "application/json", "X-Upload-Content-Type": "application/octet-stream", "X-Upload-Content-Length": String(size)])
            guard let location = response.value(forHTTPHeaderField: "Location"), let url = URLComponents(string: location),
                  url.scheme == "https", url.host == api.host, url.port == api.port, url.user == nil, url.password == nil,
                  url.fragment == nil, url.path == "/upload/drive/v3/files", let query = url.percentEncodedQuery else { throw DeltaFormat.bad }
            state["session"] = url.path + "?" + query; try save()
        }
        let input = try FileHandle(forReadingFrom: file); defer { try? input.close() }
        while offset < size {
            try await ReaderGate.checkpoint()
            try input.seek(toOffset: UInt64(offset))
            let count = Int(min(8 << 20, size - offset))
            guard let bytes = try input.read(upToCount: count), bytes.count == count else { throw DeltaFormat.bad }
            let (reply, response) = try await writeRequest("PUT", path: state["session"]!, data: bytes,
                headers: ["Content-Type": "application/octet-stream", "Content-Range": "bytes \(offset)-\(offset + Int64(count) - 1)/\(size)"], accepting: [200,201,308])
            if response.statusCode != 308 { return try await created(reply) }
            let next = try Self.offset(response, size: size)
            guard next > offset else { throw DeltaFormat.bad }; offset = next
        }
        throw NoteEditError("업로드 완료를 확인하지 못했어요. 다시 시도해 주세요.")
    }

    public func putControl(name: String, data: Data, replacing: RemoteFile?) async throws -> Bool {
        guard Self.writeName(name) else { throw DeltaFormat.bad }
        let live = try await lookup(name)
        guard live?.id == replacing?.id, live?.version == replacing?.version else { return false }
        if let live {
            _ = try await writeRequest("PATCH", path: "/upload/drive/v3/files/\(live.id)?uploadType=media&fields=id", data: data, headers: ["Content-Type": "application/json"])
        } else {
            let boundary = "penlens-\(UUID().uuidString)"
            let meta = try JSONSerialization.data(withJSONObject: ["name": name, "parents": ["appDataFolder"]])
            var body = Data("--\(boundary)\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n".utf8)
            body.append(meta); body.append(Data("\r\n--\(boundary)\r\nContent-Type: application/octet-stream\r\n\r\n".utf8)); body.append(data); body.append(Data("\r\n--\(boundary)--\r\n".utf8))
            _ = try await writeRequest("POST", path: "/upload/drive/v3/files?uploadType=multipart&fields=id", data: body, headers: ["Content-Type": "multipart/related; boundary=\(boundary)"])
        }
        guard let after = try await lookup(name) else { throw RemoteError.notFound }
        return try await download(after, limit: Int64(max(data.count, 65536))) == data
    }
    private static func writeName(_ name: String) -> Bool {
        name.range(of: #"^penlens-[a-z0-9.-]+$"#, options: .regularExpression) != nil
    }
    private static func offset(_ response: HTTPURLResponse, size: Int64) throws -> Int64 {
        guard let value = response.value(forHTTPHeaderField: "Range") else { return 0 }
        guard value.hasPrefix("bytes=0-"), let last = Int64(value.dropFirst(8)), last >= 0, last < size else { throw DeltaFormat.bad }
        return last + 1
    }
    private func writeRequest(_ method: String, path: String, data: Data, headers: [String: String], accepting: Set<Int> = [200,201,204]) async throws -> (Data, HTTPURLResponse) {
        guard api.scheme == "https", api.user == nil, api.password == nil,
              (path.hasPrefix("/upload/drive/v3/files") || method == "DELETE" && path.hasPrefix("/drive/v3/files/")),
              let url = URL(string: path, relativeTo: api)?.absoluteURL, url.host == api.host, url.port == api.port else { throw DeltaFormat.bad }
        var token = try await auth.token()
        for attempt in 0...1 {
            try await ReaderGate.checkpoint()
            var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 60)
            request.httpMethod = method; request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
            for (key, value) in headers { request.setValue(value, forHTTPHeaderField: key) }
            let bytes: Data, response: URLResponse
            do { (bytes,response) = try await session.upload(for: request, from: data, delegate: NoRedirects()) }
            catch { if error is CancellationError || (error as? URLError)?.code == .cancelled { throw CancellationError() }; throw RemoteError.offline(error.localizedDescription) }
            guard let http = response as? HTTPURLResponse else { throw RemoteError.http(0, "") }
            if accepting.contains(http.statusCode) { return (bytes,http) }
            let message = Self.explain(Data(bytes.prefix(65536)))
            if http.statusCode == 401 && attempt == 0 { await auth.refused(token); token = try await auth.token(); continue }
            if http.statusCode == 401 { throw RemoteError.signedOut }
            if http.statusCode == 429 || (500...599).contains(http.statusCode) && http.statusCode != 507 || http.statusCode == 403 && Self.rateLimited(bytes) {
                throw RemoteError.retryAfter(message, max(1, Self.retryAfter(http.value(forHTTPHeaderField: "Retry-After"))))
            }
            if [403,507].contains(http.statusCode) { throw RemoteError.blocked(message) }
            throw RemoteError.http(http.statusCode, message)
        }
        throw RemoteError.signedOut
    }
}
