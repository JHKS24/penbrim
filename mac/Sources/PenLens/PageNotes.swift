import AppKit
import PenLensSync
import SwiftUI

@MainActor
protocol PageNotesHost: AnyObject {
    func noteRect(slot: Int) -> CGRect?
    func noteSlot(atY y: CGFloat) -> Int?
    func saveNotes(_ notes: [PageNote]) -> Bool
    func noteRemoved(_ note: PageNote, undo: @escaping () -> Void)
}

@MainActor
final class PageNotesLayer: NSView {
    weak var host: PageNotesHost?
    private(set) var notes: [PageNote] = []
    private var tabs: [String: NoteTab] = [:]
    private var openId: String?
    private var card: NSHostingView<NoteCard>?
    private var model: NoteCardModel?
    private var saveSoon: DispatchWorkItem?

    static let tabHeight: CGFloat = 24
    static let tabMax: CGFloat = 132
    static let cardWidth: CGFloat = 272
    static let overlap: CGFloat = 3

    override var isFlipped: Bool { true }
    override func hitTest(_ point: NSPoint) -> NSView? {
        let hit = super.hitTest(point)
        return hit === self ? nil : hit
    }

    var isOpen: Bool { card != nil }

    func load(_ next: [PageNote]) {
        let mine = model.flatMap { $0.dirty ? current() : nil }
        notes = mine.map { m in next.filter { $0.id != m.id } + [m] } ?? next
        if let open = openId, !notes.contains(where: { $0.id == open }) { dropCard() }
        rebuildTabs()
        place()
    }

    func add(slot: Int) {
        guard let note = put(slot: slot, title: "", body: "") else { return }
        open(note.id, focus: true)
    }

    @discardableResult
    func tuck(slot: Int, title: String, body: String) -> PageNote? {
        guard let note = put(slot: slot, title: title, body: body) else { return nil }
        fold(note)
        return note
    }

    private func put(slot: Int, title: String, body: String) -> PageNote? {
        flush()
        let taken = notes.filter { $0.slot == slot }.map(\.y)
        var y = 0.06
        while taken.contains(where: { abs($0 - y) < 0.05 }) && y < 0.94 { y += 0.06 }
        let note = PageNote(id: UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased(), slot: slot, y: y,
                            title: title, body: body, color: PageNotes.colors[notes.count % PageNotes.colors.count],
                            updatedAt: Int64(Date().timeIntervalSince1970 * 1000))
        guard host?.saveNotes(notes + [note]) == true else { return nil }
        notes.append(note)
        rebuildTabs()
        place()
        return note
    }

    private func fold(_ note: PageNote) {
        guard !NSWorkspace.shared.accessibilityDisplayShouldReduceMotion, let tab = tabs[note.id], !tab.isHidden else { return }
        let renderer = ImageRenderer(content: FoldPaper(note: note))
        renderer.scale = window?.backingScaleFactor ?? 2
        guard let image = renderer.nsImage else { return }
        let margin: CGFloat = 10
        let w = image.size.width, h = min(image.size.height, bounds.height - 2 * margin)
        let x = bounds.width - tab.frame.maxX >= w + margin ? tab.frame.maxX + 6 : max(margin, tab.frame.minX - w - 6)
        let y = min(max(margin, tab.frame.minY - 8), max(margin, bounds.height - h - margin))
        let paper = NSImageView(image: image)
        paper.imageScaling = .scaleAxesIndependently
        paper.wantsLayer = true
        paper.shadow = {
            let s = NSShadow(); s.shadowColor = NSColor.black.withAlphaComponent(0.18); s.shadowBlurRadius = 10
            s.shadowOffset = NSSize(width: 0, height: -4); return s
        }()
        paper.setAccessibilityElement(false)
        paper.frame = CGRect(x: x, y: y + 6, width: w, height: h)
        paper.alphaValue = 0
        addSubview(paper)
        tab.alphaValue = 0
        Task { @MainActor in
            await NSAnimationContext.runAnimationGroup { ctx in
                ctx.duration = 0.16
                ctx.timingFunction = CAMediaTimingFunction(controlPoints: 0, 0, 0.58, 1)
                paper.animator().alphaValue = 1
                paper.animator().frame.origin.y = y
            }
            try? await Task.sleep(nanoseconds: 520_000_000)
            let start = paper.frame
            let steps = 18
            for i in 1...steps {
                let t = CGFloat(i) / CGFloat(steps)
                let e = 1 - pow(1 - t, 3)
                let end = tab.frame
                paper.frame = CGRect(x: start.minX + (end.minX - start.minX) * e, y: start.minY + (end.minY - start.minY) * e,
                                     width: start.width + (end.width - start.width) * e, height: start.height + (end.height - start.height) * e)
                paper.alphaValue = t < 0.6 ? 1 : 1 - (t - 0.6) / 0.4
                tab.alphaValue = t < 0.6 ? 0 : (t - 0.6) / 0.4
                try? await Task.sleep(nanoseconds: 16_000_000)
            }
            paper.removeFromSuperview()
            tab.alphaValue = 1
        }
    }

    func open(_ id: String, focus: Bool = false) {
        guard openId != id else { return }
        close()
        guard openId == nil else { return }
        guard let note = notes.first(where: { $0.id == id }) else { return }
        openId = id
        let model = NoteCardModel(note: note)
        model.changed = { [weak self] in self?.edited() }
        model.close = { [weak self] in _ = self?.close() }
        model.remove = { [weak self] in self?.remove(id) }
        model.recolor = { [weak self] c in self?.recolor(id, c) }
        self.model = model
        let view = NSHostingView(rootView: NoteCard(model: model, focusBody: focus))
        view.wantsLayer = true
        view.shadow = {
            let s = NSShadow(); s.shadowColor = NSColor.black.withAlphaComponent(0.18); s.shadowBlurRadius = 10
            s.shadowOffset = NSSize(width: 0, height: -4); return s
        }()
        card = view
        addSubview(view)
        tabs[id]?.open = true
        place()
        view.alphaValue = 0
        NSAnimationContext.runAnimationGroup { ctx in
            ctx.duration = 0.16
            ctx.timingFunction = CAMediaTimingFunction(controlPoints: 0, 0, 0.58, 1)
            view.animator().alphaValue = 1
        }
    }

    @discardableResult
    func close() -> Bool {
        guard let id = openId else { return false }
        guard flush() else { return true }
        dropCard()
        tabs[id]?.open = false
        return true
    }

    @discardableResult
    func flush() -> Bool {
        saveSoon?.cancel(); saveSoon = nil
        guard let model, model.dirty, let edited = current() else { return true }
        let next = notes.map { $0.id == edited.id ? edited : $0 }
        let saved = host?.saveNotes(next) == true
        if saved { notes = next; model.dirty = false }
        tabs[edited.id]?.label = edited.label
        return saved
    }

    private func current() -> PageNote? {
        guard let id = openId, let model, var note = notes.first(where: { $0.id == id }) else { return nil }
        guard note.title != model.title || note.body != model.body else { return note }
        note.title = model.title; note.body = model.body
        note.updatedAt = Int64(Date().timeIntervalSince1970 * 1000)
        return note
    }

    private func edited() {
        guard let id = openId, let model else { return }
        model.dirty = true
        let label = PageNote(id: id, slot: 0, y: 0, title: model.title, body: model.body, color: "", updatedAt: 0).label
        tabs[id]?.label = label
        saveSoon?.cancel()
        let work = DispatchWorkItem { [weak self] in self?.flush() }
        saveSoon = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.8, execute: work)
    }

    private func dropCard() {
        card?.removeFromSuperview()
        card = nil; model = nil; openId = nil
    }

    private func recolor(_ id: String, _ color: String) {
        flush()
        let next = notes.map { n -> PageNote in
            guard n.id == id else { return n }
            var c = n; c.color = color; c.updatedAt = Int64(Date().timeIntervalSince1970 * 1000); return c
        }
        guard host?.saveNotes(next) == true else { return }
        notes = next
        model?.color = color
        tabs[id]?.color = color
    }

    private func remove(_ id: String) {
        flush()
        guard let gone = notes.first(where: { $0.id == id }) else { return }
        let next = notes.filter { $0.id != id }
        guard host?.saveNotes(next) == true else { return }
        dropCard()
        notes = next
        rebuildTabs(); place()
        host?.noteRemoved(gone) { [weak self] in
            guard let self, !self.notes.contains(where: { $0.id == gone.id }) else { return }
            let back = self.notes + [gone]
            if self.host?.saveNotes(back) == true { self.notes = back; self.rebuildTabs(); self.place() }
        }
    }

    func place() {
        guard let host else { return }
        for note in notes {
            guard let tab = tabs[note.id], !tab.isDragging else { continue }
            guard let r = host.noteRect(slot: note.slot) else { tab.isHidden = true; continue }
            let cy = r.minY + note.y * r.height
            if cy < -Self.tabHeight || cy > bounds.height + Self.tabHeight || r.maxX < 0 || r.minX > bounds.width {
                tab.isHidden = true; continue
            }
            tab.isHidden = false
            let w = tab.fittingWidth
            let outward = r.maxX + w - Self.overlap <= bounds.width - 2
            tab.outward = outward
            let x = outward ? r.maxX - Self.overlap : r.maxX - w
            tab.frame = CGRect(x: x, y: cy - Self.tabHeight / 2, width: w, height: Self.tabHeight)
        }
        placeCard()
    }

    private func placeCard() {
        guard let card, let id = openId, let note = notes.first(where: { $0.id == id }), let host else { return }
        guard let r = host.noteRect(slot: note.slot), r.maxY > 0, r.minY < bounds.height else { card.isHidden = true; return }
        card.isHidden = false
        let w = Self.cardWidth, margin: CGFloat = 10
        let size = card.fittingSize
        let h = min(size.height, bounds.height - 2 * margin)
        let tabRight = tabs[id].map { $0.frame.maxX } ?? r.maxX
        let x = bounds.width - tabRight >= w + margin ? tabRight + 6 : min(max(margin, r.maxX - w - margin), max(margin, bounds.width - w - margin))
        let y = min(max(margin, r.minY + note.y * r.height - Self.tabHeight / 2), max(margin, bounds.height - h - margin))
        card.frame = CGRect(x: x, y: y, width: w, height: h)
    }

    private func rebuildTabs() {
        let keep = Set(notes.map(\.id))
        for (id, tab) in tabs where !keep.contains(id) { tab.removeFromSuperview(); tabs[id] = nil }
        for note in notes {
            let tab = tabs[note.id] ?? {
                let t = NoteTab()
                t.clicked = { [weak self] in self?.tapped(note.id) }
                t.dropped = { [weak self] mid in self?.drop(note.id, mid) }
                if let card { addSubview(t, positioned: .below, relativeTo: card) } else { addSubview(t) }
                tabs[note.id] = t
                return t
            }()
            tab.label = note.label
            tab.color = note.color
            tab.open = note.id == openId
            tab.setAccessibilityLabel(uiText("메모지 %@", "\(note.label)"))
            tab.setAccessibilityHelp(uiText("누르면 펼치고 끌면 옮겨요"))
        }
    }

    private func tapped(_ id: String) {
        if openId == id { close() } else { open(id) }
    }

    private func drop(_ id: String, _ mid: CGFloat) {
        flush()
        guard let host, var note = notes.first(where: { $0.id == id }) else { return }
        let slot = host.noteSlot(atY: mid) ?? note.slot
        guard let r = host.noteRect(slot: slot), r.height > 0 else { place(); return }
        note.slot = slot
        note.y = min(0.98, max(0.02, (mid - r.minY) / r.height))
        note.updatedAt = Int64(Date().timeIntervalSince1970 * 1000)
        let next = notes.map { $0.id == id ? note : $0 }
        if host.saveNotes(next) { notes = next }
        place()
    }
}

@MainActor
final class NoteTab: NSView {
    var label = "" { didSet { needsDisplay = true; invalidateIntrinsicContentSize() } }
    var color = PageNotes.colors[0] { didSet { needsDisplay = true } }
    var open = false { didSet { needsDisplay = true } }
    var outward = true { didSet { if outward != oldValue { needsDisplay = true } } }
    var clicked: () -> Void = {}
    var dropped: (CGFloat) -> Void = { _ in }
    private(set) var isDragging = false
    private var downY: CGFloat = 0
    private var startY: CGFloat = 0

    override var isFlipped: Bool { true }
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }
    override func resetCursorRects() { addCursorRect(bounds, cursor: .pointingHand) }

    private var attributes: [NSAttributedString.Key: Any] {
        [.font: NSFont.systemFont(ofSize: 11.5, weight: .medium), .foregroundColor: NSColor(ink: 0xFF1F_2330)]
    }

    var fittingWidth: CGFloat {
        let text = (label as NSString).size(withAttributes: attributes).width
        return min(PageNotesLayer.tabMax, max(40, ceil(text) + 20))
    }

    override func draw(_ dirtyRect: NSRect) {
        let fill = NoteCardModel.nsColor(color)
        let r: CGFloat = 6
        let rect = bounds.insetBy(dx: 0.5, dy: 0.5)
        let path = NSBezierPath()
        if outward {
            path.move(to: CGPoint(x: rect.minX, y: rect.minY))
            path.line(to: CGPoint(x: rect.maxX - r, y: rect.minY))
            path.appendArc(withCenter: CGPoint(x: rect.maxX - r, y: rect.minY + r), radius: r, startAngle: 270, endAngle: 0)
            path.line(to: CGPoint(x: rect.maxX, y: rect.maxY - r))
            path.appendArc(withCenter: CGPoint(x: rect.maxX - r, y: rect.maxY - r), radius: r, startAngle: 0, endAngle: 90)
            path.line(to: CGPoint(x: rect.minX, y: rect.maxY))
        } else {
            path.move(to: CGPoint(x: rect.maxX, y: rect.minY))
            path.line(to: CGPoint(x: rect.minX + r, y: rect.minY))
            path.appendArc(withCenter: CGPoint(x: rect.minX + r, y: rect.minY + r), radius: r, startAngle: 270, endAngle: 180, clockwise: true)
            path.line(to: CGPoint(x: rect.minX, y: rect.maxY - r))
            path.appendArc(withCenter: CGPoint(x: rect.minX + r, y: rect.maxY - r), radius: r, startAngle: 180, endAngle: 90, clockwise: true)
            path.line(to: CGPoint(x: rect.maxX, y: rect.maxY))
        }
        path.close()
        (open ? fill.blended(withFraction: 0.1, of: .black) ?? fill : fill).setFill()
        path.fill()
        (fill.blended(withFraction: 0.22, of: .black) ?? fill).setStroke()
        path.lineWidth = 1
        path.stroke()
        let text = NSAttributedString(string: label, attributes: attributes)
        let size = text.size()
        text.draw(with: CGRect(x: 10, y: (bounds.height - size.height) / 2, width: bounds.width - 20, height: size.height),
                  options: [.usesLineFragmentOrigin, .truncatesLastVisibleLine])
    }

    override func mouseDown(with event: NSEvent) {
        downY = event.locationInWindow.y
        startY = frame.minY
        isDragging = false
    }

    override func mouseDragged(with event: NSEvent) {
        let dy = downY - event.locationInWindow.y
        if !isDragging, abs(dy) > 3 { isDragging = true }
        guard isDragging else { return }
        frame.origin.y = startY + dy
    }

    override func mouseUp(with event: NSEvent) {
        let wasDragging = isDragging
        isDragging = false
        if wasDragging { dropped(frame.midY) } else { clicked() }
    }
}

@MainActor @Observable
final class NoteCardModel {
    var title: String { didSet { if title != oldValue { changed() } } }
    var body: String { didSet { if body != oldValue { changed() } } }
    var color: String
    @ObservationIgnored var dirty = false
    @ObservationIgnored var changed: () -> Void = {}
    @ObservationIgnored var close: () -> Void = {}
    @ObservationIgnored var remove: () -> Void = {}
    @ObservationIgnored var recolor: (String) -> Void = { _ in }

    init(note: PageNote) { title = note.title; body = note.body; color = note.color }

    static func nsColor(_ hex: String) -> NSColor {
        let v = UInt32(hex.dropFirst(), radix: 16) ?? 0xFFF1A8
        return NSColor(ink: 0xFF00_0000 | v)
    }
    static func swiftColor(_ hex: String) -> Color { Color(nsColor: nsColor(hex)) }
}

private struct FoldPaper: View {
    let note: PageNote
    private static let ink = Color(nsColor: NSColor(ink: 0xFF1F_2330))

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if !note.title.isEmpty {
                Text(note.title).font(Font(TextFace.typing(15, bold: true))).lineLimit(1)
            }
            Text(note.body.trimmingCharacters(in: .whitespacesAndNewlines)).font(Font(TextFace.typing(14, bold: false)))
                .lineSpacing(2).lineLimit(6)
        }
        .foregroundStyle(Self.ink)
        .padding(EdgeInsets(top: 12, leading: 14, bottom: 14, trailing: 14))
        .frame(width: PageNotesLayer.cardWidth, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 12).fill(NoteCardModel.swiftColor(note.color)))
        .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Color.black.opacity(0.14), lineWidth: 1))
    }
}

struct NoteCard: View {
    @Bindable var model: NoteCardModel
    var focusBody = false
    @FocusState private var bodyFocused: Bool
    @State private var writing: Bool
    @State private var drawnHeight: CGFloat = 48

    init(model: NoteCardModel, focusBody: Bool = false) {
        self.model = model
        self.focusBody = focusBody
        _writing = State(initialValue: focusBody || !Self.drawn(model.body))
    }

    static func drawn(_ text: String) -> Bool {
        !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && (MathDraw.mayHave(text) || text.contains("**")
            || text.contains("```") || text.range(of: #"(^|\n)\s*(#{1,6} |[-*+] |\d+[.)] |> )"#, options: .regularExpression) != nil)
    }

    private func write() {
        writing = true
        DispatchQueue.main.async { bodyFocused = true }
    }
    private static let ink = Color(nsColor: NSColor(ink: 0xFF1F_2330))
    private static var names: [String] { [uiText("노랑"), uiText("분홍"), uiText("파랑"), uiText("초록"), uiText("보라")] }

    var body: some View {
        let fill = NoteCardModel.swiftColor(model.color)
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 4) {
                TextField(uiText("제목"), text: $model.title)
                    .textFieldStyle(.plain)
                    .font(Font(TextFace.typing(15, bold: true)))
                    .foregroundStyle(Self.ink)
                    .accessibilityLabel(uiText("메모지 제목"))
                if !writing {
                    Button { write() } label: { Icon(name: "ic_pencil", size: 18, tint: Self.ink).frame(width: 30, height: 30).contentShape(Rectangle()) }
                        .buttonStyle(.plain).help(uiText("메모지 고치기"))
                }
                Button { model.close() } label: { Icon(name: "ic_minus", size: 18, tint: Self.ink).frame(width: 30, height: 30).contentShape(Rectangle()) }
                    .buttonStyle(.plain).help(uiText("메모지 접기"))
            }
            if writing {
                TextEditor(text: $model.body)
                    .font(Font(TextFace.typing(14, bold: false)))
                    .foregroundStyle(Self.ink)
                    .scrollContentBackground(.hidden)
                    .frame(minHeight: 96, idealHeight: 160, maxHeight: 320)
                    .focused($bodyFocused)
                    .accessibilityLabel(uiText("메모지 내용"))
            } else {
                ScrollView {
                    AnswerWeb(markdown: model.body, dark: false, height: $drawnHeight, quote: nil) { _, _ in }
                        .frame(height: drawnHeight)
                        .overlay(Color.clear.contentShape(Rectangle()).onTapGesture { write() })
                }
                .frame(height: min(320, drawnHeight))
                .padding(.trailing, 6)
                .accessibilityLabel(uiText("메모지 내용"))
            }
            HStack(spacing: 8) {
                ForEach(Array(PageNotes.colors.enumerated()), id: \.offset) { i, c in
                    let chosen = c.caseInsensitiveCompare(model.color) == .orderedSame
                    Button { model.recolor(c) } label: {
                        Circle().fill(NoteCardModel.swiftColor(c))
                            .overlay(Circle().strokeBorder(chosen ? Self.ink : Color.black.opacity(0.25), lineWidth: chosen ? 2 : 1))
                            .frame(width: 18, height: 18).contentShape(Circle())
                    }
                    .buttonStyle(.plain).help(uiText("메모지 색 %@", "\(Self.names[i])"))
                }
                Spacer()
                Button { model.remove() } label: { Icon(name: "ic_trash_2", size: 18, tint: Self.ink).frame(width: 30, height: 30).contentShape(Rectangle()) }
                    .buttonStyle(.plain).help(uiText("메모지 지우기"))
            }
        }
        .padding(EdgeInsets(top: 8, leading: 14, bottom: 8, trailing: 8))
        .frame(width: PageNotesLayer.cardWidth)
        .background(RoundedRectangle(cornerRadius: 12).fill(fill))
        .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Color.black.opacity(0.14), lineWidth: 1))
        .onAppear { if focusBody { DispatchQueue.main.async { bodyFocused = true } } }
    }
}
