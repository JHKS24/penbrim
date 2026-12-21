import Foundation

@MainActor final class AISharing {
    static let shared = AISharing(store: Keychain(), defaults: AIEnvironment.defaults)
    private struct State: Codable {
        let peer: String
        var fields: [String: AIShareFormat.Field] = [:]
        var sources: [String: String] = [:]
    }
    private struct WeakCredentials { weak var value: ChatCredentials? }
    private let store: any ChatSecretStore
    private let defaults: UserDefaults
    private let now: () -> Int64
    private var observers: [WeakCredentials] = []
    private var state: State?
    private static let approval = "ai-share-approved-peer-v2"

    init(store: any ChatSecretStore, defaults: UserDefaults, now: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }) {
        self.store = store
        self.defaults = defaults
        self.now = now
        if let peer = defaults.string(forKey: Self.approval), let raw = store.read("ai-share-state"),
           let saved = try? JSONDecoder().decode(State.self, from: raw), saved.peer == peer {
            state = saved
        }
    }

    func register(_ credentials: ChatCredentials) {
        observers.removeAll { $0.value == nil }
        observers.append(WeakCredentials(value: credentials))
        credentials.sharing = self
        credentials.reloadShared(sources: state?.sources ?? [:])
    }

    func allowed(_ peer: String) -> Bool { state?.peer == peer }

    func allow(_ peer: String) throws {
        if allowed(peer) { return }
        var initial = State(peer: peer)
        for field in AIShareFormat.fields {
            if let value = snapshot(field), !empty(field, value) {
                initial.fields[field] = .init(updatedAt: 1, removed: false, value: value)
            }
        }
        try save(initial)
        defaults.set(peer, forKey: Self.approval)
    }

    func disconnect() {
        defaults.removeObject(forKey: Self.approval)
        guard state != nil else { return }
        state = nil
        ErrorLog.attempt("ai.sharing.stop") { try store.remove("ai-share-state") }
        for observer in observers { observer.value?.reloadShared(sources: [:]) }
    }

    private func save(_ next: State) throws {
        try store.write("ai-share-state", JSONEncoder().encode(next))
        state = next
        for observer in observers { observer.value?.reloadShared(sources: next.sources) }
    }

    func changed(_ field: String) throws {
        guard var state, AIShareFormat.fields.contains(field) else { return }
        let value = snapshot(field)
        if let old = state.fields[field], old.removed == (value == nil), old.value == value { return }
        let stamp = max(now(), (state.fields[field]?.updatedAt ?? 0) + 1)
        let update = AIShareFormat.Field(updatedAt: stamp, removed: value == nil, value: value)
        try AIShareFormat.validate(field, update)
        state.fields[field] = update
        state.sources.removeValue(forKey: field)
        try save(state)
    }

    func exchange(_ data: Data, peer: String) throws -> Data {
        guard var state, state.peer == peer else { throw ChatProblem(.cht143) }
        let remote = try AIShareFormat.document(data)
        let merged = AIShareFormat.merge(state.fields, remote.fields)
        if merged != state.fields {
            for field in AIShareFormat.fields {
                guard let value = merged[field], state.fields[field] != value else { continue }
                try install(field, value.removed ? nil : value.value)
                state.sources[field] = "태블릿에서 가져옴"
            }
            state.fields = merged
            try save(state)
        }
        return try AIShareFormat.Document(device: "Mac", fields: merged).json()
    }

    private func snapshot(_ field: String) -> AIValue? {
        switch field {
        case "openai", "claude": return store.read(field == "openai" ? "openai-key" : "claude-key").flatMap { String(data: $0, encoding: .utf8) }.map(AIValue.string)
        case "chatgpt": return store.read("chatgpt-tokens").flatMap { try? JSONDecoder().decode(ChatGPTTokens.self, from: $0) }.map { $0.shared() }
        case "openaiStore": return .bool(defaults.bool(forKey: "ai-openai-keep-on-server"))
        case "openaiKeepLength": return .string(defaults.string(forKey: "ai-openai-keep-length") ?? "days30")
        default:
            guard let provider = ChatProvider.sharedName(String(field.dropFirst(7))) else { return nil }
            let model = defaults.string(forKey: "ai-model-\(provider.rawValue)") ?? ""
            return .object(["model": .string(model), "effort": .string(defaults.string(forKey: "ai-effort-\(provider.rawValue)-\(model)") ?? "auto")])
        }
    }
    private func empty(_ field: String, _ value: AIValue) -> Bool {
        field == "openaiKeepLength" ? value.string == "days30" : field == "openaiStore" ? value.bool != true : field.hasPrefix("models.") ? (value["model"]?.string ?? "").isEmpty : false
    }
    private func install(_ field: String, _ value: AIValue?) throws {
        switch field {
        case "openai", "claude", "chatgpt":
            let account = field == "openai" ? "openai-key" : field == "claude" ? "claude-key" : "chatgpt-tokens"
            if let value {
                let bytes = field == "chatgpt" ? try JSONEncoder().encode(ChatGPTTokens.shared(value)) : Data((value.string ?? "").utf8)
                if store.read(account) != bytes { try store.write(account, bytes) }
            } else { try store.remove(account) }
        case "openaiStore": defaults.set(value?.bool ?? false, forKey: "ai-openai-keep-on-server")
        case "openaiKeepLength": defaults.set(value?.string ?? "days30", forKey: "ai-openai-keep-length")
        default:
            guard let provider = ChatProvider.sharedName(String(field.dropFirst(7))) else { throw AIShareFormat.bad }
            let model = value?["model"]?.string ?? ""
            defaults.set(model, forKey: "ai-model-\(provider.rawValue)")
            defaults.set(value?["effort"]?.string ?? "auto", forKey: "ai-effort-\(provider.rawValue)-\(model)")
        }
    }
}

extension ChatProvider {
    var sharedName: String { switch self { case .openAI: "OPENAI"; case .chatGPT: "CHATGPT"; case .claude: "CLAUDE"; case .compatible: "COMPATIBLE" } }
    static func sharedName(_ value: String) -> ChatProvider? { allCases.first { $0.sharedName == value } }
    var sharedField: String { switch self { case .openAI: "openai"; case .chatGPT: "chatgpt"; case .claude: "claude"; case .compatible: "compatible" } }
}
