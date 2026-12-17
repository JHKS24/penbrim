import Foundation

enum LectureTerms {
    static let stop: Set<String> = ["the", "and", "for", "with", "that", "this", "are", "was", "were", "from", "have", "has", "not", "but", "you", "your", "can", "will", "its", "into", "than", "then", "there", "their", "they", "what", "which", "when", "where", "how", "all", "any", "our", "one", "two", "use", "used", "using", "also", "may", "each", "such", "more", "most", "other", "some", "been", "being", "these", "those", "about", "over", "only", "between", "both", "per", "via", "etc", "let", "now", "here", "okay"]
    static let spoken: Set<String> = ["니다", "습니", "합니", "입니", "있는", "하는", "에서", "으로", "그리", "리고", "그래", "래서", "이렇", "렇게", "그렇", "렇다", "것은", "것이", "하고", "이다", "니까", "어요", "아요", "해요", "거든", "든요", "는데", "지금", "여기", "이제", "우리", "여러", "러분", "이거", "저거", "그거", "이런", "저런"]
    static func terms(_ text: String) -> [String: Int] {
        let s = text.precomposedStringWithCanonicalMapping.lowercased()
        var out: [String: Int] = [:]
        func matches(_ pattern: String) -> [String] {
            guard let r = try? NSRegularExpression(pattern: pattern) else { return [] }
            return r.matches(in: s, range: NSRange(s.startIndex..., in: s)).map { String(s[Range($0.range, in: s)!]) }
        }
        for word in matches("[a-z][a-z0-9]{2,}") {
            let w = word.count > 4 && word.hasSuffix("s") && !word.hasSuffix("ss") ? String(word.dropLast()) : word
            if !stop.contains(w) { out["w:" + w, default: 0] += 1 }
        }
        for run in matches("[가-힣]{2,}") {
            let chars = Array(run)
            for i in 0..<(chars.count - 1) {
                let pair = String(chars[i...i+1])
                if !spoken.contains(pair) { out[pair, default: 0] += 1 }
            }
        }
        return out
    }
}
