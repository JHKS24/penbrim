import Foundation
import CryptoKit
import Security
import Network

struct ChatGPTTokens: Codable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    let access: String
    let refresh: String
    let idToken: String
    let expires: Date
    let client: String
    let subject: String
    let email: String?
    let host: String
    let scopes: Set<String>
    let earliestRefresh: Date?
    var description: String { "ChatGPT 연결" }
    var debugDescription: String { description }
    var valid: Bool {
        ChatOAuth.validClient(client) && host.chatMatches("urn:uuid:[a-fA-F0-9-]{36}") && !subject.chatBlank &&
        [access, refresh, idToken].allSatisfy(ChatOAuth.token) && ChatOAuth.required.isSubset(of: scopes)
    }
}

struct ChatOAuth: Sendable {
    static let issuer = "https://auth.openai.com"
    static let resource = "https://api.openai.com/v1"
    static let scope = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
    static let required: Set<String> = ["resource.invoke", "chatgpt.tokens.use.direct"]
    let http: ChatHTTP

    struct Attempt: Sendable {
        let host: String
        let previous: ChatGPTTokens?
        let state: String
        let nonce: String
        let verifier: String
        let redirect: String
        var authorizationURL: URL {
            var parts = URLComponents(string: ChatOAuth.issuer + "/api/accounts/authorize")!
            var fields = [("client_id", previous?.client ?? "dynamic_agent_client"), ("ext_agent_host_id", host),
                          ("response_type", "code"), ("redirect_uri", redirect), ("scope", ChatOAuth.scope),
                          ("resource", ChatOAuth.resource), ("state", state), ("nonce", nonce),
                          ("code_challenge_method", "S256"), ("code_challenge", ChatOAuth.challenge(verifier))]
            if previous == nil { fields.append(("agent_name_hint", "Penbrim")) }
            parts.percentEncodedQuery = ChatOAuth.form(fields)
            return parts.url!
        }
    }
    static func random() throws -> String {
        var bytes = [UInt8](repeating: 0, count: 32)
        guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else { throw ChatProblem("로그인 정보를 준비하지 못했어요.") }
        return base64(Data(bytes))
    }
    static func base64(_ data: Data) -> String { data.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "") }
    static func decode(_ text: String) -> Data? {
        let raw = text.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        return Data(base64Encoded: raw + String(repeating: "=", count: (4 - raw.count % 4) % 4))
    }
    static func challenge(_ verifier: String) -> String { base64(Data(SHA256.hash(data: Data(verifier.utf8)))) }
    static func form(_ fields: [(String, String)]) -> String {
        let allowed = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
        return fields.map { ($0.0.addingPercentEncoding(withAllowedCharacters: allowed) ?? "") + "=" + ($0.1.addingPercentEncoding(withAllowedCharacters: allowed) ?? "") }.joined(separator: "&")
    }
    static func token(_ text: String) -> Bool { !text.isEmpty && text.utf8.count <= 32768 && text.utf8.allSatisfy { (33...126).contains($0) } }
    static func validClient(_ text: String) -> Bool { text.chatMatches("oaiapp_[A-Za-z0-9_-]{6,256}") }
    static func same(_ a: String, _ b: String) -> Bool {
        let aa = Array(a.utf8), bb = Array(b.utf8)
        guard aa.count == bb.count else { return false }
        return zip(aa, bb).reduce(UInt8(0)) { $0 | ($1.0 ^ $1.1) } == 0
    }
    static func callback(_ target: String, state: String) -> [String: String]? {
        guard target.hasPrefix("/auth/callback?"), let url = URLComponents(string: target), url.path == "/auth/callback",
              url.scheme == nil, url.host == nil, url.fragment == nil, let query = url.percentEncodedQuery else { return nil }
        var fields: [String: String] = [:]
        for pair in query.split(separator: "&", omittingEmptySubsequences: false) {
            let terms = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard terms.count == 2, let name = String(terms[0]).replacingOccurrences(of: "+", with: " ").removingPercentEncoding,
                  let value = String(terms[1]).replacingOccurrences(of: "+", with: " ").removingPercentEncoding, fields[name] == nil else { return nil }
            fields[name] = value
        }
        guard same(fields["state"] ?? "", state), fields["error"] != nil || !(fields["code"] ?? "").isEmpty else { return nil }
        return fields
    }
    func complete(_ attempt: Attempt, callback: [String: String]) async throws -> ChatGPTTokens {
        guard callback["error"] == nil else { throw ChatProblem("ChatGPT 로그인이 승인되지 않았어요.") }
        let client = callback["client_id"] ?? attempt.previous?.client ?? "", code = callback["code"] ?? ""
        guard Self.validClient(client), attempt.previous == nil || client == attempt.previous?.client,
              code.utf8.count <= 4096, Self.token(code) else { throw ChatProblem("ChatGPT 로그인 응답이 올바르지 않아요.") }
        let reply = try await request("/api/accounts/oauth/token", fields: [("grant_type", "authorization_code"), ("client_id", client),
            ("code", code), ("code_verifier", attempt.verifier), ("redirect_uri", attempt.redirect), ("resource", Self.resource)])
        let idToken = reply.body["id_token"] as? String ?? ""
        let keys = try await request("/.well-known/jwks.json", fields: nil)
        let identity = try Self.validateID(idToken, client: client, nonce: attempt.nonce, jwks: keys.body, now: Date())
        guard attempt.previous == nil || attempt.previous?.subject == identity.subject else { throw ChatProblem("선택한 ChatGPT 계정과 일치하지 않아요.") }
        return try tokens(reply.body, client: client, subject: identity.subject, email: identity.email, host: attempt.host, idToken: idToken)
    }
    func refresh(_ old: ChatGPTTokens) async throws -> ChatGPTTokens {
        guard old.earliestRefresh.map({ Date() >= $0 }) ?? true else { throw ChatProblem("ChatGPT 세션을 아직 갱신할 수 없어요. 잠시 뒤 다시 시도해 주세요.") }
        let reply = try await request("/api/accounts/oauth/token", fields: [("grant_type", "refresh_token"), ("client_id", old.client), ("refresh_token", old.refresh), ("resource", Self.resource)])
        return try tokens(reply.body, client: old.client, subject: old.subject, email: old.email, host: old.host, idToken: old.idToken)
    }
    func revoke(_ old: ChatGPTTokens) async throws {
        _ = try await request("/api/accounts/oauth/revoke", fields: [("token", old.refresh), ("token_type_hint", "refresh_token"), ("client_id", old.client)])
    }
    private func request(_ path: String, fields: [(String, String)]?) async throws -> ChatHTTPReply {
        var request = URLRequest(url: URL(string: Self.issuer + path)!, timeoutInterval: 20)
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        if let fields {
            request.httpMethod = "POST"; request.httpBody = Data(Self.form(fields).utf8)
            request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        }
        do {
            let reply = try await http.json(request, limit: 262144)
            guard reply.status == 200 else {
                let code = reply.body["error"] as? String
                throw ChatProblem("ChatGPT 연결 요청이 거부됐어요 (HTTP \(reply.status)).",
                                  code: code == "invalid_grant" ? "invalid_grant" : reply.status == 401 ? "chatgpt.unauthorized" : nil)
            }
            return reply
        } catch is CancellationError { throw CancellationError() }
        catch let error as ChatProblem { throw error }
        catch { throw ChatProblem("ChatGPT 로그인 서버에 연결하지 못했어요.") }
    }
    private func tokens(_ json: [String: Any], client: String, subject: String, email: String?, host: String, idToken: String) throws -> ChatGPTTokens {
        let access = json["access_token"] as? String ?? "", refresh = json["refresh_token"] as? String ?? ""
        let expires = json["expires_in"] as? Double ?? 0
        let scopes = Set((json["scope"] as? String ?? "").split(whereSeparator: \.isWhitespace).map(String.init))
        guard Self.token(access), Self.token(refresh), expires >= 1 && expires <= 2592000,
              (json["token_type"] as? String)?.lowercased() == "bearer" else { throw ChatProblem("ChatGPT 토큰 응답이 올바르지 않아요.") }
        guard Self.required.isSubset(of: scopes) else { throw ChatProblem("ChatGPT 플랜 사용 권한을 받지 못했어요.") }
        let early = (json["earliest_refresh_at"] as? Double).flatMap { (1...253402300799).contains($0) ? Date(timeIntervalSince1970: $0) : nil }
        return ChatGPTTokens(access: access, refresh: refresh, idToken: idToken, expires: Date().addingTimeInterval(expires), client: client,
                             subject: subject, email: email, host: host, scopes: scopes, earliestRefresh: early)
    }

    static func validateID(_ jwt: String, client: String, nonce: String, jwks: [String: Any], now: Date) throws -> (subject: String, email: String?) {
        func invalid() -> ChatProblem { ChatProblem("ChatGPT 계정 확인에 실패했어요.") }
        let pieces = jwt.split(separator: ".", omittingEmptySubsequences: false).map(String.init)
        guard token(jwt), pieces.count == 3, let headerData = decode(pieces[0]), let claimsData = decode(pieces[1]), let signature = decode(pieces[2]),
              let header = try? JSONSerialization.jsonObject(with: headerData) as? [String: Any], header["alg"] as? String == "RS256", header["crit"] == nil,
              let kid = header["kid"] as? String, !kid.chatBlank,
              let claims = try? JSONSerialization.jsonObject(with: claimsData) as? [String: Any] else { throw invalid() }
        let keys = (jwks["keys"] as? [[String: Any]] ?? []).filter {
            $0["kid"] as? String == kid && $0["kty"] as? String == "RSA" && ($0["use"] as? String ?? "sig") == "sig" && ($0["alg"] as? String ?? "RS256") == "RS256"
        }
        guard keys.count == 1, let n = keys[0]["n"] as? String, let e = keys[0]["e"] as? String,
              let modulus = decode(n), let exponent = decode(e), (256...1024).contains(modulus.drop(while: { $0 == 0 }).count),
              (1...4).contains(exponent.drop(while: { $0 == 0 }).count),
              let publicKey = SecKeyCreateWithData(rsaDER(modulus, exponent) as CFData,
                [kSecAttrKeyType: kSecAttrKeyTypeRSA, kSecAttrKeyClass: kSecAttrKeyClassPublic] as CFDictionary, nil),
              SecKeyVerifySignature(publicKey, .rsaSignatureMessagePKCS1v15SHA256, Data((pieces[0] + "." + pieces[1]).utf8) as CFData, signature as CFData, nil),
              claims["iss"] as? String == issuer, same(claims["nonce"] as? String ?? "", nonce) else { throw invalid() }
        let audiences = (claims["aud"] as? [String]) ?? (claims["aud"] as? String).map { [$0] } ?? []
        let seconds = now.timeIntervalSince1970
        guard audiences.contains(client), audiences.count == 1 || claims["azp"] as? String == client,
              claims["azp"] == nil || claims["azp"] as? String == client,
              (claims["exp"] as? Double ?? 0) > seconds - 30, (claims["iat"] as? Double ?? seconds) <= seconds + 30,
              (claims["nbf"] as? Double ?? seconds) <= seconds + 30, let subject = claims["sub"] as? String, !subject.chatBlank, subject.utf16.count <= 1024 else { throw invalid() }
        let email = (claims["email"] as? String).flatMap { claims["email_verified"] as? Bool == true && !$0.chatBlank ? $0 : nil }
        return (subject, email)
    }
    private static func rsaDER(_ n: Data, _ e: Data) -> Data {
        func tagged(_ tag: UInt8, _ value: Data) -> Data {
            var length = value.count, bytes: [UInt8] = []
            if length < 128 { bytes = [UInt8(length)] }
            else { while length > 0 { bytes.insert(UInt8(length & 255), at: 0); length >>= 8 }; bytes.insert(0x80 | UInt8(bytes.count), at: 0) }
            return Data([tag] + bytes) + value
        }
        func integer(_ value: Data) -> Data {
            var bytes = Data(value.drop(while: { $0 == 0 }))
            if bytes.isEmpty { bytes = Data([0]) }
            if bytes.first! >= 128 { bytes.insert(0, at: 0) }
            return tagged(2, bytes)
        }
        return tagged(0x30, integer(n) + integer(e))
    }
}

final class ChatLoopback: @unchecked Sendable {
    private let listener: NWListener
    private let queue = DispatchQueue(label: "kr.penlens.mac.chatgpt.oauth")
    private let state: String
    private var starting: CheckedContinuation<Void, Error>?
    private var waiter: CheckedContinuation<[String: String], Error>?
    private var result: Result<[String: String], Error>?
    private var connections: [ObjectIdentifier: NWConnection] = [:]
    private(set) var port: UInt16 = 0
    private init(listener: NWListener, state: String) { self.listener = listener; self.state = state }
    static func start(state: String) async throws -> ChatLoopback {
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        let receiver = ChatLoopback(listener: try NWListener(using: params), state: state)
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (ready: CheckedContinuation<Void, Error>) in
                receiver.starting = ready
                receiver.listener.stateUpdateHandler = { status in
                    switch status {
                    case .ready:
                        receiver.port = receiver.listener.port?.rawValue ?? 0; receiver.started(nil)
                    case .failed: receiver.finish(.failure(ChatProblem("로그인 연결을 열지 못했어요."))); receiver.started(ChatProblem("로그인 연결을 열지 못했어요."))
                    case .cancelled: receiver.started(CancellationError())
                    default: break
                    }
                }
                receiver.listener.newConnectionHandler = { receiver.serve($0) }
                receiver.listener.start(queue: receiver.queue)
            }
        } onCancel: { receiver.cancel() }
        return receiver
    }
    func wait(seconds: Double = 300) async throws -> [String: String] {
        queue.asyncAfter(deadline: .now() + seconds) { self.finish(.failure(ChatProblem("ChatGPT 로그인 시간이 초과됐어요."))) }
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                queue.async { if let result = self.result { continuation.resume(with: result) } else { self.waiter = continuation } }
            }
        } onCancel: { self.cancel() }
    }
    func cancel() { queue.async { self.finish(.failure(CancellationError())) } }
    private func started(_ error: Error?) {
        guard let starting else { return }; self.starting = nil
        if let error { starting.resume(throwing: error) } else { starting.resume() }
    }
    private func finish(_ result: Result<[String: String], Error>) {
        guard self.result == nil else { return }; self.result = result
        listener.cancel(); connections.values.forEach { $0.cancel() }; connections.removeAll()
        waiter?.resume(with: result); waiter = nil
    }
    private func serve(_ connection: NWConnection) {
        let id = ObjectIdentifier(connection); connections[id] = connection
        connection.start(queue: queue)
        queue.asyncAfter(deadline: .now() + 1.5) { [weak self] in self?.connections.removeValue(forKey: id)?.cancel() }
        read(connection, buffer: Data())
    }
    private func read(_ connection: NWConnection, buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 8192) { data, _, done, error in
            var buffer = buffer; if let data { buffer.append(data) }
            if buffer.count <= 8192, buffer.range(of: Data("\r\n".utf8)) == nil, !done, error == nil { self.read(connection, buffer: buffer); return }
            let line = String(decoding: buffer.prefix { $0 != 10 && $0 != 13 }, as: UTF8.self)
            let parts = line.split(separator: " ", omittingEmptySubsequences: false)
            let accepted = buffer.count <= 8192 && parts.count == 3 && parts[0] == "GET" && ["HTTP/1.0", "HTTP/1.1"].contains(parts[2])
                ? ChatOAuth.callback(String(parts[1]), state: self.state) : nil
            let text = accepted == nil ? "로그인 요청을 확인하지 못했어요." : "Penbrim으로 돌아가세요."
            let body = Data("<!doctype html><meta charset=utf-8><title>Penbrim</title><p>\(text)</p>".utf8)
            let status = accepted == nil ? "400 Bad Request" : "200 OK"
            let head = "HTTP/1.1 \(status)\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nContent-Security-Policy: default-src 'none'\r\nX-Content-Type-Options: nosniff\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n"
            connection.send(content: Data(head.utf8) + body, completion: .contentProcessed { _ in
                self.connections.removeValue(forKey: ObjectIdentifier(connection)); connection.cancel()
                if let accepted { self.finish(.success(accepted)) }
            })
        }
    }
}
