import AppKit
import PenLensSync
import SwiftUI

final class StyleBox: NSObject {
    let style: TextStyle
    init(_ style: TextStyle) { self.style = style }
    override func isEqual(_ object: Any?) -> Bool { (object as? StyleBox)?.style == style }
    override var hash: Int { Int(style.size * 10) ^ (style.bold ? 1 : 0) ^ Int(style.color ?? 0) }
}

final class ParaBox: NSObject {
    let para: ParagraphStyle
    init(_ para: ParagraphStyle) { self.para = para }
    override func isEqual(_ object: Any?) -> Bool { (object as? ParaBox)?.para == para }
    override var hash: Int { para.indent ^ (para.list.rawValue << 4) ^ (para.align.rawValue << 8) }
}

extension NSAttributedString.Key {
    static let penStyle = NSAttributedString.Key("kr.penlens.text-style")
    static let penPara = NSAttributedString.Key("kr.penlens.text-paragraph")
}

enum TextFormat: CaseIterable {
    case heading1, heading2, heading3, body1, body2
    var label: String {
        switch self { case .heading1: uiText("text.heading_1"); case .heading2: uiText("text.heading_2"); case .heading3: uiText("text.heading_3"); case .body1: uiText("text.body_1"); case .body2: uiText("text.body_2") }
    }
    var size: Float {
        switch self { case .heading1: 20; case .heading2: 18; case .heading3: 15; case .body1: 14; case .body2: 15 }
    }
    var bold: Bool { self == .heading1 || self == .heading2 || self == .heading3 }
    static func of(_ s: TextStyle) -> TextFormat? { allCases.first { $0.size == s.size && $0.bold == s.bold } }
}

enum TextChoices {
    static let sizes: [Int] = Array(1...22) + [24, 26, 28, 30, 32, 36, 40, 44, 48, 52, 56, 60, 64]
    static var backgrounds: [(UInt32?, String)] { [
        (nil, uiText("text.transparent")), (0xFFFF_3636, uiText("text.red")), (0xFFFF_B426, uiText("text.orangeade")), (0xFFFF_F400, uiText("text.yellow")),
        (0xFF00_EBAD, uiText("text.green")), (0xFF00_37FF, uiText("text.royal_blue")), (0xFFAE_33FF, uiText("text.ultraviolet")), (0xFF25_2525, uiText("text.black")),
    ] }
    static let defaultSwatch: UInt32 = 0xFF25_2525
    static let bodyLeft: CGFloat = 0.045, bodyRight: CGFloat = 0.955, bodyTop: CGFloat = 0.035
}

extension NSColor {
    convenience init(ink: UInt32) {
        self.init(srgbRed: CGFloat((ink >> 16) & 0xFF) / 255, green: CGFloat((ink >> 8) & 0xFF) / 255,
                  blue: CGFloat(ink & 0xFF) / 255, alpha: CGFloat((ink >> 24) & 0xFF) / 255)
    }
}

@MainActor @Observable
final class TextEditState {
    var style = TextStyle.plain
    var para = ParagraphStyle.plain
    var editing = false
    var canUndo = false
    var canRedo = false
    var typing = TextStyle.plain
    var typingChosen = false
    @ObservationIgnored weak var view: PageTextView?

    var startStyle: TextStyle { typingChosen ? typing : TextFace.newStyle }

    func takeStart() -> TextStyle {
        let start = startStyle
        typing = start; typingChosen = false
        return start
    }

    func refresh() {
        guard let view else { editing = false; style = startStyle; para = .plain; return }
        editing = true
        style = view.styleAtCursor()
        para = view.paraAtCursor()
        canUndo = view.history.canUndo
        canRedo = view.history.canRedo
    }

    func toggle(_ get: @escaping (TextStyle) -> Bool, _ set: @escaping (TextStyle, Bool) -> TextStyle) {
        if let view { view.toggle(get, set) } else { let t = startStyle; typing = set(t, !get(t)); typingChosen = true }
        refresh()
    }

    func restyle(_ change: @escaping (TextStyle) -> TextStyle) {
        if let view { view.restyle(change) } else { typing = change(startStyle); typingChosen = true }
        refresh()
    }

    func format(_ f: TextFormat) {
        if let view { view.format(f) } else { typing = startStyle; typing.size = f.size; typing.bold = f.bold; typingChosen = true }
        refresh()
    }

    func paragraphs(_ change: @escaping (ParagraphStyle) -> ParagraphStyle) { view?.paragraphs(change); refresh() }

    func list(_ kind: ParagraphStyle.List) { view?.list(kind); refresh() }

    func undo() { view?.history.undo(); refresh() }
    func redo() { view?.history.redo(); refresh() }
}

final class PageTextView: NSTextView, NSLayoutManagerDelegate {
    var block: TypedBlock
    var isNew: Bool
    let scale: CGFloat
    var minHeight: CGFloat
    var trailingPara = ParagraphStyle.plain
    var done: (() -> Void)?
    var changed: (() -> Void)?
    let history = UndoManager()

    let dark: Bool

    init(block: TypedBlock, isNew: Bool, frame: CGRect, scale: CGFloat, dark: Bool = false) {
        self.dark = dark
        self.block = block
        self.isNew = isNew
        self.scale = scale
        self.minHeight = frame.height
        let storage = NSTextStorage()
        let manager = NSLayoutManager()
        storage.addLayoutManager(manager)
        let inset = TextMeasure.pad * scale
        let container = NSTextContainer(size: NSSize(width: max(8, frame.width - 2 * inset), height: .greatestFiniteMagnitude))
        container.widthTracksTextView = false
        container.lineFragmentPadding = 0
        manager.addTextContainer(container)
        super.init(frame: frame, textContainer: container)
        manager.delegate = self
        textContainerInset = NSSize(width: inset, height: inset)
        autoresizingMask = []
        isVerticallyResizable = false
        isHorizontallyResizable = false
        isRichText = true
        importsGraphics = false
        allowsUndo = true
        usesFontPanel = false
        isAutomaticQuoteSubstitutionEnabled = false
        isAutomaticDashSubstitutionEnabled = false
        isAutomaticTextReplacementEnabled = false
        isContinuousSpellCheckingEnabled = false
        drawsBackground = false
        insertionPointColor = dark ? .white : .black
        focusRingType = .none
    }

    required init?(coder: NSCoder) { fatalError() }
    override init(frame frameRect: NSRect, textContainer container: NSTextContainer?) {
        fatalError("use init(block:isNew:frame:scale:dark:)")
    }

    override var undoManager: UndoManager? { history }
    override func cancelOperation(_ sender: Any?) { done?() }
    override func paste(_ sender: Any?) { pasteAsPlainText(sender) }

    func attributes(_ s: TextStyle, _ p: ParagraphStyle) -> [NSAttributedString.Key: Any] {
        let size = TextUnits.fontSize(s.size) * scale
        var attrs: [NSAttributedString.Key: Any] = [
            .font: TextFace.family == .sans ? NSFont.systemFont(ofSize: size, weight: s.bold ? .bold : .regular)
                : TextFace.typing(size, bold: s.bold) as NSFont,
            .foregroundColor: NSColor(ink: NoteColors.shown(s.color ?? 0xFF00_0000, dark: dark)),
            .paragraphStyle: paragraphStyle(p),
            .penStyle: StyleBox(s),
            .penPara: ParaBox(p),
        ]
        if s.italic { attrs[.obliqueness] = 0.25 }
        if s.underline { attrs[.underlineStyle] = NSUnderlineStyle.single.rawValue }
        if s.strike { attrs[.strikethroughStyle] = NSUnderlineStyle.single.rawValue }
        if let bg = s.background { attrs[.backgroundColor] = NSColor(ink: NoteColors.shown(bg, dark: dark)) }
        return attrs
    }

    private func paragraphStyle(_ p: ParagraphStyle) -> NSParagraphStyle {
        let style = NSMutableParagraphStyle()
        let margin = floor(CGFloat(p.indent) * TextUnits.indent + (p.list != .none ? TextUnits.mark : 0)) * scale
        style.firstLineHeadIndent = margin
        style.headIndent = margin
        style.alignment = switch p.align { case .left: .left; case .center: .center; case .right: .right }
        style.lineBreakMode = .byWordWrapping
        style.lineBreakStrategy = [.hangulWordPriority]
        return style
    }

    func load(_ text: String, rich: RichText) {
        let out = NSMutableAttributedString()
        let ns = text as NSString
        let ranges = Self.paragraphRanges(ns)
        for (i, range) in ranges.enumerated() {
            let para = rich.paragraph(i)
            var at = range.location
            while at < range.location + range.length {
                let style = rich.style(at: at)
                var end = at + 1
                while end < range.location + range.length, rich.style(at: end) == style { end += 1 }
                out.append(NSAttributedString(string: ns.substring(with: NSRange(location: at, length: end - at)),
                                              attributes: attributes(style, para)))
                at = end
            }
        }
        textStorage?.setAttributedString(out)
        trailingPara = ranges.last.map { $0.length == 0 ? rich.paragraph(ranges.count - 1) : .plain } ?? .plain
        let last = ns.length > 0 ? rich.style(at: ns.length - 1) : .plain
        typingAttributes = attributes(last, ranges.last?.length == 0 ? trailingPara : rich.paragraph(max(0, ranges.count - 1)))
        history.removeAllActions()
    }

    func current() -> (String, RichText) {
        guard let storage = textStorage else { return ("", .plain) }
        let ns = storage.string as NSString
        var runs: [StyleRun] = []
        storage.enumerateAttribute(.penStyle, in: NSRange(location: 0, length: ns.length)) { value, range, _ in
            let style = (value as? StyleBox)?.style ?? .plain
            if let last = runs.last, last.style == style, last.end == range.location {
                runs[runs.count - 1] = StyleRun(start: last.start, end: range.location + range.length, style: style)
            } else {
                runs.append(StyleRun(start: range.location, end: range.location + range.length, style: style))
            }
        }
        let paras = Self.paragraphRanges(ns).map { para(of: $0) }
        return (storage.string, RichText(runs: runs, paragraphs: paras))
    }

    static func paragraphRanges(_ ns: NSString) -> [NSRange] {
        var out: [NSRange] = []
        var start = 0
        while true {
            let rest = NSRange(location: start, length: ns.length - start)
            let newline = ns.range(of: "\n", options: [], range: rest)
            if newline.location == NSNotFound { out.append(rest); return out }
            out.append(NSRange(location: start, length: newline.location + 1 - start))
            start = newline.location + 1
        }
    }

    private func para(of range: NSRange) -> ParagraphStyle {
        guard range.length > 0, let storage = textStorage else { return trailingPara }
        return (storage.attribute(.penPara, at: range.location, effectiveRange: nil) as? ParaBox)?.para ?? .plain
    }

    private func paragraphIndex(at location: Int) -> Int {
        let ranges = Self.paragraphRanges(string as NSString)
        return ranges.firstIndex { location >= $0.location && location < $0.location + max($0.length, 1) } ?? ranges.count - 1
    }

    func styleAtCursor() -> TextStyle {
        let sel = selectedRange()
        if sel.length == 0 { return (typingAttributes[.penStyle] as? StyleBox)?.style ?? .plain }
        return (textStorage?.attribute(.penStyle, at: sel.location, effectiveRange: nil) as? StyleBox)?.style ?? .plain
    }

    func paraAtCursor() -> ParagraphStyle {
        let ranges = Self.paragraphRanges(string as NSString)
        return para(of: ranges[paragraphIndex(at: selectedRange().location)])
    }

    private func change(_ range: NSRange, _ edit: (NSTextStorage) -> Void) {
        guard let storage = textStorage, shouldChangeText(in: range, replacementString: nil) else { return }
        storage.beginEditing()
        edit(storage)
        storage.endEditing()
        didChangeText()
    }

    private func restyleRange(_ range: NSRange, _ f: (TextStyle) -> TextStyle) {
        change(range) { storage in
            storage.enumerateAttributes(in: range) { attrs, sub, _ in
                let s = (attrs[.penStyle] as? StyleBox)?.style ?? .plain
                let p = (attrs[.penPara] as? ParaBox)?.para ?? .plain
                storage.setAttributes(attributes(f(s), p), range: sub)
            }
        }
    }

    private func setTyping(_ f: (TextStyle) -> TextStyle) {
        let s = (typingAttributes[.penStyle] as? StyleBox)?.style ?? .plain
        typingAttributes = attributes(f(s), paraAtCursor())
        changed?()
    }

    func toggle(_ get: (TextStyle) -> Bool, _ set: (TextStyle, Bool) -> TextStyle) {
        let sel = selectedRange()
        guard sel.length > 0, let storage = textStorage else {
            setTyping { set($0, !get($0)) }
            return
        }
        var all = true
        storage.enumerateAttribute(.penStyle, in: sel) { value, _, _ in if !get((value as? StyleBox)?.style ?? .plain) { all = false } }
        restyleRange(sel) { set($0, !all) }
        setTyping { set($0, !all) }
    }

    func restyle(_ f: (TextStyle) -> TextStyle) {
        let sel = selectedRange()
        if sel.length > 0 { restyleRange(sel, f) }
        setTyping(f)
    }

    func format(_ f: TextFormat) {
        let range = (string as NSString).paragraphRange(for: selectedRange())
        if range.length > 0 { restyleRange(range) { var s = $0; s.size = f.size; s.bold = f.bold; return s } }
        setTyping { var s = $0; s.size = f.size; s.bold = f.bold; return s }
    }

    func paragraphs(_ f: (ParagraphStyle) -> ParagraphStyle) {
        let ns = string as NSString
        let ranges = Self.paragraphRanges(ns)
        let sel = selectedRange()
        let first = paragraphIndex(at: sel.location)
        let last = paragraphIndex(at: max(sel.location, sel.location + sel.length - 1))
        for i in first...max(first, last) {
            let r = ranges[i]
            if r.length == 0 { trailingPara = f(trailingPara); continue }
            let next = f(para(of: r))
            change(r) { storage in
                storage.enumerateAttributes(in: r) { attrs, sub, _ in
                    storage.setAttributes(attributes((attrs[.penStyle] as? StyleBox)?.style ?? .plain, next), range: sub)
                }
            }
        }
        typingAttributes = attributes(styleAtCursor(), paraAtCursor())
        needsDisplay = true
        changed?()
    }

    func list(_ kind: ParagraphStyle.List) {
        let ranges = Self.paragraphRanges(string as NSString)
        let sel = selectedRange()
        let first = paragraphIndex(at: sel.location)
        let last = paragraphIndex(at: max(sel.location, sel.location + sel.length - 1))
        let all = (first...max(first, last)).allSatisfy { para(of: ranges[$0]).list == kind }
        paragraphs { var p = $0; p.list = all ? .none : kind; p.checked = false; return p }
    }

    override func insertNewline(_ sender: Any?) {
        let ns = string as NSString
        let sel = selectedRange()
        let index = paragraphIndex(at: sel.location)
        let ranges = Self.paragraphRanges(ns)
        let range = ranges[index]
        let here = para(of: range)
        let content = range.length - (range.length > 0 && ns.character(at: range.location + range.length - 1) == 10 ? 1 : 0)
        if sel.length == 0, content == 0, here.list != .none {
            paragraphs { var p = $0; p.list = .none; p.checked = false; return p }
            return
        }
        typingAttributes = attributes(styleAtCursor(), here)
        super.insertNewline(sender)
        var fresh = here
        fresh.checked = false
        let after = Self.paragraphRanges(string as NSString)
        let next = paragraphIndex(at: selectedRange().location)
        guard next < after.count else { return }
        if after[next].length == 0 { trailingPara = fresh } else if fresh != here {
            let r = after[next]
            change(r) { storage in
                storage.enumerateAttributes(in: r) { attrs, sub, _ in
                    storage.setAttributes(attributes((attrs[.penStyle] as? StyleBox)?.style ?? .plain, fresh), range: sub)
                }
            }
        }
        typingAttributes = attributes(styleAtCursor(), fresh)
        needsDisplay = true
    }

    override func deleteBackward(_ sender: Any?) {
        let sel = selectedRange()
        let ranges = Self.paragraphRanges(string as NSString)
        let index = paragraphIndex(at: sel.location)
        if sel.length == 0, index < ranges.count, ranges[index].location == sel.location, para(of: ranges[index]).list != .none {
            paragraphs { var p = $0; p.list = .none; p.checked = false; return p }
            return
        }
        super.deleteBackward(sender)
    }

    func mathAtCursor() -> (range: NSRange, tex: String, display: Bool)? {
        let text = string
        guard MathDraw.mayHave(text) else { return nil }
        let at = selectedRange().location
        guard let m = MathText.parse(text).math.first(where: { at > $0.start && at < $0.end }) else { return nil }
        let tex = (text as NSString).substring(with: NSRange(location: m.texStart, length: m.texEnd - m.texStart))
        return (NSRange(location: m.start, length: m.end - m.start), tex, m.kind == .display)
    }

    func insertMath(_ tex: String, display: Bool, replacing: NSRange?) {
        let ns = string as NSString
        let range = replacing.map { NSIntersectionRange($0, NSRange(location: 0, length: ns.length)) } ?? selectedRange()
        let body = tex.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: #"(?<!\\)\$"#, with: #"\\\$"#, options: .regularExpression)
        let before = display && range.location > 0 && ns.character(at: range.location - 1) != 10 ? "\n" : ""
        let end = NSMaxRange(range)
        let after = display && end < ns.length && ns.character(at: end) != 10 ? "\n" : ""
        let mark = display ? "$$" : "$"
        put(before + mark + body + mark + after, over: range, back: (after as NSString).length)
    }

    func insertPlain(_ value: String) { put(value, over: selectedRange(), back: 0) }

    private func put(_ value: String, over range: NSRange, back: Int) {
        window?.makeFirstResponder(self)
        insertText(value, replacementRange: range)
        let length = (string as NSString).length
        setSelectedRange(NSRange(location: min(length, range.location + (value as NSString).length - back), length: 0))
    }

    override func didChangeText() {
        super.didChangeText()
        needsDisplay = true
        changed?()
    }

    override func setSelectedRanges(_ ranges: [NSValue], affinity: NSSelectionAffinity, stillSelecting: Bool) {
        super.setSelectedRanges(ranges, affinity: affinity, stillSelecting: stillSelecting)
        let sel = selectedRange()
        if sel.length == 0, sel.location == (string as NSString).length,
           (string.isEmpty || string.hasSuffix("\n")) {
            typingAttributes = attributes(styleAtCursor(), trailingPara)
        }
        if !stillSelecting { changed?() }
    }

    func layoutManager(_ layoutManager: NSLayoutManager, shouldSetLineFragmentRect lineFragmentRect: UnsafeMutablePointer<NSRect>,
                       lineFragmentUsedRect: UnsafeMutablePointer<NSRect>, baselineOffset: UnsafeMutablePointer<CGFloat>,
                       in textContainer: NSTextContainer, forGlyphRange glyphRange: NSRange) -> Bool {
        let chars = layoutManager.characterRange(forGlyphRange: glyphRange, actualGlyphRange: nil)
        var size: Float = 0
        if let storage = textStorage, chars.length > 0 {
            storage.enumerateAttribute(.penStyle, in: chars) { value, _, _ in size = max(size, (value as? StyleBox)?.style.size ?? 15) }
        }
        if size == 0 { size = (typingAttributes[.penStyle] as? StyleBox)?.style.size ?? 15 }
        let font = TextUnits.fontSize(size)
        let ascent = TextUnits.ascent(font) * scale, height = (TextUnits.ascent(font) + TextUnits.descent(font)) * scale
        lineFragmentRect.pointee.size.height = height
        lineFragmentUsedRect.pointee.size.height = height
        baselineOffset.pointee = ascent
        return true
    }

    private func marks() -> [(ParagraphStyle, Int, CGRect, CGFloat, Float)] {
        guard let manager = layoutManager, let container = textContainer else { return [] }
        let ns = string as NSString
        let ranges = Self.paragraphRanges(ns)
        let paras = ranges.map { para(of: $0) }
        guard paras.contains(where: { $0.list != .none }) else { return [] }
        let numbers = RichText.numbers(paras)
        let origin = textContainerOrigin
        var out: [(ParagraphStyle, Int, CGRect, CGFloat, Float)] = []
        for (i, range) in ranges.enumerated() where paras[i].list != .none {
            let size: Float
            let line: CGRect
            let baseline: CGFloat
            if range.length > 0 {
                let glyph = manager.glyphIndexForCharacter(at: range.location)
                line = manager.lineFragmentRect(forGlyphAt: glyph, effectiveRange: nil)
                baseline = line.minY + manager.location(forGlyphAt: glyph).y
                size = (textStorage?.attribute(.penStyle, at: range.location, effectiveRange: nil) as? StyleBox)?.style.size ?? 15
            } else {
                line = manager.extraLineFragmentRect
                size = (typingAttributes[.penStyle] as? StyleBox)?.style.size ?? 15
                baseline = line.minY + TextUnits.ascent(TextUnits.fontSize(size)) * scale
                if line.isEmpty, ns.length > 0 { continue }
            }
            _ = container
            let x0 = CGFloat(paras[i].indent) * TextUnits.indent * scale
            let box = CGRect(x: origin.x + x0, y: origin.y + line.minY, width: TextUnits.mark * scale, height: max(line.height, 1))
            out.append((paras[i], numbers[i], box, origin.y + baseline, size))
        }
        return out
    }

    override func draw(_ dirtyRect: NSRect) {
        super.draw(dirtyRect)
        guard let c = NSGraphicsContext.current?.cgContext else { return }
        for (para, number, box, baseline, size) in marks() where box.insetBy(dx: -4, dy: -4).intersects(dirtyRect) {
            c.saveGState()
            c.translateBy(x: box.minX, y: 0)
            c.scaleBy(x: scale, y: scale)
            TextMeasure.drawMark(para, number: number, x0: 0, baseline: baseline / scale, size: size, in: c)
            c.restoreGState()
        }
    }

    @discardableResult
    func tickCheck(at windowPoint: NSPoint) -> Bool {
        let p = convert(windowPoint, from: nil)
        guard let hit = marks().first(where: { $0.0.list == .check && $0.2.contains(p) }) else { return false }
        let ranges = Self.paragraphRanges(string as NSString)
        guard let i = ranges.firstIndex(where: { r in
            guard r.length > 0, let manager = layoutManager else { return false }
            let line = manager.lineFragmentRect(forGlyphAt: manager.glyphIndexForCharacter(at: r.location), effectiveRange: nil)
            return abs(textContainerOrigin.y + line.minY - hit.2.minY) < 0.5
        }) else { return false }
        let keep = selectedRange()
        setSelectedRange(NSRange(location: ranges[i].location, length: 0))
        paragraphs { var q = $0; q.checked.toggle(); return q }
        setSelectedRange(keep)
        return true
    }

    override func mouseDown(with event: NSEvent) {
        if tickCheck(at: event.locationInWindow) { return }
        super.mouseDown(with: event)
    }

    func neededHeight() -> CGFloat {
        guard let manager = layoutManager, let container = textContainer else { return frame.height }
        manager.ensureLayout(for: container)
        return ceil(manager.usedRect(for: container).height + 2 * textContainerInset.height)
    }
}

struct TextToolbar: View {
    @Bindable var text: TextEditState
    let handwriting: () -> Void
    let insertBox: () -> Void
    var math: () -> Void = {}
    var calculator: () -> Void = {}
    var covered = false
    @State private var card: String?

    var body: some View {
        HStack(spacing: 2) {
            Button(action: handwriting) {
                Icon(name: "ic_handwriting", size: 24, tint: Pal.ink)
                    .frame(width: 40, height: 40)
                    .overlay(Circle().strokeBorder(Pal.border, lineWidth: 1))
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressStyle(radius: 20)).help(uiText("text.handwriting_mode"))
            divider
            toggle("ic_square_check", uiText("text.checklist"), text.para.list == .check) { text.list(.check) }
            colorButton("ic_text_color", uiText("text.text_color"), bar: text.style.color ?? 0xFF00_0000, id: "color") { colorCard }
            colorButton("ic_text_bg", uiText("text.text_background_color"), bar: text.style.background, id: "bg") { backgroundCard }
            drop("ic_text_format", nil, uiText("text.text_style"), id: "format") { formatMenu }
            drop(nil, size(text.style.size), uiText("text.size"), id: "size") { sizeList }
            IconButton(icon: "ic_undo_2", help: uiText("text.undo_z"), box: 40) { text.undo() }
                .disabled(!text.canUndo).opacity(text.canUndo ? 1 : 0.35)
            IconButton(icon: "ic_redo_2", help: uiText("text.redo_z"), box: 40) { text.redo() }
                .disabled(!text.canRedo).opacity(text.canRedo ? 1 : 0.35)
            divider
            toggle("ic_bold", uiText("text.bold_b"), text.style.bold) { text.toggle({ $0.bold }) { var s = $0; s.bold = $1; return s } }
            toggle("ic_italic", uiText("text.italic_i"), text.style.italic) { text.toggle({ $0.italic }) { var s = $0; s.italic = $1; return s } }
            toggle("ic_underline", uiText("text.underline_u"), text.style.underline) { text.toggle({ $0.underline }) { var s = $0; s.underline = $1; return s } }
            toggle("ic_strikethrough", uiText("text.strikethrough"), text.style.strike) { text.toggle({ $0.strike }) { var s = $0; s.strike = $1; return s } }
            divider
            toggle("ic_list_ordered", uiText("text.numbered_list"), text.para.list == .number) { text.list(.number) }
            toggle("ic_list_bullet", uiText("text.bulleted_list"), text.para.list == .bullet) { text.list(.bullet) }
            drop(alignIcon(text.para.align), nil, uiText("text.alignment"), id: "align") { alignCard }
            IconButton(icon: "ic_indent_increase", help: uiText("text.increase_indent"), box: 40) { text.paragraphs { var p = $0; p.indent = min(8, p.indent + 1); return p } }
            IconButton(icon: "ic_indent_decrease", help: uiText("text.decrease_indent"), box: 40) { text.paragraphs { var p = $0; p.indent = max(0, p.indent - 1); return p } }
                .disabled(text.para.indent == 0).opacity(text.para.indent > 0 ? 1 : 0.35)
            divider
            IconButton(icon: "ic_text_box", help: uiText("insert.textbox"), box: 40, action: insertBox)
            IconButton(icon: "ic_sigma", help: uiText("수식 넣기"), box: 40, action: math)
            IconButton(icon: "ic_calculator", help: uiText("공학용 계산기"), box: 40, action: calculator)
        }
        .padding(.horizontal, 10)
        .frame(height: 52)
        .background {
            Group {
                Button("") { text.toggle({ $0.bold }) { var s = $0; s.bold = $1; return s } }.keyboardShortcut("b")
                Button("") { text.toggle({ $0.italic }) { var s = $0; s.italic = $1; return s } }.keyboardShortcut("i")
                Button("") { text.toggle({ $0.underline }) { var s = $0; s.underline = $1; return s } }.keyboardShortcut("u")
            }
            .opacity(0).allowsHitTesting(false)
        }
        .onChange(of: covered) { _, now in if now { card = nil } }
    }

    private var divider: some View {
        Rectangle().fill(Pal.border).frame(width: 1, height: 24).padding(.horizontal, 6)
    }

    private func size(_ s: Float) -> String { s == s.rounded() ? String(Int(s)) : String(format: "%.1f", s) }

    private func alignIcon(_ a: ParagraphStyle.Align) -> String {
        switch a { case .left: "ic_align_left"; case .center: "ic_align_center"; case .right: "ic_align_right" }
    }

    private func toggle(_ icon: String, _ help: String, _ on: Bool, _ run: @escaping () -> Void) -> some View {
        IconButton(icon: icon, help: help, selected: on, box: 40, action: run)
    }

    private func binding(_ id: String) -> Binding<Bool> {
        Binding(get: { card == id }, set: { if !$0 { card = nil } })
    }

    private func colorButton<C: View>(_ icon: String, _ help: String, bar: UInt32?, id: String, @ViewBuilder content: @escaping () -> C) -> some View {
        Button { card = id } label: {
            VStack(spacing: 2) {
                Icon(name: icon, size: 22, tint: Pal.ink)
                RoundedRectangle(cornerRadius: 1.5)
                    .fill(bar.map { Color(ink: $0) } ?? .clear)
                    .overlay(RoundedRectangle(cornerRadius: 1.5).strokeBorder(bar == nil ? Pal.border : .clear, lineWidth: 1))
                    .frame(width: 20, height: 4)
            }
            .frame(width: 40, height: 40)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressStyle(radius: 12)).help(help)
        .popover(isPresented: binding(id), arrowEdge: .bottom) { content().padding(14).escCloses("text") { card = nil }.popoverPaper() }
    }

    private func drop<C: View>(_ icon: String?, _ label: String?, _ help: String, id: String, @ViewBuilder content: @escaping () -> C) -> some View {
        Button { card = id } label: {
            HStack(spacing: 2) {
                if let icon { Icon(name: icon, size: 22, tint: Pal.ink) }
                if let label { Text(label).font(.pen(15)).foregroundStyle(Pal.ink).frame(minWidth: 22) }
                Icon(name: "ic_caret_down", size: 14, tint: Pal.muted)
            }
            .frame(width: 56, height: 40)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressStyle(radius: 12)).help(help)
        .popover(isPresented: binding(id), arrowEdge: .bottom) { content().escCloses("text") { card = nil }.popoverPaper() }
    }

    private var colorCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(uiText("text.text_color")).font(.pen(15, true)).foregroundStyle(Pal.ink)
            ColorGrid(chosen: text.style.color ?? TextChoices.defaultSwatch) { c in text.restyle { var s = $0; s.color = c; return s }; card = nil }
        }
        .frame(width: 320)
    }

    private var backgroundCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(uiText("text.text_background_color")).font(.pen(15, true)).foregroundStyle(Pal.ink)
            HStack(spacing: 6) {
                ForEach(TextChoices.backgrounds, id: \.1) { c, name in
                    Button { text.restyle { var s = $0; s.background = c; return s }; card = nil } label: {
                        Circle().fill(c.map { Color(ink: $0) } ?? .white)
                            .overlay(Circle().strokeBorder(Pal.border, lineWidth: 1))
                            .overlay { if c == text.style.background { Icon(name: "ic_check", size: 14, tint: c == nil ? Pal.ink : .white) } }
                            .frame(width: 26, height: 26).frame(width: 34, height: 36).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain).help(name)
                }
            }
        }
    }

    private var formatMenu: some View {
        VStack(spacing: 0) {
            ForEach(TextFormat.allCases, id: \.self) { f in
                let chosen = TextFormat.of(text.style) == f
                Button { text.format(f); card = nil } label: {
                    HStack {
                        Text(f.label).font(.system(size: CGFloat(f.size) * 1.2, weight: f.bold ? .bold : .regular))
                            .foregroundStyle(chosen ? Pal.accent : Pal.ink)
                        Spacer()
                        if chosen { Icon(name: "ic_check", size: 18, tint: Pal.accent) }
                    }
                    .padding(.horizontal, 18).frame(width: 200, height: 46).contentShape(Rectangle())
                }
                .buttonStyle(PressStyle(radius: 0))
            }
            Divider().padding(.vertical, 4)
            Text(uiText("글꼴")).font(.pen(12)).foregroundStyle(Pal.muted)
                .padding(.horizontal, 18).frame(width: 200, alignment: .leading).padding(.bottom, 2)
            ForEach(TextFace.Family.allCases, id: \.self) { f in
                let chosen = TextFace.family == f
                Button { TextFace.setFamily(f); card = nil } label: {
                    HStack {
                        Text(uiText(f.label)).font(Font(TextFace.typing(15, bold: false, in: f)))
                            .foregroundStyle(chosen ? Pal.accent : Pal.ink)
                        Spacer()
                        if chosen { Icon(name: "ic_check", size: 18, tint: Pal.accent) }
                    }
                    .padding(.horizontal, 18).frame(width: 200, height: 40).contentShape(Rectangle())
                }
                .buttonStyle(PressStyle(radius: 0)).help(uiText("모든 글상자를 %@로 보여요", uiText(f.label)))
            }
        }
        .padding(.vertical, 6)
    }

    private var sizeList: some View {
        ScrollViewReader { reader in
            ScrollView {
                VStack(spacing: 0) {
                    ForEach(TextChoices.sizes, id: \.self) { n in
                        let chosen = Float(n) == text.style.size
                        Button { text.restyle { var s = $0; s.size = Float(n); return s }; card = nil } label: {
                            HStack {
                                Text("\(n)").font(.pen(15, chosen)).foregroundStyle(chosen ? Pal.accent : Pal.ink)
                                Spacer()
                                if chosen { Icon(name: "ic_check", size: 16, tint: Pal.accent) }
                            }
                            .padding(.horizontal, 16).frame(width: 110, height: 38).contentShape(Rectangle())
                        }
                        .buttonStyle(PressStyle(radius: 0)).id(n)
                    }
                }
                .padding(.vertical, 4)
            }
            .frame(width: 110, height: 38 * 5 + 8)
            .onAppear { reader.scrollTo(Int(text.style.size), anchor: .center) }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) { newSizeRow }
    }

    private var newSizeRow: some View {
        let now = text.style.size, already = TextFace.newSize == now
        return VStack(spacing: 0) {
            Divider()
            Button {
                TextFace.setNewSize(now); card = nil
                text.refresh()
            } label: {
                Text(already ? uiText("새 글상자 기본 크기") : uiText("새 글상자 기본으로")).font(.pen(12))
                    .foregroundStyle(already ? Pal.muted : Pal.accent)
                    .padding(.horizontal, 12).frame(width: 110, height: 34, alignment: .leading).contentShape(Rectangle())
            }
            .buttonStyle(PressStyle(radius: 0)).disabled(already)
            .help(already ? uiText("지금 크기가 새 글상자 기본 크기예요") : uiText("%@ 크기로 새 글상자를 시작해요", "\(Int(now))"))
        }
    }

    private var alignCard: some View {
        HStack(spacing: 6) {
            ForEach([ParagraphStyle.Align.left, .center, .right], id: \.self) { a in
                IconButton(icon: alignIcon(a), help: a == .left ? uiText("text.align_left") : a == .center ? uiText("text.align_center") : uiText("text.align_right"),
                           selected: text.para.align == a, box: 40) {
                    text.paragraphs { var p = $0; p.align = a; return p }
                    card = nil
                }
            }
        }
        .padding(8)
    }
}

struct ColorGrid: View {
    let chosen: UInt32
    let pick: (UInt32) -> Void
    @State private var custom = Color.black

    static var sets: [[(UInt32, String)]] { [
        [(0xFFFF_3636, uiText("text.red")), (0xFFFF_CB30, uiText("text.orangeade")), (0xFFF7_EB00, uiText("text.yellow")), (0xFF2F_EBD2, uiText("text.green")),
         (0xFF33_96FF, uiText("text.norwegian_blue")), (0xFF14_47FF, uiText("text.royal_blue")), (0xFF99_33FF, uiText("text.ultraviolet")), (0xFF25_2525, uiText("text.black"))],
        [(0xFFE9_1E63, uiText("text.virtue_pink")), (0xFFFF_7043, uiText("text.vibrant_orange")), (0xFFFF_C107, uiText("text.spectra_yellow")), (0xFFCD_DC39, uiText("text.limeade")),
         (0xFF00_BCD4, uiText("text.blue_cura_ao")), (0xFF2B_61FB, uiText("text.strong_blue")), (0xFF79_5548, uiText("text.friar_brown")), (0xFF9D_9D9D, uiText("text.neutral_gray"))],
        [(0xFFFB_E156, uiText("text.pale_yellow")), (0xFFF0_5268, uiText("text.deep_pink")), (0xFF6C_DD8F, uiText("text.bright_green")), (0xFF72_89FF, uiText("text.warm_blue")),
         (0xFFDA_DADA, uiText("text.light_gray")), (0xFF67_6767, uiText("text.dark_gray")), (0xFFFF_C000, uiText("text.warm_yellow")), (0xFF37_D366, uiText("text.green_apple"))],
        [(0xFFEF_806C, uiText("text.coral")), (0xFFD9_4D3C, uiText("text.red_clay")), (0xFF12_3644, uiText("text.ombre_blue")), (0xFF3F_8881, uiText("text.bottle_green")),
         (0xFF60_88B1, uiText("text.captain_s_blue")), (0xFF50_479A, uiText("text.navy")), (0xFFA5_6133, uiText("text.leather_brown")), (0xFFCE_B8A1, uiText("text.ch_teau_gray"))],
    ] }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(0..<Self.sets.count, id: \.self) { row in
                HStack(spacing: 4) {
                    ForEach(Self.sets[row], id: \.0) { ink, name in
                        let on = chosen & 0x00FF_FFFF == ink & 0x00FF_FFFF
                        Button { pick(ink) } label: {
                            Circle().fill(Color(ink: ink)).frame(width: 26, height: 26)
                                .overlay(Circle().strokeBorder(Pal.border.opacity(ink == 0xFFDA_DADA ? 1 : 0), lineWidth: 1))
                                .overlay { if on { Icon(name: "ic_check", size: 14, tint: ink == 0xFFF7_EB00 || ink == 0xFFDA_DADA ? Pal.ink : .white) } }
                                .frame(width: 34, height: 32).contentShape(Rectangle())
                        }
                        .buttonStyle(.plain).help(name)
                    }
                }
            }
            HStack(spacing: 8) {
                ColorPicker("", selection: Binding(get: { Color(ink: chosen) }, set: { picked in
                    if let c = NSColor(picked).usingColorSpace(.sRGB) {
                        let r = UInt32((c.redComponent * 255).rounded()), g = UInt32((c.greenComponent * 255).rounded())
                        let b = UInt32((c.blueComponent * 255).rounded())
                        pick(0xFF00_0000 | (r << 16) | (g << 8) | b)
                    }
                }), supportsOpacity: false)
                .labelsHidden().frame(width: 30)
                Text(uiText("text.spectrum")).font(.pen(13)).foregroundStyle(Pal.muted)
            }
            .padding(.top, 4)
        }
    }
}
