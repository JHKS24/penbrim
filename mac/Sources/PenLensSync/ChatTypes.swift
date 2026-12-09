import Foundation
import CoreGraphics

public enum ChatProvider: String, CaseIterable, Codable, Identifiable, Sendable {
    case openAI = "openai", chatGPT = "chatgpt", claude
    case compatible
    public var id: String { rawValue }
    public var label: String {
        switch self { case .openAI: "OpenAI API"; case .chatGPT: "ChatGPT OAuth"; case .claude: "Claude API"; case .compatible: "다른 API" }
    }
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
    public var question: String
    public var image: ChatImage?
    public var noteText: String?
    public var pdf: URL?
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
    public var attachments: [ChatAttachment] = []

    var sentContext: String {
        let base = recordedContext ?? ChatContext.assembled(noteText: noteText, imageLabel: image?.label)
        guard let line = ChatContext.attachedLine(attachments) else { return base }
        return ([line] + (base.isEmpty ? [] : [base])).joined(separator: "\n\n").chatPrefix(4500)
    }

    public init(provider: ChatProvider, model: String, effort: String? = nil, question: String,
                image: ChatImage? = nil, noteText: String? = nil, pdf: URL? = nil, web: Bool = false,
                includeHistory: Bool = true, space: String, conversationId: String, again: Int? = nil, by: String = "") {
        self.provider = provider; self.model = model; self.effort = effort; self.question = question
        self.image = image; self.noteText = noteText; self.pdf = pdf; self.web = web
        self.includeHistory = includeHistory; self.space = space; self.conversationId = conversationId
        self.again = again; self.by = by
    }
}

public enum ChatEvent: Sendable, Equatable {
    case text(String)
    case notice(String)
    case done(answer: String)
}

public struct ChatProblem: LocalizedError, CustomStringConvertible, Sendable {
    public let message: String
    public let code: String?
    public let recoveryURL: URL?
    public let requestId: String?
    public var errorDescription: String? { message }
    public var description: String { message }
    public init(_ message: String, code: String? = nil, recoveryURL: URL? = nil, requestId: String? = nil) {
        self.message = message; self.code = code; self.recoveryURL = recoveryURL; self.requestId = requestId
    }
}

public enum ChatConsent {
    public static func parts(for ask: ChatAsk, hasReferences: Bool) -> [String] {
        var lines = [ask.image.map { "\($0.label) 이미지 (필기 포함)" } ?? "이미지 없음"]
        if ask.noteText != nil { lines.append("노트 이름, 쪽 수, 보는 쪽, 글상자 글") }
        if ask.pdf != nil { lines.append("노트 전체 PDF (필기 포함)") }
        if ask.includeHistory && hasReferences { lines.append("이 대화의 앞 질문과 답, 체크한 메모") }
        if ask.web { lines.append("웹 검색 허용") }
        return lines
    }
    public static func isAgreed(for provider: ChatProvider, defaults: UserDefaults = .standard) -> Bool {
        defaults.bool(forKey: "ai-consent-\(provider.rawValue)")
    }
    public static func setAgreed(_ agreed: Bool, for provider: ChatProvider, defaults: UserDefaults = .standard) {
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
        ("요약", "보이는 내용을 핵심만 짧게 요약해 줘. 제목 한 줄과 글머리 3~6개로."),
        ("번역", "보이는 내용을 한국어로 번역해 줘. 이미 한국어인 부분은 영어로. 수식과 고유명사는 그대로 둬."),
        ("쉽게 설명", "보이는 내용을 처음 배우는 사람에게 설명하듯 쉽게 풀어 줘. 어려운 용어는 한 줄씩 뜻을 붙여 줘."),
        ("핵심 정리", "보이는 내용에서 시험에 나올 만한 핵심 개념과 식을 표로 정리해 줘."),
        ("문제 풀이", "보이는 문제를 단계별로 풀어 줘. 사용한 식과 그 이유, 계산 과정과 최종 답을 보여 줘."),
        ("교정", "보이는 글의 맞춤법과 문장을 고쳐 줘. 고친 곳만 원래 → 고친 글 형태로 보여 줘."),
        ("퀴즈", "보이는 내용으로 확인 문제 5개를 만들어 줘. 답과 짧은 해설은 맨 아래에 따로.")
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
