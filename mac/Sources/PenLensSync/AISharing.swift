import Foundation

@MainActor final class AISharing {
    static let shared = AISharing(store: Keychain(service: TestMode.current.service), defaults: TestMode.defaults)
    private struct State: Codable {
        var fields: [String: AIShareFormat.Field] = [:]
        var owned: Set<String> = []
        var secret: String?
        var sources: [String: String] = [:]
    }
    private struct WeakCredentials { weak var value: ChatCredentials? }
    private let store: any ChatSecretStore
    private let defaults: UserDefaults
    private let now: () -> Int64
    private var accounts: [String: State]
    private var scope: String?
    private var remote: (any AIShareRemote)?
    private var checked: Int64 = 0
    private var failed: Int64 = .min / 2
    private var task: Task<Void, Error>?
    private var observers: [WeakCredentials] = []
    private var scheduled: Task<Void, Never>?
    private var epoch = UUID()
    private var state: State { accounts[scope ?? "unbound"] ?? State() }
    init(store: any ChatSecretStore, defaults: UserDefaults, now: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }) {
        self.store = store; self.defaults = defaults; self.now = now
        if let bytes = store.read("ai-share-state"), let values = try? JSONDecoder().decode([String: State].self, from: bytes) { accounts = values }
        else { accounts = [:] }
    }
    func register(_ credentials: ChatCredentials) {
        observers.removeAll { $0.value == nil }; observers.append(WeakCredentials(value: credentials))
        credentials.sharing = self
        let remembered = defaults.string(forKey: "ai-share-account").flatMap { accounts[$0] }
        credentials.reloadShared(sources: remembered?.sources ?? state.sources)
    }
    func attachIfStale(_ source: DriveSource) async throws {
        guard now() - failed >= 60000 else { return }
        try await refreshIfStale(scope: try await source.indexScope(),
                                 remote: AIShareDrive(source: source, key: (source.auth.store as? Keychain)?.driveKey()))
    }
    func refreshIfStale(scope id: String, remote: any AIShareRemote) async throws {
        guard now() - failed >= 60000 else { return }
        do {
            try bind(scope: id, remote: remote)
            try await refreshIfStale()
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            failed = now()
            throw error
        }
    }
    func attach(_ source: DriveSource) async throws {
        let id = try await source.indexScope()
        try bind(scope: id, remote: AIShareDrive(source: source, key: (source.auth.store as? Keychain)?.driveKey()))
        try await synchronize()
    }
    func bind(scope id: String, remote: any AIShareRemote) throws {
        if scope != id {
            task?.cancel(); task = nil; epoch = UUID()
            var loaded = accounts[id] ?? State()
            if defaults.string(forKey: "ai-share-account") == nil {
                for field in AIShareFormat.fields where loaded.fields[field] == nil {
                    if let value = snapshot(field), !empty(field, value) {
                        loaded.fields[field] = .init(updatedAt: 1, removed: false, value: value); loaded.owned.insert(field)
                    }
                }
            }
            if let pending = accounts.removeValue(forKey: "unbound") {
                loaded.fields = AIShareFormat.merge(loaded.fields, pending.fields); loaded.owned.formUnion(pending.owned)
            }
            accounts[id] = loaded; scope = id
            defaults.set(id, forKey: "ai-share-account"); checked = 0
            try persist()
            if let secret = loaded.secret { try store.write("ai-share-secret", Data(secret.utf8)) }
            else { try store.remove("ai-share-secret") }
            try apply(loaded, clearMissing: true)
        }
        self.remote = remote
    }
    func disconnect() {
        task?.cancel(); task = nil; remote = nil; scope = nil; epoch = UUID(); checked = 0; failed = .min / 2
        scheduled?.cancel(); scheduled = nil
    }
    func changed(_ field: String) throws {
        guard AIShareFormat.fields.contains(field) else { return }
        let value = snapshot(field)
        var state = state
        if let old = state.fields[field], old.removed == (value == nil), old.value == value { return }
        let stamp = max(now(), (state.fields[field]?.updatedAt ?? 0) + 1)
        let update = AIShareFormat.Field(updatedAt: stamp, removed: value == nil, value: value)
        try AIShareFormat.validate(field, update)
        state.fields[field] = update; state.owned.insert(field); state.sources.removeValue(forKey: field)
        accounts[scope ?? "unbound"] = state
        try persist(); notify(state.sources)
        scheduled?.cancel()
        scheduled = Task { [weak self] in
            do { try await Task.sleep(for: .milliseconds(100)); try await self?.synchronize() } catch { ErrorLog.swallowed(error, "ai.sharing.sync") }
        }
    }
    func refreshIfStale() async throws {
        guard now() - checked >= 600000, now() - failed >= 60000 else { return }
        do { try await synchronize() }
        catch is CancellationError { throw CancellationError() }
        catch { failed = now(); throw error }
    }
    func synchronize() async throws {
        if remote == nil, let keychain = store as? Keychain, keychain.refreshToken() != nil, let client = keychain.client() {
            try await attach(DriveSource(auth: DriveAuth(client: client, store: keychain)))
            return
        }
        guard let remote, let scope else { return }
        if let task { return try await task.value }
        let epoch = epoch
        let job = Task { try await self.exchange(remote, scope: scope, epoch: epoch) }
        task = job
        defer { if self.epoch == epoch { task = nil } }
        do { try await job.value }
        catch is CancellationError { throw CancellationError() }
        catch { throw ChatProblem(.cht007) }
    }
    private func persist() throws { try store.write("ai-share-state", JSONEncoder().encode(accounts)) }
    private func accept(_ document: AIShareFormat.Document, secret: String, scope: String, epoch: UUID) throws {
        guard self.epoch == epoch, self.scope == scope else { throw CancellationError() }
        var state = accounts[scope] ?? State()
        for (field, value) in document.fields {
            let old = state.fields[field]
            let selected = AIShareFormat.winner(old, value)
            if selected == value && old != value {
                state.fields[field] = value; state.owned.remove(field)
                state.sources[field] = document.device + "에서 가져옴"
            }
        }
        state.secret = secret; accounts[scope] = state
        try persist(); try store.write("ai-share-secret", Data(secret.utf8)); try apply(state)
        checked = now()
    }
    private func notify(_ sources: [String: String]) {
        observers.removeAll { $0.value == nil }
        for observer in observers { observer.value?.reloadShared(sources: sources) }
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
    private func apply(_ state: State, clearMissing: Bool = false) throws {
        for field in AIShareFormat.fields {
            guard let record = state.fields[field] else { if clearMissing { try install(field, nil) }; continue }
            try install(field, record.removed ? nil : record.value)
        }
        notify(state.sources)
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
    private func exchange(_ remote: any AIShareRemote, scope: String, epoch: UUID) async throws {
        for _ in 0..<5 {
            try Task.checkCancellation()
            var secrets = try await remote.records(AIShareFormat.secretName)
            if secrets.isEmpty {
                guard state.owned.contains(where: { ["openai", "claude", "chatgpt"].contains($0) && state.fields[$0]?.removed == false }) else { checked = now(); return }
                let candidate = try state.secret ?? AIShareFormat.secret()
                let data = try AIShareFormat.bytes(AIValue.object(["version": .number(1), "secret": .string(candidate), "createdAt": .number(now())]))
                _ = try await remote.put(AIShareFormat.secretName, data: data, previous: nil)
                secrets = try await remote.records(AIShareFormat.secretName)
                if secrets.isEmpty { continue }
            }
            let candidates = try secrets.map { record -> String in
                let value = try AIShareFormat.parse(record.data)
                guard value["version"]?.number == 1, let time = value["createdAt"]?.number, AIShareFormat.validTime(time),
                      let secret = value["secret"]?.string, AIShareFormat.validSecret(secret) else { throw AIShareFormat.bad }; return secret
            }
            let selected = candidates[0], decryptors = candidates + (state.secret.map { [$0] } ?? [])
            let records = try await remote.records(AIShareFormat.connectionsName)
            var incoming: [String: AIShareFormat.Field] = [:], device = "Mac"
            for record in records {
                guard let document = decryptors.compactMap({ try? AIShareFormat.document(AIShareFormat.decrypt(record.data, secret: $0)) }).first else { throw AIShareFormat.bad }
                incoming = AIShareFormat.merge(incoming, document.fields); device = document.device
            }
            guard self.scope == scope, self.epoch == epoch else { throw CancellationError() }
            let current = state
            let owned = current.fields.filter { current.owned.contains($0.key) }
            let combined = AIShareFormat.merge(incoming, owned)
            let rekey = records.first.map { (try? AIShareFormat.decrypt($0.data, secret: selected)) == nil } ?? false
            if !combined.isEmpty && (combined != incoming || records.count > 1 || secrets.count > 1 || rekey) {
                let document = AIShareFormat.Document(device: "Mac", fields: combined)
                let encrypted = try AIShareFormat.encrypt(document.json(), secret: selected)
                guard try await remote.put(AIShareFormat.connectionsName, data: encrypted, previous: records.first?.file) else { continue }
                let confirmed = try await remote.records(AIShareFormat.connectionsName)
                guard let first = confirmed.first, let verified = try? AIShareFormat.document(AIShareFormat.decrypt(first.data, secret: selected)),
                      AIShareFormat.merge(verified.fields, combined) == verified.fields else { continue }
                guard confirmed.dropFirst().allSatisfy({ duplicate in records.contains { $0.file.id == duplicate.file.id && $0.file.version == duplicate.file.version && $0.data == duplicate.data } }) else { continue }
                let currentSecrets = try await remote.records(AIShareFormat.secretName)
                guard currentSecrets.map(\.file) == secrets.map(\.file) else { continue }
                try accept(verified, secret: selected, scope: scope, epoch: epoch)
                for duplicate in confirmed.dropFirst() { try await remote.delete(duplicate.file) }
            } else { try accept(.init(device: device, fields: incoming), secret: selected, scope: scope, epoch: epoch) }
            for duplicate in secrets.dropFirst() { try await remote.delete(duplicate.file) }
            return
        }
        throw ChatProblem(.cht008)
    }
}

extension ChatProvider {
    var sharedName: String { switch self { case .openAI: "OPENAI"; case .chatGPT: "CHATGPT"; case .claude: "CLAUDE"; case .compatible: "COMPATIBLE" } }
    static func sharedName(_ value: String) -> ChatProvider? { allCases.first { $0.sharedName == value } }
    var sharedField: String { switch self { case .openAI: "openai"; case .chatGPT: "chatgpt"; case .claude: "claude"; case .compatible: "compatible" } }
}
