import AppKit
import CoreText
import SwiftMath

public enum MathDraw {
    public static let scale: CGFloat = 1.1

    public final class Built: @unchecked Sendable {
        let display: MTMathListDisplay
        public let width: CGFloat, ascent: CGFloat, descent: CGFloat
        init(_ display: MTMathListDisplay) {
            self.display = display
            width = display.width; ascent = display.ascent; descent = display.descent
        }
    }

    private final class Store: @unchecked Sendable {
        let lock = NSLock()
        var built: [String: Built] = [:]
        var failed = Set<String>()
    }
    private static let store = Store()

    public static func build(_ tex: String, size: CGFloat, color: CGColor, display: Bool) -> Built? {
        let px = size * scale
        let key = "\(display ? "D" : "T")|\(Int((px * 4).rounded()))|\(color.components ?? [])|\(tex)"
        return store.lock.withLock { () -> Built? in
            if let b = store.built[key] { return b }
            if store.failed.contains(key) { return nil }
            if store.built.count > 512 { store.built.removeAll() }
            var error: NSError?
            guard let list = MTMathListBuilder.build(fromString: tex, error: &error), error == nil,
                  let font = MTFontManager.manager.latinModernFont(withSize: px),
                  let d = PenbrimTypeset.line(list, font: font, display: display, color: NSColor(cgColor: color) ?? .black),
                  d.width > 0 else {
                store.failed.insert(key)
                return nil
            }
            let b = Built(d)
            store.built[key] = b
            return b
        }
    }

    public static func draw(_ b: Built, in c: CGContext, x: CGFloat, baseline: CGFloat, scale s: CGFloat = 1) {
        c.saveGState()
        defer { c.restoreGState() }
        c.translateBy(x: x, y: baseline)
        c.scaleBy(x: s, y: -s)
        c.textMatrix = .identity
        let previous = NSGraphicsContext.current
        NSGraphicsContext.current = NSGraphicsContext(cgContext: c, flipped: false)
        defer { NSGraphicsContext.current = previous }
        b.display.draw(c)
    }

    public static func mayHave(_ value: String) -> Bool {
        value.contains("$") || value.contains("|") || value.contains("\\(") || value.contains("\\[")
    }
}

private final class RunRoom {
    let width: CGFloat
    init(_ width: CGFloat) { self.width = width }

    static func delegate(_ width: CGFloat) -> CTRunDelegate? {
        var callbacks = CTRunDelegateCallbacks(
            version: kCTRunDelegateVersion1,
            dealloc: { Unmanaged<RunRoom>.fromOpaque($0).release() },
            getAscent: { _ in 0 },
            getDescent: { _ in 0 },
            getWidth: { Unmanaged<RunRoom>.fromOpaque($0).takeUnretainedValue().width })
        return CTRunDelegateCreate(&callbacks, Unmanaged.passRetained(RunRoom(width)).toOpaque())
    }
}

final class MathPieces: @unchecked Sendable {
    enum Kind {
        case inline(MathDraw.Built, CGFloat)
        case block(MathDraw.Built, CGFloat, CGFloat)
        case collapse
        case hidden
        case row(MathTable, Int)
    }
    struct Piece { let start: Int; let end: Int; let kind: Kind; let size: CGFloat }
    enum Metrics { case fixed(CGFloat, CGFloat), atLeast(CGFloat, CGFloat) }

    let pieces: [Piece]

    init?(_ string: String, rich: RichText, width: CGFloat, attributed: NSMutableAttributedString, size: (Int) -> CGFloat) {
        guard MathDraw.mayHave(string) else { return nil }
        let parsed = MathText.parse(string)
        guard !parsed.math.isEmpty || !parsed.tables.isEmpty || string.contains("\\$") else { return nil }
        let text = string as NSString
        let length = text.length
        var breaks: [Int] = []
        for i in 0..<length where text.character(at: i) == 10 { breaks.append(i) }
        func lineOf(_ at: Int) -> Int {
            var lo = 0, hi = breaks.count
            while lo < hi { let m = (lo + hi) / 2; if breaks[m] < at { lo = m + 1 } else { hi = m } }
            return lo
        }
        func lineStart(_ l: Int) -> Int { l == 0 ? 0 : breaks[l - 1] + 1 }
        func lineEnd(_ l: Int) -> Int { l < breaks.count ? breaks[l] : length }
        func lineStop(_ l: Int) -> Int { l < breaks.count ? breaks[l] + 1 : length }
        func room(_ l: Int) -> CGFloat {
            let p = rich.paragraph(l)
            let margin = floor(CGFloat(p.indent) * TextUnits.indent + (p.list != .none ? TextUnits.mark : 0))
            return max(8, width - margin)
        }
        func blank(_ a: Int, _ b: Int) -> Bool {
            b <= a || text.substring(with: NSRange(location: a, length: b - a)).allSatisfy(\.isWhitespace)
        }
        let foreground = NSAttributedString.Key(kCTForegroundColorAttributeName as String)
        func color(_ at: Int) -> CGColor {
            guard at < length, let value = attributed.attribute(foreground, at: at, effectiveRange: nil) else { return NoteContent.color(0xFF00_0000) }
            return value as! CGColor
        }

        var out: [Piece] = []
        for m in parsed.math {
            let tex = text.substring(with: NSRange(location: m.texStart, length: m.texEnd - m.texStart)).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !tex.isEmpty else { continue }
            let display = m.kind == .display
            let fontSize = size(m.start)
            guard let b = MathDraw.build(tex, size: fontSize, color: color(m.start), display: display) else { continue }
            let first = lineOf(m.start), last = lineOf(max(m.start, m.end - 1))
            let r = room(first)
            let s = min(1, r / b.width)
            if display && blank(lineStart(first), m.start) && blank(m.end, lineEnd(last)) {
                out.append(Piece(start: lineStart(first), end: lineStop(first), kind: .block(b, s, r), size: fontSize))
                for l in stride(from: first + 1, through: last, by: 1) {
                    out.append(Piece(start: lineStart(l), end: lineStop(l), kind: .collapse, size: fontSize))
                }
            } else {
                out.append(Piece(start: m.start, end: first == last ? m.end : lineEnd(first), kind: .inline(b, s), size: fontSize))
                for l in stride(from: first + 1, to: last, by: 1) {
                    out.append(Piece(start: lineStart(l), end: lineStop(l), kind: .collapse, size: fontSize))
                }
                if last > first { out.append(Piece(start: lineStart(last), end: m.end, kind: .hidden, size: fontSize)) }
            }
        }
        for t in parsed.tables where t.rows.count >= 2 && !t.align.isEmpty {
            let table = MathTable(string, t, room: room(lineOf(t.start)), size: size(t.start), color: color(t.start))
            for (i, row) in t.rows.enumerated() {
                let l = lineOf(row.start)
                out.append(Piece(start: lineStart(l), end: lineStop(l), kind: i == 1 ? .collapse : .row(table, i), size: size(row.start)))
            }
        }
        var i = 1
        while i < length {
            if text.character(at: i) == 36, text.character(at: i - 1) == 92 {
                var k = i - 1
                while k > 0, text.character(at: k - 1) == 92 { k -= 1 }
                if (i - k) % 2 == 1 { out.append(Piece(start: i - 1, end: i, kind: .hidden, size: size(i))) }
            }
            i += 1
        }
        out.sort { $0.start < $1.start }
        var kept: [Piece] = []
        for p in out where p.end > p.start && (kept.last.map { p.start >= $0.end } ?? true) { kept.append(p) }
        guard !kept.isEmpty else { return nil }
        pieces = kept

        let clear = CGColor(gray: 0, alpha: 0)
        let delegateKey = NSAttributedString.Key(kCTRunDelegateAttributeName as String)
        for p in kept {
            let width: CGFloat = switch p.kind {
            case .inline(let b, let s): ceil(b.width * s)
            case .block(_, _, let r): floor(r)
            case .row(let t, _): ceil(t.width)
            case .collapse, .hidden: 0
            }
            attributed.addAttribute(foreground, value: clear, range: NSRange(location: p.start, length: p.end - p.start))
            let head = text.rangeOfComposedCharacterSequence(at: p.start)
            let headEnd = min(p.end, head.location + head.length)
            if let d = RunRoom.delegate(width) { attributed.addAttribute(delegateKey, value: d, range: NSRange(location: p.start, length: headEnd - p.start)) }
            if headEnd < p.end, let d = RunRoom.delegate(0) {
                attributed.addAttribute(delegateKey, value: d, range: NSRange(location: headEnd, length: p.end - headEnd))
            }
        }
    }

    func snap(at: Int, count: Int, end: Int) -> Int {
        let stop = at + count
        for p in pieces where p.start < stop && stop < p.end { return min(p.end, end) - at }
        return count
    }

    func metrics(_ a: Int, _ b: Int) -> Metrics? {
        var ascent: CGFloat = 0, descent: CGFloat = 0, inline = false, covered = a
        for p in pieces where p.end > a && p.start < b {
            switch p.kind {
            case .block(let built, let s, _) where p.start >= a:
                let gap = p.size * 0.3
                return .fixed(ceil(built.ascent * s + gap), ceil(built.descent * s + gap))
            case .row(let t, let i) where p.start >= a:
                return .fixed(t.heights[i], 0)
            case .inline(let built, let s) where p.start >= a:
                let gap = p.size * 0.08
                ascent = max(ascent, ceil(built.ascent * s + gap)); descent = max(descent, ceil(built.descent * s + gap))
                inline = true
            case .collapse where p.start <= covered:
                covered = max(covered, p.end)
            default: break
            }
        }
        if covered >= b { return .fixed(0, 0) }
        return inline ? .atLeast(ascent, descent) : nil
    }

    func draw(in c: CGContext, lines: [TextLayout.Line]) {
        for p in pieces {
            guard let line = lines.first(where: { p.start >= $0.range.location && p.start < $0.range.location + max(1, $0.range.length) })
            else { continue }
            let x = line.x + CTLineGetOffsetForStringIndex(line.line, p.start, nil)
            switch p.kind {
            case .inline(let b, let s):
                MathDraw.draw(b, in: c, x: x, baseline: line.baseline, scale: s)
            case .block(let b, let s, let r):
                MathDraw.draw(b, in: c, x: x + (r - b.width * s) / 2, baseline: line.baseline, scale: s)
            case .row(let t, let i):
                t.draw(i, in: c, x: x, top: line.top, bottom: line.bottom)
            case .collapse, .hidden: break
            }
        }
    }
}

final class MathTable: @unchecked Sendable {
    let x: [CGFloat]
    let cells: [[TextLayout?]]
    let heights: [CGFloat]
    let padX: CGFloat, padY: CGFloat
    let color: CGColor
    let last: Int
    var width: CGFloat { x.last ?? 0 }

    init(_ string: String, _ t: MathText.Table, room: CGFloat, size: CGFloat, color: CGColor) {
        let text = string as NSString
        padX = size * 0.45; padY = size * 0.28
        self.color = color
        last = t.rows.count - 1
        let cols = t.align.count
        func content(_ cell: MathText.Cell?) -> String {
            guard let cell, cell.end > cell.start else { return "" }
            return text.substring(with: NSRange(location: cell.start, length: cell.end - cell.start)).replacingOccurrences(of: "\\|", with: "|")
        }
        func rich(_ value: String, header: Bool, column: Int) -> RichText {
            let length = (value as NSString).length
            let style = TextStyle(bold: header, size: Float(size * 15 / TextUnits.base))
            let align: ParagraphStyle.Align = switch t.align[column] { case .center: .center; case .right: .right; default: .left }
            return RichText(runs: length > 0 && style != .plain ? [StyleRun(start: 0, end: length, style: style)] : [],
                            paragraphs: [ParagraphStyle(align: align)])
        }
        var widths = [CGFloat](repeating: size * 1.6, count: cols)
        for (r, row) in t.rows.enumerated() where r != 1 {
            for c in 0..<cols {
                let value = content(c < row.cells.count ? row.cells[c] : nil)
                guard !value.isEmpty else { continue }
                let natural = TextLayout(value, rich: rich(value, header: r == 0, column: c), width: 100_000).widest
                widths[c] = max(widths[c], ceil(natural) + 2 * padX)
            }
        }
        if widths.reduce(0, +) > room {
            var left = room
            var open = Array(0..<cols)
            while !open.isEmpty {
                let share = left / CGFloat(open.count)
                let small = open.filter { widths[$0] <= share }
                if small.isEmpty { for c in open { widths[c] = share }; break }
                for c in small { left -= widths[c] }
                open.removeAll { small.contains($0) }
            }
        }
        var edges = [CGFloat](repeating: 0, count: cols + 1)
        for c in 0..<cols { edges[c + 1] = edges[c] + widths[c] }
        x = edges
        var grid: [[TextLayout?]] = []
        var tall: [CGFloat] = []
        for (r, row) in t.rows.enumerated() {
            guard r != 1 else { grid.append([]); tall.append(0); continue }
            var line: [TextLayout?] = []
            var h = size * 1.2
            for c in 0..<cols {
                let value = content(c < row.cells.count ? row.cells[c] : nil)
                let inner = max(1, floor(widths[c] - 2 * padX))
                let layout = TextLayout(value, rich: rich(value, header: r == 0, column: c), width: inner)
                h = max(h, layout.height)
                line.append(layout)
            }
            grid.append(line)
            tall.append(ceil(h + 2 * padY))
        }
        cells = grid
        heights = tall
    }

    func draw(_ row: Int, in c: CGContext, x left: CGFloat, top: CGFloat, bottom: CGFloat) {
        let right = left + width
        let w = max(0.8, padX / 0.45 * 0.04)
        if row == 0 {
            c.setFillColor(color.copy(alpha: 0x24 / 255) ?? color)
            c.fill(CGRect(x: left, y: top, width: width, height: bottom - top))
        }
        c.setFillColor(color.copy(alpha: 0x70 / 255) ?? color)
        c.fill(CGRect(x: left, y: top, width: right - left, height: w))
        if row == 0 || row == last { c.fill(CGRect(x: left, y: bottom - w, width: right - left, height: w)) }
        for edge in x { c.fill(CGRect(x: left + edge - w / 2, y: top, width: w, height: bottom - top)) }
        for (i, cell) in cells[row].enumerated() {
            guard let cell else { continue }
            c.saveGState()
            c.translateBy(x: left + x[i] + padX, y: top + padY)
            cell.draw(in: c)
            c.restoreGState()
        }
    }
}
