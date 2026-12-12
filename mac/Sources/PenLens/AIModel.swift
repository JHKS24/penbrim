import AppKit
import PenLensSync
import SwiftUI

typealias AIImage = ChatImage
typealias AIModelRow = ChatModel
typealias AIMemo = ChatMemory

enum AnswerAssets {
    static var folder: URL? { AnswerPage.baseURL }
}

struct AIRequest {
    let provider: String
    let question: String
    let image: AIImage?
    let noteText: String?
    let pdf: Bool
    let web: Bool
    let includeHistory: Bool
    let space: String
    let thread: String
    let sourceNoteID: String
    let pageSlot: Int?
    let replyTo: String?
    let revision: ChatTurn?
    var attachments: [ChatAttachment] = []
}

struct AICatalog {
    let models: [AIModelRow]
    let error: Error?
    @MainActor var message: String { error.map { AIModel.message($0, fallback: uiText("ai.cannot_load_the_model_list")) } ?? "" }
}

@MainActor @Observable
final class AIModel {
    let credentials: ChatCredentials
    let models: ChatModels
    let conversations: ChatConversations
    @ObservationIgnored let service: ChatService
    private var catalogs: [String: [ChatModel]] = [:]
    @ObservationIgnored private var panels: [String: ChatPanelModel] = [:]
    private var tick = 0

    init(libraryRoot: URL) {
        credentials = ChatCredentials()
        models = ChatModels(credentials: credentials)
        conversations = ChatConversations.forLibrary(libraryRoot)
        service = ChatService(credentials: credentials, models: models, conversations: conversations)
        service.nameLanguage = {
            let code = InterfaceLanguage.shared.locale.language.languageCode?.identifier ?? "ko"
            return Locale(identifier: "en").localizedString(forLanguageCode: code) ?? "Korean"
        }
    }

    private func provider(_ p: String) -> ChatProvider { ChatProvider(rawValue: p) ?? .openAI }

    var providers: [String] { [ChatProvider.chatGPT, .openAI, .claude, .compatible].map(\.rawValue) }
    var builtIns: [String] { [ChatProvider.chatGPT, .openAI, .claude].map(\.rawValue) }
    var compatible: String { ChatProvider.compatible.rawValue }

    func ready(_ p: String) -> Bool {
        _ = credentials.chatGPTAccount
        return credentials.hasKey(for: provider(p))
    }

    func label(_ p: String) -> String { provider(p).label }

    func shortName(_ p: String) -> String {
        switch provider(p) { case .openAI: "OpenAI"; case .chatGPT: "ChatGPT"; case .claude: "Claude"; case .compatible: uiText("다른 API") }
    }

    func isChatGPT(_ p: String) -> Bool { provider(p) == .chatGPT }
    func account(_ p: String) -> String? { isChatGPT(p) ? credentials.chatGPTAccount : nil }

    func model(_ p: String) -> String { _ = tick; return models.defaultModel(for: provider(p)) }

    func modelLabel(_ p: String) -> String {
        let id = model(p)
        let listed = catalogs[p]?.first { $0.id == id }?.label
        guard provider(p) == .compatible, let (connection, server) = OtherAPIs.split(id) else { return listed ?? id }
        let name = credentials.otherAPIs.first { $0.id == connection }?.name ?? uiText("다른 API")
        return name + ": " + (listed.map { String($0.split(separator: "  (").first ?? Substring($0)) } ?? server)
    }

    func efforts(_ p: String) -> [String] {
        let id = model(p)
        guard !id.isEmpty else { return ["auto"] }
        let levels = models.efforts(for: provider(p), model: id)
        return levels.isEmpty ? ["auto"] : ["auto"] + levels.filter { $0 != "auto" }
    }

    func effort(_ p: String) -> String { _ = tick; let e = models.effort(for: provider(p)); return e.isEmpty ? "auto" : e }

    func supportsSearch(_ p: String) -> Bool {
        let id = model(p)
        return !id.isEmpty && models.supportsWebSearch(provider(p), id)
    }

    func catalog(_ p: String, refresh: Bool) async -> AICatalog {
        do {
            let list = refresh ? try await models.refreshModels(for: provider(p)) : try await models.models(for: provider(p))
            catalogs[p] = list
            return AICatalog(models: list, error: nil)
        } catch {
            return AICatalog(models: [], error: error)
        }
    }

    func answerer(_ p: String) -> String {
        let model = modelLabel(p)
        if model.isEmpty { return shortName(p) }
        return provider(p) == .compatible ? model : "\(shortName(p)): \(model)"
    }

    func choose(_ p: String, model id: String) {
        try? models.chooseModel(id, for: provider(p))
        tick += 1
    }

    func chooseEffort(_ p: String, _ effort: String) {
        try? models.chooseEffort(effort, for: provider(p))
        tick += 1
    }

    func keepsConversations(_ p: String) -> Bool? {
        _ = tick
        return provider(p) == .openAI ? service.keepOnOpenAI : nil
    }

    func setKeepsConversations(_ p: String, _ on: Bool) {
        guard provider(p) == .openAI else { return }
        service.keepOnOpenAI = on
        tick += 1
    }

    var openAIKeepLength: OpenAIKeepLength {
        get { _ = tick; return service.openAIKeepLength }
        set { service.openAIKeepLength = newValue; tick += 1 }
    }

    var aiCache: Bool {
        get { _ = tick; return service.aiCache }
        set { service.aiCache = newValue; tick += 1 }
    }

    func source(_ p: String) -> String? { _ = tick; return credentials.source(for: provider(p)) }

    func setKey(_ key: String, for p: String) throws { try credentials.setKey(key, for: provider(p)); tick += 1 }
    func removeKey(for p: String) throws { try credentials.clearKey(for: provider(p)); tick += 1 }
    func signIn(_ p: String, switching: Bool = false) async throws { try await credentials.signIn(switching: switching); tick += 1 }
    func needsSignInAgain(_ p: String) -> Bool { isChatGPT(p) && credentials.needsSignInAgain }
    func cancelSignIn() { credentials.cancelSignIn() }
    func signOut(_ p: String) async throws { credentials.signOut(); tick += 1 }

    var otherAPIs: [OtherAPI] { _ = tick; return credentials.otherAPIs }
    func otherHasKey(_ id: String) -> Bool { _ = tick; return credentials.hasOtherKey(id) }
    func saveOther(_ api: OtherAPI, key: String) throws { try credentials.saveOther(api, key: key); catalogs[compatible] = nil; tick += 1 }
    func removeOther(_ id: String) throws {
        try credentials.removeOther(id)
        if OtherAPIs.split(model(compatible))?.id == id { choose(compatible, model: "") }
        catalogs[compatible] = nil
        tick += 1
    }
    func otherCatalog(_ api: OtherAPI) async -> (models: [AIModelRow], message: String) {
        do {
            let list = try await models.otherModels(api)
            return (list, list.isEmpty ? uiText("이 연결에서 조회된 모델이 없어요.") : uiText("연결됨, 모델 %@개", "\(list.count)"))
        } catch {
            return ([], Self.message(error, fallback: uiText("ai.cannot_load_the_model_list")))
        }
    }

    func agreed(_ p: String) -> Bool { _ = tick; return ChatConsent.isAgreed(for: provider(p)) }
    func agree(_ p: String) { ChatConsent.setAgreed(true, for: provider(p)); tick += 1 }

    func consentParts(_ r: AIRequest) -> [String] {
        let space = conversations.read(r.space)
        let prior = space.history(for: r.thread, replyTo: r.replyTo, revisionOf: r.revision?.id)
        let parts = ChatConsent.parts(for: ask(r, pdf: r.pdf ? URL(fileURLWithPath: "/dev/null") : nil),
                                      hasReferences: !prior.isEmpty || !space.memos.isEmpty)
        guard !r.attachments.isEmpty else { return parts }
        return parts + [uiText("첨부: %@", r.attachments.map(\.name).joined(separator: ", "))]
    }

    func conversation(_ space: String) -> ChatConversation {
        let selected = conversations.session(for: space)
        return conversations.records(in: selected.owner).first { $0.id == selected.thread }!
    }
    func memos(_ space: String) -> [AIMemo] { conversations.read(space).memories }
    func setHistory(_ space: String, _ on: Bool) {
        let selected = conversations.session(for: space)
        try? conversations.setHistory(on, for: selected.thread, in: selected.owner)
    }
    func rename(_ owner: String, id: String, name: String) throws { try conversations.rename(id, in: owner, name: name) }
    func addMemo(_ space: String, _ text: String) throws { try conversations.addMemory(text, in: space) }
    func editMemo(_ space: String, _ id: String, _ text: String) throws { try conversations.editMemory(id, in: space, text: text) }
    func includeMemo(_ space: String, _ id: String, _ on: Bool) { try? conversations.includeMemory(id, in: space, included: on) }
    func removeMemo(_ space: String, _ id: String) { try? conversations.removeMemory(id, in: space) }

    private func ask(_ r: AIRequest, pdf: URL?) -> ChatAsk {
        let p = provider(r.provider)
        let effort = effort(r.provider)
        var request = ChatAsk(provider: p, model: models.defaultModel(for: p), effort: effort == "auto" ? nil : effort,
                       question: r.question, image: r.image, noteText: r.noteText, pdf: pdf, web: r.web,
                       includeHistory: r.includeHistory, space: r.space, conversationId: r.thread, by: answerer(r.provider))
        request.sourceNoteID = r.sourceNoteID
        request.pageSlot = r.pageSlot
        request.replyTo = r.replyTo
        request.revisionOf = r.revision?.id
        request.recordedContext = r.revision == nil ? nil : r.noteText
        request.attachments = r.attachments
        request.contextWindow = contextWindow(r.provider)
        return request
    }

    func pdfLimit(_ p: String) -> Int { ChatLimits.pdfBytes(provider(p)) / (1024 * 1024) }

    func pdfPages(_ p: String) -> Int { ChatLimits.pdfPages(provider(p), window: contextWindow(p)) }

    func contextWindow(_ p: String) -> Int? {
        let chosen = provider(p)
        return models.metadata(chosen, models.defaultModel(for: chosen))?.contextWindow
    }

    func compact(_ p: String, space: String, thread: String) async throws -> String {
        let chosen = provider(p)
        let effort = effort(p)
        return try await service.compact(space: space, thread: thread, provider: chosen, model: models.defaultModel(for: chosen),
                                         effort: effort == "auto" ? nil : effort, by: answerer(p), contextWindow: contextWindow(p))
    }

    var suggestOn: Bool {
        get { _ = tick; return ChatSuggestSettings.on }
        set { ChatSuggestSettings.on = newValue; tick += 1 }
    }

    var suggestChoice: ChatSuggestChoice? {
        get { _ = tick; return ChatSuggestSettings.choice }
        set { ChatSuggestSettings.choice = newValue; tick += 1 }
    }

    func suggestEfforts(_ choice: ChatSuggestChoice) -> [String] {
        let levels = models.efforts(for: provider(choice.provider), model: choice.model)
        return levels.isEmpty ? ["auto"] : ["auto"] + levels.filter { $0 != "auto" }
    }

    func suggestLabel(_ choice: ChatSuggestChoice) -> String {
        let listed = catalogs[choice.provider]?.first { $0.id == choice.model }?.label ?? choice.model
        return provider(choice.provider) == .compatible ? listed : "\(shortName(choice.provider)): \(listed)"
    }

    var nameOn: Bool {
        get { _ = tick; return ChatNameSettings.on }
        set { ChatNameSettings.on = newValue; tick += 1 }
    }

    var nameChoice: ChatSuggestChoice? {
        get { _ = tick; return ChatNameSettings.choice }
        set { ChatNameSettings.choice = newValue; tick += 1 }
    }

    func nameEfforts(_ choice: ChatSuggestChoice) -> [String] { suggestEfforts(choice) }

    func nameLabel(_ choice: ChatSuggestChoice) -> String { suggestLabel(choice) }

    func suggest(panelProvider: String?, picture: CGImage?, text: String?, quote: String?, recent: [String]) async throws -> [String] {
        let p: String, model: String, effort: String?
        if let choice = suggestChoice, ready(choice.provider) {
            p = choice.provider; model = choice.model
            effort = choice.effort.flatMap { $0 == "auto" ? nil : $0 }
        } else if let chat = panelProvider, ready(chat), !self.model(chat).isEmpty {
            p = chat; model = self.model(chat)
            let level = self.effort(chat)
            effort = level == "auto" ? nil : level
        } else {
            throw ChatProblem(uiText("질문 추천에 쓸 AI와 모델을 먼저 골라 주세요."))
        }
        let code = InterfaceLanguage.shared.locale.language.languageCode?.identifier ?? "ko"
        let language = Locale(identifier: "en").localizedString(forLanguageCode: code) ?? "Korean"
        return try await service.suggest(provider: provider(p), model: model, effort: effort, picture: picture, text: text,
                                         quote: quote, recent: recent, language: language)
    }

    func accept(_ r: AIRequest) throws -> ChatAsk {
        var request = ask(r, pdf: nil)
        let id = UUID().uuidString
        try service.accept(request, id: id)
        request.acceptedID = id
        return request
    }

    func ask(_ request: ChatAsk, status: @escaping (String) -> Void) async throws {
        var receiving = false
        for try await event in service.ask(request) {
            try Task.checkCancellation()
            switch event {
            case .text:
                if !receiving { receiving = true; status(uiText("ai.receiving_answer")) }
            case .notice(let message):
                status(uiMessage(message))
            case .done:
                return
            }
        }
        try Task.checkCancellation()
    }

    func panel(_ noteID: String) -> ChatPanelModel {
        let session = conversations.session(for: noteID)
        let key = session.owner + "\0" + session.thread
        if let made = panels[key] { return made }
        let made = ChatPanelModel(space: session.owner, thread: session.thread)
        panels[key] = made
        return made
    }

    func deleteSession(_ thread: String, in noteID: String) throws {
        try conversations.delete(thread, in: noteID)
        panels.removeValue(forKey: noteID + "\0" + thread)?.task?.cancel()
    }

    func metadata(_ p: String, model id: String? = nil) -> AIModelRow? {
        models.metadata(provider(p), id ?? model(p))
    }

    static func effortHelp(_ value: String, model: AIModelRow?) -> String {
        let level = value == "auto" ? model?.defaultEffort : value
        return level.flatMap { model?.effortDescriptions?[$0] } ?? ""
    }

    static func effortName(_ value: String, model: AIModelRow? = nil) -> String {
        switch value {
        case "auto": uiText("ai.automatic") + (model?.defaultEffort.map { " (\(effortName($0)))" } ?? "")
        case "none": uiText("ai.off")
        case "minimal": uiText("ai.minimal")
        case "low": uiText("ai.low")
        case "medium": uiText("tool.medium")
        case "high": uiText("ai.high")
        case "xhigh": uiText("ai.very_high")
        case "max": uiText("ai.maximum")
        default: value
        }
    }

    static func message(_ error: Error, fallback: String = uiText("ai.cannot_finish_the_request")) -> String {
        if let problem = error as? ChatProblem { return uiMessage(problem.message) }
        if let local = error as? LocalizedError, let text = local.errorDescription, !text.isEmpty { return uiMessage(text) }
        return fallback
    }

    static func notePDF(note: LocalNote, content: NoteContent, requestID: String) async throws -> URL {
        let folder = FileManager.default.temporaryDirectory.appending(path: "PenLens-ai-\(note.id)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let url = folder.appending(path: requestID + ".pdf")
        let export = Task.detached(priority: .userInitiated) { try content.exportPDF(to: url) }
        try await withTaskCancellationHandler { try await export.value } onCancel: { export.cancel() }
        return url
    }
}
