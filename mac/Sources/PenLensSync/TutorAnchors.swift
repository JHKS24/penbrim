import Foundation

public struct Anchor: Equatable, Sendable {
    public let id: String, region: Region, text: String
    public init(id: String, region: Region, text: String = "") { self.id = id; self.region = region; self.text = text }
}

public struct Grid: Equatable, Sendable {
    public let columns: Int, rows: Int
    public static let SHORT_SIDE = 8
    public static let MAX_CELLS = 20
    public init(columns: Int, rows: Int) { self.columns = columns; self.rows = rows }
    public func column(_ index: Int) -> String { String(UnicodeScalar(65 + index)!) }
    public func cell(_ name: String) -> (Int, Int)? {
        guard name.count >= 2, let first = name.uppercased().unicodeScalars.first, let row = Int(name.dropFirst()) else { return nil }
        let c = Int(first.value) - 65, r = row - 1
        return (0..<columns).contains(c) && (0..<rows).contains(r) ? (c, r) : nil
    }
    public func region(from: String, to: String) -> Region? {
        guard let a = cell(from), let b = cell(to) else { return nil }
        return Region(Float(min(a.0, b.0)) / Float(columns), Float(min(a.1, b.1)) / Float(rows),
            Float(max(a.0, b.0) + 1) / Float(columns), Float(max(a.1, b.1) + 1) / Float(rows))
    }
    public static func forAspect(_ aspect: Float) -> Grid {
        let a = aspect.isFinite && aspect > 0 ? aspect : 1
        return a <= 1 ? Grid(columns: SHORT_SIDE, rows: min(MAX_CELLS, max(1, Int((Float(SHORT_SIDE) / a).rounded()))))
            : Grid(columns: min(MAX_CELLS, max(1, Int((Float(SHORT_SIDE) * a).rounded()))), rows: SHORT_SIDE)
    }
}

public struct PageAnchors: Sendable {
    public let number: Int, printed: [Anchor], written: [Anchor], grid: Grid
    public init(number: Int, printed: [Anchor], written: [Anchor], grid: Grid) {
        self.number = number; self.printed = printed; self.written = written; self.grid = grid
    }
    public func anchor(_ id: String) -> Anchor? { (id.hasPrefix("T") ? printed : written).first { $0.id == id } }
    public func region(_ target: Target) -> Region? {
        switch target {
        case .anchor(let id, _): anchor(id)?.region
        case .grid(let from, let to): grid.region(from: from, to: to)
        case .none: nil
        }
    }
    public func describe(budget: Int = 4400, picture: Bool = true) -> String {
        func pct(_ value: Float) -> Int { min(100, max(0, Int((value * 100).rounded()))) }
        let head = "Page \(number). " + (picture ? "The picture is this page alone; handwritten lines are boxed and numbered H1, H2 in it, and the grid is labelled on its edges." : "No picture of the page could be sent with this model: point with T lines or say where in words.") + "\n"
        let gridPart = "Grid: columns \(grid.column(0))-\(grid.column(grid.columns - 1)) left to right, rows 1-\(grid.rows) top to bottom. Name a cell as G:C4 or an area as G:C4-D6.\n"
        let inkPart = written.isEmpty ? "Handwritten lines: none.\n" : "Handwritten lines (H), top to bottom:\n" + written.map {
            "\($0.id) y=\(pct($0.region.top))-\(pct($0.region.bottom))% x=\(pct($0.region.left))-\(pct($0.region.right))%\n"
        }.joined()
        func printedPart(_ cut: Int, _ lines: [Anchor]) -> String {
            if lines.isEmpty { return "" }
            return "Printed lines (T), in reading order:\n" + lines.map { a in
                let words = a.text.replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression).tutorTrim
                return "\(a.id) y=\(pct(a.region.top))%: " + (words.utf16.count > cut ? words.chatPrefix(cut) + "~" : words) + "\n"
            }.joined()
        }
        let fixed = head.utf16.count + gridPart.utf16.count + inkPart.utf16.count
        let none = printed.isEmpty ? "Printed lines: none found (a scanned page or a handwritten note): use H lines and the grid.\n" : ""
        for cut in [140, 80, 48, 28] {
            let part = printedPart(cut, printed)
            if fixed + part.utf16.count <= budget { return head + part + none + inkPart + gridPart }
        }
        let note = "(Later printed lines are not listed; point at them with the grid.)\n"
        var keep = printed.count
        while keep > 0 && fixed + note.utf16.count + printedPart(28, Array(printed.prefix(keep))).utf16.count > budget { keep -= 1 }
        return (head + printedPart(28, Array(printed.prefix(keep))) + note + inkPart + gridPart).chatPrefix(budget)
    }
}

public enum TutorAnchors {
    public static let MAX_PRINTED = 160
    public static func printed(_ lines: [(String, Region)]) -> [Anchor] {
        lines.filter { !$0.0.tutorTrim.isEmpty }.prefix(MAX_PRINTED).enumerated().map { i, line in Anchor(id: "T\(i + 1)", region: line.1, text: line.0.tutorTrim) }
    }
    public static func written(_ lines: [Region]) -> [Anchor] { lines.enumerated().map { Anchor(id: "H\($0.offset + 1)", region: $0.element) } }
    public static func written(_ lines: [InkLines.Line]) -> [Anchor] { written(lines.map(\.box)) }
    public static func quoteSpan(_ line: Anchor, quote: String) -> Region? {
        func squeeze(_ s: String) -> String { s.replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression).tutorTrim }
        let text = squeeze(line.text), wanted = squeeze(quote)
        guard !text.isEmpty, !wanted.isEmpty, let range = text.range(of: wanted, options: .caseInsensitive) else { return nil }
        let ns = NSRange(range, in: text), n = Float(text.utf16.count), r = line.region, w = r.right - r.left
        return Region(r.left + Float(ns.location) / n * w, r.top, r.left + Float(ns.location + ns.length) / n * w, r.bottom)
    }
}
