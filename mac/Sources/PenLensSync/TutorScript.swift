import Foundation

public enum Target: Equatable, Sendable {
    case anchor(String, quote: String? = nil)
    case grid(from: String, to: String)
    case none
}
public struct Step: Equatable, Sendable {
    public let target: Target, body: String, complete: Bool
    public init(target: Target, body: String, complete: Bool) { self.target = target; self.body = body; self.complete = complete }
}
public struct Proposal: Equatable, Sendable {
    public let shared: Bool, text: String
    public init(shared: Bool, text: String) { self.shared = shared; self.text = text }
}
public struct Script: Equatable, Sendable {
    public let steps: [Step], proposals: [Proposal], finished: Bool
}

public enum TutorScript {
    public static let MAX_STEPS = 6
    public static let MAX_PROPOSALS = 2
    private enum Head { case point(Target), remember(Bool) }
    private static func header(_ line: String) -> Head? {
        guard line.hasPrefix("@@") else { return nil }
        let rest = String(line.dropFirst(2)).tutorTrim
        let pieces = rest.split(separator: "|", maxSplits: 1, omittingEmptySubsequences: false)
        let name = String(pieces[0]).tutorTrim
        let after = pieces.count > 1 ? String(pieces[1]).tutorTrim : ""
        if name.lowercased() == "remember" || name == "기억" { return .remember(after.lowercased() == "shared" || after == "공통") }
        if name == "-" || name.isEmpty && pieces.count < 2 { return .point(.none) }
        if let m = name.tutorMatch(#"^[TtHh]([1-9][0-9]{0,3})$"#) {
            let quote = after.trimmingCharacters(in: CharacterSet(charactersIn: "\"'“”‘’` "))
            return .point(.anchor(String(name.prefix(1)).uppercased() + m[1], quote: quote.isEmpty ? nil : quote))
        }
        if let m = name.tutorMatch(#"^[Gg]\s*:\s*([A-Za-z][1-9][0-9]?)(?:\s*-\s*([A-Za-z][1-9][0-9]?))?$"#) {
            return .point(.grid(from: m[1].uppercased(), to: (m[2].isEmpty ? m[1] : m[2]).uppercased()))
        }
        return nil
    }
    public static func parse(_ raw: String, finished: Bool) -> Script {
        let text = raw.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        var lines = text.components(separatedBy: "\n")
        if !finished, lines.last?.hasPrefix("@@") == true { lines.removeLast() }
        struct Open { let head: Head?; var body = "" }
        var parts = [Open(head: nil)], fence: String?
        for line in lines {
            let trimmed = line.replacingOccurrences(of: #"^\s+"#, with: "", options: .regularExpression)
            if fence == nil, let head = header(line) { parts.append(Open(head: head)); continue }
            if trimmed.hasPrefix("```") || trimmed.hasPrefix("~~~") {
                let mark = String(trimmed.prefix(3))
                if fence == nil { fence = mark } else if fence == mark { fence = nil }
            }
            parts[parts.count - 1].body += line + "\n"
        }
        var steps: [Step] = [], proposals: [Proposal] = []
        for (i, part) in parts.enumerated() {
            let body = part.body.trimmingCharacters(in: CharacterSet(charactersIn: "\n")).tutorTrimEnd
            let complete = finished || i < parts.count - 1
            switch part.head {
            case nil:
                if !body.tutorTrim.isEmpty { steps.append(.init(target: .none, body: body, complete: complete)) }
            case .remember(let shared):
                if complete, !body.tutorTrim.isEmpty, proposals.count < MAX_PROPOSALS {
                    proposals.append(.init(shared: shared, text: body.components(separatedBy: "\n").map(\.tutorTrim).joined(separator: " ").tutorTrim.chatPrefix(300)))
                }
            case .point(let target):
                if !body.tutorTrim.isEmpty || !complete { steps.append(.init(target: target, body: body, complete: complete)) }
            }
        }
        if steps.count > MAX_STEPS {
            let rest = Array(steps.dropFirst(MAX_STEPS - 1))
            steps = Array(steps.prefix(MAX_STEPS - 1)) + [Step(target: rest[0].target,
                body: rest.map(\.body).joined(separator: "\n\n").tutorTrim, complete: rest.last!.complete)]
        }
        return Script(steps: steps, proposals: proposals, finished: finished)
    }
    public static func plain(_ raw: String, finished: Bool = true) -> String {
        parse(raw, finished: finished).steps.filter { !$0.body.tutorTrim.isEmpty }.map(\.body).joined(separator: "\n\n")
    }
}

extension String {
    var tutorTrim: String { trimmingCharacters(in: .whitespacesAndNewlines) }
    var tutorTrimEnd: String { replacingOccurrences(of: #"\s+$"#, with: "", options: .regularExpression) }
}
