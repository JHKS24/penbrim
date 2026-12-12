import Foundation

enum ChatFailures {
    static func api(_ status: Int?, body: [String: Any], provider: ChatProvider, web: Bool = false, pdf: Bool = false, requestId: String? = nil) -> ChatProblem {
        let error = body["error"] as? [String: Any] ?? body
        let code = (error["code"] as? String).flatMap { $0.chatMatches("[A-Za-z0-9_.-]{1,100}") ? $0 : nil }
        func line(_ value: Any?) -> String? {
            (value as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
                .split(whereSeparator: \.isNewline).first.map { String($0).trimmingCharacters(in: .whitespaces).chatPrefix(160) }
        }
        var message: String
        if provider == .compatible {
            let said = line(error["message"]) ?? line(body["detail"]) ?? line(body["error"])
            switch status ?? 0 {
            case 401: message = "API 키가 맞지 않아요."
            case 402: message = "크레딧이나 잔액이 모자라요."
            case 404: message = "주소나 모델을 찾지 못했어요. 주소가 /v1까지 들어갔는지 확인해 주세요."
            case 429: message = "요청 한도에 도달했어요. 잠시 뒤 다시 물어 주세요."
            case 500...599: message = "서버 오류예요 (\(status ?? 0))."
            default: message = "연결이 실패했어요 (HTTP \(status ?? 0))."
            }
            if let said, !said.isEmpty { message += " 서버: " + said }
        } else if provider == .chatGPT {
            let param = line(error["param"])
            var diagnose = status == 400
            switch code {
            case "subscription_sharing_usage_limit_exceeded": message = "ChatGPT 플랜 사용 한도에 도달했어요. ChatGPT 사용량 설정을 확인해 주세요."
            case "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable": message = "ChatGPT 사용 가능 상태를 확인하지 못했어요. 잠시 뒤 다시 시도해 주세요."
            case "subscription_sharing_user_not_eligible": message = "현재 계정 또는 워크스페이스에서는 ChatGPT 플랜 연결을 사용할 수 없어요."
            case "subscription_sharing_unsupported_capability":
                switch param?.split(whereSeparator: { $0 == "[" || $0 == "." }).first {
                case "input": message = "현재 ChatGPT 모델에서 이 입력을 처리할 수 없어요. 입력 형식이나 모델을 바꿔 주세요."
                case "model": message = "현재 ChatGPT 연결에서 이 모델을 사용할 수 없어요. 모델을 다시 선택해 주세요."
                case "reasoning": message = "현재 ChatGPT 모델이 이 추론 설정을 지원하지 않아요. 자동으로 바꿔 주세요."
                default:
                    diagnose = true
                    message = "현재 ChatGPT 연결에서 이 요청의 일부 기능을 사용할 수 없어요."
                }
            case "subscription_sharing_route_not_supported": message = "현재 ChatGPT 연결이 이 요청 경로를 허용하지 않아요."
            case "subscription_sharing_invalid_user": message = "ChatGPT 계정 연결을 확인하지 못했어요. 설정에서 계정 상태를 확인해 주세요."
            case "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context": message = "현재 연결에 ChatGPT 플랜을 사용할 권한이 없어요. 승인 상태를 확인해 주세요."
            default:
                diagnose = true
                switch status ?? 0 {
                case 401: message = "ChatGPT 로그인 또는 허용 권한을 확인해 주세요."
                case 403: message = "현재 ChatGPT 계정이나 정책에서 이 요청을 허용하지 않아요."
                case 429: message = "ChatGPT 요청 한도에 도달했어요. 사용량 설정을 확인해 주세요."
                case 500...599: message = "ChatGPT에 일시적으로 연결할 수 없어요. 잠시 뒤 다시 시도해 주세요."
                default: message = "ChatGPT 요청을 완료하지 못했어요."
                }
            }
            if diagnose, let said = line(error["message"]) ?? line(body["detail"]) { message += " 서버: " + said }
            if let param { message += " (param=\(param))" }
        } else {
            switch status ?? 0 {
            case 400:
                message = web ? "웹 검색 요청이 거부됐어요. 제공자의 웹 검색 설정과 선택한 모델을 확인해 주세요." : pdf
                    ? "요청이 거부됐어요. 노트 PDF가 이 모델에 너무 클 수 있어요. 입력칸 위 노트 PDF 칩을 끄고 다시 물어 주세요."
                    : "요청이 거부됐어요. 모델의 이미지 입력 지원과 추론 설정을 확인해 주세요."
            case 401: message = "API 키가 유효하지 않아요. 설정에서 다시 확인해 주세요."
            case 403: message = "이 키에 모델 사용 권한이 없어요."
            case 404: message = "모델을 찾을 수 없어요. 설정에서 모델 ID를 확인해 주세요."
            case 413: message = "보낼 내용이 너무 커요. 입력칸 위 노트 PDF 칩을 끄고 다시 물어 주세요."
            case 429: message = "제공자 한도에 도달했어요. 요청 한도나 크레딧을 확인해 주세요."
            case 500...599: message = "제공자 서버 오류예요 (\(status ?? 0)). 잠시 뒤 다시 시도해 주세요."
            default: message = "제공자 연결이 실패했어요 (HTTP \(status ?? 0))."
            }
        }
        return ChatProblem(message, code: code, recoveryURL: provider == .chatGPT && (code == "subscription_sharing_usage_limit_exceeded" || status == 429) ? URL(string: "https://chatgpt.com/settings/usage") : nil, requestId: requestId)
    }
}

enum ChatResponse {
    static func answer(_ body: [String: Any], provider: ChatProvider, web: Bool) throws -> String {
        var output: [String] = [], sources: [(url: String, title: String)] = []
        var issue: String?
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
                if web && message["type"] as? String == "web_search_call" && message["status"] as? String == "failed" { issue = "일부 웹 검색을 완료하지 못했어요." }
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
                    issue = content["error_code"] as? String == "max_uses_exceeded" ? "웹 검색 횟수 한도에 도달했어요." : "일부 웹 검색을 완료하지 못했어요."
                }
                if part["type"] as? String == "text", let text = part["text"] as? String {
                    output.append(web ? cite(text, part["citations"] as? [[String: Any]] ?? [], openAI: false) : text)
                }
            }
            if web && body["stop_reason"] as? String == "pause_turn" { issue = "웹 검색이 중간에 멈췄어요. 질문을 좁혀 다시 시도해 주세요." }
        }
        let limited = provider == .compatible ? ((body["choices"] as? [[String: Any]])?.first)?["finish_reason"] as? String == "length" :
            provider == .claude ? body["stop_reason"] as? String == "max_tokens" :
            body["status"] as? String == "incomplete" && (body["incomplete_details"] as? [String: Any])?["reason"] as? String == "max_output_tokens"
        var paragraphs = output.filter { !$0.chatBlank }
        guard !paragraphs.isEmpty else {
            throw ChatProblem(issue ?? (limited ? "응답 한도에 도달했어요. 추론 강도를 낮추거나 질문을 나눠 주세요." : "제공자가 표시할 응답을 반환하지 않았어요."))
        }
        if limited { paragraphs.append("응답이 출력 한도에서 잘렸어요.") }
        if let issue { paragraphs.append(issue) }
        if web {
            if !sources.isEmpty { paragraphs += ["웹 출처"] + sources.enumerated().map { "［\($0.offset + 1)］ \($0.element.title)\n\($0.element.url)" } }
            else if issue == nil { paragraphs.append("확인 가능한 웹 출처가 없어요.") }
        }
        return paragraphs.joined(separator: "\n\n")
    }
}
