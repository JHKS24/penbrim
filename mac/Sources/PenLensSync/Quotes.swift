import Foundation

public enum Quotes {
    public static func split(_ text: String) -> (quote: String?, question: String) {
        let lines = text.components(separatedBy: "\n")
        guard let first = lines.first, first.hasPrefix(">") else { return (nil, text) }
        var quoted: [String] = []
        var index = 0
        while index < lines.count, lines[index].trimmingCharacters(in: .whitespaces).hasPrefix(">") {
            var line = Substring(lines[index].drop(while: { $0 == " " || $0 == "\t" }).dropFirst())
            if line.hasPrefix(" ") { line = line.dropFirst() }
            quoted.append(String(line))
            index += 1
        }
        let rest = lines[index...].joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
        let quote = quoted.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !rest.isEmpty, !quote.isEmpty else { return (nil, text) }
        return (quote, rest)
    }

    public static func question(_ text: String) -> String { split(text).question }

    public static func compose(_ quote: String?, _ question: String) -> String {
        let asked = question.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let quote, !quote.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return asked }
        let marked = quote.trimmingCharacters(in: .whitespacesAndNewlines).components(separatedBy: "\n")
            .map { $0.trimmingCharacters(in: .whitespaces).isEmpty ? ">" : "> " + $0 }.joined(separator: "\n")
        return marked + "\n\n" + asked
    }

    public static let limit = 4000

    public static func clean(_ text: String) -> String {
        let lines = text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
            .replacingOccurrences(of: "\u{00A0}", with: " ")
            .components(separatedBy: "\n").map { line in
                var line = Substring(line)
                while let last = line.last, last.isWhitespace { line = line.dropLast() }
                return String(line)
            }
        var joined = lines.joined(separator: "\n")
        while joined.contains("\n\n\n") { joined = joined.replacingOccurrences(of: "\n\n\n", with: "\n\n") }
        joined = joined.trimmingCharacters(in: .whitespacesAndNewlines)
        guard joined.count > limit else { return joined }
        var cut = String(joined.prefix(limit))
        while let last = cut.last, last.isWhitespace { cut.removeLast() }
        return cut
    }
}
