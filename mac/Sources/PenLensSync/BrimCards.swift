import Foundation

public enum BrimCards {
    public struct Pair: Equatable, Sendable {
        public var front: String
        public var back: String
        public init(front: String, back: String) { self.front = front; self.back = back }
    }

    public static let request = "이 쪽에서 시험에 나올 내용으로 복습 카드 5장을 만들어 줘. 카드마다 `앞면:` 한 줄과 `뒷면:` 한 줄로 쓰고, 카드 사이는 한 줄 띄워 줘. 수식은 $ 사이에 LaTeX로 써 줘."

    private enum Side { case front, back }

    public static func pairs(in answer: String) -> [Pair] {
        var result: [Pair] = []
        var front: [String]?
        var back: [String]?
        var side: Side?
        func finish() {
            if let f = front, let b = back {
                let pair = Pair(front: clean(f), back: clean(b))
                if !pair.front.isEmpty, !pair.back.isEmpty { result.append(pair) }
            }
            front = nil; back = nil; side = nil
        }
        for raw in answer.components(separatedBy: .newlines) {
            let line = raw.trimmingCharacters(in: .whitespaces)
            if let (label, rest) = labelled(line) {
                switch label {
                case .front:
                    finish()
                    front = rest.isEmpty ? [] : [rest]
                    side = .front
                case .back:
                    guard front != nil, back == nil else { finish(); continue }
                    back = rest.isEmpty ? [] : [rest]
                    side = .back
                }
            } else if line.isEmpty {
                if side == .back { finish() }
            } else if side == .front {
                front?.append(line)
            } else if side == .back {
                back?.append(line)
            }
        }
        finish()
        return result
    }

    private static func labelled(_ line: String) -> (Side, String)? {
        let pattern = #"^(?:#{1,6}\s*)?(?:[-*+•]\s+|\d{1,3}[.)]\s*)?(?:\*\*|__|\*|_)?\s*(앞면|뒷면|front|back)\s*(?:\*\*|__|\*|_)?\s*[:：]\s*(?:\*\*|__)?\s*(.*)$"#
        guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]),
              let match = regex.firstMatch(in: line, range: NSRange(line.startIndex..., in: line)),
              let labelRange = Range(match.range(at: 1), in: line), let restRange = Range(match.range(at: 2), in: line) else { return nil }
        let label = line[labelRange].lowercased()
        let side: Side = label == "앞면" || label == "front" ? .front : .back
        return (side, String(line[restRange]))
    }

    private static func clean(_ lines: [String]) -> String {
        var text = lines.joined(separator: "\n")
        text = text.replacingOccurrences(of: "**", with: "").replacingOccurrences(of: "__", with: "")
        return text.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    public static func back(from plain: String, limit: Int = 600) -> String {
        let text = plain.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.count > limit else { return text }
        let head = String(text.prefix(limit))
        let ends = [". ", ".\n", "? ", "?\n", "! ", "!\n", "\n\n"]
        let cut = ends.compactMap { head.range(of: $0, options: .backwards)?.lowerBound }.max()
        guard let cut, head.distance(from: head.startIndex, to: cut) > limit / 3 else { return head.trimmingCharacters(in: .whitespacesAndNewlines) }
        let end = head.index(after: cut)
        return String(head[..<end]).trimmingCharacters(in: .whitespacesAndNewlines)
    }
}
