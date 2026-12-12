import Foundation

public enum ChatHistory {
    public static let blockSize = 10
    public static func budget(window: Int?) -> Int {
        min(400_000, max(32_000, window.flatMap { $0 > 0 ? $0 / 5 * 2 + $0 % 5 * 2 / 5 : nil } ?? 64_000))
    }
    public static func tokens(_ text: String) -> Int {
        let ascii = text.utf16.filter { $0 < 128 }.count
        return (ascii + 3) / 4 + text.utf16.count - ascii
    }
    public static func cost(_ turn: ChatTurn) -> Int { tokens(turn.question) + tokens(turn.answer) + tokens(turn.context) }
    public static func select(_ turns: [ChatTurn], window: Int? = nil) -> [ChatTurn] {
        let cut = turns.map { turn in
            var turn = turn
            turn = ChatTurn(question: turn.question.chatPrefix(ChatAsk.questionLimit), answer: turn.answer.chatPrefix(11000),
                            context: turn.context.chatPrefix(4500), chain: turn.chain, pdf: turn.pdf, id: turn.id, by: turn.by,
                            tutorKind: turn.tutorKind, tutorSessionID: turn.tutorSessionID)
            return turn
        }
        guard !cut.isEmpty else { return [] }
        let budget = budget(window: window)
        var start = 0, size = cut.reduce(0) { $0 + cost($1) }
        func digest() -> ChatTurn? {
            guard start > 0 else { return nil }
            func line(_ text: String, _ count: Int) -> String {
                text.chatPrefix(count).replacingOccurrences(of: "\n", with: " ").replacingOccurrences(of: "\r", with: " ")
            }
            let lines = cut.prefix(start).map { line($0.question, 200) + " / " + line($0.answer, 300) }
            var from = 0
            while true {
                let turn = ChatTurn(question: "이 대화의 앞부분을 짧게 줄인 내용입니다.\n" + lines.dropFirst(from).joined(separator: "\n"),
                                    answer: "앞 대화의 내용을 참고하겠습니다.")
                if cost(turn) <= budget / 5 && turn.question.utf16.count <= ChatAsk.questionLimit { return turn }
                from = min(lines.count, from + blockSize)
            }
        }
        while start < cut.count - 1 && size + (digest().map(cost) ?? 0) > budget {
            let next = min(start + blockSize, cut.count - 1)
            size -= cut[start..<next].reduce(0) { $0 + cost($1) }
            start = next
        }
        return (digest().map { [$0] } ?? []) + cut.dropFirst(start)
    }
}
