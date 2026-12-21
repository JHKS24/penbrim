import CoreGraphics
import Foundation

public struct InkReplay: Sendable, Equatable {
    public let start: Int64
    public let end: Int64
    public let now: Int64

    public init(start: Int64, end: Int64, now: Int64) {
        self.start = start; self.end = end; self.now = now
    }

    public static let faint: CGFloat = 0.2
    public static let lead: Int64 = 2_000

    public static func of(recordingName: String, durationMillis: Int64) -> InkReplay? {
        guard let start = Int64(recordingName.split(separator: ".").first ?? ""), start > 0, durationMillis > 0 else { return nil }
        return InkReplay(start: start, end: start + durationMillis, now: start)
    }

    public func during(_ at: Int64) -> Bool { at >= start && at <= end }
    public func ahead(_ at: Int64) -> Bool { at > now && during(at) }
    public func at(position: Int64) -> InkReplay {
        InkReplay(start: start, end: end, now: start + min(max(position, 0), end - start))
    }
    public func position(for at: Int64) -> Int64 { min(max(at - start - Self.lead, 0), end - start) }

    public static func ahead(_ replay: InkReplay?, _ at: Int64) -> Bool { replay?.ahead(at) == true }

    public static func hit(_ strokes: [InkStroke], replay: InkReplay, point: CGPoint, aspect: CGFloat, reach: CGFloat) -> Int? {
        let unit = StrokeRenderer.unit
        let px = point.x * unit, py = point.y * unit / aspect
        var best: Int?
        var bestGap = CGFloat.greatestFiniteMagnitude
        for (index, stroke) in strokes.enumerated() where replay.during(stroke.at) && !stroke.points.isEmpty {
            let gap = distance(stroke, px, py, aspect) - CGFloat(stroke.width) * unit / 2
            if gap <= reach && gap <= bestGap { best = index; bestGap = gap }
        }
        return best
    }

    private static func distance(_ stroke: InkStroke, _ px: CGFloat, _ py: CGFloat, _ aspect: CGFloat) -> CGFloat {
        let unit = StrokeRenderer.unit
        func at(_ p: InkPoint) -> CGPoint { CGPoint(x: CGFloat(p.x) * unit, y: CGFloat(p.y) * unit / aspect) }
        var a = at(stroke.points[0])
        var best = hypot(px - a.x, py - a.y)
        for p in stroke.points.dropFirst() {
            let b = at(p)
            let dx = b.x - a.x, dy = b.y - a.y
            let length = dx * dx + dy * dy
            let t = length < 1e-6 ? 0 : min(max(((px - a.x) * dx + (py - a.y) * dy) / length, 0), 1)
            best = min(best, hypot(px - (a.x + t * dx), py - (a.y + t * dy)))
            a = b
        }
        return best
    }

    private static let key = "kr.penlens.ink-replay"

    public static var active: InkReplay? { Thread.current.threadDictionary[key] as? InkReplay }

    public static func drawing<T>(_ replay: InkReplay?, _ body: () throws -> T) rethrows -> T {
        let before = Thread.current.threadDictionary[key]
        Thread.current.threadDictionary[key] = replay
        defer { Thread.current.threadDictionary[key] = before }
        return try body()
    }
}
