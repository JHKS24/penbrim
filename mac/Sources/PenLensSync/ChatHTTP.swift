import Foundation
import os

struct ChatHTTPReply: @unchecked Sendable {
    let status: Int
    let body: [String: Any]
    let requestId: String?
    let streamed: Bool
    init(status: Int, body: [String: Any], requestId: String?, streamed: Bool = false) {
        self.status = status; self.body = body; self.requestId = requestId; self.streamed = streamed
    }
}

final class ChatHTTP: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    static let shared = ChatHTTP()
    private var client: URLSession = .shared
    private let mode: TestMode
    init(mode: TestMode = .current) {
        self.mode = mode
        super.init()
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 600; config.timeoutIntervalForResource = 660
        config.urlCache = nil; config.httpShouldSetCookies = false
        client = URLSession(configuration: config, delegate: self, delegateQueue: nil)
    }
    init(session: URLSession, mode: TestMode = .current) { self.mode = mode; super.init(); client = session }
    func allow(_ url: URL?) throws {
        if mode.refuses(url) { throw ChatProblem(.cht139) }
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) { completionHandler(nil) }

    func json(_ request: URLRequest, limit: Int = 2 * 1024 * 1024) async throws -> ChatHTTPReply {
        try allow(request.url)
        let (bytes, response) = try await client.bytes(for: request)
        defer { bytes.task.cancel() }
        return try await withTaskCancellationHandler {
            var data = Data()
            for try await byte in bytes {
                try Task.checkCancellation()
                guard data.count < limit else { throw ChatProblem(.cht034) }
                data.append(byte)
            }
            let http = response as? HTTPURLResponse
            return ChatHTTPReply(status: http?.statusCode ?? 0, body: (try? JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:], requestId: id(http))
        } onCancel: { bytes.task.cancel() }
    }
    func answer(_ request: URLRequest, provider: ChatProvider, emit: @Sendable (String) async throws -> Void) async throws -> ChatHTTPReply {
        try allow(request.url)
        let (bytes, response) = try await client.bytes(for: request)
        defer { bytes.task.cancel() }
        return try await withTaskCancellationHandler {
            guard let http = response as? HTTPURLResponse else { throw ChatProblem(.cht035) }
            let sse = http.mimeType?.lowercased() == "text/event-stream"
            if (200...299).contains(http.statusCode) && sse {
                var parser = ChatSSE(provider: provider, requestId: id(http))
                var streamed = false
                var lines = ChatSSELines()
                for try await byte in bytes {
                    try Task.checkCancellation()
                    var part: String?
                    let done = try lines.feed(byte, into: &parser) { part = $0 }
                    if let part { streamed = true; try await emit(part) }
                    if done { break }
                }
                return ChatHTTPReply(status: http.statusCode, body: try parser.finish(), requestId: id(http), streamed: streamed)
            }
            var data = Data()
            for try await byte in bytes {
                try Task.checkCancellation()
                guard data.count < 2 * 1024 * 1024 else { throw ChatProblem(.cht034) }
                data.append(byte)
            }
            if (200...299).contains(http.statusCode), provider == .chatGPT {
                return try await Self.unlabeled(data, type: http.value(forHTTPHeaderField: "Content-Type"), status: http.statusCode, requestId: id(http), emit: emit)
            }
            return ChatHTTPReply(status: http.statusCode, body: (try? JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:], requestId: id(http))
        } onCancel: { bytes.task.cancel() }
    }
    static func unlabeled(_ data: Data, type: String?, status: Int, requestId: String?, emit: (String) async throws -> Void) async throws -> ChatHTTPReply {
        let start = String(decoding: data.prefix(64), as: UTF8.self).drop { $0 == "\u{FEFF}" || $0.isWhitespace }
        if start.hasPrefix("event:") || start.hasPrefix("data:") || start.hasPrefix(":") {
            log.notice("ChatGPT answer as \(type ?? "no type", privacy: .public): stream events")
            var parser = ChatSSE(provider: .chatGPT, requestId: requestId), lines = ChatSSELines(), streamed = false
            for byte in data + [10, 10] {
                var part: String?
                let done = try lines.feed(byte, into: &parser) { part = $0 }
                if let part { streamed = true; try await emit(part) }
                if done { break }
            }
            return ChatHTTPReply(status: status, body: try parser.finish(), requestId: requestId, streamed: streamed)
        }
        if let body = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            if body["object"] as? String == "response" || body["output"] is [Any] {
                log.notice("ChatGPT answer as \(type ?? "no type", privacy: .public): whole response, \(body["status"] as? String ?? "no status", privacy: .public)")
                switch body["status"] as? String ?? "completed" {
                case "completed": return ChatHTTPReply(status: status, body: body, requestId: requestId)
                case "incomplete":
                    guard (try? ChatResponse.answer(body, provider: .chatGPT, web: false)) != nil else {
                        throw ChatSSE.incomplete(body, requestId: requestId)
                    }
                    return ChatHTTPReply(status: status, body: body, requestId: requestId)
                case "failed": throw ChatFailures.api(nil, body: body, provider: .chatGPT, requestId: requestId)
                default: throw ChatProblem(.cht036, requestId: requestId)
                }
            }
            if body["error"] is [String: Any] || body["detail"] != nil {
                log.notice("ChatGPT answer as \(type ?? "no type", privacy: .public): error body")
                throw ChatFailures.api(status, body: body, provider: .chatGPT, requestId: requestId)
            }
        }
        log.notice("ChatGPT answer as \(type ?? "no type", privacy: .public): unreadable, \(data.count) bytes")
        let named = type.flatMap { $0.chatMatches("[A-Za-z0-9!#$&^_.+/-]{1,80}(;.{0,80})?") ? $0 : nil } ?? "형식 표시 없음"
        throw ChatProblem(.cht037, "\(named)", requestId: requestId)
    }
    private static let log = Logger(subsystem: UpdateLimits.bundleID, category: "chat")

    private func id(_ response: HTTPURLResponse?) -> String? {
        response?.value(forHTTPHeaderField: "x-request-id").flatMap { $0.chatMatches("[A-Za-z0-9_-]{1,128}") ? $0 : nil }
    }
    static func other(base: String, path: String, key: String, body: Data? = nil) throws -> URLRequest {
        guard let url = URL(string: try OtherAPIs.address(base) + path) else { throw ChatProblem(.cht038) }
        var request = URLRequest(url: url, timeoutInterval: body == nil ? 20 : 600)
        if !key.isEmpty {
            guard key.unicodeScalars.allSatisfy({ !CharacterSet.whitespacesAndNewlines.contains($0) && !CharacterSet.controlCharacters.contains($0) }) else {
                throw ChatProblem(.cht039)
            }
            request.setValue("Bearer " + key, forHTTPHeaderField: "Authorization")
        }
        request.setValue("Penbrim", forHTTPHeaderField: "X-OpenRouter-Title")
        request.setValue("Penbrim", forHTTPHeaderField: "X-Title")
        request.setValue("https://jhks24.github.io/penbrim/", forHTTPHeaderField: "HTTP-Referer")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        if let body {
            request.httpMethod = "POST"; request.httpBody = body
            request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        }
        return request
    }
    static func chat(provider: ChatProvider, base: String?, key: String, body: [String: Any]) throws -> URLRequest {
        let data = try JSONSerialization.data(withJSONObject: body, options: .sortedKeys)
        if provider == .compatible { return try other(base: base ?? "", path: "/chat/completions", key: key, body: data) }
        var result = try request(provider: provider, path: provider == .claude ? "/messages" : "/responses", key: key, body: data)
        if provider == .chatGPT, let session = body["prompt_cache_key"] as? String {
            result.setValue(session, forHTTPHeaderField: "session-id")
            result.setValue(session, forHTTPHeaderField: "thread-id")
        }
        return result
    }
    static func request(provider: ChatProvider, path: String, key: String, body: Data? = nil) throws -> URLRequest {
        guard provider != .compatible else { throw ChatProblem(.cht040) }
        guard !key.chatBlank, key.unicodeScalars.allSatisfy({ !CharacterSet.whitespacesAndNewlines.contains($0) && !CharacterSet.controlCharacters.contains($0) }) else {
            throw ChatProblem(.cht039)
        }
        let base = provider == .claude ? "https://api.anthropic.com/v1" : "https://api.openai.com/v1"
        guard let url = URL(string: base + path) else { throw ChatProblem(.cht038) }
        var request = URLRequest(url: url, timeoutInterval: body == nil ? 20 : 600)
        if provider == .claude {
            request.setValue(key, forHTTPHeaderField: "x-api-key")
            request.setValue("2026-10-21", forHTTPHeaderField: "anthropic-version")
        } else { request.setValue("Bearer " + key, forHTTPHeaderField: "Authorization") }
        request.setValue(body != nil && provider == .chatGPT ? "text/event-stream" : "application/json", forHTTPHeaderField: "Accept")
        if let body {
            request.httpMethod = "POST"; request.httpBody = body
            request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        }
        return request
    }
}
