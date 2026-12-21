import Foundation
import CoreGraphics

public enum ChatProvider: String, CaseIterable, Codable, Identifiable, Sendable {
    case openAI = "openai", chatGPT = "chatgpt", claude
    case compatible
    public var id: String { rawValue }
    public var brand: String? {
        switch self { case .openAI: "OpenAI API"; case .chatGPT: "ChatGPT OAuth"; case .claude: "Claude API"; case .compatible: nil }
    }
    var label: String { brand ?? "다른 API" }
}

public struct ChatImage: Sendable {
    public let image: CGImage
    public let label: String
    public init(image: CGImage, label: String) { self.image = image; self.label = label }
}

public struct ChatAttachment: Sendable, Identifiable, Equatable {
    public enum Kind: Sendable { case picture, pdf, text }
    public let id: UUID
    public let name: String
    public let kind: Kind
    public let url: URL
    public init(name: String, kind: Kind, url: URL) { self.id = UUID(); self.name = name; self.kind = kind; self.url = url }

    private static let textNames = ["txt", "md", "markdown", "csv", "tsv", "json", "tex", "bib", "py", "kt", "java", "c", "h", "cpp", "hpp",
                                    "js", "ts", "html", "xml", "yaml", "yml", "m", "r", "sql", "log", "swift"]
    private static let pictureNames = ["png", "jpg", "jpeg", "heic", "heif", "gif", "webp", "tif", "tiff", "bmp"]
    public static func kind(of url: URL) -> Kind? {
        let ext = url.pathExtension.lowercased()
        if pictureNames.contains(ext) { return .picture }
        if ext == "pdf" { return .pdf }
        if textNames.contains(ext) { return .text }
        return nil
    }
}

public enum ChatLimits {
    public static func pdfBytes(_ provider: ChatProvider) -> Int { ChatPDF.limit(provider) }
    public static let pdfPages = ChatPDF.pageLimit
    public static func pdfPages(_ provider: ChatProvider, window: Int? = nil) -> Int { ChatPDF.pages(provider, window: window) }
    public static let pictures = 5
    public static let files = 3
    public static let textCharacters = 100_000
    public static let pictureEdge = 2048
    public static let webSearches = 5
}

public struct ChatAsk: Sendable {
    static let questionLimit = ChatConversations.questionLimit
    public var provider: ChatProvider
    public var model: String
    public var effort: String?
    public var contextWindow: Int? = nil
    public var question: String
    public var image: ChatImage?
    public var noteText: String?
    public var pdf: URL?
    public var pdfPageOrder: [Int]? = nil
    public var pdfParts: NotePDFParts? = nil
    public var onPDFSelection: (@MainActor @Sendable (ChatPDFSelection) -> Void)? = nil
    public var pdfCacheDirectory: URL? = nil
    public var web: Bool
    public var includeHistory: Bool
    public var space: String
    public var conversationId: String
    public var again: Int?
    public var by: String
    public var acceptedID: String?
    public var pageSlot: Int?
    public var sourceNoteID: String?
    public var replyTo: String?
    public var revisionOf: String?
    public var recordedContext: String?
    public var consented = false
    public var attachments: [ChatAttachment] = []
    public var tutorDirections: String? = nil
    public var tutorKind: String? = nil
    public var tutorSessionID: String? = nil
    public var tutorLog: TutorLog? = nil
    public var tutorMemory: String = ""
    public var tutorEarlier = true
    var isTutor: Bool { tutorDirections != nil }

    var sentContext: String {
        let base = recordedContext ?? ChatContext.assembled(noteText: noteText, imageLabel: image?.label)
        guard let line = ChatContext.attachedLine(attachments) else { return base }
        return ([line] + (base.isEmpty ? [] : [base])).joined(separator: "\n\n").chatPrefix(4500)
    }

    public init(provider: ChatProvider, model: String, effort: String? = nil, question: String,
                image: ChatImage? = nil, noteText: String? = nil, pdf: URL? = nil, web: Bool = false,
                includeHistory: Bool = true, space: String, conversationId: String, again: Int? = nil, by: String = "", contextWindow: Int? = nil) {
        self.provider = provider; self.model = model; self.effort = effort; self.question = question
        self.image = image; self.noteText = noteText; self.pdf = pdf; self.web = web
        self.includeHistory = includeHistory; self.space = space; self.conversationId = conversationId
        self.again = again; self.by = by; self.contextWindow = contextWindow
    }
}

public enum ChatEvent: Sendable, Equatable {
    case text(String)
    case notice(String)
    case done(answer: String)
}

public struct ChatProblem: LocalizedError, CustomStringConvertible, Sendable, CodedError {
    public let errorCode: ErrorCode
    public let errorArguments: [String]
    public let suffix: String
    public let code: String?
    public let recoveryURL: URL?
    public let requestId: String?
    public var message: String { ErrorText.text(errorCode, errorArguments) + suffix }
    public var errorDescription: String? { message }
    public var description: String { message }
    public init(_ errorCode: ErrorCode, _ arguments: String..., suffix: String = "", code: String? = nil, recoveryURL: URL? = nil,
                requestId: String? = nil) {
        self.init(errorCode, arguments: arguments, suffix: suffix, code: code, recoveryURL: recoveryURL, requestId: requestId)
    }
    public init(_ errorCode: ErrorCode, arguments: [String], suffix: String = "", code: String? = nil, recoveryURL: URL? = nil,
                requestId: String? = nil) {
        self.errorCode = errorCode; errorArguments = arguments; self.suffix = suffix
        self.code = code; self.recoveryURL = recoveryURL; self.requestId = requestId
    }
}

public enum ChatConsent {
    public enum Item: Equatable, Sendable {
        case image(String)
        case noImage
        case noteInfo(folder: Bool)
        case nameAndPage
        case pageText
        case wholeNote
        case history
        case memos
        case web
        case pagePlaces
        case lecture
        case tutorLog
        case tutorMemory
    }

    public static func items(for ask: ChatAsk, pdf: Bool, history: Bool, memos: Bool) -> [Item] {
        var items: [Item] = [ask.image.map { .image($0.label) } ?? .noImage]
        if let text = ask.noteText, !text.chatBlank { items.append(note(text)) }
        if pdf { items.append(.wholeNote) }
        if ask.includeHistory && history { items.append(.history) }
        if memos { items.append(.memos) }
        if ask.web { items.append(.web) }
        return items
    }

    static func note(_ text: String) -> Item {
        let lines = text.split(separator: "\n").map(String.init)
        if lines.contains(where: { $0.hasPrefix("종류: ") }) { return .noteInfo(folder: lines.contains { $0.hasPrefix("폴더: ") }) }
        return lines.contains { $0.hasPrefix("노트 이름: ") } ? .nameAndPage : .pageText
    }
    public static func isAgreed(for provider: ChatProvider, defaults: UserDefaults = AIEnvironment.defaults) -> Bool {
        defaults.bool(forKey: "ai-consent-\(provider.rawValue)")
    }
    public static func setAgreed(_ agreed: Bool, for provider: ChatProvider, defaults: UserDefaults = AIEnvironment.defaults) {
        defaults.set(agreed, forKey: "ai-consent-\(provider.rawValue)")
    }
}

public enum ChatContext {
    public struct Page: Sendable {
        public let number: Int
        public let textBoxes: [String]
        public let translations: [String]
        public init(number: Int, textBoxes: [String] = [], translations: [String] = []) {
            self.number = number; self.textBoxes = textBoxes; self.translations = translations
        }
    }
    public static func describeNote(title: String, isPDF: Bool, pageCount: Int, folder: String = "", pages: [Page]) -> String {
        var lines = ["노트 이름: \(title)", "종류: \(isPDF ? "가져온 PDF 문서에 필기" : "손글씨 노트"), 전체 \(pageCount)쪽",
                     "지금 보는 쪽: " + pages.map { "\($0.number)쪽" }.joined(separator: ", ")]
        if !folder.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { lines.append("폴더: \(folder)") }
        for page in pages.prefix(3) where !page.textBoxes.isEmpty {
            lines.append("\(page.number)쪽 글상자:\n" + page.textBoxes.joined(separator: "\n").chatPrefix(1500))
        }
        for page in pages where !page.translations.isEmpty {
            lines.append("\(page.number)쪽 번역문:\n" + page.translations.joined(separator: "\n").chatPrefix(1500))
        }
        return lines.joined(separator: "\n").chatPrefix(4000)
    }

    public static let quickPrompts: [(label: String, prompt: String)] = [
        ("요약", "이 내용을 공부용으로 요약해 줘. 맨 위에 무엇에 관한 내용인지 한 문장, 그 아래 꼭 기억할 점 3~6개를 글머리로. " +
            "정의와 식은 자료의 기호 그대로 쓰고, 자료에 없는 내용은 보태지 마."),
        ("번역", "이 내용을 자연스러운 한국어로 옮겨 줘. 이미 한국어인 부분은 영어로. 전문 용어는 처음 나올 때 원어를 괄호에 함께 쓰고, " +
            "수식, 기호, 코드, 고유명사는 그대로 둬. 문단과 목록은 원문 모양대로."),
        ("쉽게 설명", "이 내용을 처음 배우는 사람이 이해하도록 풀어 줘. 먼저 한두 문장으로 큰 그림을 말하고, 핵심 개념을 하나씩 " +
            "왜 그런지와 함께 설명한 뒤, 짧은 예를 하나 들어 줘. 처음 나오는 용어는 바로 뜻을 붙이고 자료의 기호를 그대로 써."),
        ("핵심 정리", "이 내용에서 시험에 나올 만한 것을 표로 정리해 줘. 열은 개념, 정의나 식, 언제 쓰는지, 자주 하는 실수. " +
            "식은 LaTeX로, 자료에 있는 것만 넣어 줘."),
        ("문제 풀이", "이 문제를 풀어 줘. 주어진 것과 구할 것을 먼저 정리하고, 쓸 원리와 그 이유를 말한 뒤 단계별로 계산해 줘. " +
            "단위와 부호를 확인하고 마지막 줄에 답을 굵게. 손글씨나 그림에서 읽기 애매한 값은 어떻게 읽었는지 먼저 밝혀 줘. " +
            "내가 푼 흔적이 있으면 어디가 맞고 어디서 틀렸는지도 짚어 줘."),
        ("교정", "이 글의 맞춤법, 띄어쓰기, 문장을 고쳐 줘. 뜻과 말투는 그대로 두고, 고친 곳만 표로(원래, 고친 글, 이유) 보여 준 뒤 " +
            "맨 아래에 고친 전체 글을 붙여 줘."),
        ("퀴즈", "이 내용으로 확인 문제 5개를 만들어 줘. 개념을 묻는 것 2개, 계산이나 적용 2개, 헷갈리기 쉬운 점을 묻는 것 1개로. " +
            "문제를 먼저 다 쓰고, 답과 짧은 해설은 맨 아래 '답' 제목 밑에 따로 모아 줘.")
    ]

    static func attachedLine(_ attachments: [ChatAttachment]) -> String? {
        guard !attachments.isEmpty else { return nil }
        let pictures = attachments.filter { $0.kind == .picture }.count
        let names = (pictures > 0 ? ["\(pictures) picture(s)"] : []) + attachments.filter { $0.kind != .picture }.map { "\"\($0.name)\"" }
        return "[Attached to this question: \(names.joined(separator: ", ")). Only this question carries them; later questions see this line instead.]"
    }

    static func assembled(noteText: String?, imageLabel: String?) -> String {
        var parts: [String] = []
        if let noteText { parts.append("[지금 열린 노트]\n\(noteText)") }
        if let imageLabel { parts.append("[첨부 이미지] \(imageLabel). 사용자가 지금 보고 있는 화면이에요. 이미지에서 읽을 수 있는 내용을 근거로 답하세요.") }
        return parts.joined(separator: "\n\n").chatPrefix(4500)
    }
}

extension String {
    func chatPrefix(_ count: Int) -> String { String(decoding: utf16.prefix(count), as: UTF16.self) }
    var chatBlank: Bool { trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    func chatMatches(_ pattern: String) -> Bool { range(of: "^(?:\(pattern))$", options: .regularExpression) != nil }
}
