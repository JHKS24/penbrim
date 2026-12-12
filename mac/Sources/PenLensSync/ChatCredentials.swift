import Foundation
import AppKit
import Observation
import Security

protocol ChatSecretStore: Sendable {
    var service: String { get }
    func read(_ account: String) -> Data?
    func write(_ account: String, _ data: Data) throws
    func remove(_ account: String) throws
}
extension Keychain: ChatSecretStore {
    func remove(_ account: String) throws {
        do { try erase(account) } catch { throw ChatProblem("이 맥에서 연결을 지우지 못했어요.") }
    }
}

@MainActor @Observable public final class ChatCredentials: CustomStringConvertible, CustomDebugStringConvertible {
    public private(set) var chatGPTAccount: String?
    public private(set) var isSigningIn = false
    public private(set) var signOutNotice: String?
    public private(set) var needsSignInAgain = false
    @ObservationIgnored private let keychain: any ChatSecretStore
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private let oauth: ChatOAuth
    @ObservationIgnored private var tokens: ChatGPTTokens?
    @ObservationIgnored private var signing: Task<ChatGPTTokens, Error>?
    @ObservationIgnored private var refreshing: Task<ChatGPTTokens, Error>?
    @ObservationIgnored private var sharedRefresh: Task<Void, Never>?
    @ObservationIgnored private var generation = UUID()
    @ObservationIgnored private var signingID = UUID()
    private var revisions: [ChatProvider: String] = [:]
    @ObservationIgnored weak var sharing: AISharing?
    private var sharedSources: [String: String] = [:]
    private var observedSecrets: [ChatProvider: Data] = [:]
    var settingsRevision = 0
    nonisolated public var description: String { "ChatCredentials" }
    nonisolated public var debugDescription: String { description }

    public init(service: String = "kr.penlens.mac", defaults: UserDefaults = .standard) {
        self.keychain = Keychain(service: service); self.defaults = defaults; self.oauth = ChatOAuth(http: .shared)
        load()
        if service == "kr.penlens.mac" { AISharing.shared.register(self) }
    }
    init(store: any ChatSecretStore, defaults: UserDefaults, http: ChatHTTP) {
        self.keychain = store; self.defaults = defaults; self.oauth = ChatOAuth(http: http); load()
    }
    private func load() {
        if let data = keychain.read("chatgpt-tokens"), let value = try? JSONDecoder().decode(ChatGPTTokens.self, from: data), value.valid {
            tokens = value; chatGPTAccount = value.email ?? "ChatGPT 플랜"
            needsSignInAgain = defaults.bool(forKey: Self.signInAgainKey)
        }
        for provider in ChatProvider.allCases {
            revisions[provider] = defaults.string(forKey: revisionKey(provider)) ?? UUID().uuidString
            if provider != .compatible { observedSecrets[provider] = keychain.read(provider == .chatGPT ? "chatgpt-tokens" : account(provider)) }
        }
    }
    public func setKey(_ key: String, for provider: ChatProvider) throws {
        guard provider != .chatGPT else { throw ChatProblem("ChatGPT는 브라우저에서 로그인해 주세요.") }
        guard provider != .compatible else { throw ChatProblem("다른 API는 연결마다 키를 넣어 주세요.") }
        let trimmed = key.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (8...600).contains(trimmed.utf16.count), trimmed.unicodeScalars.allSatisfy({ !CharacterSet.whitespacesAndNewlines.contains($0) && !CharacterSet.controlCharacters.contains($0) }) else {
            throw ChatProblem("유효한 API 키를 입력해 주세요.")
        }
        let account = account(provider)
        let data = Data(trimmed.utf8)
        guard keychain.read(account) != data else { return }
        do { try keychain.write(account, data) } catch { throw ChatProblem("이 맥에 저장하지 못했어요.") }
        changed(provider)
        try sharedChanged(provider.sharedField)
    }
    public func clearKey(for provider: ChatProvider) throws {
        if provider == .chatGPT { signOut(); return }
        if provider == .compatible { for api in otherAPIs { try removeOther(api.id) }; return }
        try delete(account(provider)); changed(provider); try sharedChanged(provider.sharedField)
    }
    public func hasKey(for provider: ChatProvider) -> Bool {
        _ = revisions[provider]
        if provider == .chatGPT { return tokens != nil }
        if provider == .compatible { return !OtherAPIs.all(defaults).isEmpty }
        return keychain.read(account(provider)).map { !$0.isEmpty } ?? false
    }
    public func signIn(switching: Bool = false) async throws {
        cancelSignIn()
        let id = UUID(); signingID = id
        let old = tokens
        let previous = switching ? nil : old
        let host = previous?.host ?? defaults.string(forKey: "ai-chatgpt-host") ?? "urn:uuid:" + UUID().uuidString.lowercased()
        guard host.chatMatches("urn:uuid:[a-fA-F0-9-]{36}") else { throw ChatProblem("ChatGPT 연결의 기기 식별자가 올바르지 않아요.") }
        defaults.set(host, forKey: "ai-chatgpt-host")
        let task = Task { [oauth] in
            let state = try ChatOAuth.random(), nonce = try ChatOAuth.random(), verifier = try ChatOAuth.random()
            let receiver = try await ChatLoopback.start(state: state)
            defer { receiver.cancel() }
            let attempt = ChatOAuth.Attempt(host: host, previous: previous, state: state, nonce: nonce, verifier: verifier,
                                            redirect: "http://127.0.0.1:\(receiver.port)/auth/callback")
            try Task.checkCancellation()
            guard NSWorkspace.shared.open(attempt.authorizationURL) else { throw ChatProblem("로그인할 브라우저를 열지 못했어요.") }
            let callback = try await receiver.wait()
            try Task.checkCancellation()
            return try await oauth.complete(attempt, callback: callback)
        }
        signing = task; isSigningIn = true
        defer { if signingID == id { signing = nil; isSigningIn = false } }
        do {
            let value = try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
            try Task.checkCancellation()
            guard signingID == id else { throw CancellationError() }
            try save(value)
            generation = UUID(); refreshing?.cancel(); refreshing = nil; changed(.chatGPT)
            if switching, let old, old.subject != value.subject {
                Task { [oauth] in try? await oauth.revoke(old) }
            }
        } catch is CancellationError { throw CancellationError() }
        catch let error as ChatProblem { throw error }
        catch { throw ChatProblem("ChatGPT 로그인에 실패했어요.") }
    }
    public func cancelSignIn() { signing?.cancel(); signing = nil; isSigningIn = false; signingID = UUID() }
    public func signOut() {
        cancelSignIn(); generation = UUID(); refreshing?.cancel(); refreshing = nil
        let previous = tokens
        do { try delete("chatgpt-tokens") }
        catch { signOutNotice = "이 맥에서 ChatGPT 연결을 지우지 못했어요."; return }
        tokens = nil; chatGPTAccount = nil; signOutNotice = nil; markSignInAgain(false); changed(.chatGPT)
        do { try sharedChanged("chatgpt") } catch { signOutNotice = "연결 해제를 다른 기기에 보내지 못했어요. Drive 연결을 확인해 주세요." }
        if let previous {
            Task { [oauth] in
                do { try await oauth.revoke(previous) }
                catch { signOutNotice = "이 Mac에서 연결을 지웠어요. ChatGPT 설정에서 연결 해제도 확인해 주세요." }
            }
        }
    }
    func authorization(for provider: ChatProvider) async throws -> String {
        try await refreshSharedForQuestion(provider: provider)
        if provider == .compatible { return "" }
        if provider != .chatGPT {
            guard let data = keychain.read(account(provider)), let key = String(data: data, encoding: .utf8), !key.isEmpty else { throw ChatProblem("먼저 API 키를 저장해 주세요.") }
            return key
        }
        guard let current = tokens else { throw ChatProblem("먼저 ChatGPT에 로그인해 주세요.") }
        if current.expires.timeIntervalSinceNow > 60 { return current.access }
        let id = generation
        if refreshing == nil {
            refreshing = Task { [oauth] in
                do { return try await oauth.refresh(current) }
                catch let error as ChatProblem where ["invalid_grant", "chatgpt.unauthorized"].contains(error.code ?? "") {
                    try await sharing?.synchronize()
                    guard let latest = tokens, latest.refresh != current.refresh, latest.subject == current.subject else {
                        throw ChatProblem(Self.signInAgain)
                    }
                    do { return try await oauth.refresh(latest) }
                    catch { throw ChatProblem(Self.signInAgain) }
                }
            }
        }
        let task = refreshing!
        do {
            let value = try await task.value
            guard generation == id else { throw CancellationError() }
            if tokens?.access != value.access { try save(value) }
            refreshing = nil
            try await sharing?.synchronize()
            guard generation == id else { throw CancellationError() }
            return tokens?.access ?? value.access
        } catch {
            if generation == id { refreshing = nil }
            if generation == id, current.expires > Date(), !(error is CancellationError) { return current.access }
            if generation == id, (error as? ChatProblem)?.message == Self.signInAgain { markSignInAgain(true) }
            throw error
        }
    }
    func revision(for provider: ChatProvider) -> String { revisions[provider] ?? "" }

    public var otherAPIs: [OtherAPI] { _ = revisions[.compatible]; return OtherAPIs.all(defaults) }
    public func hasOtherKey(_ id: String) -> Bool { _ = revisions[.compatible]; return keychain.read("other-key-" + id).map { !$0.isEmpty } ?? false }
    public func saveOther(_ api: OtherAPI, key: String?) throws {
        guard OtherAPIs.validID(api.id) else { throw ChatProblem("연결을 다시 만들어 주세요.") }
        let name = api.name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty else { throw ChatProblem("연결 이름을 적어 주세요.") }
        var saved = api; saved.name = String(name.prefix(40)); saved.baseURL = try OtherAPIs.address(api.baseURL)
        if let key {
            let trimmed = key.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty {
                guard (8...600).contains(trimmed.utf16.count), trimmed.unicodeScalars.allSatisfy({ !CharacterSet.whitespacesAndNewlines.contains($0) && !CharacterSet.controlCharacters.contains($0) }) else {
                    throw ChatProblem("API 키를 공백 없이 넣어 주세요.")
                }
                do { try keychain.write("other-key-" + api.id, Data(trimmed.utf8)) } catch { throw ChatProblem("이 맥에 저장하지 못했어요.") }
            }
        } else { try? keychain.remove("other-key-" + api.id) }
        let list = OtherAPIs.all(defaults)
        OtherAPIs.store(list.contains { $0.id == api.id } ? list.map { $0.id == api.id ? saved : $0 } : list + [saved], defaults)
        changed(.compatible)
    }
    public func removeOther(_ id: String) throws {
        try? keychain.remove("other-key-" + id)
        OtherAPIs.store(OtherAPIs.all(defaults).filter { $0.id != id }, defaults)
        changed(.compatible)
    }
    func otherKey(_ id: String) -> String { keychain.read("other-key-" + id).flatMap { String(data: $0, encoding: .utf8) } ?? "" }
    private func account(_ provider: ChatProvider) -> String { provider == .openAI ? "openai-key" : "claude-key" }
    private func save(_ value: ChatGPTTokens) throws {
        do { try keychain.write("chatgpt-tokens", JSONEncoder().encode(value)) }
        catch { throw ChatProblem("이 맥에 ChatGPT 연결을 저장하지 못했어요.") }
        tokens = value; chatGPTAccount = value.email ?? "ChatGPT 플랜"; signOutNotice = nil; markSignInAgain(false)
        try sharedChanged("chatgpt")
    }
    static let signInAgain = "ChatGPT에 다시 로그인해 주세요."
    private static let signInAgainKey = "ai-chatgpt-sign-in-again"
    private func markSignInAgain(_ value: Bool) {
        guard needsSignInAgain != value else { return }
        needsSignInAgain = value; defaults.set(value, forKey: Self.signInAgainKey)
    }
    private func delete(_ account: String) throws {
        try keychain.remove(account)
    }
    private func revisionKey(_ provider: ChatProvider) -> String { "ai-credential-revision-\(keychain.service)-\(provider.rawValue)" }
    private func changed(_ provider: ChatProvider) {
        let value = UUID().uuidString; revisions[provider] = value; defaults.set(value, forKey: revisionKey(provider))
    }
    public func source(for provider: ChatProvider) -> String? { sharedSources[provider.sharedField] }
    func sharedChanged(_ field: String) throws { try sharing?.changed(field) }
    func refreshShared() async throws { try await sharing?.refreshIfStale() }
    func refreshSharedForQuestion(provider: ChatProvider) async throws {
        try Task.checkCancellation()
        let usable = provider == .chatGPT ? (tokens?.expires.timeIntervalSinceNow ?? 0) > 60 : hasKey(for: provider)
        guard usable else { try await refreshShared(); return }
        guard sharedRefresh == nil else { return }
        sharedRefresh = Task { [weak self] in
            guard let self else { return }
            defer { self.sharedRefresh = nil }
            try? await self.refreshShared()
        }
    }
    func reloadShared(sources: [String: String]) {
        for provider in ChatProvider.allCases where provider != .compatible {
            let data = keychain.read(provider == .chatGPT ? "chatgpt-tokens" : account(provider))
            if data != observedSecrets[provider] { observedSecrets[provider] = data; changed(provider) }
        }
        let latest = keychain.read("chatgpt-tokens").flatMap { try? JSONDecoder().decode(ChatGPTTokens.self, from: $0) }
        if latest?.subject != tokens?.subject || latest?.client != tokens?.client {
            generation = UUID(); refreshing?.cancel(); refreshing = nil
        }
        if latest?.refresh != tokens?.refresh { markSignInAgain(false) }
        tokens = latest; chatGPTAccount = latest.map { $0.email ?? "ChatGPT 플랜" }
        sharedSources = sources; settingsRevision += 1
    }
}
