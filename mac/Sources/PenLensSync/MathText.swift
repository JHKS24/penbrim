import Foundation

public enum MathText {
    public enum Kind: String, Sendable { case inline, display }
    public struct Math: Equatable, Sendable {
        public let start, end, texStart, texEnd: Int
        public let kind: Kind
    }
    public enum Align: String, Sendable { case none, left, center, right }
    public struct Cell: Equatable, Sendable {
        public let start, end: Int
    }
    public struct Row: Equatable, Sendable {
        public let start, end: Int
        public let cells: [Cell]
        public let delimiter: Bool
    }
    public struct Table: Equatable, Sendable {
        public let start, end: Int
        public let rows: [Row]
        public let align: [Align]
    }
    public struct Parsed: Equatable, Sendable {
        public let math: [Math]
        public let tables: [Table]
    }

    public static func holds(_ text: String, tex: String, at range: NSRange) -> Bool {
        guard let m = parse(text).math.first(where: { $0.start == range.location && $0.end == NSMaxRange(range) }) else { return false }
        return (text as NSString).substring(with: NSRange(location: m.texStart, length: m.texEnd - m.texStart)) == tex
    }

    public static func parse(_ text: String) -> Parsed {
        scan(text.utf16[...], base: 0, inlineOnly: false)
    }

    public static func inlineMath(_ text: String, start: Int, end: Int) -> [Math] {
        let u = text.utf16
        let a = u.index(u.startIndex, offsetBy: start)
        let b = u.index(a, offsetBy: end - start)
        return scan(u[a..<b], base: start, inlineOnly: true).math
    }

    private final class Line {
        let start, end: Int
        var blocked = false
        var pipes: [Int] = []
        var math: [Math] = []
        init(_ start: Int, _ end: Int) { self.start = start; self.end = end }
    }

    private static func scan(_ units: Substring.UTF16View, base: Int, inlineOnly: Bool) -> Parsed {
        var s = units.map { Unicode.Scalar($0) ?? "\u{fffd}" }
        let n = s.count
        var lines: [Line] = []
        var code = Array(repeating: false, count: n)
        var close = Array(repeating: -1, count: n)
        var fenced = false
        var i = 0
        while i < n {
            let start = i
            while i < n && s[i] != "\r" && s[i] != "\n" { i += 1 }
            let line = Line(start, i)
            lines.append(line)
            let fence = i - start >= 3 && s[start..<(start + 3)].allSatisfy { $0 == "`" }
            line.blocked = fenced || fence
            if fence { fenced.toggle() }
            if i < n {
                i += 1
                if s[i - 1] == "\r" && i < n && s[i] == "\n" { i += 1 }
            }
            if line.blocked {
                for p in start..<i { code[p] = true }
                continue
            }
            var j = start
            while j < line.end {
                if s[j] == "\\" && j + 1 < line.end && "\\$|`".unicodeScalars.contains(s[j + 1]) {
                    s[j + 1] = "x"
                    j += 2
                } else { j += 1 }
            }
            var ticks: [(Int, Int)] = []
            j = start
            while j < line.end {
                let a = j
                j += 1
                if s[a] != "`" { continue }
                while j < line.end && s[j] == "`" { j += 1 }
                ticks.append((a, j - a))
            }
            var next: [Int: Int] = [:]
            for (a, width) in ticks.reversed() {
                close[a] = next.updateValue(a, forKey: width) ?? -1
            }
            var until = start
            for (a, width) in ticks where a >= until && close[a] >= 0 {
                until = close[a] + width
                for p in a..<until { code[p] = true }
            }
        }

        var display = Array(repeating: 0, count: n)
        var dollar = -1, bracket = -1
        for p in s.indices.reversed() {
            close[p] = -1
            if code[p] { dollar = -1; bracket = -1; continue }
            if p + 1 >= n { continue }
            if s[p] == "$" && s[p + 1] == "$" {
                close[p] = dollar
                dollar = p
            } else if s[p] == "\\" {
                if s[p + 1] == "]" { bracket = p }
                if s[p + 1] == "[" { close[p] = bracket }
            }
        }
        i = 0
        while i < n {
            let b = close[i]
            if b >= i + 2 {
                if s[(i + 2)..<b].contains(where: { !$0.properties.isWhitespace }) {
                    display[i] = b + 2
                    for p in i..<(b + 2) { code[p] = true }
                }
                i = b + 2
            } else { i += 1 }
        }

        var displayEnd = 0
        for line in lines where !line.blocked {
            line.blocked = line.start < displayEnd
            dollar = -1
            bracket = -1
            for p in (line.start..<line.end).reversed() {
                close[p] = -1
                if code[p] { dollar = -1; bracket = -1; continue }
                if s[p] == "$" {
                    if p + 1 < line.end && !s[p + 1].properties.isWhitespace { close[p] = dollar }
                    if p == line.start || s[p - 1].properties.isWhitespace { dollar = -1 }
                    else if p + 1 == line.end || s[p + 1].properties.generalCategory != .decimalNumber { dollar = p }
                } else if s[p] == "\\" && p + 1 < line.end {
                    if s[p + 1] == ")" { bracket = p }
                    if s[p + 1] == "(" { close[p] = bracket }
                }
            }
            i = line.start
            while i < line.end {
                let width = s[i] == "$" ? 1 : 2
                let b = close[i]
                if display[i] > 0 {
                    line.blocked = true
                    displayEnd = display[i]
                    if !inlineOnly {
                        line.math.append(Math(start: i, end: displayEnd, texStart: i + 2, texEnd: displayEnd - 2, kind: .display))
                    }
                    i = displayEnd
                } else if code[i] { i += 1 }
                else if s[i] == "$" && i + 1 < line.end && s[i + 1] == "$" && !code[i + 1] { i += 2 }
                else if b > i + width {
                    line.math.append(Math(start: base + i, end: base + b + width, texStart: base + i + width,
                                          texEnd: base + b, kind: .inline))
                    i = b + width
                } else {
                    if s[i] == "|" { line.pipes.append(i) }
                    i += 1
                }
            }
        }

        func cells(_ line: Line) -> [Cell] {
            var result: [Cell] = []
            var a = line.start
            for k in 0...line.pipes.count {
                let p = k < line.pipes.count ? line.pipes[k] : line.end
                var b = p
                while a < b && s[a].properties.isWhitespace { a += 1 }
                while b > a && s[b - 1].properties.isWhitespace { b -= 1 }
                if a < b || k > 0 && k < line.pipes.count { result.append(Cell(start: a, end: b)) }
                a = p + 1
            }
            return result
        }

        func alignment(_ cell: Cell) -> Align? {
            var a = cell.start, b = cell.end
            let left = a < b && s[a] == ":"
            let right = a < b && s[b - 1] == ":"
            if left { a += 1 }
            if right { b -= 1 }
            guard a < b, s[a..<b].allSatisfy({ $0 == "-" }) else { return nil }
            if left && right { return .center }
            if left { return .left }
            if right { return .right }
            return Align.none
        }

        var math: [Math] = [], tables: [Table] = []
        i = 0
        while i < lines.count {
            let line = lines[i]
            if !inlineOnly && tables.count < 100 && !line.blocked && !line.pipes.isEmpty &&
                i + 1 < lines.count && !lines[i + 1].blocked {
                let delimiter = lines[i + 1]
                let header = cells(line), rule = cells(delimiter)
                let align = rule.compactMap(alignment)
                if !header.isEmpty && header.count == rule.count && align.count == rule.count {
                    var rows = [Row(start: line.start, end: line.end, cells: header, delimiter: false),
                                Row(start: delimiter.start, end: delimiter.end, cells: rule, delimiter: true)]
                    i += 2
                    while i < lines.count && !lines[i].blocked && !lines[i].pipes.isEmpty {
                        let body = lines[i]
                        rows.append(Row(start: body.start, end: body.end, cells: Array(cells(body).prefix(header.count)), delimiter: false))
                        i += 1
                    }
                    tables.append(Table(start: line.start, end: rows.last!.end, rows: rows, align: align))
                    continue
                }
            }
            math += line.math.prefix(2000 - math.count)
            i += 1
        }
        return Parsed(math: math, tables: tables)
    }
}
