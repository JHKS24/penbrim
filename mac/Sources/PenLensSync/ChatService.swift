import Foundation
import ImageIO

@MainActor public final class ChatService {
    public let credentials: ChatCredentials
    public let models: ChatModels
    public let conversations: ChatConversations
    public var keepOnOpenAI: Bool {
        get { _ = credentials.settingsRevision; return defaults.bool(forKey: "ai-openai-keep-on-server") }
        set { defaults.set(newValue, forKey: "ai-openai-keep-on-server"); try? credentials.sharedChanged("openaiStore") }
    }
    public var aiCache: Bool {
        get { !defaults.bool(forKey: "ai-cache-off") }
        set { defaults.set(!newValue, forKey: "ai-cache-off") }
    }
    private let defaults: UserDefaults
    private let http: ChatHTTP
    public init(credentials: ChatCredentials, models: ChatModels, conversations: ChatConversations, defaults: UserDefaults = .standard) {
        self.credentials = credentials; self.models = models; self.conversations = conversations; self.defaults = defaults; self.http = .shared
        installForget()
    }
    init(credentials: ChatCredentials, models: ChatModels, conversations: ChatConversations, defaults: UserDefaults, http: ChatHTTP) {
        self.credentials = credentials; self.models = models; self.conversations = conversations; self.defaults = defaults; self.http = http; installForget()
    }
    public func ask(_ request: ChatAsk) -> AsyncThrowingStream<ChatEvent, Error> {
        AsyncThrowingStream { continuation in
            let task = Task {
                var request = request
                let pendingKey = request.space + "\u{0}" + request.conversationId
                guard conversations.pending.insert(pendingKey).inserted else {
                    let problem = ChatProblem("앞 질문의 답을 기다리는 중이에요.")
                    do {
                        if request.acceptedID != nil { try finishPreparation(request, error: problem) }
                        continuation.finish(throwing: problem)
                    } catch { continuation.finish(throwing: error) }
                    return
                }
                defer { conversations.pending.remove(pendingKey) }
                let turnID = request.acceptedID ?? UUID().uuidString
                var turn: ChatTurn?
                var checkpoint: Task<Void, Never>?
                defer { checkpoint?.cancel() }
                do {
                    guard !request.question.chatBlank else { throw ChatProblem("물어볼 말을 써 주세요.") }
                    let space = conversations.read(request.space)
                    guard space.conversations.contains(where: { $0.id == request.conversationId }) else { throw ChatProblem("대화를 찾지 못했어요.") }
                    if request.acceptedID == nil { try accept(request, id: turnID) }
                    turn = conversations.read(request.space).conversations.first { $0.id == request.conversationId }?.turns.first { $0.id == turnID }
                    guard ChatCapabilities.validChoice(request.provider, request.model) else { throw ChatProblem("설정에서 모델 목록을 불러오고 모델을 골라 주세요.") }
                    let previousModel = models.defaultModel(for: request.provider)
                    let previousEffort = models.effort(for: request.provider)
                    do { try await credentials.refreshShared() } catch is CancellationError { throw CancellationError() } catch {}
                    if request.model == previousModel {
                        let selected = models.defaultModel(for: request.provider)
                        if selected != previousModel { request.model = selected; request.effort = models.effort(for: request.provider) }
                        else if request.effort == previousEffort { request.effort = models.effort(for: request.provider) }
                    }
                    let all = request.includeHistory ? space.history(for: request.conversationId, replyTo: request.replyTo, revisionOf: request.revisionOf) : []
                    let history = request.again.map { Array(all.prefix(max(0, $0))) } ?? all
                    let memos = request.includeHistory ? space.memos : ""
                    turn?.by = request.by.isEmpty ? "\(request.provider.label): \(request.model)" : request.by
                    var key = try await credentials.authorization(for: request.provider)
                    var base: String?
                    if request.provider == .compatible, let (id, _) = OtherAPIs.split(request.model) {
                        guard let api = credentials.otherAPIs.first(where: { $0.id == id }) else { throw ChatProblem("그 연결이 지워졌어요. 모델을 다시 골라 주세요.") }
                        key = credentials.otherKey(id); base = api.baseURL
                    }
                    let metadata = models.metadata(request.provider, request.model)
                    let keep = keepOnOpenAI && request.provider == .openAI
                    let cache = aiCache
                    if cache, let fresh = request.pdf {
                        request.pdf = ChatKeptPDF.pick(fresh: fresh, key: ChatRequestBuilder.cacheKey(space: request.space, conversation: request.conversationId),
                                                       continuing: !history.isEmpty)
                    }
                    let result = try await ChatRun.execute(request, history: history, memos: memos, metadata: metadata,
                                                           keep: keep, cache: cache, key: key, base: base, http: http) { event in
                        if case .text(let part) = event {
                            let first = turn?.answer.isEmpty == true
                            turn?.answer += part
                            if first, let turn {
                                try self.conversations.save(turn, in: request.space, thread: request.conversationId, publish: false)
                            } else if checkpoint == nil {
                                checkpoint = Task { @MainActor in
                                    try? await Task.sleep(for: .milliseconds(500))
                                    guard !Task.isCancelled, let turn else { return }
                                    checkpoint = nil
                                    do { try self.conversations.save(turn, in: request.space, thread: request.conversationId, publish: false) }
                                    catch { continuation.finish(throwing: error) }
                                }
                            }
                        }
                        continuation.yield(event)
                    }
                    if var turn {
                        turn.answer = result.answer
                        turn.context = result.context
                        turn.chain = result.chain
                        turn.pdf = result.chain.isEmpty ? "" : result.digest
                        turn.status = result.interrupted ? .interrupted : .complete
                        turn.usage = result.usage
                        turn.locallyPending = nil
                        try conversations.save(turn, in: request.space, thread: request.conversationId)
                    }
                    continuation.yield(.done(answer: result.answer)); continuation.finish()
                } catch {
                    let cancelled = Task.isCancelled || error is CancellationError || (error as? URLError)?.code == .cancelled
                    let problem = error as? ChatProblem ?? ChatProblem("제공자에 연결하지 못했어요. 네트워크를 확인해 주세요.")
                    if var turn {
                        turn.status = cancelled || problem.code == "response.incomplete" ? .interrupted : .failed
                        turn.error = cancelled ? nil : problem.message
                        turn.locallyPending = nil
                        do { try conversations.save(turn, in: request.space, thread: request.conversationId) }
                        catch { continuation.finish(throwing: error); return }
                    }
                    continuation.finish(throwing: cancelled ? CancellationError() : problem)
                }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }
    public func accept(_ request: ChatAsk, id: String) throws {
        guard request.question.utf16.count <= ChatAsk.questionLimit else {
            throw ChatProblem("질문은 16,000자까지 보낼 수 있어요. 질문이나 선택한 글을 줄여 주세요.", code: "question_too_long")
        }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        var turn = ChatTurn(question: request.question, answer: "",
                            context: request.sentContext,
                            id: id, by: request.by.isEmpty ? "\(request.provider.label): \(request.model)" : request.by, order: now,
                            pageSlot: request.pageSlot, createdAt: now, status: .pending, replyTo: request.replyTo, revisionOf: request.revisionOf, sourceNoteID: request.sourceNoteID)
        turn.locallyPending = true
        try conversations.append(turn, to: request.conversationId, in: request.space)
    }

    public func compact(space: String, thread: String, provider: ChatProvider, model: String, effort: String?, by: String) async throws -> String {
        let value = conversations.read(space)
        let chat = value.conversations.first { $0.id == thread }
        let turns = Array((chat?.turns ?? []).filter { !$0.answer.isEmpty && ($0.status == nil || $0.status == .complete) }.suffix(30))
        guard let chat, !turns.isEmpty else { throw ChatProblem("요약할 답이 아직 없어요.") }
        let sent = value.history(for: thread)
        do { try await credentials.refreshShared() } catch is CancellationError { throw CancellationError() } catch {}
        var key = try await credentials.authorization(for: provider)
        var base: String?
        if provider == .compatible, let (id, _) = OtherAPIs.split(model) {
            guard let api = credentials.otherAPIs.first(where: { $0.id == id }) else { throw ChatProblem("그 연결이 지워졌어요. 모델을 다시 골라 주세요.") }
            key = credentials.otherKey(id); base = api.baseURL
        }
        let history = !sent.isEmpty ? sent : turns.map { ChatTurn(question: $0.question.chatPrefix(ChatAsk.questionLimit), answer: $0.answer.chatPrefix(11000),
                                                                  context: $0.context.chatPrefix(4500)) }
        let body = try ChatRequestBuilder.body(provider: provider, model: model, effort: effort, question: ChatInstructions.compact, context: nil,
                                               history: history, cacheKey: ChatRequestBuilder.cacheKey(space: space, conversation: thread), cache: aiCache,
                                               metadata: models.metadata(provider, model))
        let data = try JSONSerialization.data(withJSONObject: body)
        let request = try provider == .compatible ? ChatHTTP.other(base: base ?? "", path: "/chat/completions", key: key, body: data)
            : ChatHTTP.request(provider: provider, path: provider == .claude ? "/messages" : "/responses", key: key, body: data)
        let reply = try await http.answer(request, provider: provider) { _ in }
        guard (200...299).contains(reply.status) else { throw ChatFailures.api(reply.status, body: reply.body, provider: provider, web: false, pdf: false, requestId: reply.requestId) }
        APIUsage.shared.record(provider, body: reply.body)
        let summary = try ChatResponse.answer(reply.body, provider: provider, web: false).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !summary.isEmpty else { throw ChatProblem("답을 받지 못했어요.") }
        let id = try conversations.new(in: space, name: String((chat.name.isEmpty || chat.name == "새 대화" ? (turns.first?.question ?? "") : chat.name).prefix(70)) + " 이어서")
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        try conversations.append(ChatTurn(question: "앞 대화를 요약해 줘.", answer: summary, id: UUID().uuidString, by: by, order: now, createdAt: now,
                                          status: .complete, usage: APIUsage.turn(provider, body: reply.body, model: model)), to: id, in: space)
        return id
    }

    public func suggest(provider: ChatProvider, model: String, effort: String?, picture: CGImage?, text: String?, quote: String?, recent: [String], language: String) async throws -> [String] {
        do { try await credentials.refreshShared() } catch is CancellationError { throw CancellationError() } catch {}
        var key = try await credentials.authorization(for: provider)
        var base: String?
        if provider == .compatible, let (id, _) = OtherAPIs.split(model) {
            guard let api = credentials.otherAPIs.first(where: { $0.id == id }) else { throw ChatProblem("그 연결이 지워졌어요. 모델을 다시 골라 주세요.") }
            key = credentials.otherKey(id); base = api.baseURL
        }
        let metadata = models.metadata(provider, model)
        let sees = picture != nil && (provider == .chatGPT ? ChatCapabilities.knownImage(provider, model) : metadata?.imageInput != false)
        let image = try sees ? picture.map { try ChatRequestBuilder.jpeg($0) } : nil
        let body = try ChatRequestBuilder.body(provider: provider, model: model, effort: effort,
            question: ChatSuggestions.material(quote: quote, text: text, recent: recent, picture: sees), context: nil,
            imageJPEG: image, cache: false, metadata: metadata, instructionOverride: ChatSuggestions.instruction(language: language))
        let data = try JSONSerialization.data(withJSONObject: body)
        let request = try provider == .compatible ? ChatHTTP.other(base: base ?? "", path: "/chat/completions", key: key, body: data)
            : ChatHTTP.request(provider: provider, path: provider == .claude ? "/messages" : "/responses", key: key, body: data)
        let reply = try await http.answer(request, provider: provider) { _ in }
        guard (200...299).contains(reply.status) else { throw ChatFailures.api(reply.status, body: reply.body, provider: provider, web: false, pdf: false, requestId: reply.requestId) }
        APIUsage.shared.record(provider, body: reply.body)
        let questions = ChatSuggestions.parse(try ChatResponse.answer(reply.body, provider: provider, web: false))
        guard !questions.isEmpty else { throw ChatProblem("추천 질문을 받지 못했어요.") }
        return questions
    }

    public func finishPreparation(_ request: ChatAsk, error: Error) throws {
        guard var turn = conversations.read(request.space).conversations.first(where: { $0.id == request.conversationId })?.turns
            .first(where: { $0.id == request.acceptedID }) else { return }
        turn.status = error is CancellationError ? .interrupted : .failed
        turn.error = error is CancellationError ? nil : error.localizedDescription
        turn.locallyPending = nil
        try conversations.save(turn, in: request.space, thread: request.conversationId)
    }
    private func installForget() {
        conversations.onForget = { [weak self] ids in
            guard let self else { return }
            Task {
                guard self.credentials.hasKey(for: .openAI), let key = try? await self.credentials.authorization(for: .openAI) else { return }
                for id in Set(ids) where id.chatMatches("[A-Za-z0-9_-]{1,200}") {
                    guard var request = try? ChatHTTP.request(provider: .openAI, path: "/responses/" + ChatModels.encode(id), key: key) else { continue }
                    request.httpMethod = "DELETE"; _ = try? await self.http.json(request)
                }
            }
        }
    }
}

private enum ChatRun {
    struct Result: Sendable { let answer: String; let context: String; let chain: String; let digest: String; let interrupted: Bool; let usage: ChatUsage? }

    static func attachments(_ list: [ChatAttachment]) throws -> (pictures: [String], files: [(name: String, data: Data)], texts: [(name: String, text: String)]) {
        func read(_ item: ChatAttachment, limit: Int) throws -> Data {
            let size = (try? item.url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
            guard size <= limit else { throw ChatProblem("\(item.name): \(limit / (1024 * 1024))MB보다 커서 보낼 수 없어요.") }
            guard let data = try? Data(contentsOf: item.url, options: .mappedIfSafe), !data.isEmpty else {
                throw ChatProblem("\(item.name): 파일을 읽지 못했어요. 다시 붙여 주세요.")
            }
            return data
        }
        var pictures: [String] = [], files: [(name: String, data: Data)] = [], texts: [(name: String, text: String)] = []
        for item in list {
            switch item.kind {
            case .picture:
                let data = try read(item, limit: 40 * 1024 * 1024)
                guard let source = CGImageSourceCreateWithData(data as CFData, nil),
                      let image = CGImageSourceCreateImageAtIndex(source, 0, [kCGImageSourceShouldCache: false] as CFDictionary) else {
                    throw ChatProblem("\(item.name): 사진을 읽지 못했어요.")
                }
                pictures.append(try ChatRequestBuilder.jpeg(image, edge: Double(ChatLimits.pictureEdge)))
            case .pdf:
                files.append((item.name, try read(item, limit: 30 * 1024 * 1024)))
            case .text:
                let data = try read(item, limit: 2 * 1024 * 1024)
                guard let text = String(data: data, encoding: .utf8) else { throw ChatProblem("\(item.name): UTF-8 텍스트가 아니라서 보낼 수 없어요.") }
                texts.append((item.name, String(text.prefix(ChatLimits.textCharacters))))
            }
        }
        return (pictures, files, texts)
    }
    static func execute(_ ask: ChatAsk, history: [ChatTurn], memos: String, metadata: ChatModel?, keep: Bool, cache: Bool = true, key: String, base: String? = nil,
                        http: ChatHTTP, emit: @MainActor @Sendable (ChatEvent) throws -> Void) async throws -> Result {
        try Task.checkCancellation()
        let context = ask.sentContext
        let image = try ask.image.map { try ChatRequestBuilder.jpeg($0.image) }
        let attached = try attachments(ask.attachments)
        if ask.pdf != nil && ask.provider == .compatible { try await emit(.notice("다른 API로는 노트 PDF를 보내지 않아요. 화면과 노트 글은 같이 가요.")) }
        let document = try ask.pdf.flatMap { ask.provider == .compatible ? nil : try ChatPDF.load($0, provider: ask.provider) }
        let pdf = document?.0
        if let skipped = document?.1 { try await emit(.notice(skipped)) }
        let digest = pdf?.digest ?? ""
        let last = history.last
        let previous = keep && last?.pdf == digest && !(last?.chain.isEmpty ?? true) ? last?.chain : nil
        func send(_ previous: String?) async throws -> ChatHTTPReply {
            let body = try ChatRequestBuilder.body(provider: ask.provider, model: ask.model, effort: ask.effort, question: ask.question,
                context: context, memos: memos, imageJPEG: image, history: history, pdf: pdf, web: ask.web,
                cacheKey: ChatRequestBuilder.cacheKey(space: ask.space, conversation: ask.conversationId), cache: cache, keep: keep, previous: previous, metadata: metadata,
                pictures: attached.pictures, files: attached.files, texts: attached.texts)
            let data = try JSONSerialization.data(withJSONObject: body)
            let request = try ask.provider == .compatible ? ChatHTTP.other(base: base ?? "", path: "/chat/completions", key: key, body: data)
                : ChatHTTP.request(provider: ask.provider, path: ask.provider == .claude ? "/messages" : "/responses", key: key, body: data)
            return try await http.answer(request, provider: ask.provider) { try await emit(.text($0)) }
        }
        var reply = try await send(previous)
        let error = reply.body["error"] as? [String: Any] ?? [:]
        if previous != nil, [400, 404].contains(reply.status), error["param"] as? String == "previous_response_id" || (error["code"] as? String ?? "").contains("previous_response") {
            reply = try await send(nil)
        }
        guard (200...299).contains(reply.status) else { throw ChatFailures.api(reply.status, body: reply.body, provider: ask.provider, web: ask.web, pdf: pdf != nil && previous == nil, requestId: reply.requestId) }
        APIUsage.shared.record(ask.provider, body: reply.body)
        let answer = try ChatResponse.answer(reply.body, provider: ask.provider, web: ask.web)
        if !reply.streamed { try await emit(.text(answer)) }
        let chain = keep ? (reply.body["id"] as? String).flatMap { $0.chatMatches("[A-Za-z0-9_-]{1,200}") ? $0 : nil } ?? "" : ""
        let interrupted = reply.body["status"] as? String == "incomplete" ||
            ["max_tokens", "pause_turn"].contains(reply.body["stop_reason"] as? String ?? "")
        return Result(answer: answer, context: context, chain: interrupted ? "" : chain, digest: digest, interrupted: interrupted,
                      usage: APIUsage.turn(ask.provider, body: reply.body, model: ask.model))
    }
}
