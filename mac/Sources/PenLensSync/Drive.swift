import CryptoKit
import Foundation
import Network

public enum DriveAuthError: Error, Equatable, CustomStringConvertible {
    case badClientFile
    case webClient
    case cancelled
    case timedOut
    case denied(String)
    case stateMismatch
    case scopeMissing
    case exchangeFailed(String)
    case noRefreshToken
    case revoked

    public var description: String {
        switch self {
        case .badClientFile: "Google Cloud에서 받은 OAuth 클라이언트 JSON 파일이 아니에요."
        case .webClient: "웹 애플리케이션용 클라이언트예요. 유형을 '데스크톱 앱'으로 만든 파일을 골라 주세요."
        case .cancelled: "Google 연결을 취소했어요."
        case .timedOut: "브라우저에서 응답이 오지 않아 연결을 멈췄어요. 다시 시도해 주세요."
        case .denied(let why): "Google이 연결을 허락하지 않았어요(\(why))."
        case .stateMismatch: "브라우저에서 온 응답이 이 연결 요청과 맞지 않아요. 다시 시도해 주세요."
        case .scopeMissing: "Drive 앱 데이터 권한을 허용해야 태블릿 백업을 읽을 수 있어요."
        case .exchangeFailed(let why): "Google 계정 권한을 받지 못했어요. \(why)"
        case .noRefreshToken: "Google이 계속 연결할 권한을 주지 않았어요. 다시 연결해 주세요."
        case .revoked: "Google 계정 연결이 끊겼어요. 다시 연결해 주세요."
        }
    }
}

public struct OAuthClient: Sendable, Equatable, Codable {
    public let id: String
    let secret: String?

    static let authURL = URL(string: "https://accounts.google.com/o/oauth2/v2/auth")!
    static let tokenURL = URL(string: "https://oauth2.googleapis.com/token")!
    public static let scope = "https://www.googleapis.com/auth/drive.appdata"

    public init(id: String, secret: String?) { self.id = id; self.secret = secret }

    public init(file: Data) throws {
        guard let root = try? JSONSerialization.jsonObject(with: file) as? [String: Any] else { throw DriveAuthError.badClientFile }
        if root["web"] != nil, root["installed"] == nil { throw DriveAuthError.webClient }
        guard let body = root["installed"] as? [String: Any], let id = body["client_id"] as? String,
              id.hasSuffix(".apps.googleusercontent.com"), id.utf8.count <= 256, Self.isPlain(id) else {
            throw DriveAuthError.badClientFile
        }
        let secret = body["client_secret"] as? String
        if let secret, !(1...256).contains(secret.utf8.count) || !Self.isPlain(secret) { throw DriveAuthError.badClientFile }
        self.init(id: id, secret: secret)
    }

    static func isPlain(_ text: String) -> Bool { text.unicodeScalars.allSatisfy { (0x21...0x7E).contains($0.value) } }
}

public protocol CredentialStore: Sendable {
    func refreshToken() -> String?
    func setRefreshToken(_ token: String?) throws
}

public final class PendingSignIn: Sendable {
    public let url: URL
    let client: OAuthClient
    let verifier: String
    let state: String
    let redirect: String
    let receiver: LoopbackReceiver

    init(client: OAuthClient, receiver: LoopbackReceiver) {
        self.client = client
        self.receiver = receiver
        verifier = Self.random(32)
        state = Self.random(16)
        redirect = "http://127.0.0.1:\(receiver.port)"
        var parts = URLComponents(url: OAuthClient.authURL, resolvingAgainstBaseURL: false)!
        parts.queryItems = [
            .init(name: "client_id", value: client.id),
            .init(name: "redirect_uri", value: redirect),
            .init(name: "response_type", value: "code"),
            .init(name: "scope", value: OAuthClient.scope),
            .init(name: "code_challenge", value: Self.base64url(Data(SHA256.hash(data: Data(verifier.utf8))))),
            .init(name: "code_challenge_method", value: "S256"),
            .init(name: "state", value: state),
            .init(name: "access_type", value: "offline"),
            .init(name: "prompt", value: "consent"),
        ]
        url = parts.url!
    }

    public static func start(client: OAuthClient) async throws -> PendingSignIn {
        PendingSignIn(client: client, receiver: try await LoopbackReceiver.start())
    }

    public func finish(store: CredentialStore, session: URLSession = .shared) async throws -> DriveAuth {
        defer { receiver.cancel() }
        let query = try await receiver.wait(seconds: 300)
        if let error = query["error"] { throw error == "access_denied" ? DriveAuthError.cancelled : DriveAuthError.denied(error) }
        guard query["state"] == state else { throw DriveAuthError.stateMismatch }
        guard let code = query["code"], !code.isEmpty else { throw DriveAuthError.exchangeFailed("응답에 코드가 없어요.") }
        var form = ["grant_type": "authorization_code", "code": code, "code_verifier": verifier,
                    "redirect_uri": redirect, "client_id": client.id]
        form["client_secret"] = client.secret
        let reply = try await DriveAuth.post(form, session: session)
        guard let refresh = reply.refresh else { throw DriveAuthError.noRefreshToken }
        guard reply.scopes.contains(OAuthClient.scope) else { throw DriveAuthError.scopeMissing }
        try store.setRefreshToken(refresh)
        return DriveAuth(client: client, store: store, session: session, access: (reply.access, reply.expires))
    }

    public func cancel() { receiver.cancel() }

    static func random(_ count: Int) -> String {
        var bytes = [UInt8](repeating: 0, count: count)
        _ = SecRandomCopyBytes(kSecRandomDefault, count, &bytes)
        return base64url(Data(bytes))
    }

    static func base64url(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
}

final class LoopbackReceiver: @unchecked Sendable {
    private let listener: NWListener
    private let queue = DispatchQueue(label: "kr.penlens.mac.oauth")
    private var waiter: CheckedContinuation<[String: String], Error>?
    private var outcome: Result<[String: String], Error>?
    private(set) var port: UInt16 = 0
    private var starting: CheckedContinuation<Void, Error>?

    private init(listener: NWListener) { self.listener = listener }

    static func start() async throws -> LoopbackReceiver {
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        let receiver = LoopbackReceiver(listener: try NWListener(using: parameters))
        try await withCheckedThrowingContinuation { (ready: CheckedContinuation<Void, Error>) in
            receiver.starting = ready
            receiver.listener.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    receiver.port = receiver.listener.port?.rawValue ?? 0
                    receiver.started(nil)
                case .failed(let error):
                    receiver.finish(.failure(error))
                    receiver.started(error)
                case .cancelled:
                    receiver.started(DriveAuthError.cancelled)
                default: break
                }
            }
            receiver.listener.newConnectionHandler = { receiver.serve($0) }
            receiver.listener.start(queue: receiver.queue)
        }
        return receiver
    }

    func wait(seconds: Int) async throws -> [String: String] {
        queue.asyncAfter(deadline: .now() + .seconds(seconds)) { [weak self] in self?.finish(.failure(DriveAuthError.timedOut)) }
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                queue.async {
                    if let outcome = self.outcome { continuation.resume(with: outcome) } else { self.waiter = continuation }
                }
            }
        } onCancel: {
            self.cancel()
        }
    }

    func cancel() { queue.async { self.finish(.failure(DriveAuthError.cancelled)) } }

    private func started(_ error: Error?) {
        guard let starting else { return }
        self.starting = nil
        if let error { starting.resume(throwing: error) } else { starting.resume() }
    }

    private func finish(_ result: Result<[String: String], Error>) {
        guard outcome == nil else { return }
        outcome = result
        listener.cancel()
        waiter?.resume(with: result)
        waiter = nil
    }

    private func serve(_ connection: NWConnection) {
        connection.start(queue: queue)
        read(connection, Data())
    }

    private func read(_ connection: NWConnection, _ buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 16_384) { [weak self] data, _, done, error in
            guard let self else { return }
            var buffer = buffer
            if let data { buffer.append(data) }
            if buffer.range(of: Data("\r\n\r\n".utf8)) == nil && !done && error == nil && buffer.count < 16_384 {
                self.read(connection, buffer)
                return
            }
            let line = String(decoding: buffer.prefix { $0 != 13 && $0 != 10 }, as: UTF8.self)
            let parts = line.split(separator: " ")
            guard parts.count == 3, parts[0] == "GET", let target = URLComponents(string: String(parts[1])),
                  target.path == "/" || target.path.isEmpty, let items = target.queryItems,
                  items.contains(where: { $0.name == "code" || $0.name == "error" }) else {
                self.respond(connection, status: "404 Not Found", body: "")
                return
            }
            let query = Dictionary(items.map { ($0.name, $0.value ?? "") }, uniquingKeysWith: { a, _ in a })
            let ok = query["code"] != nil
            self.respond(connection, status: "200 OK", body: Self.page(ok: ok))
            self.finish(.success(query))
        }
    }

    private func respond(_ connection: NWConnection, status: String, body: String) {
        let bytes = Data(body.utf8)
        let head = "HTTP/1.1 \(status)\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: \(bytes.count)\r\n"
            + "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        connection.send(content: Data(head.utf8) + bytes, completion: .contentProcessed { _ in connection.cancel() })
    }

    static func page(ok: Bool) -> String {
        let title = ok ? "Penbrim과 연결됐어요" : "연결하지 않았어요"
        let text = ok ? "이 탭을 닫고 Penbrim으로 돌아가세요." : "Penbrim으로 돌아가 다시 시도할 수 있어요."
        return """
        <!doctype html><meta charset="utf-8"><title>PenLens</title>
        <style>body{font:16px -apple-system,system-ui,sans-serif;display:grid;place-items:center;height:90vh;margin:0;color:#1d1d1f}
        @media(prefers-color-scheme:dark){body{background:#1d1d1f;color:#f5f5f7}}h1{font-size:22px;margin:0 0 8px}</style>
        <div><h1>\(title)</h1><p>\(text)</p></div>
        """
    }
}

public actor DriveAuth {
    let client: OAuthClient
    let store: CredentialStore
    let session: URLSession
    var access: (token: String, expires: Date)?
    var deltaScope: String?

    public init(client: OAuthClient, store: CredentialStore, session: URLSession = .shared) {
        self.init(client: client, store: store, session: session, access: nil)
    }

    init(client: OAuthClient, store: CredentialStore, session: URLSession, access: (String, Date)?) {
        self.client = client; self.store = store; self.session = session
        self.access = access.map { (token: $0.0, expires: $0.1) }
    }

    func setDeltaScope(_ value: String) { deltaScope = value }

    public func token() async throws -> String {
        if let access, access.expires.timeIntervalSinceNow > 60 { return access.token }
        guard let refresh = store.refreshToken() else { throw RemoteError.signedOut }
        var form = ["grant_type": "refresh_token", "refresh_token": refresh, "client_id": client.id]
        form["client_secret"] = client.secret
        do {
            let reply = try await Self.post(form, session: session)
            access = (reply.access, reply.expires)
            return reply.access
        } catch DriveAuthError.revoked {
            try? store.setRefreshToken(nil)
            throw RemoteError.signedOut
        }
    }

    public func refused(_ token: String) { if access?.token == token { access = nil } }

    struct Reply { let access: String; let expires: Date; let refresh: String?; let scopes: Set<String> }

    static func post(_ form: [String: String], session: URLSession) async throws -> Reply {
        var request = URLRequest(url: OAuthClient.tokenURL, timeoutInterval: 30)
        request.httpMethod = "POST"
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~")
        request.httpBody = Data(form.sorted { $0.key < $1.key }.map { key, value in
            "\(key)=\(value.addingPercentEncoding(withAllowedCharacters: allowed) ?? "")"
        }.joined(separator: "&").utf8)
        let (data, response): (Data, URLResponse)
        do { (data, response) = try await session.data(for: request, delegate: NoRedirects()) } catch {
            throw RemoteError.offline(error.localizedDescription)
        }
        let json = (try? JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
        let code = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard code == 200 else {
            if json["error"] as? String == "invalid_grant" { throw DriveAuthError.revoked }
            let why = json["error_description"] as? String ?? json["error"] as? String ?? "HTTP \(code)"
            throw DriveAuthError.exchangeFailed(String(why.prefix(300)))
        }
        guard let token = json["access_token"] as? String, OAuthClient.isPlain(token), token.utf8.count <= 4096 else {
            throw DriveAuthError.exchangeFailed("응답을 읽지 못했어요.")
        }
        let life = (json["expires_in"] as? NSNumber)?.doubleValue ?? 3_600
        let scopes = Set(((json["scope"] as? String) ?? "").split(separator: " ").map(String.init))
        let refresh = (json["refresh_token"] as? String).flatMap { OAuthClient.isPlain($0) && $0.utf8.count <= 4096 ? $0 : nil }
        return Reply(access: token, expires: Date().addingTimeInterval(max(60, life)), refresh: refresh, scopes: scopes)
    }
}

final class NoRedirects: NSObject, URLSessionTaskDelegate, Sendable {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest) async -> URLRequest? { nil }
}

final class Watching: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    private let report: @Sendable (Int64) -> Void
    private let lock = NSLock()
    private var watch: NSKeyValueObservation?

    init(_ report: @escaping @Sendable (Int64) -> Void) { self.report = report }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest) async -> URLRequest? { nil }

    func urlSession(_ session: URLSession, didCreateTask task: URLSessionTask) {
        let report = self.report
        let watch = task.observe(\.countOfBytesReceived, options: [.new]) { task, _ in report(task.countOfBytesReceived) }
        lock.withLock { self.watch = watch }
    }
}

public struct DriveSource: RemoteSource {
    let auth: DriveAuth
    let session: URLSession
    let api: URL
    let indexDirectory: URL?

    public init(auth: DriveAuth, session: URLSession = .shared, api: URL = URL(string: "https://www.googleapis.com")!, indexDirectory: URL? = nil) {
        self.auth = auth; self.session = session; self.api = api; self.indexDirectory = indexDirectory
    }

    func indexScope() async throws -> String {
        if let value = await auth.deltaScope { return value }
        let (data, _) = try await get("/drive/v3/about", ["fields": "user(permissionId)"])
        guard let o = try JSONSerialization.jsonObject(with: data) as? [String: Any], let user = o["user"] as? [String: Any],
              let id = user["permissionId"] as? String, !id.isEmpty else { throw RemoteError.http(200, "계정을 확인하지 못했어요.") }
        let value = DeltaFormat.hash(Data("\(auth.client.id)\n\(id)\n\(api.absoluteString)\nappDataFolder".utf8))
        await auth.setDeltaScope(value)
        return value
    }
    public func account() async throws -> String {
        let (data, _) = try await get("/drive/v3/about", ["fields": "user(emailAddress)"])
        let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        await shareAIConnections()
        return String(((json?["user"] as? [String: Any])?["emailAddress"] as? String ?? "").prefix(320))
    }

    public func list() async throws -> [RemoteFile] {
        await shareAIConnections()
        return try await DriveChanges.shared.refresh(self)
    }

    private func shareAIConnections() async {
        guard (auth.store as? Keychain)?.service == "kr.penlens.mac" else { return }
        try? await AISharing.shared.attachIfStale(self)
    }

    public func lookup(_ name: String) async throws -> RemoteFile? {
        guard name.utf8.count <= 151, name.utf8.allSatisfy({ (48...57).contains($0) || (97...122).contains($0) || $0 == 45 || $0 == 46 }) else { throw RemoteError.notFound }
        let asked = Date()
        let found = try await fullList(query: "name = '\(name)' and trashed = false")
        try await DriveChanges.shared.confirm(self, name: name, files: found, at: asked)
        return BackupReader.pick(name, in: found)
    }
    func fullList(query filter: String = "trashed = false") async throws -> [RemoteFile] {
        var files: [RemoteFile] = []
        var page: String?
        repeat {
            var query = ["spaces": "appDataFolder", "pageSize": "1000", "q": filter,
                         "fields": "nextPageToken,incompleteSearch,files(id,name,version,createdTime,modifiedTime,size,properties,trashed)"]
            query["pageToken"] = page
            let (data, _) = try await get("/drive/v3/files", query)
            guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let rows = json["files"] as? [[String: Any]] else { throw RemoteError.http(200, "응답을 읽지 못했어요.") }
            if json["incompleteSearch"] as? Bool == true { throw RemoteError.http(200, "파일 목록이 불완전해요.") }
            for row in rows {
                guard let id = row["id"] as? String, Self.isDriveId(id), let name = row["name"] as? String,
                      name.hasPrefix("penlens-") else { continue }
                let size = (row["size"] as? String).flatMap { Int64($0) } ?? (row["size"] as? NSNumber)?.int64Value
                files.append(RemoteFile(id: id, name: name, created: row["createdTime"] as? String ?? "", size: size, version: row["version"] as? String, properties: row["properties"] as? [String: String] ?? [:]))
            }
            page = (json["nextPageToken"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        } while page != nil && files.count < 1_000_000
        guard page == nil else { throw RemoteError.tooLarge }
        return files
    }

    public func download(_ file: RemoteFile, limit: Int64) async throws -> Data {
        if let size = file.size, size > limit { throw RemoteError.tooLarge }
        guard Self.isDriveId(file.id) else { throw RemoteError.notFound }
        let (data, _) = try await get("/drive/v3/files/\(file.id)", ["alt": "media"], limit: limit)
        return data
    }

    public func download(_ file: RemoteFile, limit: Int64, progress: @escaping @Sendable (Int64) -> Void) async throws -> Data {
        if let size = file.size, size > limit { throw RemoteError.tooLarge }
        guard Self.isDriveId(file.id) else { throw RemoteError.notFound }
        let (data, _) = try await get("/drive/v3/files/\(file.id)", ["alt": "media"], limit: limit, progress: progress)
        return data
    }

    static func isDriveId(_ id: String) -> Bool {
        (1...256).contains(id.utf8.count) && id.utf8.allSatisfy { c in
            (48...57).contains(c) || (65...90).contains(c) || (97...122).contains(c) || c == 45 || c == 95
        }
    }

    public func download(_ file: RemoteFile, to: URL, limit: Int64) async throws {
        guard Self.isDriveId(file.id), (file.size ?? 0) <= limit else { throw RemoteError.tooLarge }
        let (temp, _) = try await getFile("/drive/v3/files/\(file.id)", ["alt": "media"], limit: limit)
        defer { try? FileManager.default.removeItem(at: temp) }
        try Task.checkCancellation()
        try FileManager.default.moveItem(at: temp, to: to)
    }
    func get(_ path: String, _ query: [String: String], limit: Int64 = 1 << 20,
             progress: (@Sendable (Int64) -> Void)? = nil) async throws -> (Data, HTTPURLResponse) {
        let (file, response) = try await getFile(path, query, limit: limit, progress: progress)
        defer { try? FileManager.default.removeItem(at: file) }
        return (try Data(contentsOf: file), response)
    }
    func getFile(_ path: String, _ query: [String: String], limit: Int64 = 1 << 20,
             progress: (@Sendable (Int64) -> Void)? = nil) async throws -> (URL, HTTPURLResponse) {
        var parts = URLComponents(url: api.appending(path: path), resolvingAgainstBaseURL: false)!
        parts.queryItems = query.sorted { $0.key < $1.key }.map { URLQueryItem(name: $0.key, value: $0.value) }
        parts.percentEncodedQuery = parts.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        var token = try await auth.token()
        var renewed = false
        var busy = 0
        while true {
            var request = URLRequest(url: parts.url!, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 60)
            request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
            let file: URL, response: URLResponse
            let delegate: URLSessionTaskDelegate = progress.map { Watching($0) } ?? NoRedirects()
            do { (file, response) = try await session.download(for: request, delegate: delegate) } catch {
                if (error as? URLError)?.code == .cancelled || error is CancellationError { throw CancellationError() }
                throw RemoteError.offline(error.localizedDescription)
            }
            var retained = false
            defer { if !retained { try? FileManager.default.removeItem(at: file) } }
            guard let http = response as? HTTPURLResponse else { throw RemoteError.http(0, "") }
            let size = (try? FileManager.default.attributesOfItem(atPath: file.path)[.size] as? NSNumber)?.int64Value ?? 0
            let errorBody = http.statusCode != 200 && size <= 65536 ? (try? Data(contentsOf: file)) ?? Data() : Data()
            let limited = http.statusCode == 429 || (500...599).contains(http.statusCode) || (http.statusCode == 403 && Self.rateLimited(errorBody))
            if limited && http.statusCode != 507 {
                let delay = max(min(pow(2, Double(busy)) + Double.random(in: 0...1), 64), Self.retryAfter(http.value(forHTTPHeaderField: "Retry-After")))
                if ReaderGate.permit?.background == true || busy >= 2 { throw RemoteError.retryAfter(Self.explain(errorBody), delay) }
                try await Task.sleep(for: .seconds(delay)); busy += 1; continue
            }
            if http.statusCode == 403 || http.statusCode == 507 { throw RemoteError.blocked(Self.explain(errorBody)) }
            switch http.statusCode {
            case 200:
                guard size <= limit else { throw RemoteError.tooLarge }
                retained = true
                return (file, http)
            case 401 where !renewed:
                renewed = true
                await auth.refused(token)
                token = try await auth.token()
            case 401:
                throw RemoteError.signedOut
            case 404:
                throw RemoteError.notFound
            default:
                let body = size <= 65_536 ? (try? Data(contentsOf: file)) ?? Data() : Data()
                throw RemoteError.http(http.statusCode, Self.explain(body))
            }
        }
    }

    static func retryAfter(_ header: String?) -> TimeInterval {
        if let header, let seconds = Double(header) { return max(0, seconds) }
        let formatter = DateFormatter(); formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
        return header.flatMap(formatter.date).map { max(0,$0.timeIntervalSinceNow) } ?? 0
    }
    static func rateLimited(_ body: Data) -> Bool {
        guard let o = try? JSONSerialization.jsonObject(with: body) as? [String: Any], let e = o["error"] as? [String: Any] else { return false }
        let reasons = (e["errors"] as? [[String: Any]])?.compactMap { $0["reason"] as? String } ?? []
        return reasons.contains { ["rateLimitExceeded","userRateLimitExceeded","RATE_LIMIT_EXCEEDED"].contains($0) }
    }
    static func explain(_ body: Data) -> String {
        let json = try? JSONSerialization.jsonObject(with: body) as? [String: Any]
        let error = json?["error"] as? [String: Any]
        let message = error?["message"] as? String ?? ""
        let reasons = (error?["errors"] as? [[String: Any]])?.compactMap { $0["reason"] as? String } ?? []
        if reasons.contains("accessNotConfigured") || message.contains("has not been used in project")
            || message.contains("SERVICE_DISABLED") {
            return "Google Cloud 프로젝트에서 Google Drive API를 켜 주세요."
        }
        return message.isEmpty ? "Google Drive가 요청을 완료하지 못했어요." : String(message.prefix(300))
    }
}
