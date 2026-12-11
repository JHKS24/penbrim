import Foundation

public struct Size: Equatable, Sendable {
    public let width: Int, height: Int
    public init(width: Int, height: Int) { self.width = width; self.height = height }
}

public enum TutorLocate {
    public static func box(answer: String, picture: Size, band: Int, page: Size, grid: Grid, from: String, to: String) -> Region? {
        guard let m = answer.tutorMatch(#"(?i)\bnone\b|(?<![\d.])(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)(?![\d.])"#), m[0].lowercased() != "none" else { return nil }
        let v = m.dropFirst().compactMap(Int.init)
        guard v.count == 4, v.allSatisfy({ (0...1000).contains($0) }), let area = grid.region(from: from, to: to) else { return nil }
        func x(_ n: Int) -> Int64 { min(Int64(page.width) * 1000, max(0, Int64(n) * Int64(picture.width) - Int64(band) * 1000)) }
        func y(_ n: Int) -> Int64 { min(Int64(page.height) * 1000, max(0, Int64(n) * Int64(picture.height) - Int64(band) * 1000)) }
        let x0 = x(v[0]), y0 = y(v[1]), x1 = x(v[2]), y1 = y(v[3]), w = x1 - x0, h = y1 - y0
        guard w >= Int64(page.width) * 4, h >= Int64(page.height) * 4,
              Double(w) * Double(h) <= 0.5 * Double(page.width) * Double(page.height) * 1_000_000 else { return nil }
        let r = Region(Float(x0) / (Float(page.width) * 1000), Float(y0) / (Float(page.height) * 1000),
            Float(x1) / (Float(page.width) * 1000), Float(y1) / (Float(page.height) * 1000))
        let dx = 1 / Float(grid.columns), dy = 1 / Float(grid.rows)
        guard r.right > area.left - dx, r.left < area.right + dx, r.bottom > area.top - dy, r.top < area.bottom + dy else { return nil }
        return r
    }
}
