import Foundation
import ImageIO

public enum OpenAIKeepLength: String, Codable, Sendable { case days30, untilDeleted }

@MainActor public final class ChatService {
    public let credentials: ChatCredentials
    public let models: ChatModels
    public let conversations: ChatConversations
    public var keepOnOpenAI: Bool {
        get { _ = credentials.settingsRevision; return defaults.bool(forKey: "ai-openai-keep-on-server") }
        set { defaults.set(newValue, forKey: "ai-openai-keep-on-server"); try? credentials.sharedChanged("openaiStore") }
    }
    public var openAIKeepLength: OpenAIKeepLength {
        get { _ = credentials.settingsRevision; return OpenAIKeepLength(rawValue: defaults.string(forKey: "ai-openai-keep-length") ?? "days30") ?? .days30 }
        set { defaults.set(newValue.rawValue, forKey: "ai-openai-keep-length"); try? credentials.sharedChanged("openaiKeepLength") }
    }
    public var aiCache: Bool {
        get { !defaults.bool(forKey: "ai-cache-off") }
        set { defaults.set(!newValue, forKey: "ai-cache-off") }
    }
    public var nameLanguage: () -> String = { "Korean" }
    public var pdfCacheDirectory: URL = ChatKeptPDF.folder
    private let defaults: UserDefaults
    private let http: ChatHTTP
    private var deletionObserver: NSObjectProtocol?
    private var deletingConversations = false
    private var archiveTask: Task<Void, Never>?
    public private(set) var archivalIssue: String?
    var archiveQueue: OpenAIArchiveQueue { OpenAIArchiveQueue(directory: conversations.directory.appending(path: "OpenAIArchives")) }
    public init(credentials: ChatCredentials, models: ChatModels, conversations: ChatConversations, defaults: UserDefaults = .standard) {
        self.credentials = credentials; self.models = models; self.conversations = conversations; self.defaults = defaults; self.http = .shared
        installForget(); installConversationDeletions()
    }
    init(credentials: ChatCredentials, models: ChatModels, conversations: ChatConversations, defaults: UserDefaults, http: ChatHTTP) {
        self.credentials = credentials; self.models = models; self.conversations = conversations; self.defaults = defaults; self.http = http; installForget(); installConversationDeletions()
    }
    public func reusableNotePDF(for request: ChatAsk) async -> URL? {
        guard aiCache, request.provider != .compatible, request.includeHistory else { return nil }
        let continuing = !conversations.read(request.space).history(for: request.conversationId, replyTo: request.replyTo,
            revisionOf: request.revisionOf, before: request.again, window: request.contextWindow).isEmpty
        let page = request.pageSlot.flatMap { slot in request.pdfPageOrder?.firstIndex(of: slot) ?? slot } ?? 0
        let key = ChatRequestBuilder.cacheKey(space: request.space, conversation: request.conversationId)
        let folder = request.pdfCacheDirectory ?? pdfCacheDirectory
        return await Task.detached {
            ChatPDF.reusableURL(provider: request.provider, page: page, window: request.contextWindow,
                                cacheKey: key, continuing: continuing, folder: folder)
        }.value
    }
    public func ask(_ request: ChatAsk) -> AsyncThrowingStream<ChatEvent, Error> {
        AsyncThrowingStream { continuation in
            let task = Task {
                var request = request
                request.space = ChatConversations.normalizedSpace(request.space)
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
                let turnID = request.acceptedID ?? request.tutorSessionID ?? UUID().uuidString
                var turn: ChatTurn?
                var rawAnswer = ""
                var nextCheckpoint = ContinuousClock.now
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
                    do { try await credentials.refreshSharedForQuestion(provider: request.provider) } catch is CancellationError { throw CancellationError() } catch {}
                    if request.model == previousModel {
                        let selected = models.defaultModel(for: request.provider)
                        if selected != previousModel { request.model = selected; request.effort = models.effort(for: request.provider) }
                        else if request.effort == previousEffort { request.effort = models.effort(for: request.provider) }
                    }
                    let all = request.includeHistory ? space.history(for: request.conversationId, replyTo: request.replyTo, revisionOf: request.revisionOf, before: request.again, window: request.contextWindow) : []
                    let history = all
                    let memos = [request.includeHistory ? space.memos : "", request.tutorMemory].filter { !$0.isEmpty }.joined(separator: "\n\n")
                    if request.isTutor {
                        let log = request.tutorLog ?? conversations.tutorLog(request.sourceNoteID ?? request.space)
                        let earlier = log.keep == true ? TutorLogStore.contextFor(log, slot: request.pageSlot ?? 0,
                            excludingSessionIDs: Set(history.compactMap(\.tutorSessionID))) : ""
                        if !earlier.isEmpty {
                            let base = request.recordedContext ?? ChatContext.assembled(noteText: request.noteText, imageLabel: request.image?.label)
                            request.recordedContext = base + "\n\nEarlier tutoring on this note:\n" + earlier
                        }
                    }
                    turn?.by = request.by.isEmpty ? "\(request.provider.label): \(request.model)" : request.by
                    var key = try await credentials.authorization(for: request.provider)
                    var base: String?
                    if request.provider == .compatible, let (id, _) = OtherAPIs.split(request.model) {
                        guard let api = credentials.otherAPIs.first(where: { $0.id == id }) else { throw ChatProblem("그 연결이 지워졌어요. 모델을 다시 골라 주세요.") }
                        key = credentials.otherKey(id); base = api.baseURL
                    }
                    let metadata = models.metadata(request.provider, request.model)
                    let transient = conversations.isHeldTutorTurn(turnID) || history.contains { conversations.isHeldTutorTurn($0.id) }
                    let keep = keepOnOpenAI && request.provider == .openAI && !transient
                    let durable = keep && openAIKeepLength == .untilDeleted
                    if request.provider == .openAI { Task { await self.retryOpenAIConversationDeletions() }; retryOpenAIArchives() }
                    let serverThread = durable ? conversations.read(request.space).conversations.first { $0.id == request.conversationId } : nil
                    let server = serverThread?.openaiConversation
                    let cache = aiCache
                    request.pdfPageOrder = request.pdfPageOrder ?? conversations.pageOrder(noteID: request.sourceNoteID ?? request.space)
                    request.pdfCacheDirectory = request.pdfCacheDirectory ?? pdfCacheDirectory
                    let attached = try await ChatPreparedAttachments.prepare(request.attachments)
                    if !attached.kept.isEmpty {
                        let files = await conversations.keepFiles(space: request.space, thread: request.conversationId, turnID: turnID, items: attached.kept)
                        turn?.files = files.isEmpty ? nil : files
                    }
                    try Task.checkCancellation()
                    let result = try await ChatRun.execute(request, attached: attached, history: history, memos: memos, metadata: metadata,
                                                           keep: keep, cache: cache, key: key, base: base, http: http,
                                                           untilDeleted: durable, conversation: server, material: serverThread?.openaiMaterial,
                                                           saveConversation: { id in try self.conversations.setOpenAIConversation(id, for: request.conversationId, in: request.space) }) { event in
                        if case .text(let part) = event {
                            rawAnswer += part
                            turn?.answer = request.isTutor ? TutorScript.plain(rawAnswer, finished: false) : rawAnswer
                            if let turn {
                                try self.conversations.save(turn, in: request.space, thread: request.conversationId, publish: false, persist: false)
                            }
                            if checkpoint == nil, ContinuousClock.now >= nextCheckpoint {
                                try self.conversations.checkpoint(request.space)
                                nextCheckpoint = .now + .milliseconds(750)
                            } else if checkpoint == nil {
                                checkpoint = Task { @MainActor in
                                    try? await Task.sleep(until: nextCheckpoint, clock: .continuous)
                                    guard !Task.isCancelled else { return }
                                    checkpoint = nil
                                    nextCheckpoint = .now + .milliseconds(750)
                                    do { try self.conversations.checkpoint(request.space) }
                                    catch { continuation.finish(throwing: error) }
                                }
                            }
                        }
                        continuation.yield(event)
                    }
                    checkpoint?.cancel(); checkpoint = nil
                    if durable { try conversations.setOpenAIMaterial(result.material, for: request.conversationId, in: request.space) }
                    if var turn {
                        turn.answer = request.isTutor ? TutorScript.plain(result.answer) : result.answer
                        turn.context = request.isTutor ? "" : result.context
                        turn.chain = result.chain
                        turn.pdf = durable || !result.chain.isEmpty ? result.digest : ""
                        turn.status = result.interrupted ? .interrupted : .complete
                        turn.usage = result.usage
                        turn.locallyPending = nil
                        try conversations.save(turn, in: request.space, thread: request.conversationId)
                        nameAfterAnswer(space: request.space, thread: request.conversationId, completed: turnID,
                                        provider: request.provider, model: request.model)
                    }
                    if let server = result.conversation {
                        do {
                            try archiveQueue.enqueue(.init(id: String(Int64(Date().timeIntervalSince1970 * 1000)) + "-" + UUID().uuidString,
                                space: request.space, thread: request.conversationId, conversation: server,
                                question: request.question, context: result.context, answer: result.answer))
                        } catch { archivalIssue = "OpenAI 보관 재시도를 기록하지 못했어요. 답은 이 맥에 저장했어요." }
                    }
                    continuation.yield(.done(answer: result.answer)); continuation.finish()
                    if result.conversation != nil { retryOpenAIArchives() }
                } catch {
                    checkpoint?.cancel(); checkpoint = nil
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
                            context: request.isTutor ? "" : request.sentContext,
                            id: id, by: request.by.isEmpty ? "\(request.provider.label): \(request.model)" : request.by, order: now,
                            pageSlot: request.pageSlot, createdAt: now, status: .pending, replyTo: request.replyTo, revisionOf: request.revisionOf, sourceNoteID: request.sourceNoteID, tutorKind: request.tutorKind, tutorSessionID: request.tutorSessionID)
        turn.locallyPending = true
        let note = request.sourceNoteID ?? request.space
        let hold = request.isTutor && (request.tutorLog ?? conversations.tutorLog(note)).keep != true
        try conversations.append(turn, to: request.conversationId, in: request.space, holdFor: hold ? note : nil)
    }

    public func compact(space: String, thread: String, provider: ChatProvider, model: String, effort: String?, by: String, contextWindow: Int? = nil) async throws -> String {
        let value = conversations.read(space)
        let chat = value.conversations.first { $0.id == thread }
        let turns = Array((chat?.turns ?? []).filter { !$0.answer.isEmpty && ($0.status == nil || $0.status == .complete) })
        guard let chat, !turns.isEmpty else { throw ChatProblem("요약할 답이 아직 없어요.") }
        let sent = value.history(for: thread, window: contextWindow)
        do { try await credentials.refreshShared() } catch is CancellationError { throw CancellationError() } catch {}
        var key = try await credentials.authorization(for: provider)
        var base: String?
        if provider == .compatible, let (id, _) = OtherAPIs.split(model) {
            guard let api = credentials.otherAPIs.first(where: { $0.id == id }) else { throw ChatProblem("그 연결이 지워졌어요. 모델을 다시 골라 주세요.") }
            key = credentials.otherKey(id); base = api.baseURL
        }
        let history = !sent.isEmpty ? sent : ChatHistory.select(turns, window: contextWindow)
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

    @discardableResult
    func nameAfterAnswer(space: String, thread: String, completed: String, provider: ChatProvider, model: String) -> Task<Void, Never>? {
        guard let chat = conversations.read(space).conversations.first(where: { $0.id == thread }),
              let turn = ChatNaming.firstAnswer(chat, completed: completed, on: ChatNameSettings.enabled(in: defaults)) else { return nil }
        let choice = ChatNameSettings.choice(in: defaults)
        let selected: ChatProvider
        if let choice {
            guard let picked = ChatProvider(rawValue: choice.provider) else { return nil }
            selected = picked
        } else { selected = provider }
        let model = choice?.model ?? model
        let effort = ChatNaming.effort(picked: choice?.effort, levels: choice == nil ? models.efforts(for: selected, model: model) : [])
        let language = nameLanguage()
        return Task {
            do {
                let name = try await nameConversation(provider: selected, model: model, effort: effort,
                    question: turn.question, answer: turn.answer, language: language)
                try conversations.renameStock(thread, in: space, name: name)
            } catch {}
        }
    }

    public func nameConversation(provider: ChatProvider, model: String, effort: String?, question: String, answer: String, language: String) async throws -> String {
        do { try await credentials.refreshShared() } catch is CancellationError { throw CancellationError() } catch {}
        var key = try await credentials.authorization(for: provider)
        var base: String?
        if provider == .compatible, let (id, _) = OtherAPIs.split(model) {
            guard let api = credentials.otherAPIs.first(where: { $0.id == id }) else { throw ChatProblem("그 연결이 지워졌어요. 모델을 다시 골라 주세요.") }
            key = credentials.otherKey(id); base = api.baseURL
        }
        let body = try ChatRequestBuilder.body(provider: provider, model: model, effort: effort,
            question: ChatNaming.material(question: question, answer: answer), context: nil, cache: false,
            metadata: models.metadata(provider, model), instructionOverride: ChatNaming.instruction(language: language))
        let data = try JSONSerialization.data(withJSONObject: body)
        let request = try provider == .compatible ? ChatHTTP.other(base: base ?? "", path: "/chat/completions", key: key, body: data)
            : ChatHTTP.request(provider: provider, path: provider == .claude ? "/messages" : "/responses", key: key, body: data)
        let reply = try await http.answer(request, provider: provider) { _ in }
        guard (200...299).contains(reply.status) else { throw ChatFailures.api(reply.status, body: reply.body, provider: provider, web: false, pdf: false, requestId: reply.requestId) }
        APIUsage.shared.record(provider, body: reply.body)
        return try conversationName(ChatResponse.answer(reply.body, provider: provider, web: false))
    }

    public func tutor(_ input: ChatAsk, memos: String = "") -> AsyncThrowingStream<ChatEvent, Error> {
        var request = input
        request.tutorDirections = request.tutorDirections ?? TutorInstruction.text
        request.tutorKind = request.tutorKind ?? "ask"
        request.tutorSessionID = request.tutorSessionID ?? UUID().uuidString
        request.tutorMemory = [request.tutorMemory, memos].filter { !$0.isEmpty }.joined(separator: "\n\n")
        return ask(request)
    }

    public func tutorSees(provider: ChatProvider, model: String) -> Bool {
        provider == .chatGPT ? ChatCapabilities.knownImage(provider, model) : models.metadata(provider, model)?.imageInput != false
    }

    public static func tutorJPEG(_ image: CGImage) throws -> String { try ChatRequestBuilder.jpeg(image) }

    public func locate(provider: ChatProvider, model: String, effort: String?, pictureJpeg: String, area: String, said: String) async throws -> String {
        var key = try await credentials.authorization(for: provider)
        var base: String?
        if provider == .compatible, let (id, _) = OtherAPIs.split(model) {
            guard let api = credentials.otherAPIs.first(where: { $0.id == id }) else { throw ChatProblem("그 연결이 지워졌어요. 모델을 다시 골라 주세요.") }
            key = credentials.otherKey(id); base = api.baseURL
        }
        let body = try ChatRequestBuilder.body(provider: provider, model: model, effort: effort,
            question: "Tutor says: " + said.chatPrefix(600), context: nil, imageJPEG: pictureJpeg, cache: false,
            metadata: models.metadata(provider, model), instructionOverride: TutorInstruction.locate.replacingOccurrences(of: "{AREA}", with: area))
        let data = try JSONSerialization.data(withJSONObject: body)
        let request = try provider == .compatible ? ChatHTTP.other(base: base ?? "", path: "/chat/completions", key: key, body: data)
            : ChatHTTP.request(provider: provider, path: provider == .claude ? "/messages" : "/responses", key: key, body: data)
        let reply = try await http.answer(request, provider: provider) { _ in }
        guard (200...299).contains(reply.status) else { throw ChatFailures.api(reply.status, body: reply.body, provider: provider, web: false, pdf: false, requestId: reply.requestId) }
        return try ChatResponse.answer(reply.body, provider: provider, web: false)
    }

    public func finishPreparation(_ request: ChatAsk, error: Error) throws {
        guard var turn = conversations.read(request.space).conversations.first(where: { $0.id == request.conversationId })?.turns
            .first(where: { $0.id == request.acceptedID }) else { return }
        turn.status = error is CancellationError ? .interrupted : .failed
        turn.error = error is CancellationError ? nil : error.localizedDescription
        turn.locallyPending = nil
        try conversations.save(turn, in: request.space, thread: request.conversationId)
    }
    func retryOpenAIArchives() {
        guard archiveTask == nil, credentials.hasKey(for: .openAI) else { return }
        archiveTask = Task { [weak self] in
            guard let self else { return }
            defer { self.archiveTask = nil }
            guard let key = try? await self.credentials.authorization(for: .openAI) else { return }
            do {
                var deferred = Set<String>()
                while let entry = try self.archiveQueue.pending().first(where: { !deferred.contains($0.conversation) }) {
                    guard self.conversations.read(entry.space).conversations.contains(where: {
                        $0.id == entry.thread && $0.openaiConversation == entry.conversation
                    }) else { try self.archiveQueue.complete(entry); continue }
                    let kept: Bool
                    do {
                        kept = try await OpenAIConversations.archive(entry.conversation, question: entry.question,
                            context: entry.context, answer: entry.answer, key: key, http: self.http)
                    } catch {
                        deferred.insert(entry.conversation)
                        continue
                    }
                    if !kept, self.conversations.read(entry.space).conversations.contains(where: {
                        $0.id == entry.thread && $0.openaiConversation == entry.conversation
                    }) { try self.conversations.setOpenAIConversation(nil, for: entry.thread, in: entry.space) }
                    try self.archiveQueue.complete(entry)
                }
            } catch {  }
        }
    }
    func waitForArchives() async { await archiveTask?.value }
    private func installConversationDeletions() {
        deletionObserver = NotificationCenter.default.addObserver(forName: OpenAIConversationDeletions.changed, object: nil, queue: nil) { [weak self] notification in
            guard let path = notification.object as? String else { return }
            Task { @MainActor [weak self] in await self?.retryOpenAIConversationDeletions(queue: OpenAIConversationDeletions(file: URL(fileURLWithPath: path))) }
        }
        Task { [weak self] in self?.retryOpenAIArchives(); await self?.retryOpenAIConversationDeletions() }
    }
    public func retryOpenAIConversationDeletions() async { await retryOpenAIConversationDeletions(queue: conversations.openAIDeletions) }
    private func retryOpenAIConversationDeletions(queue: OpenAIConversationDeletions) async {
        guard !deletingConversations, (try? queue.pending().isEmpty) == false, credentials.hasKey(for: .openAI) else { return }
        deletingConversations = true
        defer { deletingConversations = false }
        guard let key = try? await credentials.authorization(for: .openAI) else { return }
        try? await queue.retry(key: key, http: http)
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
    struct Result: Sendable { let answer: String; let context: String; let chain: String; let digest: String; let material: String; let interrupted: Bool; let usage: ChatUsage?; let conversation: String? }

    static func execute(_ ask: ChatAsk, attached: ChatPreparedAttachments, history: [ChatTurn], memos: String, metadata: ChatModel?, keep: Bool, cache: Bool = true, key: String, base: String? = nil,
                        http: ChatHTTP, untilDeleted: Bool = false, conversation: String? = nil, material: String? = nil,
                        saveConversation: @MainActor (String?) throws -> Void = { _ in }, emit: @MainActor @Sendable (ChatEvent) throws -> Void) async throws -> Result {
        try Task.checkCancellation()
        var context = ask.sentContext
        let image = try ask.image.map { try ChatRequestBuilder.jpeg($0.image) }
        if ask.pdf != nil && ask.provider == .compatible {
            await ask.onPDFSelection?(ChatPDFSelection(kind: .none, firstPage: 0, lastPage: 0, totalPages: ask.pdfPageOrder?.count ?? 0, reason: "unsupported"))
            try await emit(.notice("다른 API로는 노트 PDF를 보내지 않아요. 화면과 노트 글은 같이 가요."))
        }
        let page = ask.pageSlot.flatMap { slot in ask.pdfPageOrder?.firstIndex(of: slot) ?? slot } ?? 0
        let document = try ask.pdf.flatMap { ask.provider == .compatible ? nil : try ChatPDF.prepare($0, provider: ask.provider,
            page: page, window: ask.contextWindow, cacheKey: cache ? ChatRequestBuilder.cacheKey(space: ask.space, conversation: ask.conversationId) : nil,
            continuing: !history.isEmpty, folder: ask.pdfCacheDirectory ?? ChatKeptPDF.folder) }
        let pdf = document?.pdf
        if let selection = document?.selection {
            await ask.onPDFSelection?(selection)
            if let line = selection.contextLine { context = line + "\n" + context }
        }
        if let skipped = document?.notice { try await emit(.notice(skipped)) }
        let digest = pdf?.digest ?? ""
        let pageDigest = untilDeleted ? DeltaFormat.hash(Data(context.utf8) + Data([0]) + Data((image ?? "").utf8)) : ""
        var server = conversation
        if untilDeleted && server == nil {
            server = try await OpenAIConversations.create(key: key, http: http)
            try await saveConversation(server)
        }
        func send() async throws -> ChatHTTPReply {
            let body = try ChatRequestBuilder.body(provider: ask.provider, model: ask.model, effort: ask.effort, question: ask.question,
                context: context, memos: memos, imageJPEG: image, history: history, pdf: pdf, web: ask.web,
                cacheKey: ChatRequestBuilder.cacheKey(space: ask.space, conversation: ask.conversationId), cache: cache, keep: keep,
                metadata: metadata,
                pictures: attached.pictures, files: attached.files, texts: attached.texts, tutorDirections: ask.tutorDirections)
            let data = try JSONSerialization.data(withJSONObject: body)
            let request = try ask.provider == .compatible ? ChatHTTP.other(base: base ?? "", path: "/chat/completions", key: key, body: data)
                : ChatHTTP.request(provider: ask.provider, path: ask.provider == .claude ? "/messages" : "/responses", key: key, body: data)
            return try await http.answer(request, provider: ask.provider) { try await emit(.text($0)) }
        }
        let reply = try await send()
        guard (200...299).contains(reply.status) else { throw ChatFailures.api(reply.status, body: reply.body, provider: ask.provider, web: ask.web, pdf: pdf != nil, requestId: reply.requestId) }
        APIUsage.shared.record(ask.provider, body: reply.body)
        let answer = try ChatResponse.answer(reply.body, provider: ask.provider, web: ask.web)
        if !reply.streamed { try await emit(.text(answer)) }
        let chain = keep && !untilDeleted ? (reply.body["id"] as? String).flatMap { $0.chatMatches("[A-Za-z0-9_-]{1,200}") ? $0 : nil } ?? "" : ""
        let interrupted = reply.body["status"] as? String == "incomplete" ||
            ["max_tokens", "pause_turn"].contains(reply.body["stop_reason"] as? String ?? "")
        return Result(answer: answer, context: context, chain: interrupted ? "" : chain, digest: digest, material: pageDigest, interrupted: interrupted,
                      usage: APIUsage.turn(ask.provider, body: reply.body, model: ask.model), conversation: untilDeleted ? server : nil)
    }
}
