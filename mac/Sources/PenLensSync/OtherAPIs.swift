import Foundation

public struct OtherAPI: Codable, Identifiable, Equatable, Sendable {
    public let id: String
    public var name: String
    public var baseURL: String
    public var kind: String
    public init(id: String, name: String, baseURL: String, kind: String) {
        self.id = id; self.name = name; self.baseURL = baseURL; self.kind = kind
    }
    public var local: Bool { OtherAPIs.isLocal(baseURL) }
}

public enum OtherAPIs {
    public struct Kind: Identifiable, Sendable {
        public let id: String, name: String, baseURL: String, needsKey: Bool, about: String
    }
    public static let kinds: [Kind] = [
        Kind(id: "deepseek", name: "DeepSeek", baseURL: "https://api.deepseek.com", needsKey: true, about: "platform.deepseek.com에서 만든 API 키"),
        Kind(id: "openrouter", name: "OpenRouter", baseURL: "https://openrouter.ai/api/v1", needsKey: true, about: "여러 회사 모델을 키 하나로. openrouter.ai/keys"),
        Kind(id: "gemini", name: "Gemini", baseURL: "https://generativelanguage.googleapis.com/v1beta/openai", needsKey: true,
             about: "Google AI Studio의 API 키. Gemini의 OpenAI 호환 주소로 보내요"),
        Kind(id: "wiro", name: "Wiro AI", baseURL: "https://llm.wiro.ai/v1", needsKey: true, about: "Wiro 프로젝트 API 키. 서명을 쓰는 프로젝트면 키:시크릿"),
        Kind(id: "groq", name: "Groq", baseURL: "https://api.groq.com/openai/v1", needsKey: true, about: "console.groq.com에서 만든 API 키"),
        Kind(id: "together", name: "Together AI", baseURL: "https://api.together.ai/v1", needsKey: true, about: "api.together.ai의 API 키"),
        Kind(id: "mistral", name: "Mistral", baseURL: "https://api.mistral.ai/v1", needsKey: true, about: "console.mistral.ai의 API 키"),
        Kind(id: "xai", name: "xAI Grok", baseURL: "https://api.x.ai/v1", needsKey: true, about: "console.x.ai의 API 키"),
        Kind(id: "moonshot", name: "Kimi (Moonshot)", baseURL: "https://api.moonshot.ai/v1", needsKey: true, about: "platform.moonshot.ai의 API 키"),
        Kind(id: "local", name: "내 컴퓨터의 모델 서버", baseURL: "http://127.0.0.1:8080/v1", needsKey: false,
             about: "mlx_vlm.server(8080), LM Studio(1234), Ollama(11434). 맥미니라면 그 주소"),
        Kind(id: "custom", name: "다른 OpenAI 호환 주소", baseURL: "https://", needsKey: true, about: "Chat Completions를 받는 주소")
    ]
    static let listKey = "ai-other-apis"

    public static func all(_ defaults: UserDefaults = .standard) -> [OtherAPI] {
        guard let data = defaults.data(forKey: listKey), let list = try? JSONDecoder().decode([OtherAPI].self, from: data) else { return [] }
        var seen = Set<String>()
        return list.compactMap { api in
            guard validID(api.id), seen.insert(api.id).inserted, let url = try? address(api.baseURL) else { return nil }
            var api = api; api.baseURL = url; api.name = String(api.name.prefix(40)); return api
        }
    }
    static func store(_ list: [OtherAPI], _ defaults: UserDefaults) {
        defaults.set(try? JSONEncoder().encode(list), forKey: listKey)
    }
    public static func newID() -> String { String(UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased().prefix(8)) }
    static func validID(_ id: String) -> Bool { id.chatMatches("[a-z0-9]{8}") }
    static func validModel(_ id: String) -> Bool { id.chatMatches("[A-Za-z0-9._:/@+-]{1,200}") }

    public static func split(_ choice: String) -> (id: String, model: String)? {
        guard let slash = choice.firstIndex(of: "/") else { return nil }
        let id = String(choice[..<slash]), model = String(choice[choice.index(after: slash)...])
        return validID(id) && validModel(model) ? (id, model) : nil
    }

    public static func address(_ raw: String) throws -> String {
        guard let parts = URLComponents(string: raw.trimmingCharacters(in: .whitespacesAndNewlines)),
              let scheme = parts.scheme?.lowercased(), let host = parts.host, !host.isEmpty else { throw ChatProblem("주소 형식을 확인해 주세요.") }
        guard scheme == "https" || scheme == "http" else { throw ChatProblem("https:// 또는 http://로 시작하는 주소를 넣어 주세요.") }
        guard parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil else { throw ChatProblem("주소 뒤의 ?나 #는 빼 주세요.") }
        guard scheme == "https" || isLocalHost(host) else { throw ChatProblem("http 주소는 같은 네트워크의 서버만 쓸 수 있어요. 인터넷 주소는 https로 넣어 주세요.") }
        var path = parts.percentEncodedPath
        while path.hasSuffix("/") { path.removeLast() }
        let shown = host.contains(":") ? "[\(host)]" : host
        return "\(scheme)://\(shown)\(parts.port.map { ":\($0)" } ?? "")\(path)"
    }
    public static func isLocal(_ url: String) -> Bool { URLComponents(string: url)?.host.map(isLocalHost) ?? false }

    public static func isLocalHost(_ raw: String) -> Bool {
        let host = raw.trimmingCharacters(in: CharacterSet(charactersIn: "[]")).lowercased()
        if host == "localhost" || host.hasSuffix(".local") { return true }
        let v4 = host.split(separator: ".", omittingEmptySubsequences: false).compactMap { UInt8($0) }
        if v4.count == 4, host.split(separator: ".").count == 4 {
            let (a, b) = (v4[0], v4[1])
            return a == 127 || a == 10 || (a == 172 && (16...31).contains(b)) || (a == 192 && b == 168) ||
                (a == 169 && b == 254) || (a == 100 && (64...127).contains(b))
        }
        guard host.contains(":") else { return false }
        if host == "::1" { return true }
        let first = host.split(separator: ":").first.flatMap { UInt16($0, radix: 16) } ?? 0
        return first & 0xFE00 == 0xFC00 || first & 0xFFC0 == 0xFE80
    }
}
