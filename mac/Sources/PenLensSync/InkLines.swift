import Foundation

public enum InkLines {
    public struct Line: Equatable, Sendable {
        public let strokes: [Int], box: Region, words: [Region], glyphs: [[Region]]
        public init(strokes: [Int], box: Region, words: [Region], glyphs: [[Region]]) {
            self.strokes = strokes; self.box = box; self.words = words; self.glyphs = glyphs
        }
    }
    private struct Box {
        let index: Int, l: Float, t: Float, r: Float, b: Float
        var h: Float { b - t }; var cy: Float { (t + b) / 2 }
    }
    private struct Acc {
        var members: [Box], l: Float, t: Float, r: Float, b: Float, centers: Float, heights: Float
        init(_ s: Box, _ h: Float) { members = [s]; l = s.l; t = s.t; r = s.r; b = s.b; centers = s.cy; heights = h }
        var cy: Float { centers / Float(members.count) }
        var half: Float { heights / Float(members.count) / 2 }
        mutating func add(_ s: Box, _ h: Float) {
            members.append(s); l = min(l, s.l); t = min(t, s.t); r = max(r, s.r); b = max(b, s.b); centers += s.cy; heights += h
        }
    }
    public static func group(_ strokes: [InkStroke], aspect: Float) -> [Line] {
        guard aspect.isFinite, aspect > 0 else { return [] }
        let sq: Float = 1000 / aspect
        let boxes: [Box] = strokes.enumerated().compactMap { i, s in
            guard s.tool == .pen, !s.points.isEmpty else { return nil }
            return Box(index: i, l: s.points.map(\.x).min()! * 1000, t: s.points.map(\.y).min()! * sq,
                r: s.points.map(\.x).max()! * 1000, b: s.points.map(\.y).max()! * sq)
        }
        if boxes.isEmpty { return [] }
        let tall = boxes.map(\.h).filter { $0 > 4 }.sorted(), unit = min(160, max(8, tall.isEmpty ? 20 : tall[tall.count / 2]))
        let writing = boxes.filter { $0.h <= max(unit * 4.5, 140) && $0.r - $0.l <= max(unit * 30, 400) }
        var lines: [Acc] = []
        func place(_ s: Box, small: Bool) {
            let half = max(s.h, unit * 0.6) / 2, st = s.cy - half, sb = s.cy + half
            var best: Int?, distance = Float.greatestFiniteMagnitude
            for (i, a) in lines.enumerated() {
                let lt = a.cy - a.half, lb = a.cy + a.half
                let fits = small ? s.cy >= lt - a.half && s.cy <= lb + a.half : min(sb, lb) - max(st, lt) >= 0.45 * min(sb - st, lb - lt)
                if !fits || max(0, max(a.l - s.r, s.l - a.r)) > unit * 5 { continue }
                let d = abs(a.cy - s.cy)
                if d < distance { distance = d; best = i }
            }
            if let best { lines[best].add(s, max(s.h, unit * 0.6)) } else { lines.append(Acc(s, max(s.h, unit * 0.6))) }
        }
        for s in writing.filter({ $0.h >= unit * 0.5 }).sorted(by: { $0.cy < $1.cy }) { place(s, small: false) }
        for s in writing.filter({ $0.h < unit * 0.5 }).sorted(by: { $0.cy < $1.cy }) { place(s, small: true) }
        let aspectY: Float = 1 / sq
        func region(_ l: Float, _ t: Float, _ r: Float, _ b: Float) -> Region { Region(l / 1000, t * aspectY, r / 1000, b * aspectY) }
        return lines.sorted { $0.t == $1.t ? $0.l < $1.l : $0.t < $1.t }.prefix(160).map { a in
            let lineH = max(a.half * 2, unit)
            var glyphs: [[Float]] = []
            for s in a.members.sorted(by: { $0.l < $1.l }) {
                if let last = glyphs.last, s.l <= last[2] + lineH * 0.08 {
                    glyphs[glyphs.count - 1] = [last[0], min(last[1], s.t), max(last[2], s.r), max(last[3], s.b)]
                } else { glyphs.append([s.l, s.t, s.r, s.b]) }
            }
            let gaps = glyphs.indices.dropFirst().map { glyphs[$0][0] - glyphs[$0 - 1][2] }, ordered = gaps.sorted()
            let usual: Float = ordered.isEmpty ? 0 : ordered[ordered.count / 2], wordGap = min(max(lineH * 0.35, usual * 1.8), lineH * 1.2)
            var words: [Region] = [], letters: [[Region]] = [], run = [glyphs[0]]
            func close() {
                words.append(region(run.map { $0[0] }.min()!, run.map { $0[1] }.min()!, run.map { $0[2] }.max()!, run.map { $0[3] }.max()!))
                letters.append(run.map { region($0[0], $0[1], $0[2], $0[3]) })
            }
            for k in glyphs.indices.dropFirst() {
                if gaps[k - 1] > wordGap { close(); run = [glyphs[k]] } else { run.append(glyphs[k]) }
            }
            close()
            return Line(strokes: a.members.map(\.index).sorted(), box: region(a.l, a.t, a.r, a.b), words: words, glyphs: letters)
        }
    }
}
