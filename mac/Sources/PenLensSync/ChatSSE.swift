import Foundation

struct ChatSSELines {
    private var line = Data()
    private var lastCR = false

    mutating func feed(_ byte: UInt8, into parser: inout ChatSSE, emit: (String) -> Void) throws -> Bool {
        if byte == 13 || byte == 10 {
            if byte == 10 && lastCR { lastCR = false; return false }
            try parser.line(String(decoding: line, as: UTF8.self), emit: emit)
            line.removeAll(keepingCapacity: true)
            lastCR = byte == 13
            return parser.completed != nil
        }
        lastCR = false
        guard line.count < 2 * 1024 * 1024 else { throw ChatProblem("서버 응답이 너무 커요.") }
        line.append(byte)
        return false
    }
}

struct ChatSSE {
    let provider: ChatProvider
    let requestId: String?
    private var first = true
    private var total = 0
    private var name: String?
    private var data: [String] = []
    private var parts: [Int: [Int: (kind: String, text: String)]] = [:]
    private var message: [String: Any] = [:]
    private var blocks: [Int: [String: Any]] = [:]
    private(set) var completed: [String: Any]?

    init(provider: ChatProvider, requestId: String? = nil) { self.provider = provider; self.requestId = requestId }
    mutating func line(_ raw: String, emit: (String) -> Void) throws {
        total += raw.utf8.count + 1
        guard total <= 2 * 1024 * 1024 else { throw ChatProblem("서버 응답이 너무 커요.", requestId: requestId) }
        let line = first && raw.hasPrefix("\u{FEFF}") ? String(raw.dropFirst()) : raw
        first = false
        if line.isEmpty {
            defer { name = nil; data = [] }
            guard !data.isEmpty else { return }
            let encoded = data.joined(separator: "\n")
            if encoded == "[DONE]" { return }
            guard let bytes = encoded.data(using: .utf8), let event = try? JSONSerialization.jsonObject(with: bytes) as? [String: Any] else {
                throw ChatProblem("응답을 읽지 못했어요.", requestId: requestId)
            }
            let type = event["type"] as? String ?? name ?? ""
            if let name, name != "message", type != name { throw ChatProblem("응답 이벤트가 올바르지 않아요.", requestId: requestId) }
            if provider == .claude { try anthropic(type, event, emit) } else { try responses(type, event, emit) }
        } else if line.hasPrefix("data:") { data.append(strip(String(line.dropFirst(5)))) }
        else if line.hasPrefix("event:") { name = strip(String(line.dropFirst(6))) }
    }
    func finish() throws -> [String: Any] {
        guard let completed else { throw ChatProblem(provider == .chatGPT ? "ChatGPT 응답이 완료되기 전에 연결이 끊겼어요." : "응답이 완료되기 전에 연결이 끊겼어요.", requestId: requestId) }
        return completed
    }
    private func strip(_ s: String) -> String { s.hasPrefix(" ") ? String(s.dropFirst()) : s }
    static func incomplete(_ response: [String: Any], requestId: String?) -> ChatProblem {
        let reason = (response["incomplete_details"] as? [String: Any])?["reason"] as? String
        return ChatProblem(reason == "max_output_tokens" ? "ChatGPT가 응답을 끝내지 못했어요. 질문을 나누거나 추론 강도를 낮춰 주세요." : "ChatGPT 응답이 완료되지 않았어요.", code: "response.incomplete", requestId: requestId)
    }
    private mutating func responses(_ type: String, _ event: [String: Any], _ emit: (String) -> Void) throws {
        switch type {
        case "response.completed":
            guard var response = event["response"] as? [String: Any] else { throw ChatProblem("ChatGPT 최종 응답이 없어요.") }
            if let status = response["status"] as? String, !status.isEmpty && status != "completed" { throw ChatProblem("ChatGPT 응답이 완료되지 않았어요.") }
            let visible = (response["output"] as? [[String: Any]] ?? []).flatMap { $0["content"] as? [[String: Any]] ?? [] }
                .contains { !(($0[$0["type"] as? String == "refusal" ? "refusal" : "text"] as? String) ?? "").chatBlank }
            if !visible && !parts.isEmpty {
                let content: [[String: Any]] = parts.keys.sorted().flatMap { output in
                    parts[output]!.keys.sorted().map { index in
                        let part = parts[output]![index]!
                        return ["type": part.kind, part.kind == "refusal" ? "refusal" : "text": part.text]
                    }
                }
                response["output"] = [["content": content]]
            }
            completed = response
        case "response.failed": throw ChatFailures.api(nil, body: event["response"] as? [String: Any] ?? event, provider: provider, requestId: requestId)
        case "error": throw ChatFailures.api(nil, body: event, provider: provider, requestId: requestId)
        case "response.incomplete":
            var response = event["response"] as? [String: Any] ?? [:]
            response["status"] = "incomplete"
            guard (try? ChatResponse.answer(response, provider: provider, web: false)) != nil else {
                throw Self.incomplete(response, requestId: requestId)
            }
            completed = response
        case "response.output_text.delta", "response.output_text.done", "response.refusal.delta", "response.refusal.done":
            let output = event["output_index"] as? Int ?? 0, index = event["content_index"] as? Int ?? 0
            let kind = type.hasPrefix("response.refusal") ? "refusal" : "output_text"
            var part = parts[output]?[index] ?? (kind, "")
            if type.hasSuffix(".delta"), let delta = event["delta"] as? String { part.text += delta; emit(delta) }
            else if let text = event[kind == "refusal" ? "refusal" : "text"] as? String {
                if part.text.isEmpty { emit(text) }
                part.text = text
            }
            parts[output, default: [:]][index] = part
        default: break
        }
    }
    private mutating func anthropic(_ type: String, _ event: [String: Any], _ emit: (String) -> Void) throws {
        let index = event["index"] as? Int ?? 0
        switch type {
        case "message_start": message = event["message"] as? [String: Any] ?? [:]
        case "content_block_start":
            let block = event["content_block"] as? [String: Any] ?? [:]; blocks[index] = block
            if block["type"] as? String == "text", let text = block["text"] as? String, !text.isEmpty { emit(text) }
        case "content_block_delta":
            let delta = event["delta"] as? [String: Any] ?? [:]
            if delta["type"] as? String == "text_delta", let text = delta["text"] as? String {
                blocks[index, default: ["type": "text"]]["text"] = (blocks[index]?["text"] as? String ?? "") + text
                emit(text)
            } else if delta["type"] as? String == "citations_delta", let citation = delta["citation"] as? [String: Any] {
                var citations = blocks[index]?["citations"] as? [[String: Any]] ?? []; citations.append(citation)
                blocks[index, default: ["type": "text"]]["citations"] = citations
            }
        case "message_delta":
            for (key, value) in event["delta"] as? [String: Any] ?? [:] { message[key] = value }
            if let counts = event["usage"] as? [String: Any] {
                var usage = message["usage"] as? [String: Any] ?? [:]
                for (key, value) in counts { usage[key] = value }
                message["usage"] = usage
            }
        case "message_stop":
            guard !message.isEmpty else { throw ChatProblem("최종 응답이 없어요.") }
            message["content"] = blocks.keys.sorted().compactMap { blocks[$0] }; completed = message
        case "error": throw ChatFailures.api(nil, body: event, provider: provider, requestId: requestId)
        default: break
        }
    }
}
