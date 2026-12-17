import Foundation

enum ChatFailures {
    static func api(_ status: Int?, body: [String: Any], provider: ChatProvider, web: Bool = false, pdf: Bool = false, requestId: String? = nil) -> ChatProblem {
        let error = body["error"] as? [String: Any] ?? body
        let code = (error["code"] as? String).flatMap { $0.chatMatches("[A-Za-z0-9_.-]{1,100}") ? $0 : nil }
        func line(_ value: Any?) -> String? {
            (value as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
                .split(whereSeparator: \.isNewline).first.map { String($0).trimmingCharacters(in: .whitespaces).chatPrefix(160) }
        }
        var failure: ErrorCode
        var arguments: [String] = []
        var suffix = ""
        if provider == .compatible {
            let said = line(error["message"]) ?? line(body["detail"]) ?? line(body["error"])
            switch status ?? 0 {
            case 401: failure = .cht098
            case 402: failure = .cht099
            case 404: failure = .cht100
            case 429: failure = .cht101
            case 500...599: failure = .cht102; arguments = ["\(status ?? 0)"]
            default: failure = .cht103; arguments = ["\(status ?? 0)"]
            }
            if let said, !said.isEmpty { suffix += " 서버: " + said }
        } else if provider == .chatGPT {
            let param = line(error["param"])
            var diagnose = status == 400
            switch code {
            case "subscription_sharing_usage_limit_exceeded": failure = .cht104
            case "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable": failure = .cht105
            case "subscription_sharing_user_not_eligible": failure = .cht106
            case "subscription_sharing_unsupported_capability":
                switch param?.split(whereSeparator: { $0 == "[" || $0 == "." }).first {
                case "input": failure = .cht107
                case "model": failure = .cht108
                case "reasoning": failure = .cht109
                default:
                    diagnose = true
                    failure = .cht110
                }
            case "subscription_sharing_route_not_supported": failure = .cht111
            case "subscription_sharing_invalid_user": failure = .cht112
            case "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context": failure = .cht113
            default:
                diagnose = true
                switch status ?? 0 {
                case 401: failure = .cht114
                case 403: failure = .cht115
                case 429: failure = .cht116
                case 500...599: failure = .cht117
                default: failure = .cht118
                }
            }
            if diagnose, let said = line(error["message"]) ?? line(body["detail"]) { suffix += " 서버: " + said }
            if let param { suffix += " (param=\(param))" }
        } else {
            switch status ?? 0 {
            case 400:
                failure = web ? .cht119 : pdf ? .cht120 : .cht121
            case 401: failure = .cht122
            case 403: failure = .cht123
            case 404: failure = .cht124
            case 413: failure = .cht125
            case 429: failure = .cht126
            case 500...599: failure = .cht127; arguments = ["\(status ?? 0)"]
            default: failure = .cht128; arguments = ["\(status ?? 0)"]
            }
        }
        return ChatProblem(failure, arguments: arguments, suffix: suffix, code: code, recoveryURL: provider == .chatGPT && (code == "subscription_sharing_usage_limit_exceeded" || status == 429) ? URL(string: "https://chatgpt.com/settings/usage") : nil, requestId: requestId)
    }
}

enum ChatResponse {
    static func answer(_ body: [String: Any], provider: ChatProvider, web: Bool) throws -> String {
        var output: [String] = [], sources: [(url: String, title: String)] = []
        var issue: ErrorCode?
        func safeURL(_ raw: String) -> String? {
            guard raw.utf16.count <= 2048, !raw.unicodeScalars.contains(where: { CharacterSet.whitespacesAndNewlines.contains($0) || CharacterSet.controlCharacters.contains($0) }),
                  let url = URLComponents(string: raw), url.scheme?.lowercased() == "https", url.user == nil, url.password == nil,
                  url.port == nil || url.port == 443, let host = url.host?.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: ".")),
                  host.contains("."), host.last?.isNumber != true, !host.contains(":"),
                  ![".localhost", ".local", ".internal", ".home.arpa"].contains(where: { host.hasSuffix($0) }) else { return nil }
            return url.url?.absoluteString
        }
        func cite(_ text: String, _ annotations: [[String: Any]], openAI: Bool) -> String {
            var markers: [Int: Set<Int>] = [:]
            let scalars = Array(text.unicodeScalars)
            for annotation in annotations where annotation["type"] as? String == (openAI ? "url_citation" : "web_search_result_location") {
                guard let raw = annotation["url"] as? String, let url = safeURL(raw) else { continue }
                let index: Int
                if let found = sources.firstIndex(where: { $0.url == url }) { index = found + 1 }
                else {
                    guard sources.count < 12 else { continue }
                    let title = String((annotation["title"] as? String ?? "").unicodeScalars.filter {
                        !CharacterSet.controlCharacters.contains($0) && $0.properties.generalCategory != .format
                    }).trimmingCharacters(in: .whitespacesAndNewlines).chatPrefix(160)
                    sources.append((url, title.isEmpty ? URL(string: url)!.host! : title)); index = sources.count
                }
                let end = annotation["end_index"] as? Int ?? -1
                let position = openAI && end > 0 && end <= scalars.count ? end : scalars.count
                markers[position, default: []].insert(index)
            }
            var result = ""
            for position in 0...scalars.count {
                if let numbers = markers[position] { for number in numbers.sorted() { result += " ［\(number)］" } }
                if position < scalars.count { result.unicodeScalars.append(scalars[position]) }
            }
            return result
        }
        if provider == .compatible {
            let message = ((body["choices"] as? [[String: Any]])?.first)?["message"] as? [String: Any] ?? [:]
            if let text = message["content"] as? String { output.append(text) }
            for part in message["content"] as? [[String: Any]] ?? [] where part["type"] as? String == "text" {
                if let text = part["text"] as? String { output.append(text) }
            }
            if let refusal = message["refusal"] as? String, !refusal.chatBlank { output.append(refusal) }
        } else if provider != .claude {
            for message in body["output"] as? [[String: Any]] ?? [] {
                if web && message["type"] as? String == "web_search_call" && message["status"] as? String == "failed" { issue = .cht129 }
                for part in message["content"] as? [[String: Any]] ?? [] {
                    if part["type"] as? String == "output_text", let text = part["text"] as? String {
                        output.append(web ? cite(text, part["annotations"] as? [[String: Any]] ?? [], openAI: true) : text)
                    }
                    if part["type"] as? String == "refusal", let text = part["refusal"] as? String, !text.chatBlank { output.append(text) }
                }
            }
        } else {
            for part in body["content"] as? [[String: Any]] ?? [] {
                if web && part["type"] as? String == "web_search_tool_result",
                   let content = part["content"] as? [String: Any], content["type"] as? String == "web_search_tool_result_error" {
                    issue = content["error_code"] as? String == "max_uses_exceeded" ? .cht130 : .cht129
                }
                if part["type"] as? String == "text", let text = part["text"] as? String {
                    output.append(web ? cite(text, part["citations"] as? [[String: Any]] ?? [], openAI: false) : text)
                }
            }
            if web && body["stop_reason"] as? String == "pause_turn" { issue = .cht131 }
        }
        let limited = provider == .compatible ? ((body["choices"] as? [[String: Any]])?.first)?["finish_reason"] as? String == "length" :
            provider == .claude ? body["stop_reason"] as? String == "max_tokens" :
            body["status"] as? String == "incomplete" && (body["incomplete_details"] as? [String: Any])?["reason"] as? String == "max_output_tokens"
        var paragraphs = output.filter { !$0.chatBlank }
        guard !paragraphs.isEmpty else {
            throw ChatProblem(issue ?? (limited ? .cht132 : .cht133))
        }
        if limited { paragraphs.append("응답이 출력 한도에서 잘렸어요.") }
        if let issue { paragraphs.append(issue.korean) }
        if web {
            if !sources.isEmpty { paragraphs += ["웹 출처"] + sources.enumerated().map { "［\($0.offset + 1)］ \($0.element.title)\n\($0.element.url)" } }
            else if issue == nil { paragraphs.append("확인 가능한 웹 출처가 없어요.") }
        }
        return paragraphs.joined(separator: "\n\n")
    }
}
