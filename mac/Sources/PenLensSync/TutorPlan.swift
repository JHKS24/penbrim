import Foundation

public struct TutorPlan: Equatable, Sendable {
    public let provider: String
    public let model: String
    public let effort: String?
    public let slot: Int
    public let picture: Bool
    public let lecture: Bool
    public let pdf: Bool
    public let history: Bool
    public let memos: Bool
    public let earlier: Bool
    public let memory: Bool

    public init(provider: String, model: String, effort: String?, slot: Int, picture: Bool, lecture: Bool, pdf: Bool,
                history: Bool, memos: Bool, earlier: Bool, memory: Bool) {
        self.provider = provider; self.model = model; self.effort = effort; self.slot = slot; self.picture = picture
        self.lecture = lecture; self.pdf = pdf; self.history = history; self.memos = memos; self.earlier = earlier; self.memory = memory
    }

    public static func carries(historyOn: Bool, references: Bool) -> (earlier: Bool, memory: Bool) {
        let on = historyOn && references
        return (on, on)
    }

    public static func make(provider: String, model: String, effort: String?, slot: Int, sees: Bool, lecture: Bool, wholeNote: Bool,
                            compatible: Bool, references: Bool, historyOn: Bool, hasHistory: Bool, hasMemos: Bool,
                            hasEarlier: Bool, hasMemory: Bool) -> TutorPlan {
        let carry = carries(historyOn: historyOn, references: references)
        return TutorPlan(provider: provider, model: model, effort: effort, slot: slot, picture: sees, lecture: lecture,
                         pdf: wholeNote && !compatible, history: references && historyOn && hasHistory, memos: references && hasMemos,
                         earlier: carry.earlier && hasEarlier, memory: carry.memory && hasMemory)
    }

    public func items(page: String) -> [ChatConsent.Item] {
        var items: [ChatConsent.Item] = [picture ? .image(page) : .noImage, .pagePlaces]
        if lecture { items.append(.lecture) }
        if pdf { items.append(.wholeNote) }
        if history { items.append(.history) }
        if earlier { items.append(.tutorLog) }
        if memos { items.append(.memos) }
        if memory { items.append(.tutorMemory) }
        return items
    }
}
