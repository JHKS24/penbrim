import Foundation

public enum BrimScope: String, CaseIterable, Sendable {
    case page
    case selection
    case note

    public static let key = "ai-scope"

    public static func load(saved: String?, sharePdf: Bool) -> BrimScope {
        switch saved.flatMap(BrimScope.init(rawValue:)) {
        case .note?: .note
        case .page?, .selection?: .page
        case nil: sharePdf ? .note : .page
        }
    }

    public static func start(saved: String?, sharePdf: Bool) -> (scope: BrimScope, sharePdf: Bool) {
        let scope = load(saved: saved, sharePdf: sharePdf)
        return (scope, scope.sharePdf ?? sharePdf)
    }

    public var sendsWholeNote: Bool { self == .note }

    public var saved: String? { self == .selection ? nil : rawValue }

    public var sharePdf: Bool? {
        switch self {
        case .page: false
        case .note: true
        case .selection: nil
        }
    }
}

public struct BrimPlan: Equatable, Sendable {
    public enum Picture: Equatable, Sendable {
        case page(Int)
        case selection(Int)
        case screen([Int])
        case reference(String)
    }

    public enum Text: Equatable, Sendable {
        case page(Int)
        case nameAndPage(Int)
        case screen([Int])
    }

    public struct Input: Sendable {
        public var scope: BrimScope
        public var shareScreen: Bool
        public var shareNote: Bool
        public var page: Int
        public var visible: [Int]
        public var hasSelection: Bool
        public var reference: String?
        public var pdfReceivable: Bool
        public var pageCount: Int
        public var attachments: Int
        public var memos: Int
        public var history: Bool

        public init(scope: BrimScope, shareScreen: Bool, shareNote: Bool, page: Int, visible: [Int], hasSelection: Bool,
                    reference: String? = nil, pdfReceivable: Bool, pageCount: Int, attachments: Int = 0, memos: Int = 0, history: Bool = false) {
            self.scope = scope; self.shareScreen = shareScreen; self.shareNote = shareNote; self.page = page
            self.visible = visible; self.hasSelection = hasSelection; self.reference = reference
            self.pdfReceivable = pdfReceivable; self.pageCount = pageCount
            self.attachments = attachments; self.memos = memos; self.history = history
        }
    }

    public let scope: BrimScope
    public let used: BrimScope
    public let picture: Picture?
    public let text: Text?
    public let pdf: Bool
    public let pageCount: Int
    public let attachments: Int
    public let memos: Int
    public let history: Bool

    public static func make(_ input: Input) -> BrimPlan {
        let used: BrimScope = input.scope == .selection && !input.hasSelection ? .page : input.scope
        let page = max(1, input.page)
        let shown = input.visible.isEmpty ? [page] : input.visible
        var picture: Picture?
        if let reference = input.reference {
            picture = .reference(reference)
        } else if input.shareScreen {
            switch used {
            case .page: picture = .page(page)
            case .selection: picture = .selection(page)
            case .note: picture = .screen(shown)
            }
        }
        var text: Text?
        if input.shareNote {
            switch used {
            case .page: text = .page(page)
            case .selection: text = .nameAndPage(page)
            case .note: text = .screen(shown)
            }
        }
        return BrimPlan(scope: input.scope, used: used, picture: picture, text: text,
                        pdf: used == .note && input.pdfReceivable, pageCount: input.pageCount,
                        attachments: max(0, input.attachments), memos: max(0, input.memos), history: input.history)
    }

    public var pages: [Int] {
        var all: [Int] = []
        switch picture {
        case .page(let n)?, .selection(let n)?: all.append(n)
        case .screen(let list)?: all += list
        case .reference?, nil: break
        }
        switch text {
        case .page(let n)?, .nameAndPage(let n)?: all.append(n)
        case .screen(let list)?: all += list
        case nil: break
        }
        return Array(Set(all)).sorted()
    }

    public static func label(_ picture: Picture) -> String {
        switch picture {
        case .page(let n): "현재 쪽 (\(n)쪽)"
        case .selection(let n): "고른 부분 (\(n)쪽)"
        case .screen(let pages): "현재 화면 (\(pageRange(pages)))"
        case .reference(let name): name
        }
    }

    static func pageRange(_ pages: [Int]) -> String {
        guard let first = pages.first, let last = pages.last else { return "" }
        return pages.count > 1 ? "\(first)-\(last)쪽" : "\(first)쪽"
    }

    public static func nameAndPage(title: String, page: Int) -> String {
        "노트 이름: \(title)\n지금 보는 쪽: \(page)쪽"
    }

    public enum Part: Equatable, Sendable {
        case page(Int)
        case selection(Int)
        case pageNumber(Int)
        case pages([Int])
        case wholeNote(Int)
        case reference(String)
        case attachments(Int)
        case memos(Int)
        case history
    }

    public var summary: [Part] {
        var parts: [Part] = []
        if case .reference(let name)? = picture { parts.append(.reference(name)) }
        if pdf {
            parts.append(.wholeNote(pageCount))
        } else {
            switch picture {
            case .page(let n)?: parts.append(.page(n))
            case .selection(let n)?: parts.append(.selection(n))
            case .screen?: parts.append(.pages(pages))
            case .reference?, nil:
                switch text {
                case .page(let n)?: parts.append(.page(n))
                case .nameAndPage(let n)?: parts.append(.pageNumber(n))
                case .screen?: if !pages.isEmpty { parts.append(.pages(pages)) }
                case nil: break
                }
            }
        }
        if attachments > 0 { parts.append(.attachments(attachments)) }
        if memos > 0 { parts.append(.memos(memos)) }
        if history { parts.append(.history) }
        return parts
    }

    public var fellBack: Bool { scope == .selection && used == .page }

    public var basis: BrimBasis? {
        if pdf { return .wholeNote }
        switch picture {
        case .page(let n)?: return .page(n)
        case .selection(let n)?: return .selection(n)
        case .reference?: return .reference
        case .screen(let list)?: return .pages(list)
        case nil: break
        }
        switch text {
        case .page(let n)?: return .page(n)
        case .nameAndPage, nil: return nil
        case .screen(let list)?: return .pages(list)
        }
    }
}

public enum BrimBasis: Equatable, Sendable {
    case page(Int)
    case selection(Int)
    case pages([Int])
    case wholeNote
    case reference

    public static func parse(context: String?) -> BrimBasis? {
        guard let context, let marker = context.range(of: "[첨부 이미지] ") else { return nil }
        let rest = context[marker.upperBound...]
        for (head, make) in [("현재 쪽 (", BrimBasis.page), ("고른 부분 (", BrimBasis.selection)] where rest.hasPrefix(head) {
            let digits = rest.dropFirst(head.count).prefix { $0.isASCII && $0.isNumber }
            guard let n = Int(digits), n > 0, rest.dropFirst(head.count + digits.count).hasPrefix("쪽)") else { return nil }
            return make(n)
        }
        return nil
    }
}

public struct BrimAgain: Equatable, Sendable {
    public let plan: BrimPlan
    public let context: String?
    public let narrowed: Bool
    public let folder: Bool

    enum Shape: Equatable {
        case none
        case nameAndPage(String, Int)
        case pages(String?, [Int])
        case unknown(String?, Int?)
    }

    public static func make(_ start: BrimPlan.Input, original: String?) -> BrimAgain {
        var input = start
        input.shareScreen = false; input.reference = nil; input.attachments = 0
        let base = BrimPlan.make(input)
        func plan(_ text: BrimPlan.Text?) -> BrimPlan {
            BrimPlan(scope: base.scope, used: base.used, picture: nil, text: text, pdf: base.pdf, pageCount: base.pageCount,
                     attachments: 0, memos: base.memos, history: base.history)
        }
        guard input.shareNote, let original, !original.chatBlank else {
            return BrimAgain(plan: plan(nil), context: nil, narrowed: false, folder: false)
        }
        let shape = shape(original)
        let folder = original.contains("\n폴더: ")
        let kept: BrimPlan.Text?
        switch shape {
        case .none: kept = nil
        case .nameAndPage(_, let n): kept = .nameAndPage(n)
        case .pages(_, let list): kept = list.count == 1 ? .page(list[0]) : .screen(list)
        case .unknown(_, let n): kept = .screen([n ?? max(1, input.page)])
        }
        let wider: Bool
        switch (base.used, shape) {
        case (.note, _), (_, .none), (_, .nameAndPage): wider = false
        case (.page, .pages(_, let list)): wider = list.count > 1
        case (.selection, .pages), (_, .unknown): wider = true
        }
        guard wider else { return BrimAgain(plan: plan(kept), context: original, narrowed: false, folder: folder) }
        let named: (String, Int)?
        switch shape {
        case .pages(let name?, let list): named = list.first.map { (name, $0) }
        case .unknown(let name?, let n?): named = (name, n)
        default: named = nil
        }
        guard let named else { return BrimAgain(plan: plan(nil), context: nil, narrowed: true, folder: false) }
        let (name, page) = named
        let context = ChatContext.assembled(noteText: BrimPlan.nameAndPage(title: name, page: page), imageLabel: nil)
        return BrimAgain(plan: plan(.nameAndPage(page)), context: context, narrowed: true, folder: false)
    }

    static func shape(_ context: String) -> Shape {
        let marker = "[지금 열린 노트]\n"
        guard let start = context.range(of: marker) else {
            return context.contains("노트 이름: ") ? .unknown(nil, nil) : .none
        }
        var block = context[start.upperBound...]
        if let end = block.range(of: "\n\n[첨부 이미지] ") { block = block[..<end.lowerBound] }
        let lines = block.split(separator: "\n", omittingEmptySubsequences: false).map(String.init)
        func value(_ head: String) -> String? { lines.first { $0.hasPrefix(head) }.map { String($0.dropFirst(head.count)) } }
        let name = value("노트 이름: ")
        let pages = value("지금 보는 쪽: ").map { line in
            line.components(separatedBy: ", ").compactMap { item -> Int? in
                guard item.hasSuffix("쪽"), let n = Int(item.dropLast()), n > 0 else { return nil }
                return n
            }
        } ?? []
        guard let name, !pages.isEmpty else { return .unknown(name, pages.first) }
        if value("종류: ") == nil { return lines.count == 2 && pages.count == 1 ? .nameAndPage(name, pages[0]) : .unknown(name, pages.first) }
        return .pages(name, pages)
    }
}

public enum BrimCarry {
    public static func shown(from origin: String?, in note: String) -> Bool { origin == nil || origin == note }
}

public enum BrimPDFSource {
    public static func check(requested: String, note: String, content: String) throws {
        guard requested == note, note == content else { throw ChatProblem(.cht140) }
    }

    public static func other(_ requested: String, listed: [LocalNote]) throws -> LocalNote {
        guard let found = listed.first(where: { $0.id == requested }) else { throw ChatProblem(.cht141) }
        guard !found.driveOnly else { throw ChatProblem(.cht142) }
        return found
    }
}

public enum BrimSuggest {
    public enum Receiver: Equatable, Sendable {
        case none
        case waiting(String)
        case ready(String)
    }

    public struct Outgoing: Equatable, Sendable {
        public let text: String?
        public let quote: String?
        public let recent: [String]
    }

    public static func receiver(chosen: String?, panel: String?, ready: (String) -> Bool, hasModel: (String) -> Bool,
                                agreed: (String) -> Bool) -> Receiver {
        let p: String
        if let chosen, ready(chosen) { p = chosen }
        else if let panel, ready(panel), hasModel(panel) { p = panel }
        else { return .none }
        return agreed(p) ? .ready(p) : .waiting(p)
    }

    public static func outgoing(history: Bool, picture: Bool, text: String?, quote: String?, recent: [String]) -> Outgoing? {
        let text = text.flatMap { $0.chatBlank ? nil : $0 }
        let quote = quote.flatMap { $0.chatBlank ? nil : $0 }
        let recent = history ? recent.filter { !$0.chatBlank } : []
        guard picture || text != nil || quote != nil || !recent.isEmpty else { return nil }
        return Outgoing(text: text, quote: quote, recent: recent)
    }
}
