import Foundation

struct OpenAIConversationDeletions: Sendable {
    static let changed = Notification.Name("PenLensOpenAIConversationDeletion")
    let file: URL
    static func library(_ root: URL) -> Self { Self(file: root.appending(path: ".openai-conversation-deletions.json")) }
    func pending() throws -> [String] {
        try NoteFiles.lock.withLock {
            guard FileManager.default.fileExists(atPath: file.path) else { return [] }
            return try JSONDecoder().decode([String].self, from: Data(contentsOf: file))
        }
    }
    func enqueue(_ ids: [String]) throws {
        guard !ids.isEmpty else { return }
        try NoteFiles.lock.withLock {
            try NoteFiles.atomic(JSONEncoder().encode(Set(try pending()).union(ids).sorted()), to: file)
        }
        NotificationCenter.default.post(name: Self.changed, object: file.path)
    }
    func complete(_ id: String) throws {
        try NoteFiles.lock.withLock { try NoteFiles.atomic(JSONEncoder().encode(try pending().filter { $0 != id }), to: file) }
    }
    func enqueueAttachment(_ data: Data?) throws {
        guard let data else { return }
        let space = try ConversationWire.decode(data, active: nil)
        try enqueue(space.conversations.compactMap(\.openaiConversation))
    }
    @MainActor func retry(key: String, http: ChatHTTP) async throws {
        for id in try pending() {
            try await OpenAIConversations.delete(id, key: key, http: http)
            try complete(id)
        }
    }
}

@MainActor enum OpenAIConversations {
    static func create(key: String, http: ChatHTTP) async throws -> String {
        let reply = try await http.json(ChatHTTP.request(provider: .openAI, path: "/conversations", key: key, body: Data("{}".utf8)))
        guard (200...299).contains(reply.status) else { throw ChatFailures.api(reply.status, body: reply.body, provider: .openAI) }
        guard let id = reply.body["id"] as? String else { throw ChatProblem("OpenAI 대화를 만들지 못했어요.") }
        return id
    }
    static func archive(_ id: String, question: String, context: String, answer: String, key: String, http: ChatHTTP) async throws -> Bool {
        let items: [[String: Any]] = [
            ["type": "message", "role": "user", "content": [["type": "input_text", "text": question + (context.isEmpty ? "" : "\n\n" + context)]]],
            ["type": "message", "role": "assistant", "content": [["type": "output_text", "text": answer]]]
        ]
        let body = try JSONSerialization.data(withJSONObject: ["items": items])
        let reply = try await http.json(ChatHTTP.request(provider: .openAI, path: "/conversations/" + ChatModels.encode(id) + "/items", key: key, body: body))
        if reply.status == 404 { return false }
        guard (200...299).contains(reply.status) else { throw ChatFailures.api(reply.status, body: reply.body, provider: .openAI) }
        return true
    }
    static func delete(_ id: String, key: String, http: ChatHTTP) async throws {
        let path = "/conversations/" + ChatModels.encode(id)
        func send(_ path: String, method: String) async throws -> ChatHTTPReply {
            var request = try ChatHTTP.request(provider: .openAI, path: path, key: key)
            request.httpMethod = method
            let reply = try await http.json(request)
            guard reply.status == 404 || (200...299).contains(reply.status) else { throw ChatFailures.api(reply.status, body: reply.body, provider: .openAI) }
            return reply
        }
        var after: String?
        repeat {
            let reply = try await send(path + "/items?limit=100&order=asc" + (after.map { "&after=" + ChatModels.encode($0) } ?? ""), method: "GET")
            if reply.status == 404 { break }
            guard let items = reply.body["data"] as? [[String: Any]], let more = reply.body["has_more"] as? Bool else { throw ChatProblem("OpenAI 대화 항목을 읽지 못했어요.") }
            for item in items {
                guard let itemID = item["id"] as? String else { throw ChatProblem("OpenAI 대화 항목을 읽지 못했어요.") }
                _ = try await send(path + "/items/" + ChatModels.encode(itemID), method: "DELETE")
            }
            if more {
                guard let cursor = items.last?["id"] as? String else { throw ChatProblem("OpenAI 대화 항목을 읽지 못했어요.") }
                after = cursor
            } else { after = nil }
        } while after != nil
        _ = try await send(path, method: "DELETE")
    }
}
