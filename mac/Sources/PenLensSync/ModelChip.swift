import Foundation

public enum ModelChip {
    public static func model(_ label: String) -> String {
        var plain = label
        if let cut = plain.range(of: ": ", options: .backwards) { plain = String(plain[cut.upperBound...]) }
        if let cut = plain.range(of: "  (") { plain = String(plain[..<cut.lowerBound]) }
        plain = plain.trimmingCharacters(in: .whitespaces)
        let bare = plain.replacing(#/^(models\/)?(chatgpt|gpt|claude|gemini)[- ]/#.ignoresCase(), with: "")
            .replacing(#/-(\d{4}-\d{2}-\d{2}|\d{8})$/#, with: "")
        var words: [String] = []
        for word in bare.split(whereSeparator: { $0 == " " || $0 == "-" || $0 == "_" }).map(String.init) {
            if let last = words.last, word.count <= 2, last.count <= 2, number(word), number(last) {
                words[words.count - 1] = last + "." + word
            } else {
                words.append(word)
            }
        }
        let chip = words.map { $0.first?.isLetter == true ? $0.prefix(1).uppercased() + $0.dropFirst() : $0 }.joined(separator: " ")
        return chip.trimmingCharacters(in: .whitespaces).isEmpty ? plain : chip
    }

    public static func effort(_ value: String) -> String? {
        switch value {
        case "", "auto": nil
        case "xhigh": "XHigh"
        case "none", "minimal", "low", "medium", "high", "max": value.prefix(1).uppercased() + value.dropFirst()
        default: value
        }
    }

    private static func number(_ word: String) -> Bool { word.allSatisfy { $0.isASCII && $0.isNumber } }
}
