import Foundation

public enum ReviewCardClash: Equatable, Sendable {
    case changed(ReviewCard)
    case gone

    public enum Next: Equatable, Sendable { case again, clash, error }

    public static func after(_ code: ErrorCode, card: ReviewCard?, in cards: [ReviewCard], tried: Bool) -> Next {
        guard let card, code == .edt075 || code == .edt053 else { return .error }
        if code == .edt053, !tried, find(card, in: cards) == .changed(card) { return .again }
        return .clash
    }

    public static func find(_ card: ReviewCard, in cards: [ReviewCard]) -> ReviewCardClash {
        cards.first { $0.name == card.name }.map(ReviewCardClash.changed) ?? .gone
    }

    public static func mine(front: String, back: String, over base: ReviewCard) -> ReviewCard {
        var card = base
        card.front = front; card.back = back
        return card
    }

    public static func restored(_ card: ReviewCard, into cards: [ReviewCard]) -> (cards: [ReviewCard], index: Int) {
        let all = ReviewCardFiles.sorted(cards.filter { $0.name != card.name } + [card])
        return (all, all.firstIndex { $0.name == card.name } ?? 0)
    }
}
