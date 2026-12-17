public enum LooseMath {
    public static func marked(_ text: String) -> String {
        let c = Array(text)
        let found = spans(c)
        guard !found.isEmpty else { return text }
        var out = ""
        var at = 0
        for r in found {
            out += String(c[at..<r.lowerBound])
            out += "$" + c[r].map { greek[$0].map { $0 + " " } ?? String($0) }.joined() + "$"
            at = r.upperBound
        }
        out += String(c[at...])
        return out
    }

    public static func spans(in text: String) -> [Range<Int>] { spans(Array(text)) }

    static let greek: [Character: String] = [
        "α": "\\alpha", "β": "\\beta", "γ": "\\gamma", "δ": "\\delta", "ε": "\\epsilon", "ζ": "\\zeta", "η": "\\eta",
        "θ": "\\theta", "ι": "\\iota", "κ": "\\kappa", "λ": "\\lambda", "μ": "\\mu", "ν": "\\nu", "ξ": "\\xi",
        "π": "\\pi", "ρ": "\\rho", "σ": "\\sigma", "τ": "\\tau", "υ": "\\upsilon", "φ": "\\phi", "χ": "\\chi",
        "ψ": "\\psi", "ω": "\\omega", "Γ": "\\Gamma", "Δ": "\\Delta", "Θ": "\\Theta", "Λ": "\\Lambda", "Ξ": "\\Xi",
        "Π": "\\Pi", "Σ": "\\Sigma", "Φ": "\\Phi", "Ψ": "\\Psi", "Ω": "\\Omega",
    ]

    private static func isASCIILetter(_ ch: Character) -> Bool { ch.isASCII && ch.isLetter }
    private static func isASCIIWord(_ ch: Character) -> Bool { ch.isASCII && (ch.isLetter || ch.isNumber || ch == "_") }
    private static func isBase(_ ch: Character) -> Bool { isASCIILetter(ch) || greek[ch] != nil }
    private static func joins(_ ch: Character) -> Bool { isASCIIWord(ch) || greek[ch] != nil }

    private static func spans(_ c: [Character]) -> [Range<Int>] {
        let n = c.count
        var found: [Range<Int>] = []
        var i = 0
        var fence: String?
        func lineStart(_ i: Int) -> Bool { i == 0 || c[i - 1].isNewline }
        func lineEnd(_ i: Int) -> Int {
            var j = i
            while j < n && !c[j].isNewline { j += 1 }
            return j
        }
        func starts(_ s: String, at i: Int) -> Bool {
            let p = Array(s)
            return i + p.count <= n && Array(c[i..<(i + p.count)]) == p
        }
        while i < n {
            if lineStart(i) {
                var k = i
                while k < n && k - i < 3 && c[k] == " " { k += 1 }
                if let open = fence {
                    if starts(open, at: k) { fence = nil }
                    i = min(n, lineEnd(i) + 1)
                    continue
                }
                if starts("```", at: k) || starts("~~~", at: k) {
                    fence = String(c[k..<(k + 3)])
                    i = min(n, lineEnd(i) + 1)
                    continue
                }
            }
            let ch = c[i]
            if ch == "`" {
                var k = i
                while k < n && c[k] == "`" { k += 1 }
                let run = k - i
                var j = k
                var closed = false
                while j < n {
                    if c[j] == "`" {
                        var e = j
                        while e < n && c[e] == "`" { e += 1 }
                        if e - j == run { i = e; closed = true; break }
                        j = e
                    } else { j += 1 }
                }
                if !closed { i = k }
                continue
            }
            if ch == "\\" {
                if i + 1 < n, c[i + 1] == "(" || c[i + 1] == "[" {
                    let close: String = c[i + 1] == "(" ? "\\)" : "\\]"
                    var j = i + 2
                    while j < n && !starts(close, at: j) { j += 1 }
                    i = min(n, j + 2)
                } else {
                    i += 2
                }
                continue
            }
            if ch == "$" {
                if i + 1 < n && c[i + 1] == "$" {
                    var j = i + 2
                    while j < n && !starts("$$", at: j) { j += 1 }
                    i = min(n, j + 2)
                    continue
                }
                let before = i > 0 ? c[i - 1] : " "
                if before != "\\" && before != "$" && !isASCIIWord(before), i + 1 < n, !c[i + 1].isWhitespace {
                    var j = i + 1
                    while j < n {
                        if c[j] == "\\" { j += 2; continue }
                        if c[j].isNewline || c[j] == "$" { break }
                        j += 1
                    }
                    if j < n, c[j] == "$", !c[j - 1].isWhitespace, j + 1 >= n || !(isASCIIWord(c[j + 1]) || c[j + 1] == "$") {
                        i = j + 1
                        continue
                    }
                }
                i += 1
                continue
            }
            if ch == "[" , let end = link(c, from: i) { i = end; continue }
            if ch == "<" {
                var j = i + 1
                while j < n && c[j] != ">" && !c[j].isWhitespace { j += 1 }
                if j < n, c[j] == ">", c[(i + 1)..<j].contains(where: { $0 == ":" || $0 == "@" }) { i = j + 1; continue }
            }
            if i == 0 || c[i - 1].isWhitespace || c[i - 1] == "(" {
                if ["http://", "https://", "ftp://", "www.", "file://"].contains(where: { starts($0, at: i) }) {
                    while i < n && !c[i].isWhitespace { i += 1 }
                    continue
                }
            }
            if let r = script(c, at: i) {
                found.append(r)
                i = r.upperBound
                continue
            }
            i += 1
        }
        return found
    }

    private static func link(_ c: [Character], from i: Int) -> Int? {
        let n = c.count
        var j = i + 1
        var depth = 1
        while j < n && !c[j].isNewline {
            if c[j] == "[" { depth += 1 }
            if c[j] == "]" { depth -= 1; if depth == 0 { break } }
            j += 1
        }
        guard j + 1 < n, c[j] == "]", c[j + 1] == "(" else { return nil }
        var k = j + 2
        var parens = 1
        while k < n && !c[k].isNewline {
            if c[k] == "(" { parens += 1 }
            if c[k] == ")" { parens -= 1; if parens == 0 { return k + 1 } }
            k += 1
        }
        return nil
    }

    private static func script(_ c: [Character], at i: Int) -> Range<Int>? {
        let n = c.count
        guard isBase(c[i]) else { return nil }
        if i > 0 {
            let p = c[i - 1]
            if isASCIIWord(p) || "/\\.@$#%&'^".contains(p) { return nil }
        }
        var j = i + 1
        var used = Set<Character>()
        while j < n, c[j] == "_" || c[j] == "^", !used.contains(c[j]) {
            used.insert(c[j])
            let k = j + 1
            if k < n && c[k] == "{" {
                var e = k + 1
                while e < n && c[e] != "}" && c[e] != "{" && !c[e].isNewline && e - k <= 20 { e += 1 }
                guard e < n, c[e] == "}", e > k + 1 else { return nil }
                j = e + 1
            } else {
                var e = k
                while e < n && (isASCIILetter(c[e]) || (c[e].isASCII && c[e].isNumber)) { e += 1 }
                guard (1...3).contains(e - k) else { return nil }
                j = e
            }
        }
        guard j > i + 1 else { return nil }
        if j < n {
            let q = c[j]
            if joins(q) || q == "^" || "/\\@$".contains(q) { return nil }
            if q == ".", j + 1 < n, isASCIILetter(c[j + 1]) { return nil }
        }
        return i..<j
    }
}
