import CoreGraphics
import CoreText
import Foundation

public struct TextStyle: Sendable, Equatable, Codable {
    public var bold = false, italic = false, underline = false, strike = false
    public var color: UInt32?
    public var background: UInt32?
    public var size: Float = 15
    public static let plain = TextStyle()

    public init(bold: Bool = false, italic: Bool = false, underline: Bool = false, strike: Bool = false,
                color: UInt32? = nil, background: UInt32? = nil, size: Float = 15) {
        self.bold = bold; self.italic = italic; self.underline = underline; self.strike = strike
        self.color = color; self.background = background; self.size = size
    }
}

public struct StyleRun: Sendable, Equatable, Codable {
    public let start: Int, end: Int
    public let style: TextStyle

    public init(start: Int, end: Int, style: TextStyle) {
        self.start = start; self.end = end; self.style = style
    }
}

public struct ParagraphStyle: Sendable, Equatable, Codable {
    public enum Align: Int, Sendable, Codable { case left, center, right }
    public enum List: Int, Sendable, Codable { case none, bullet, number, check }
    public var align: Align = .left
    public var list: List = .none
    public var checked = false
    public var indent = 0
    public static let plain = ParagraphStyle()

    public init(align: Align = .left, list: List = .none, checked: Bool = false, indent: Int = 0) {
        self.align = align; self.list = list; self.checked = checked; self.indent = indent
    }
}

public struct RichText: Sendable, Equatable, Codable {
    public var runs: [StyleRun] = []
    public var paragraphs: [ParagraphStyle] = []
    public static let plain = RichText()

    public init(runs: [StyleRun] = [], paragraphs: [ParagraphStyle] = []) {
        self.runs = runs; self.paragraphs = paragraphs
    }

    public var isPlain: Bool { runs.allSatisfy { $0.style == .plain } && paragraphs.allSatisfy { $0 == .plain } }
    public func paragraph(_ index: Int) -> ParagraphStyle { index < paragraphs.count ? paragraphs[index] : .plain }
    public func style(at index: Int) -> TextStyle { runs.first { index >= $0.start && index < $0.end }?.style ?? .plain }

    public static func numbers(_ paras: [ParagraphStyle]) -> [Int] {
        var out = [Int](repeating: 0, count: paras.count)
        var counters = [Int](repeating: 0, count: 9)
        for (i, p) in paras.enumerated() {
            if p.indent + 1 <= 8 { for deeper in (p.indent + 1)...8 { counters[deeper] = 0 } }
            if p.list == .number { counters[p.indent] += 1; out[i] = counters[p.indent] } else { counters[p.indent] = 0 }
        }
        return out
    }

    func valid(_ text: String) -> Bool {
        let length = text.utf16.count
        var last = 0
        for r in runs {
            if r.start < last || r.end <= r.start || r.end > length { return false }
            if !r.style.size.isFinite || !(1...64).contains(r.style.size) { return false }
            last = r.end
        }
        return paragraphs.count <= text.utf16.filter { $0 == 10 }.count + 1 && paragraphs.allSatisfy { (0...8).contains($0.indent) }
    }
}

public struct TypedBlock: Sendable, Equatable, Codable {
    public let id: String
    public let slot: Int
    public let bounds: CGRect
    public let text: String
    public let createdAt: Int64
    public let rich: RichText
    public let isBody: Bool

    public init(id: String, slot: Int, bounds: CGRect, text: String, createdAt: Int64,
                rich: RichText = .plain, isBody: Bool = false) {
        self.id = id; self.slot = slot; self.bounds = bounds; self.text = text
        self.createdAt = createdAt; self.rich = rich; self.isBody = isBody
    }

    public static let maxTextPoints = 64_000
    static let maxRowBytes = 4 * 1024 * 1024
    static let prefix = "penlens-page-text-v1-"

    static func parseName(_ name: String) -> (Int, String)? {
        guard name.hasPrefix(prefix), name.hasSuffix(".json") else { return nil }
        let middle = name.dropFirst(prefix.count).dropLast(5)
        guard let dash = middle.firstIndex(of: "-") else { return nil }
        let slotText = middle[..<dash], id = String(middle[middle.index(after: dash)...])
        guard (1...4).contains(slotText.count), slotText.utf8.allSatisfy({ (48...57).contains($0) }),
              slotText == "0" || slotText.first != "0", let slot = Int(slotText), slot <= 4_999, isUUID4(id) else { return nil }
        return (slot, id)
    }

    static func isUUID4(_ id: String) -> Bool {
        let u = Array(id.utf8)
        guard u.count == 36 else { return false }
        func hex(_ c: UInt8) -> Bool { (48...57).contains(c) || (97...102).contains(c) }
        for (i, c) in u.enumerated() {
            switch i {
            case 8, 13, 18, 23: if c != 45 { return false }
            case 14: if c != 52 { return false }
            case 19: if ![56, 57, 97, 98].contains(c) { return false }
            default: if !hex(c) { return false }
            }
        }
        return true
    }

    init?(json raw: Data, slot: Int, id: String) {
        guard let text = String(data: raw, encoding: .utf8), let data = text.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let box = json["bounds"] as? [Any], box.count == 4, let version = Self.long(json["version"]),
              version == 1 || version == 2 else { return nil }
        let keys: Set<String> = ["kind", "version", "id", "page", "createdAt", "bounds", "text"]
        guard Set(json.keys) == (version == 2 ? keys.union(["rich", "role"]) : keys), json["kind"] as? String == "penlens-page-text",
              json["id"] as? String == id, Self.long(json["page"]) == Int64(slot) else { return nil }
        var c: [CGFloat] = []
        for value in box {
            guard let n = value as? NSNumber, !Self.isBool(n), (0...1).contains(n.doubleValue) else { return nil }
            c.append(CGFloat(n.floatValue))
        }
        guard let body = json["text"] as? String, let created = Self.long(json["createdAt"]) else { return nil }
        var rich = RichText.plain
        var isBody = false
        if version == 2 {
            guard let object = json["rich"] as? [String: Any], let parsed = Self.rich(object) else { return nil }
            rich = parsed
            switch json["role"] as? String {
            case "body": isBody = true
            case "box": isBody = false
            default: return nil
            }
        }
        guard (1...253_402_300_799_999).contains(created), c[0] < c[2], c[1] < c[3], Self.validText(body), rich.valid(body) else { return nil }
        self.id = id; self.slot = slot; self.text = body; self.createdAt = created; self.rich = rich; self.isBody = isBody
        bounds = CGRect(x: c[0], y: c[1], width: c[2] - c[0], height: c[3] - c[1])
    }

    static func drawOrder(_ a: TypedBlock, _ b: TypedBlock) -> Bool {
        if a.bounds.minY != b.bounds.minY { return a.bounds.minY < b.bounds.minY }
        if a.bounds.minX != b.bounds.minX { return a.bounds.minX < b.bounds.minX }
        if a.createdAt != b.createdAt { return a.createdAt < b.createdAt }
        return a.id < b.id
    }

    static func isBool(_ n: NSNumber) -> Bool { CFGetTypeID(n) == CFBooleanGetTypeID() }

    static func long(_ any: Any?) -> Int64? {
        guard let n = any as? NSNumber, !isBool(n) else { return nil }
        let d = n.doubleValue
        guard d.isFinite, d.rounded() == d, abs(d) < 9.2e18 else { return nil }
        return Int64(d)
    }

    static func validText(_ text: String) -> Bool {
        guard !text.unicodeScalars.allSatisfy({ CharacterSet.whitespacesAndNewlines.contains($0) }), text.utf16.count <= maxTextPoints * 2 else { return false }
        var count = 0
        for s in text.unicodeScalars {
            if (s.value < 0x20 || (0x7F...0x9F).contains(s.value)) && s != "\n" && s != "\t" { return false }
            count += 1
            if count > maxTextPoints { return false }
        }
        return true
    }

    static func rich(_ json: [String: Any]) -> RichText? {
        guard Set(json.keys) == ["runs", "paras"], let runs = json["runs"] as? [Any], let paras = json["paras"] as? [Any],
              runs.count <= maxTextPoints, paras.count <= maxTextPoints + 1 else { return nil }
        func color(_ any: Any) -> UInt32?? {
            if any is NSNull { return .some(nil) }
            guard let v = long(any), (0...0xFFFF_FFFF).contains(v) else { return nil }
            return .some(UInt32(v))
        }
        var outRuns: [StyleRun] = []
        for value in runs {
            guard let a = value as? [Any], a.count == 6, let start = long(a[0]), let end = long(a[1]), let flags = long(a[2]),
                  (0...15).contains(flags), let fg = color(a[3]), let bg = color(a[4]), let size = a[5] as? NSNumber, !isBool(size),
                  let s = Int(exactly: start), let e = Int(exactly: end) else { return nil }
            outRuns.append(StyleRun(start: s, end: e, style: TextStyle(bold: flags & 1 != 0, italic: flags & 2 != 0, underline: flags & 4 != 0,
                                                                        strike: flags & 8 != 0, color: fg, background: bg, size: size.floatValue)))
        }
        var outParas: [ParagraphStyle] = []
        for value in paras {
            guard let a = value as? [Any], a.count == 4, let align = long(a[0]).flatMap({ ParagraphStyle.Align(rawValue: Int($0)) }),
                  let list = long(a[1]).flatMap({ ParagraphStyle.List(rawValue: Int($0)) }), let checked = long(a[2]),
                  checked == 0 || checked == 1, let indent = long(a[3]), (0...8).contains(indent) else { return nil }
            outParas.append(ParagraphStyle(align: align, list: list, checked: checked == 1, indent: Int(indent)))
        }
        return RichText(runs: outRuns, paragraphs: outParas)
    }
}

public enum TextFace {
    public enum Family: String, CaseIterable, Sendable {
        case sans, serif, mono
        public var label: String {
            switch self { case .sans: "고딕"; case .serif: "명조"; case .mono: "고정폭" }
        }
    }

    public static let changed = Notification.Name("kr.penlens.text-face-changed")

    private final class State: @unchecked Sendable {
        let lock = NSLock()
        var family: Family = .sans
        var generation = 0
        var loaded = false
    }
    private static let state = State()
    private static let familyKey = "textFace.family", sizeKey = "textFace.newSize"

    public static var family: Family {
        state.lock.lock(); defer { state.lock.unlock() }
        if !state.loaded {
            state.loaded = true
            state.family = UserDefaults.standard.string(forKey: familyKey).flatMap(Family.init(rawValue:)) ?? .sans
        }
        return state.family
    }

    public static var generation: Int {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.generation
    }

    public static func setFamily(_ next: Family) {
        guard next != family else { return }
        state.lock.lock()
        state.family = next
        state.generation += 1
        state.lock.unlock()
        UserDefaults.standard.set(next.rawValue, forKey: familyKey)
        NotificationCenter.default.post(name: changed, object: nil)
    }

    public static var newSize: Float {
        let stored = UserDefaults.standard.float(forKey: sizeKey)
        return stored > 0 ? min(max(stored, 1), 64) : 15
    }

    public static func setNewSize(_ size: Float) {
        UserDefaults.standard.set(min(max(size, 1), 64), forKey: sizeKey)
    }

    public static var newStyle: TextStyle { TextStyle(size: newSize) }

    public static func latin(_ size: CGFloat, bold: Bool, in family: Family? = nil) -> CTFont {
        let font: CTFont
        switch family ?? self.family {
        case .sans:
            font = CTFontCreateUIFontForLanguage(.system, size, nil) ?? CTFontCreateWithName("Helvetica" as CFString, size, nil)
        case .serif:
            font = CTFontCreateWithName("TimesNewRomanPSMT" as CFString, size, nil)
        case .mono:
            font = CTFontCreateWithName("Menlo-Regular" as CFString, size, nil)
        }
        guard bold else { return font }
        return CTFontCreateCopyWithSymbolicTraits(font, size, nil, .traitBold, .traitBold) ?? font
    }

    public static func hangulName(bold: Bool, in family: Family? = nil) -> String {
        if (family ?? self.family) == .serif { return "AppleMyungjo" }
        return bold ? "AppleSDGothicNeo-Bold" : "AppleSDGothicNeo-Regular"
    }

    public static func typing(_ size: CGFloat, bold: Bool, in family: Family? = nil) -> CTFont {
        let font = latin(size, bold: bold, in: family)
        let hangul = CTFontDescriptorCreateWithNameAndSize(hangulName(bold: bold, in: family) as CFString, size)
        let cascade = CTFontDescriptorCreateWithAttributes([kCTFontCascadeListAttribute: [hangul]] as CFDictionary)
        return CTFontCreateCopyWithAttributes(font, size, nil, cascade)
    }
}

public enum TextUnits {
    public static let base: CGFloat = 21
    public static let indent: CGFloat = 40
    public static let mark: CGFloat = 34
    static let hangulScale: CGFloat = 1.035
    public static func fontSize(_ size: Float) -> CGFloat { base * CGFloat(size) / 15 }
    public static func ascent(_ size: CGFloat) -> CGFloat { floor(size * 1900 / 2048) }
    public static func descent(_ size: CGFloat) -> CGFloat { floor(size * 500 / 2048) }

    static func font(_ size: CGFloat, bold: Bool = false, italic: Bool = false) -> CTFont {
        let font = TextFace.latin(size, bold: bold)
        return italic ? slanted(font, size) : font
    }

    static func hangul(_ size: CGFloat, bold: Bool = false, italic: Bool = false) -> CTFont {
        let scaled = size * hangulScale
        let font = CTFontCreateWithName(TextFace.hangulName(bold: bold) as CFString, scaled, nil)
        return italic ? slanted(font, scaled) : font
    }

    static func slanted(_ font: CTFont, _ size: CGFloat) -> CTFont {
        var skew = CGAffineTransform(a: 1, b: 0, c: -0.25, d: 1, tx: 0, ty: 0)
        return CTFontCreateCopyWithAttributes(font, size, &skew, nil)
    }

    static func isHangul(_ u: UInt16) -> Bool {
        (0xAC00...0xD7A3).contains(u) || (0x1100...0x11FF).contains(u) || (0x3130...0x318F).contains(u)
            || (0xA960...0xA97F).contains(u) || (0xD7B0...0xD7FF).contains(u)
    }

    static func setHangul(_ text: NSMutableAttributedString, style: (Int) -> (CGFloat, Bool, Bool)) {
        let string = text.string as NSString
        var i = 0
        while i < string.length {
            guard isHangul(string.character(at: i)) else { i += 1; continue }
            let (size, bold, italic) = style(i)
            var j = i + 1
            while j < string.length, isHangul(string.character(at: j)), style(j) == (size, bold, italic) { j += 1 }
            text.addAttribute(NSAttributedString.Key(kCTFontAttributeName as String), value: hangul(size, bold: bold, italic: italic),
                              range: NSRange(location: i, length: j - i))
            i = j
        }
    }

    static func lineBreak(_ typesetter: CTTypesetter, _ text: NSString, at: Int, width: Double, end: Int) -> Int {
        var count = max(1, CTTypesetterSuggestLineBreak(typesetter, at, width))
        let stop = at + count
        guard stop < end else { return count }
        func space(_ k: Int) -> Bool { let c = text.character(at: k); return c == 32 || c == 9 || c == 10 }
        if space(stop - 1) || space(stop) { return count }
        guard isHangul(text.character(at: stop - 1)) || isHangul(text.character(at: stop)) else { return count }
        var k = stop - 1
        while k > at, !space(k) { k -= 1 }
        if k > at { count = k + 1 - at }
        return count
    }
}

final class TextLayout: @unchecked Sendable {
    struct Line {
        let line: CTLine
        let range: NSRange
        let x: CGFloat
        let top: CGFloat
        let baseline: CGFloat
        let bottom: CGFloat
    }
    struct Mark {
        let para: ParagraphStyle
        let number: Int
        let x0: CGFloat
        let baseline: CGFloat
        let font: CGFloat
    }

    let text: NSString
    let rich: RichText
    let lines: [Line]
    let marks: [Mark]
    let height: CGFloat
    let attributed: NSAttributedString
    let widest: CGFloat
    let math: MathPieces?

    init(_ string: String, rich: RichText, width: CGFloat) {
        text = string as NSString
        self.rich = rich
        let plain = rich.isPlain
        let length = text.length
        let black = NoteContent.color(0xFF00_0000)
        let attributed = NSMutableAttributedString(string: string, attributes: [
            NSAttributedString.Key(kCTFontAttributeName as String): TextUnits.font(TextUnits.base),
            NSAttributedString.Key(kCTForegroundColorAttributeName as String): black,
        ])
        if !plain {
            for run in rich.runs where run.end <= length {
                let s = run.style
                var attributes: [NSAttributedString.Key: Any] = [
                    NSAttributedString.Key(kCTFontAttributeName as String): TextUnits.font(TextUnits.fontSize(s.size), bold: s.bold, italic: s.italic),
                ]
                if let color = s.color { attributes[NSAttributedString.Key(kCTForegroundColorAttributeName as String)] = NoteContent.color(color) }
                attributed.addAttributes(attributes, range: NSRange(location: run.start, length: run.end - run.start))
            }
        }
        TextUnits.setHangul(attributed) { i in
            if plain { return (TextUnits.base, false, false) }
            let st = rich.style(at: i)
            return (TextUnits.fontSize(st.size), st.bold, st.italic)
        }
        let math = MathPieces(string, rich: rich, width: width, attributed: attributed) { i in
            plain || i >= length ? TextUnits.base : TextUnits.fontSize(rich.style(at: i).size)
        }
        self.math = math
        self.attributed = attributed
        let typesetter = CTTypesetterCreateWithAttributedString(attributed)

        var paragraphs: [NSRange] = []
        var start = 0
        while true {
            let rest = NSRange(location: start, length: length - start)
            let newline = text.range(of: "\n", options: [], range: rest)
            if newline.location == NSNotFound { paragraphs.append(rest); break }
            paragraphs.append(NSRange(location: start, length: newline.location + 1 - start))
            start = newline.location + 1
        }
        let numbers = RichText.numbers(rich.paragraphs)
        var lines: [Line] = []
        var marks: [Mark] = []
        var y: CGFloat = 0
        var widest: CGFloat = 0
        func sizeAt(_ index: Int) -> CGFloat { plain ? TextUnits.base : TextUnits.fontSize(rich.style(at: index).size) }
        for (index, range) in paragraphs.enumerated() {
            let para = plain || range.length == 0 ? ParagraphStyle.plain : rich.paragraph(index)
            let margin = floor(CGFloat(para.indent) * TextUnits.indent + (para.list != .none ? TextUnits.mark : 0))
            let available = max(1, width - margin)
            let empty = range.length == 0
            var at = range.location
            var first = true
            repeat {
                let end = range.location + range.length
                var count = empty ? 0 : TextUnits.lineBreak(typesetter, text, at: at, width: Double(available), end: end)
                if let math, !empty { count = math.snap(at: at, count: count, end: end) }
                let piece = NSRange(location: at, length: min(count, end - at))
                let line = CTTypesetterCreateLine(typesetter, CFRange(location: piece.location, length: piece.length))
                var size: CGFloat = 0
                if piece.length == 0 {
                    size = length > 0 ? sizeAt(length - 1) : TextUnits.base
                } else {
                    for i in piece.location..<(piece.location + piece.length) { size = max(size, sizeAt(i)) }
                }
                var ascent = TextUnits.ascent(size), descent = TextUnits.descent(size)
                switch math?.metrics(piece.location, piece.location + max(piece.length, 1)) {
                case .fixed(let a, let d): ascent = a; descent = d
                case .atLeast(let a, let d): ascent = max(ascent, a); descent = max(descent, d)
                case nil: break
                }
                let visible = CGFloat(CTLineGetTypographicBounds(line, nil, nil, nil) - CTLineGetTrailingWhitespaceWidth(line))
                widest = max(widest, visible)
                let x: CGFloat = switch para.align {
                case .left: margin
                case .center: margin + (available - visible) / 2
                case .right: margin + available - visible
                }
                lines.append(Line(line: line, range: piece, x: x, top: y, baseline: y + ascent, bottom: y + ascent + descent))
                if first && para.list != .none && !empty {
                    let font = TextUnits.fontSize(plain ? 15 : rich.style(at: range.location).size)
                    marks.append(Mark(para: para, number: index < numbers.count ? numbers[index] : 0,
                                      x0: CGFloat(para.indent) * TextUnits.indent, baseline: y + ascent, font: font))
                }
                first = false
                y += ascent + descent
                at += piece.length
            } while at < range.location + range.length
        }
        if !plain, length == 0 || text.character(at: length - 1) == 10, let last = lines.last {
            let count = paragraphs.count
            let para = rich.paragraph(count - 1)
            if para.list != .none {
                let number = RichText.numbers((0..<count).map { rich.paragraph($0) }).last ?? 0
                let x0 = para.align == .left ? CGFloat(para.indent) * TextUnits.indent : last.x - TextUnits.mark
                let size = length > 0 ? rich.style(at: length - 1).size : 15
                marks.append(Mark(para: para, number: number, x0: x0, baseline: last.baseline, font: TextUnits.fontSize(size)))
            }
        }
        self.lines = lines
        self.marks = marks
        self.widest = widest
        height = y
    }

    func draw(in c: CGContext) {
        c.saveGState()
        defer { c.restoreGState() }
        c.textMatrix = CGAffineTransform(scaleX: 1, y: -1)
        for line in lines {
            for run in rich.runs where run.style.background != nil {
                let s = max(run.start, line.range.location), e = min(run.end, line.range.location + line.range.length)
                guard s < e else { continue }
                let x0 = CTLineGetOffsetForStringIndex(line.line, s, nil), x1 = CTLineGetOffsetForStringIndex(line.line, e, nil)
                c.setFillColor(NoteContent.color(run.style.background!))
                c.fill(CGRect(x: line.x + min(x0, x1), y: line.top, width: abs(x1 - x0), height: line.bottom - line.top))
            }
            c.textPosition = CGPoint(x: line.x, y: line.baseline)
            CTLineDraw(line.line, c)
            for run in rich.runs where run.style.underline || run.style.strike {
                let s = max(run.start, line.range.location), e = min(run.end, line.range.location + line.range.length)
                guard s < e else { continue }
                let x0 = CTLineGetOffsetForStringIndex(line.line, s, nil), x1 = CTLineGetOffsetForStringIndex(line.line, e, nil)
                let size = TextUnits.fontSize(run.style.size), thick = size * 100 / 2048
                c.setFillColor(run.style.color.map(NoteContent.color) ?? NoteContent.color(0xFF00_0000))
                if run.style.underline {
                    c.fill(CGRect(x: line.x + min(x0, x1), y: line.baseline + size * 150 / 2048 - thick / 2, width: abs(x1 - x0), height: thick))
                }
                if run.style.strike {
                    c.fill(CGRect(x: line.x + min(x0, x1), y: line.baseline - size * 528 / 2048 - thick / 2, width: abs(x1 - x0), height: thick))
                }
            }
        }
        math?.draw(in: c, lines: lines)
        for mark in marks { Self.drawMark(mark, in: c) }
    }

    static func drawMark(_ m: Mark, in c: CGContext) {
        let black = NoteContent.color(0xFF00_0000)
        let cx = m.x0 + TextUnits.mark * 0.42
        let cy = m.baseline - m.font * 0.34
        switch m.para.list {
        case .bullet:
            let r = m.font * 0.14
            c.setFillColor(black)
            c.fillEllipse(in: CGRect(x: cx - r, y: cy - r, width: 2 * r, height: 2 * r))
        case .number:
            TextPainter.centered("\(m.number).", in: c, center: CGPoint(x: cx, y: m.baseline), size: m.font, color: black, baseline: true)
        case .check:
            let s = m.font * 0.72
            let box = CGRect(x: cx - s / 2, y: cy - s / 2, width: s, height: s)
            let shape = CGPath(roundedRect: box, cornerWidth: s * 0.2, cornerHeight: s * 0.2, transform: nil)
            if m.para.checked {
                c.setFillColor(NoteContent.color(0xFF36_4D9B))
                c.addPath(shape); c.fillPath()
                c.setStrokeColor(NoteContent.color(0xFFFF_FFFF)); c.setLineWidth(s * 0.13)
                c.setLineCap(.round); c.setLineJoin(.round)
                c.move(to: CGPoint(x: box.minX + s * 0.24, y: box.midY + s * 0.02))
                c.addLine(to: CGPoint(x: box.minX + s * 0.43, y: box.maxY - s * 0.27))
                c.addLine(to: CGPoint(x: box.maxX - s * 0.22, y: box.minY + s * 0.28))
                c.strokePath()
            } else {
                c.setStrokeColor(black); c.setLineWidth(s * 0.1)
                c.addPath(shape); c.strokePath()
            }
        case .none: break
        }
    }

    func boxes(_ start: Int, _ end: Int) -> [CGRect] {
        var out: [CGRect] = []
        for line in lines {
            let s = max(start, line.range.location), e = min(end, line.range.location + line.range.length)
            guard s < e else { continue }
            let x0 = CTLineGetOffsetForStringIndex(line.line, s, nil), x1 = CTLineGetOffsetForStringIndex(line.line, e, nil)
            out.append(CGRect(x: line.x + min(x0, x1), y: line.top, width: abs(x1 - x0), height: line.bottom - line.top))
        }
        return out
    }
}

public enum TextMeasure {
    public static let pad = TextPainter.pad

    public static func height(_ text: String, rich: RichText, boxWidth: CGFloat) -> CGFloat {
        let inner = max(8, (boxWidth - 2 * TextPainter.pad).rounded(.towardZero))
        return TextLayout(text, rich: rich, width: inner).height + 2 * TextPainter.pad
    }

    public static func logicalHeight(aspect: CGFloat) -> CGFloat? {
        guard aspect.isFinite, aspect > 0 else { return nil }
        return TextPainter.logicalHeight(CGRect(x: 0, y: 0, width: 1000, height: 1000 / aspect))
    }

    public static func drawMark(_ para: ParagraphStyle, number: Int, x0: CGFloat, baseline: CGFloat, size: Float, in c: CGContext) {
        TextLayout.drawMark(TextLayout.Mark(para: para, number: number, x0: x0, baseline: baseline, font: TextUnits.fontSize(size)), in: c)
    }
}

enum TextPainter {
    static let pad: CGFloat = 8

    static func logicalHeight(_ rect: CGRect) -> CGFloat? {
        guard rect.width > 0, rect.height > 0 else { return nil }
        let scaled = rect.height / rect.width * 1000
        guard (1...200_000).contains(scaled) else { return nil }
        return scaled.rounded()
    }

    static func box(_ bounds: CGRect, height: CGFloat) -> CGRect {
        CGRect(x: bounds.minX * 1000, y: bounds.minY * height, width: bounds.width * 1000, height: bounds.height * height)
    }

    static func draw(_ blocks: [TypedBlock], in c: CGContext, rect: CGRect, layouts: (TypedBlock, Int) -> TextLayout) {
        guard let height = logicalHeight(rect) else { return }
        c.saveGState()
        defer { c.restoreGState() }
        c.clip(to: rect)
        c.translateBy(x: rect.minX, y: rect.minY)
        c.scaleBy(x: rect.width / 1000, y: rect.height / height)
        for block in blocks {
            let box = box(block.bounds, height: height)
            let width = Int(box.width - 2 * pad)
            guard width >= 8, box.height > pad else { continue }
            let layout = layouts(block, width)
            c.saveGState()
            c.clip(to: box)
            c.translateBy(x: box.minX + pad, y: box.minY + pad)
            layout.draw(in: c)
            if layout.height > box.height - 2 * pad + (layout.math == nil ? 1 : pad) {
                let black = NoteContent.color(0xFF00_0000)
                label("\u{2026}", in: c, at: CGPoint(x: box.width - 2 * pad, y: box.height - pad), size: TextUnits.base, color: black, right: true)
            }
            c.restoreGState()
        }
    }

    static func boxes(_ block: TypedBlock, _ start: Int, _ end: Int, aspect: CGFloat, layout: (TypedBlock, Int) -> TextLayout) -> [CGRect] {
        guard let height = logicalHeight(CGRect(x: 0, y: 0, width: 1000, height: 1000 / aspect)) else { return [] }
        let box = box(block.bounds, height: height)
        let width = Int(box.width - 2 * pad)
        guard width >= 8 else { return [] }
        return layout(block, width).boxes(start, end).compactMap { r in
            let top = box.minY + pad + r.minY, bottom = box.minY + pad + r.maxY
            guard bottom <= box.maxY + 1 else { return nil }
            let left = box.minX + pad + r.minX, right = min(box.minX + pad + r.maxX, box.maxX)
            guard right > left else { return nil }
            return CGRect(x: left / 1000, y: top / height, width: (right - left) / 1000, height: (bottom - top) / height)
        }
    }

    static func label(_ text: String, in c: CGContext, at: CGPoint, size: CGFloat, color: CGColor, right: Bool = false) {
        let line = CTLineCreateWithAttributedString(styled(text, size: size, color: color))
        let width = CGFloat(CTLineGetTypographicBounds(line, nil, nil, nil))
        c.saveGState()
        c.textMatrix = CGAffineTransform(scaleX: 1, y: -1)
        c.textPosition = CGPoint(x: right ? at.x - width : at.x, y: at.y)
        CTLineDraw(line, c)
        c.restoreGState()
    }

    static func centered(_ text: String, in c: CGContext, center: CGPoint, size: CGFloat, color: CGColor, baseline: Bool = true) {
        let line = CTLineCreateWithAttributedString(styled(text, size: size, color: color))
        let width = CGFloat(CTLineGetTypographicBounds(line, nil, nil, nil))
        c.saveGState()
        c.textMatrix = CGAffineTransform(scaleX: 1, y: -1)
        c.textPosition = CGPoint(x: center.x - width / 2, y: center.y)
        CTLineDraw(line, c)
        c.restoreGState()
    }

    static func styled(_ text: String, size: CGFloat, color: CGColor) -> NSAttributedString {
        let out = NSMutableAttributedString(string: text, attributes: [
            NSAttributedString.Key(kCTFontAttributeName as String): TextUnits.font(size),
            NSAttributedString.Key(kCTForegroundColorAttributeName as String): color,
        ])
        TextUnits.setHangul(out) { _ in (size, false, false) }
        return out
    }
}
