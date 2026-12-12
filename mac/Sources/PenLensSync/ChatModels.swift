import Foundation
import Observation

@MainActor @Observable public final class ChatModels {
    private struct Catalog: Codable { let at: Date; let revision: String; let models: [ChatModel] }
    private let credentials: ChatCredentials
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private let http: ChatHTTP
    private var catalogs: [ChatProvider: Catalog] = [:]
    private var choices: [ChatProvider: String] = [:]
    private var effortRevision = 0
    public init(credentials: ChatCredentials, defaults: UserDefaults = .standard) {
        self.credentials = credentials; self.defaults = defaults; self.http = .shared
        load()
    }
    init(credentials: ChatCredentials, defaults: UserDefaults, http: ChatHTTP) {
        self.credentials = credentials; self.defaults = defaults; self.http = http; load()
    }
    private func load() {
        for provider in ChatProvider.allCases {
            choices[provider] = defaults.string(forKey: "ai-model-\(provider.rawValue)") ?? ""
            if let data = defaults.data(forKey: "ai-catalog-\(provider.rawValue)"), let value = try? JSONDecoder().decode(Catalog.self, from: data) { catalogs[provider] = value }
        }
    }
    public func models(for provider: ChatProvider) async throws -> [ChatModel] {
        let revision = credentials.revision(for: provider)
        if let catalog = catalogs[provider], catalog.revision == revision, Date().timeIntervalSince(catalog.at) >= 0,
           Date().timeIntervalSince(catalog.at) < 86400,
           provider != .chatGPT || catalog.models.contains(where: { $0.effortLevels != nil }) { return catalog.models }
        if provider == .compatible { return try await otherModels(revision: revision) }
        let key = try await credentials.authorization(for: provider)
        var models: [ChatModel] = [], seen = Set<String>(), cursors = Set<String>(), cursor: String?
        do {
            for _ in 0..<25 {
                let path = provider == .claude ? "/models?limit=100" + (cursor.map { "&after_id=" + Self.encode($0) } ?? "") : "/models"
                let reply = try await http.json(ChatHTTP.request(provider: provider, path: path, key: key))
                guard (200...299).contains(reply.status) else { throw ChatFailures.api(reply.status, body: reply.body, provider: provider, requestId: reply.requestId) }
                guard let rows = reply.body[provider == .chatGPT ? "models" : "data"] as? [[String: Any]] else { throw ChatProblem("모델 목록 형식을 확인하지 못했어요.") }
                for row in rows {
                    if let model = Self.parse(provider, row), seen.insert(model.id).inserted { models.append(model) }
                }
                if provider != .claude || reply.body["has_more"] as? Bool != true {
                    guard revision == credentials.revision(for: provider) else { throw ChatProblem("연결이 바뀌었어요. 목록을 다시 불러와 주세요.") }
                    let catalog = Catalog(at: Date(), revision: revision, models: models)
                    catalogs[provider] = catalog
                    defaults.set(try JSONEncoder().encode(catalog), forKey: "ai-catalog-\(provider.rawValue)")
                    return models
                }
                guard let next = reply.body["last_id"] as? String, ChatCapabilities.validID(next), cursors.insert(next).inserted else { throw ChatProblem("모델 목록의 다음 페이지를 확인하지 못했어요.") }
                cursor = next
            }
            throw ChatProblem("모델 목록을 모두 불러오지 못했어요. 잠시 뒤 다시 시도해 주세요.")
        } catch is CancellationError { throw CancellationError() }
        catch let error as ChatProblem { throw error }
        catch { throw ChatProblem("모델 목록을 불러오지 못했어요.") }
    }
    private func otherModels(revision: String) async throws -> [ChatModel] {
        var models: [ChatModel] = [], failure: Error?, reached = false
        for api in credentials.otherAPIs {
            do { models += try await otherModels(api); reached = true } catch { failure = failure ?? error }
        }
        if !reached, let failure { throw failure }
        guard revision == credentials.revision(for: .compatible) else { throw ChatProblem("연결이 바뀌었어요. 목록을 다시 불러와 주세요.") }
        let catalog = Catalog(at: Date(), revision: revision, models: models)
        catalogs[.compatible] = catalog
        defaults.set(try JSONEncoder().encode(catalog), forKey: "ai-catalog-\(ChatProvider.compatible.rawValue)")
        return models
    }
    public func otherModels(_ api: OtherAPI) async throws -> [ChatModel] {
        do {
            let reply = try await http.json(ChatHTTP.other(base: api.baseURL, path: "/models", key: credentials.otherKey(api.id)))
            guard (200...299).contains(reply.status) else { throw ChatFailures.api(reply.status, body: reply.body, provider: .compatible, requestId: reply.requestId) }
            guard let rows = (reply.body["data"] ?? reply.body["models"]) as? [[String: Any]] else {
                throw ChatProblem("모델 목록 형식을 확인하지 못했어요. 주소가 /v1까지 들어갔는지 확인해 주세요.")
            }
            var seen = Set<String>()
            return rows.compactMap { row -> ChatModel? in
                guard let id = (row["id"] ?? row["name"]) as? String, OtherAPIs.validModel(id), seen.insert(id).inserted else { return nil }
                let inputs = ((row["architecture"] as? [String: Any])?["input_modalities"] ?? row["input_modalities"]) as? [String]
                let name = (row["name"] as? String).map { $0.chatPrefix(120) } ?? id
                return ChatModel(id: api.id + "/" + id, label: name + "  (" + api.name + ")", imageInput: inputs.map { $0.contains("image") },
                                 maxOutputTokens: (((row["top_provider"] as? [String: Any])?["max_completion_tokens"] ?? row["max_output_tokens"]) as? Int).flatMap { $0 > 0 ? $0 : nil },
                                 contextWindow: ((row["context_length"] ?? row["context_window"]) as? Int).flatMap { $0 > 0 ? $0 : nil })
            }.sorted { $0.label.localizedCaseInsensitiveCompare($1.label) == .orderedAscending }
        } catch is CancellationError { throw CancellationError() }
        catch let error as ChatProblem { throw error }
        catch let error as URLError where error.code == .appTransportSecurityRequiresSecureConnection { throw ChatProblem("이 주소는 https로 넣어 주세요.") }
        catch { throw ChatProblem("\(api.name)에 연결하지 못했어요. 주소와 서버가 켜져 있는지 확인해 주세요.") }
    }
    public func defaultModel(for provider: ChatProvider) -> String {
        _ = credentials.settingsRevision
        return defaults.string(forKey: "ai-model-\(provider.rawValue)") ?? ""
    }
    public func chooseModel(_ model: String, for provider: ChatProvider) throws {
        guard model.isEmpty || ChatCapabilities.validChoice(provider, model) else { throw ChatProblem("모델 ID 형식을 확인해 주세요.") }
        choices[provider] = model; defaults.set(model, forKey: "ai-model-\(provider.rawValue)")
        try credentials.sharedChanged("models." + provider.sharedName)
    }
    public func efforts(for provider: ChatProvider, model: String) -> [String] { ChatCapabilities.efforts(provider, model, metadata(provider, model)) }
    public func supportsWebSearch(_ provider: ChatProvider, _ model: String) -> Bool { ChatCapabilities.supportsWebSearch(provider, model, metadata(provider, model)) }
    public func effort(for provider: ChatProvider) -> String {
        _ = effortRevision
        let model = defaultModel(for: provider), effort = defaults.string(forKey: "ai-effort-\(provider.rawValue)-\(model)") ?? "auto"
        return efforts(for: provider, model: model).contains(effort) ? effort : "auto"
    }
    public func chooseEffort(_ effort: String, for provider: ChatProvider) throws {
        let model = defaultModel(for: provider)
        guard effort == "auto" || efforts(for: provider, model: model).contains(effort) else { throw ChatProblem("추론 강도를 확인해 주세요.") }
        defaults.set(effort, forKey: "ai-effort-\(provider.rawValue)-\(model)")
        effortRevision += 1
        try credentials.sharedChanged("models." + provider.sharedName)
    }
    public func refreshModels(for provider: ChatProvider) async throws -> [ChatModel] {
        catalogs.removeValue(forKey: provider); defaults.removeObject(forKey: "ai-catalog-\(provider.rawValue)")
        return try await models(for: provider)
    }
    public func metadata(_ provider: ChatProvider, _ id: String) -> ChatModel? {
        guard let catalog = catalogs[provider], catalog.revision == credentials.revision(for: provider) else { return nil }
        return catalog.models.first { $0.id == id }
    }
    static func encode(_ text: String) -> String { text.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? "" }
    static func parse(_ provider: ChatProvider, _ row: [String: Any]) -> ChatModel? {
        func string(_ key: String) -> String? { (row[key] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).nilIfEmpty }
        if provider == .chatGPT {
            guard string("visibility") == "list", let id = string("slug"), ChatCapabilities.validID(id) else { return nil }
            var descriptions: [String: String] = [:]
            let levels = (row["supported_reasoning_levels"] as? [Any])?.compactMap { item -> String? in
                guard let level = item as? [String: Any],
                      let name = (level["effort"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).nilIfEmpty else { return nil }
                descriptions[name] = (level["description"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).nilIfEmpty
                return name
            }
            return ChatModel(id: id, label: string("display_name")?.chatPrefix(160), effortLevels: levels,
                             imageInput: (row["input_modalities"] as? [String])?.contains("image"),
                             contextWindow: (row["context_window"] as? Int).flatMap { $0 > 0 ? $0 : nil },
                             defaultEffort: string("default_reasoning_level"), effortDescriptions: descriptions,
                             supportsSearchTool: row["supports_search_tool"] as? Bool, webSearchToolType: string("web_search_tool_type"))
        }
        guard let id = string("id"), ChatCapabilities.validID(id) else { return nil }
        if provider != .claude { return ChatModel(id: id) }
        let caps = row["capabilities"] as? [String: Any] ?? [:]
        let effort = caps["effort"] as? [String: Any]
        let levels = effort.map { effort -> [String] in
            guard effort["supported"] as? Bool == true else { return [] }
            let order = ChatCapabilities.order
            return (order + effort.keys.filter { !order.contains($0) }.sorted()).filter {
                (effort[$0] as? [String: Any])?["supported"] as? Bool == true
            }
        }
        let thinking = caps["thinking"] as? [String: Any]
        func supportsThinking(_ type: String) -> Bool? {
            if thinking?["supported"] as? Bool == false { return false }
            let types = thinking?["types"] as? [String: Any]
            return (types?[type] as? [String: Any])?["supported"] as? Bool
        }
        return ChatModel(id: id, label: string("display_name")?.chatPrefix(160), effortLevels: levels,
                         imageInput: (caps["image_input"] as? [String: Any])?["supported"] as? Bool,
                         adaptiveThinking: supportsThinking("adaptive"),
                         maxOutputTokens: (row["max_tokens"] as? Int).flatMap { $0 > 0 ? $0 : nil }, lifecycle: string("lifecycle"),
                         webSearch: ((caps["server_tools"] as? [String: Any])?["web_search"] as? [String: Any])?["supported"] as? Bool,
                         contextWindow: (row["max_input_tokens"] as? Int).flatMap { $0 > 0 ? $0 : nil },
                         enabledThinking: supportsThinking("enabled"))
    }
}

private extension String { var nilIfEmpty: String? { isEmpty ? nil : self } }
