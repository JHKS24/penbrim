import AppKit
import PDFKit
import PenLensSync
import UniformTypeIdentifiers

struct InkSelection: Equatable {
    var slot: Int
    var strokes: Set<Int>
    var images: Set<String>
    var texts: Set<String> = []
    var isEmpty: Bool { strokes.isEmpty && images.isEmpty && texts.isEmpty }
}

@MainActor
final class EditBridge {
    weak var stack: EditablePageStack? {
        didSet { stack?.notesLayer.openTurn = openTurn; stack?.notesLayer.findTurn = findTurn; stack?.dialog = dialog }
    }
    var openTurn: ((_ turnID: String) -> Void)? { didSet { stack?.notesLayer.openTurn = openTurn } }
    var findTurn: ((_ noteID: String) -> String?)? { didSet { stack?.notesLayer.findTurn = findTurn } }
    weak var pages: PageStack?
    var dialog: ((DialogSpec) -> Void)? { didSet { stack?.dialog = dialog } }
    func perform(_ action: EditAction) { stack?.perform(action) }
}

final class InkOverlay: NSView {
    var paint: ((CGContext, NSRect) -> Void)?
    override var isFlipped: Bool { true }
    override var isOpaque: Bool { false }
    override func hitTest(_ point: NSPoint) -> NSView? { nil }
    override func draw(_ dirtyRect: NSRect) {
        guard let context = NSGraphicsContext.current?.cgContext else { return }
        paint?(context, dirtyRect)
    }
}

@MainActor
final class EditablePageStack: PageStack {
    private(set) var editor: NoteEditor
    let state: EditState
    var pagesChanged: () -> Void = {}
    var dialog: ((DialogSpec) -> Void)?

    private enum Gesture {
        case none
        case pen(slot: Int, frame: CGRect, points: [InkPoint], highlighter: Bool)
        case erase(InkDraft)
        case lasso(slot: Int, path: [CGPoint])
        case move(slot: Int, picked: Set<Int>, images: Set<String>, start: CGPoint, offset: CGSize, lifted: Bool,
                  original: [InkStroke], carried: [InkStroke], rows: [PageImageRow], boxes: [TypedBlock])
        case pan(start: CGPoint, origin: CGPoint)
        case resize(slot: Int, id: String, picture: Bool, start: CGRect, fixed: CGPoint, now: CGRect)
    }

    private var gesture = Gesture.none
    private let overlay = InkOverlay()
    private var textView: PageTextView?
    private let typing = UnsavedInput()
    private var menuPoint: CGPoint?
    private(set) var selection: InkSelection? {
        didSet {
            let picked = !(selection?.isEmpty ?? true)
            if state.hasSelection != picked { state.hasSelection = picked }
            let slot = picked ? selection?.slot : nil
            if state.selectedSlot != slot { state.selectedSlot = slot }
            overlay.needsDisplay = true
        }
    }

    static let inkType = NSPasteboard.PasteboardType("kr.penlens.ink")

    private static let objectsType = NSPasteboard.PasteboardType("kr.penlens.selection.v1")
    private struct ClipboardObjects: Codable {
        struct Picture: Codable { let bounds: CGRect; let data: Data }
        let aspect: CGFloat
        let bounds: CGRect
        let ink: Data
        let boxes: [TypedBlock]
        let pictures: [Picture]
    }
    private let pasteboard: NSPasteboard

    init(editor: NoteEditor, state: EditState, pasteboard: NSPasteboard = .general) {
        self.pasteboard = pasteboard
        self.editor = editor
        self.state = state
        super.init(content: editor.content)
        overlay.frame = bounds
        overlay.autoresizingMask = [.width, .height]
        overlay.paint = { [weak self] context, dirty in self?.drawOverlay(context, dirty) }
        addSubview(overlay)
        registerForDraggedTypes([.fileURL, .png, .tiff])
        NotificationCenter.default.addObserver(self, selector: #selector(toolChanged), name: EditState.toolChanged, object: state)
        NotificationCenter.default.addObserver(self, selector: #selector(saveTyping), name: .flushPenLensTyping, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(saveTyping), name: NSApplication.willTerminateNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(windowClosing), name: NSWindow.willCloseNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(saveTyping), name: TextFace.changed, object: nil)
        notesLayer.host = self
        notesLayer.load(editor.content.note.pageNotes())
        locks = editor.content.note.locks()
    }

    let notesLayer = PageNotesLayer()

    var tutor: TutorDriver? {
        didSet {
            guard tutor !== oldValue else { return }
            oldValue?.detach()
            tutor?.stack = self
            attachTutor()
        }
    }

    private func attachTutor() {
        guard let scroll = enclosingScrollView, let overlay = tutor?.overlay else { return }
        if overlay.superview !== scroll {
            overlay.autoresizingMask = [.width, .height]
            scroll.addSubview(overlay, positioned: .above, relativeTo: notesLayer.superview === scroll ? notesLayer : scroll.contentView)
        }
        placeTutor()
    }

    private func placeTutor() {
        guard let overlay = tutor?.overlay, let scroll = overlay.superview else { return }
        if overlay.frame != scroll.bounds { overlay.frame = scroll.bounds }
        overlay.place()
        let visible = visibleRect
        overlay.pagesInView(frames.indices.filter { frames[$0].intersects(visible) && content.order.indices.contains($0) }.map { content.order[$0] })
    }

    static let undoHistory = 300

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        if let undo = undoManager, undo.levelsOfUndo == 0 || undo.levelsOfUndo > Self.undoHistory {
            undo.levelsOfUndo = Self.undoHistory
        }
        guard let scroll = enclosingScrollView else { notesLayer.removeFromSuperview(); return }
        if notesLayer.superview !== scroll {
            notesLayer.frame = scroll.bounds
            notesLayer.autoresizingMask = [.width, .height]
            scroll.addSubview(notesLayer, positioned: .above, relativeTo: scroll.contentView)
            NotificationCenter.default.addObserver(self, selector: #selector(pagesMoved), name: NSView.boundsDidChangeNotification, object: scroll.contentView)
            NotificationCenter.default.addObserver(self, selector: #selector(pagesMoved), name: NSView.frameDidChangeNotification, object: scroll)
        }
        notesLayer.place()
        attachTutor()
    }

    @objc private func pagesMoved() {
        if let scroll = enclosingScrollView, notesLayer.superview === scroll, notesLayer.frame != scroll.bounds { notesLayer.frame = scroll.bounds }
        notesLayer.place(); placeTutor()
    }

    func addPageNote() {
        guard let slot = currentSlot else { return }
        notesLayer.add(slot: slot)
    }

    func tuckPageNote(title: String, body: String, slot: Int? = nil) -> Int? {
        guard let slot = slot ?? currentSlot, notesLayer.tuck(slot: slot, title: title, body: body) != nil else { return nil }
        return (content.order.firstIndex(of: slot) ?? 0) + 1
    }

    func insertAnswerNote(turnID: String, body: String, slot: Int?) -> Int? {
        let id = BrimNoteID.make(turnID)
        let there = notesLayer.notes.first { $0.id == id }
        let target: Int
        switch BrimNoteID.place(existing: there?.slot, shown: content.order, asked: slot, current: currentSlot) {
        case .open(let at)?: notesLayer.open(id); target = at
        case .move(let to)?: guard notesLayer.move(id, to: to) else { return nil }; target = to
        case .add(let to)?:
            guard notesLayer.insert(id: id, slot: to, title: uiText("브림 답변"), body: body, color: "#D3E5FF") != nil else { return nil }
            target = to
        case nil: return nil
        }
        return (content.order.firstIndex(of: target) ?? 0) + 1
    }

    var selectedPage: Int? {
        guard let slot = state.selectedSlot, let at = content.order.firstIndex(of: slot) else { return nil }
        return at + 1
    }

    func openPageNote(_ id: String) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
            self?.notesLayer.place()
            self?.notesLayer.open(id)
        }
    }

    override func viewWillMove(toWindow newWindow: NSWindow?) {
        if newWindow == nil {
            saveTyping()
            tutor?.tutorStop()
            undoManager?.removeAllActions(withTarget: self)
        }
        super.viewWillMove(toWindow: newWindow)
    }

    @objc private func saveTyping() {
        if textView != nil { finishText() }
        if case .erase(let draft) = gesture { saveErasing(draft) }
        notesLayer.flush()
    }

    @objc private func windowClosing(_ note: Notification) {
        if let closing = note.object as? NSWindow, closing === window { saveTyping() }
    }

    func use(_ next: NoteEditor) {
        guard next !== editor else { return }
        if case .erase(let draft) = gesture { gesture = .none; saveErasing(draft) }
        next.content.hiddenTexts = content.hiddenTexts
        next.content.hiddenImages = content.hiddenImages
        next.content.hiddenInk = content.hiddenInk
        editor = next
        notesLayer.load(next.content.note.pageNotes())
        locks = next.content.note.locks()
        selection = nil
        pdfPick = nil
        content = next.content
        undoManager?.removeAllActions(withTarget: self)
        refreshUndo()
    }

    private var textState: TextEditState { state.text }

    private var laidOutOnce = false

    override func layout(width available: CGFloat) {
        super.layout(width: available)
        if let first = frames.first { state.pageWidth = first.width }
        notesLayer.place()
        placeTutor()
        if textView != nil { finishText() }
        if !laidOutOnce, !frames.isEmpty {
            laidOutOnce = true
            if state.tool == .text, !state.reading {
                DispatchQueue.main.async { [weak self] in
                    guard let self, self.state.tool == .text, !self.state.reading, self.textView == nil, let slot = self.currentSlot else { return }
                    self.bodyAtEnd(slot)
                }
            }
        }
    }

    @objc private func toolChanged() {
        window?.invalidateCursorRects(for: self)
        overlay.needsDisplay = true
        pdfPick = nil
        if state.reading { selection = nil }
        if state.reading || state.tool != .text { finishText(); return }
        DispatchQueue.main.async { [weak self] in
            guard let self, self.state.tool == .text, !self.state.reading, self.textView == nil, let slot = self.currentSlot else { return }
            self.bodyAtEnd(slot)
        }
    }

    required init?(coder: NSCoder) { fatalError() }

    override var acceptsFirstResponder: Bool { true }
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }

    override var picksText: Bool { state.reading || state.tool == .hand }
    override var idleCursor: NSCursor { .openHand }

    override func consumeEscape() -> Bool {
        if super.consumeEscape() { return true }
        if notesLayer.close() { return true }
        if let overlay = tutor?.overlay, overlay.isOpen { overlay.close(); return true }
        guard selection != nil else { return false }
        selection = nil
        return true
    }

    override func resetCursorRects() {
        if picksText, content.note.kind == .pdf { return }
        let cursor: NSCursor = switch state.reading ? .hand : state.tool {
        case .hand: .openHand
        case .text: .iBeam
        case .lasso: .arrow
        default: .crosshair
        }
        addCursorRect(visibleRect, cursor: cursor)
    }

    private func index(at p: CGPoint, nearest: Bool = false) -> Int? {
        if let i = frames.firstIndex(where: { $0.contains(p) }) { return i }
        guard nearest, !frames.isEmpty else { return nil }
        func distance(_ r: CGRect) -> CGFloat { max(0, r.minY - p.y, p.y - r.maxY) + max(0, r.minX - p.x, p.x - r.maxX) }
        return frames.indices.min { distance(frames[$0]) < distance(frames[$1]) }
    }

    private func frame(of slot: Int) -> CGRect? {
        content.order.firstIndex(of: slot).flatMap { frames.indices.contains($0) ? frames[$0] : nil }
    }

    private func normal(_ p: CGPoint, _ f: CGRect) -> CGPoint {
        CGPoint(x: (p.x - f.minX) / f.width, y: (p.y - f.minY) / f.height)
    }

    private func onScreen(_ q: InkPoint, _ f: CGRect) -> CGPoint {
        CGPoint(x: f.minX + CGFloat(q.x) * f.width, y: f.minY + CGFloat(q.y) * f.height)
    }

    private func rect(_ r: CGRect, in f: CGRect) -> CGRect {
        CGRect(x: f.minX + r.minX * f.width, y: f.minY + r.minY * f.height, width: r.width * f.width, height: r.height * f.height)
    }

    private func pressure(_ event: NSEvent) -> Float {
        guard state.pressure, event.subtype == .tabletPoint else { return 1 }
        return min(1, max(0.18, event.pressure))
    }

    private func point(_ p: CGPoint, _ f: CGRect, _ event: NSEvent) -> InkPoint {
        let q = normal(p, f)
        return InkPoint(x: Float(min(1, max(0, q.x))), y: Float(min(1, max(0, q.y))), pressure: pressure(event))
    }

    private func selectionRect() -> CGRect? {
        guard let selection, !selection.isEmpty, let f = frame(of: selection.slot) else { return nil }
        let strokes = editor.strokes(slot: selection.slot)
        return groupRect(selection.strokes.sorted().filter { strokes.indices.contains($0) }.map { strokes[$0] },
                         editor.images(slot: selection.slot).filter { selection.images.contains($0.id) },
                         editor.texts(slot: selection.slot).filter { selection.texts.contains($0.id) }, in: f)
    }

    private func groupRect(_ strokes: [InkStroke], _ rows: [PageImageRow], _ boxes: [TypedBlock], in f: CGRect) -> CGRect? {
        var box = CGRect.null
        for stroke in strokes {
            let pad = CGFloat(stroke.width) * f.width / 2 + 2
            for q in stroke.points { box = box.union(CGRect(origin: onScreen(q, f), size: .zero).insetBy(dx: -pad, dy: -pad)) }
        }
        for row in rows { box = box.union(rect(row.bounds, in: f)) }
        for block in boxes { box = box.union(rect(block.bounds, in: f)) }
        return box.isNull ? nil : box.insetBy(dx: -6, dy: -6)
    }

    private var locks: Set<String> = []

    private func isLocked(_ id: String) -> Bool { locks.contains(id.lowercased()) }

    private var selectionLocked: Bool {
        guard let selection else { return false }
        return selection.images.contains(where: isLocked) || selection.texts.contains(where: isLocked)
    }

    private func setLocked(_ ids: Set<String>, _ locked: Bool) {
        let ids = Set(ids.map { $0.lowercased() })
        let next = locked ? locks.union(ids) : locks.subtracting(ids)
        guard next != locks else { return }
        do { try editor.setLocks(next) } catch { notify(uiText("edit.lock_failed")); return }
        locks = next
        notify(uiText(locked ? "edit.locked_done" : "edit.unlocked_done"))
        overlay.needsDisplay = true
    }

    private func resizable() -> (slot: Int, id: String, picture: Bool, bounds: CGRect, frame: CGRect)? {
        guard let selection, selection.strokes.isEmpty, selection.images.count + selection.texts.count == 1,
              !selectionLocked, let f = frame(of: selection.slot) else { return nil }
        if let id = selection.images.first, let row = editor.images(slot: selection.slot).first(where: { $0.id == id }) {
            return (selection.slot, id, true, row.bounds, f)
        }
        if let id = selection.texts.first, let block = editor.texts(slot: selection.slot).first(where: { $0.id == id }), !block.isBody {
            return (selection.slot, id, false, block.bounds, f)
        }
        return nil
    }

    private static func corners(_ r: CGRect) -> [CGPoint] {
        [CGPoint(x: r.minX, y: r.minY), CGPoint(x: r.maxX, y: r.minY), CGPoint(x: r.minX, y: r.maxY), CGPoint(x: r.maxX, y: r.maxY)]
    }

    private func beginResize(at p: CGPoint) -> Bool {
        guard let target = resizable() else { return false }
        let corners = Self.corners(rect(target.bounds, in: target.frame))
        guard let k = corners.indices.first(where: { hypot(corners[$0].x - p.x, corners[$0].y - p.y) <= 8 }) else { return false }
        gesture = .resize(slot: target.slot, id: target.id, picture: target.picture, start: target.bounds,
                          fixed: normal(corners[3 - k], target.frame), now: target.bounds)
        if target.picture { content.hiddenImages.insert(target.id) } else { content.hiddenTexts.insert(target.id) }
        setNeedsDisplay(target.frame)
        return true
    }

    private func resized(slot: Int, id: String, picture: Bool, start: CGRect, fixed: CGPoint, to p: CGPoint, in f: CGRect) -> CGRect {
        let anchor = CGPoint(x: f.minX + fixed.x * f.width, y: f.minY + fixed.y * f.height)
        let right = p.x >= anchor.x, down = p.y >= anchor.y
        let roomW = right ? f.maxX - anchor.x : anchor.x - f.minX
        let roomH = down ? f.maxY - anchor.y : anchor.y - f.minY
        var w = abs(p.x - anchor.x), h = abs(p.y - anchor.y)
        if picture {
            let ow = max(1, start.width * f.width), oh = max(1, start.height * f.height)
            let least = 16 / min(ow, oh)
            let k = min(max(max(w / ow, h / oh), least), max(least, min(roomW / ow, roomH / oh)))
            w = ow * k
            h = oh * k
        } else {
            w = min(max(w, 48), max(48, roomW))
            if let block = editor.texts(slot: slot).first(where: { $0.id == id }), let logicalH = logical(slot) {
                h = max(h, TextMeasure.height(block.text, rich: block.rich, boxWidth: w / f.width * 1000) / logicalH * f.height)
            }
            h = min(max(h, 24), max(24, roomH))
        }
        let x = right ? anchor.x : anchor.x - w
        let y = down ? anchor.y : anchor.y - h
        return CGRect(x: (x - f.minX) / f.width, y: (y - f.minY) / f.height, width: w / f.width, height: h / f.height)
    }

    private func endResize(slot: Int, id: String, picture: Bool, start: CGRect, now: CGRect) {
        if picture { content.hiddenImages.remove(id) } else { content.hiddenTexts.remove(id) }
        redraw([slot])
        let change = abs(now.minX - start.minX) + abs(now.minY - start.minY) + abs(now.width - start.width) + abs(now.height - start.height)
        guard change > 0.0005 else { return }
        if picture {
            setPicture(id, slot: slot, bounds: now, from: start, name: uiText("edit.resize"))
        } else if let block = editor.texts(slot: slot).first(where: { $0.id == id }) {
            save(TypedBlock(id: block.id, slot: block.slot, bounds: now, text: block.text, createdAt: block.createdAt,
                            rich: block.rich, isBody: block.isBody), replacing: block, text: block.text)
        }
    }

    private func textBox(at p: CGPoint) -> TypedBlock? {
        guard let i = index(at: p) else { return nil }
        return editor.texts(slot: content.order[i]).last { !$0.isBody && rect($0.bounds, in: frames[i]).contains(p) }
    }

    private func textBoxEdge(at p: CGPoint) -> TypedBlock? {
        guard let i = index(at: p, nearest: true) else { return nil }
        return editor.texts(slot: content.order[i]).last { block in
            let r = rect(block.bounds, in: frames[i])
            return !block.isBody && r.insetBy(dx: -6, dy: -6).contains(p) && !r.insetBy(dx: 5, dy: 5).contains(p)
        }
    }

    private func textBlock(at p: CGPoint) -> (TypedBlock, CGRect)? {
        guard let i = index(at: p) else { return nil }
        let f = frames[i]
        return editor.texts(slot: content.order[i]).last { rect($0.bounds, in: f).contains(p) }.map { ($0, f) }
    }

    private func picture(at p: CGPoint) -> (Int, PageImageRow)? {
        guard let i = index(at: p) else { return nil }
        let slot = content.order[i]
        return editor.images(slot: slot).last { rect($0.bounds, in: frames[i]).contains(p) }.map { (slot, $0) }
    }

    override func mouseDown(with event: NSEvent) {
        if state.cardOpen || Date().timeIntervalSince(state.cardClosedAt) < 0.3 { state.cardOpen = false; return }
        window?.makeFirstResponder(self)
        let p = convert(event.locationInWindow, from: nil)
        if textView != nil { finishText() }
        if beginPick(at: p, clicks: event.clickCount) { selection = nil; return }
        pdfPick = nil
        if state.reading {
            if let clip = enclosingScrollView?.contentView {
                gesture = .pan(start: event.locationInWindow, origin: clip.bounds.origin)
                NSCursor.closedHand.push()
            }
            return
        }
        if event.clickCount == 2, state.tool != .hand, state.tool != .text, let (block, _) = textBlock(at: p),
           block.isBody || !isLocked(block.id) {
            state.tool = .text
            textAt(p)
            return
        }
        if beginResize(at: p) { return }
        if let box = selectionRect(), box.contains(p) {
            if selectionLocked { notify(uiText("edit.locked")) } else { beginMove(at: p) }
            return
        }
        if state.tool == .text, let block = textBoxEdge(at: p) {
            selection = InkSelection(slot: block.slot, strokes: [], images: [], texts: [block.id])
            if !isLocked(block.id) { beginMove(at: p) }
            return
        }
        switch state.tool {
        case .hand:
            if let clip = enclosingScrollView?.contentView {
                gesture = .pan(start: event.locationInWindow, origin: clip.bounds.origin)
                NSCursor.closedHand.push()
            }
        case .pen, .highlighter:
            if state.penOnly, event.subtype != .tabletPoint {
                if let clip = enclosingScrollView?.contentView {
                    gesture = .pan(start: event.locationInWindow, origin: clip.bounds.origin)
                    NSCursor.closedHand.push()
                }
                return
            }
            selection = nil
            guard let i = index(at: p) else { return }
            gesture = .pen(slot: content.order[i], frame: frames[i], points: [point(p, frames[i], event)],
                           highlighter: state.tool == .highlighter)
            tutor?.overlay.writing(true)
            overlay.setNeedsDisplay(frames[i])
        case .eraser:
            selection = nil
            gesture = .erase(InkDraft(editor: editor))
            erase(at: p)
        case .lasso:
            if let (slot, row) = picture(at: p) {
                selection = InkSelection(slot: slot, strokes: [], images: [row.id])
                if !isLocked(row.id) { beginMove(at: p) }
                return
            }
            if let block = textBox(at: p) {
                selection = InkSelection(slot: block.slot, strokes: [], images: [], texts: [block.id])
                if !isLocked(block.id) { beginMove(at: p) }
                return
            }
            selection = nil
            guard let i = index(at: p, nearest: true) else { return }
            gesture = .lasso(slot: content.order[i], path: [p])
        case .text:
            selection = nil
            textAt(p)
            textView?.tickCheck(at: event.locationInWindow)
        }
    }

    override func mouseDragged(with event: NSEvent) {
        let p = convert(event.locationInWindow, from: nil)
        if isPicking { dragPick(to: p); autoscroll(with: event); return }
        switch gesture {
        case .none:
            return
        case .pan(let start, let origin):
            guard let scroll = enclosingScrollView else { return }
            let now = event.locationInWindow
            let scale = max(scroll.magnification, 0.01)
            var target = CGPoint(x: origin.x - (now.x - start.x) / scale, y: origin.y + (now.y - start.y) / scale)
            let doc = scroll.documentView?.frame.size ?? .zero
            let visible = scroll.contentView.bounds.size
            target.x = min(max(0, target.x), max(0, doc.width - visible.width))
            target.y = min(max(0, target.y), max(0, doc.height - visible.height))
            scroll.contentView.setBoundsOrigin(scroll.contentView.constrainBoundsRect(NSRect(origin: target, size: visible)).origin)
            scroll.reflectScrolledClipView(scroll.contentView)
            return
        case .pen(let slot, let f, var points, let highlighter):
            let next = point(p, f, event)
            if highlighter && state.straightHighlighter { points = [points[0], next] } else { points.append(next) }
            gesture = .pen(slot: slot, frame: f, points: points, highlighter: highlighter)
            overlay.setNeedsDisplay(f)
        case .erase:
            erase(at: p)
        case .lasso(let slot, var path):
            if let last = path.last, hypot(p.x - last.x, p.y - last.y) < 2 { return }
            if state.lassoRect, let start = path.first {
                path = [start, CGPoint(x: p.x, y: start.y), p, CGPoint(x: start.x, y: p.y)]
            } else {
                path.append(p)
            }
            gesture = .lasso(slot: slot, path: path)
            overlay.needsDisplay = true
        case .resize(let slot, let id, let picture, let start, let fixed, _):
            guard let f = frame(of: slot) else { return }
            gesture = .resize(slot: slot, id: id, picture: picture, start: start, fixed: fixed,
                              now: resized(slot: slot, id: id, picture: picture, start: start, fixed: fixed, to: p, in: f))
            overlay.needsDisplay = true
        case .move(let slot, let picked, let images, let start, _, var lifted, let original, let carried, let rows, let boxes):
            let offset = CGSize(width: p.x - start.x, height: p.y - start.y)
            if !lifted, hypot(offset.width, offset.height) > 3 {
                lifted = true
                if !picked.isEmpty { content.hiddenInk = (slot, picked) }
                content.hiddenImages.formUnion(images)
                content.hiddenTexts.formUnion(boxes.map(\.id))
                if let f = frame(of: slot) { setNeedsDisplay(f) }
            }
            gesture = .move(slot: slot, picked: picked, images: images, start: start, offset: offset, lifted: lifted,
                            original: original, carried: carried, rows: rows, boxes: boxes)
            overlay.needsDisplay = true
        }
        autoscroll(with: event)
    }

    override func mouseUp(with event: NSEvent) {
        let p = convert(event.locationInWindow, from: nil)
        if isPicking {
            if !endPick(), let at = replayHit(at: p) { replayTap?(at) }
            return
        }
        let done = gesture
        gesture = .none
        switch done {
        case .none:
            break
        case .pan(let start, _):
            NSCursor.pop()
            let now = event.locationInWindow
            if hypot(now.x - start.x, now.y - start.y) < 4, let at = replayHit(at: p) { replayTap?(at) }
        case .pen(let slot, let f, let points, let highlighter):
            overlay.setNeedsDisplay(f)
            tutor?.overlay.writing(false)
            let still = points.allSatisfy { hypot(CGFloat($0.x - points[0].x) * f.width, CGFloat($0.y - points[0].y) * f.height) < 3 }
            if replay != nil, still, let at = replayHit(at: p) { replayTap?(at); break }
            let stroke = InkStroke(tool: highlighter ? .highlighter : .pen, color: state.inkColor(highlighter: highlighter),
                                   width: state.width(highlighter: highlighter), points: points,
                                   brush: highlighter ? .ballpoint : state.brush, gradient: state.inkGradient(highlighter: highlighter))
            let before = editor.strokes(slot: slot)
            change([slot: before + [stroke]], from: [slot: before], name: highlighter ? uiText("tool.highlighter") : uiText("edit.handwriting"))
        case .erase(let draft):
            saveErasing(draft)
        case .lasso(let slot, let path):
            overlay.needsDisplay = true
            select(slot: slot, path: path)
        case .move(let slot, let picked, let images, _, let offset, let lifted, let original, let carried, let rows, let boxes):
            overlay.needsDisplay = true
            if lifted {
                content.hiddenInk = nil
                content.hiddenImages.subtract(images)
                content.hiddenTexts.subtract(boxes.map(\.id))
                redraw([slot])
            }
            drop(InkSelection(slot: slot, strokes: picked, images: images, texts: Set(boxes.map(\.id))), offset: offset,
                 lifted: lifted && !picked.isEmpty, original: original, carried: carried, rows: rows, boxes: boxes)
        case .resize(let slot, let id, let picture, let start, _, let now):
            overlay.needsDisplay = true
            endResize(slot: slot, id: id, picture: picture, start: start, now: now)
        }
    }

    @discardableResult
    private func change(_ pages: [Int: [InkStroke]], from old: [Int: [InkStroke]], name: String) -> Bool {
        do {
            for (slot, strokes) in pages { try editor.setStrokes(strokes, slot: slot) }
        } catch {
            notify(uiError(error))
            for (slot, strokes) in old { try? editor.setStrokes(strokes, slot: slot) }
            redraw(old.keys)
            return false
        }
        recordUndo(pages, from: old, name: name)
        return true
    }

    private func recordUndo(_ pages: [Int: [InkStroke]], from old: [Int: [InkStroke]], name: String) {
        undoManager?.registerUndo(withTarget: self) { target in
            target.selection = nil
            target.change(old, from: pages, name: name)
        }
        undoManager?.setActionName(name)
        redraw(pages.keys)
        refreshUndo()
    }

    static let pagesEdited = Notification.Name("PenLens.pagesEdited")

    private func redraw<S: Sequence>(_ slots: S) where S.Element == Int {
        let list = Array(slots)
        for slot in list { if let f = frame(of: slot) { setNeedsDisplay(f.insetBy(dx: -4, dy: -4)) } }
        overlay.needsDisplay = true
        NotificationCenter.default.post(name: Self.pagesEdited, object: content, userInfo: ["slots": list])
    }

    func refreshUndo() {
        let undo = undoManager?.canUndo ?? false, redo = undoManager?.canRedo ?? false
        if state.canUndo != undo { state.canUndo = undo }
        if state.canRedo != redo { state.canRedo = redo }
    }

    private func erase(at p: CGPoint) {
        guard case .erase(let draft) = gesture, let i = index(at: p) else { return }
        let f = frames[i]
        let slot = content.order[i]
        let strokes = editor.strokes(slot: slot)
        let reach = CGFloat(state.eraserSize) / 2
        let target: (InkStroke) -> Bool = { [state] s in !state.eraseHighlighterOnly || s.tool == .highlighter }
        var keep: [InkStroke] = []
        var touched: [Int] = []
        for (index, stroke) in strokes.enumerated() {
            guard target(stroke), touches(stroke, p, reach, f) else { keep.append(stroke); continue }
            touched.append(index)
            if state.areaEraser { keep += cut(stroke, around: p, reach, f) }
        }
        guard !touched.isEmpty else { return }
        let area = editor.content.inkArea(slot: slot, at: touched, in: f)
        draft.replace(keep, slot: slot)
        setNeedsDisplay(area)
    }

    private func saveErasing(_ draft: InkDraft) {
        do {
            guard let done = try draft.save() else { return }
            recordUndo(done.after, from: done.before, name: uiText("chat.delete"))
        } catch {
            notify(uiError(error))
            redraw(content.order)
        }
    }

    private func cut(_ stroke: InkStroke, around p: CGPoint, _ reach: CGFloat, _ f: CGRect) -> [InkStroke] {
        let r = reach + CGFloat(stroke.width) * f.width / 4
        var pieces: [[InkPoint]] = [[]]
        for q in stroke.points {
            let at = onScreen(q, f)
            if hypot(at.x - p.x, at.y - p.y) <= r {
                if !(pieces.last?.isEmpty ?? true) { pieces.append([]) }
            } else {
                pieces[pieces.count - 1].append(q)
            }
        }
        return pieces.filter { $0.count >= 2 }.map {
            InkStroke(tool: stroke.tool, color: stroke.color, width: stroke.width, points: $0, brush: stroke.brush, at: stroke.at,
                      gradient: stroke.gradient)
        }
    }

    private func touches(_ stroke: InkStroke, _ p: CGPoint, _ reach: CGFloat, _ f: CGRect) -> Bool {
        let r = reach + CGFloat(stroke.width) * f.width / 2
        let pts = stroke.points.map { onScreen($0, f) }
        guard let first = pts.first else { return false }
        if pts.count == 1 { return hypot(first.x - p.x, first.y - p.y) <= r }
        for k in 1..<pts.count {
            let a = pts[k - 1], b = pts[k]
            let dx = b.x - a.x, dy = b.y - a.y
            let t = dx == 0 && dy == 0 ? 0 : max(0, min(1, ((p.x - a.x) * dx + (p.y - a.y) * dy) / (dx * dx + dy * dy)))
            if hypot(a.x + t * dx - p.x, a.y + t * dy - p.y) <= r { return true }
        }
        return false
    }

    private func select(slot: Int, path: [CGPoint]) {
        guard path.count > 2, let f = frame(of: slot) else { return }
        let shape = CGMutablePath()
        shape.addLines(between: path)
        shape.closeSubpath()
        let strokes = editor.strokes(slot: slot)
        let box = shape.boundingBox
        let chosen = Set(strokes.indices.filter { i in
            let points = strokes[i].points.map { onScreen($0, f) }
            if points.contains(where: { shape.contains($0) }) { return true }
            for k in points.indices.dropFirst() {
                let a = points[k - 1], b = points[k]
                let span = CGRect(x: min(a.x, b.x), y: min(a.y, b.y), width: abs(a.x - b.x), height: abs(a.y - b.y)).insetBy(dx: -1, dy: -1)
                if span.intersects(box), Self.crosses(a, b, path) { return true }
            }
            return false
        })
        let pictures = Set(editor.images(slot: slot).filter { row in
            let r = rect(row.bounds, in: f)
            return !isLocked(row.id) && shape.contains(CGPoint(x: r.midX, y: r.midY))
        }.map(\.id))
        let boxes = Set(editor.texts(slot: slot).filter { block in
            let r = rect(block.bounds, in: f)
            return !block.isBody && !isLocked(block.id) && shape.contains(CGPoint(x: r.midX, y: r.midY))
        }.map(\.id))
        let picked = InkSelection(slot: slot, strokes: chosen, images: pictures, texts: boxes)
        selection = picked.isEmpty ? nil : picked
    }

    private static func crosses(_ a: CGPoint, _ b: CGPoint, _ polygon: [CGPoint]) -> Bool {
        func side(_ o: CGPoint, _ p: CGPoint, _ q: CGPoint) -> CGFloat { (p.x - o.x) * (q.y - o.y) - (p.y - o.y) * (q.x - o.x) }
        var j = polygon.count - 1
        for i in polygon.indices {
            let c = polygon[j], d = polygon[i]
            if (side(c, d, a) > 0) != (side(c, d, b) > 0), (side(a, b, c) > 0) != (side(a, b, d) > 0) { return true }
            j = i
        }
        return false
    }

    private func beginMove(at p: CGPoint) {
        guard let selection else { return }
        let strokes = editor.strokes(slot: selection.slot)
        let carried = strokes.enumerated().filter { selection.strokes.contains($0.offset) }.map(\.element)
        let rows = editor.images(slot: selection.slot).filter { selection.images.contains($0.id) }
        let boxes = editor.texts(slot: selection.slot).filter { selection.texts.contains($0.id) }
        gesture = .move(slot: selection.slot, picked: selection.strokes, images: selection.images, start: p, offset: .zero,
                        lifted: false, original: strokes, carried: carried, rows: rows, boxes: boxes)
    }

    private func drop(_ selection: InkSelection, offset: CGSize, lifted: Bool, original: [InkStroke], carried: [InkStroke],
                      rows: [PageImageRow], boxes: [TypedBlock]) {
        guard let from = frame(of: selection.slot) else {
            if lifted { redraw([selection.slot]) }
            return
        }
        let moved = hypot(offset.width, offset.height) > 3
        if !moved {
            if lifted { redraw([selection.slot]) }
            return
        }
        let rest = original.enumerated().filter { !selection.strokes.contains($0.offset) }.map(\.element)
        var box = CGRect.null
        for s in carried { for q in s.points { box = box.union(CGRect(origin: onScreen(q, from), size: .zero)) } }
        for row in rows { box = box.union(rect(row.bounds, in: from)) }
        for block in boxes { box = box.union(rect(block.bounds, in: from)) }
        var target = selection.slot
        var to = from
        if !box.isNull, let i = index(at: CGPoint(x: box.midX + offset.width, y: box.midY + offset.height), nearest: true) {
            target = content.order[i]
            to = frames[i]
        }
        let across = target != selection.slot
        var landed = carried.map { s in
            InkStroke(tool: s.tool, color: s.color, width: s.width * Float(from.width / to.width), points: s.points.map { q in
                let v = onScreen(q, from)
                return InkPoint(x: Float((v.x + offset.width - to.minX) / to.width), y: Float((v.y + offset.height - to.minY) / to.height),
                                pressure: q.pressure)
            }, brush: s.brush, at: s.at, gradient: s.gradient)
        }
        func there(_ r: CGRect) -> CGRect {
            let v = rect(r, in: from).offsetBy(dx: offset.width, dy: offset.height)
            return CGRect(x: (v.minX - to.minX) / to.width, y: (v.minY - to.minY) / to.height, width: v.width / to.width, height: v.height / to.height)
        }
        var pictures = across ? rows.map { ($0, there($0.bounds)) } : []
        var texts = across ? boxes.map { ($0, there($0.bounds)) } : []
        var l: Float = 1, t: Float = 1, r: Float = 0, b: Float = 0
        for s in landed { for q in s.points { l = min(l, q.x); t = min(t, q.y); r = max(r, q.x); b = max(b, q.y) } }
        for rr in pictures.map(\.1) + texts.map(\.1) {
            l = min(l, Float(rr.minX)); t = min(t, Float(rr.minY)); r = max(r, Float(rr.maxX)); b = max(b, Float(rr.maxY))
        }
        let sx: Float = l < 0 ? -l : (r > 1 ? max(-l, 1 - r) : 0)
        let sy: Float = t < 0 ? -t : (b > 1 ? max(-t, 1 - b) : 0)
        if sx != 0 || sy != 0 {
            landed = landed.map { s in InkStroke(tool: s.tool, color: s.color, width: s.width,
                                                 points: s.points.map { InkPoint(x: $0.x + sx, y: $0.y + sy, pressure: $0.pressure) },
                                                 brush: s.brush, at: s.at, gradient: s.gradient) }
            pictures = pictures.map { ($0.0, $0.1.offsetBy(dx: CGFloat(sx), dy: CGFloat(sy))) }
            texts = texts.map { ($0.0, $0.1.offsetBy(dx: CGFloat(sx), dy: CGFloat(sy))) }
        }
        if !carried.isEmpty {
            let done: Bool
            if target == selection.slot {
                done = change([target: rest + landed], from: [target: original], name: uiText("edit.move"))
            } else {
                let there = editor.strokes(slot: target)
                done = change([selection.slot: rest, target: there + landed], from: [selection.slot: original, target: there], name: uiText("edit.move"))
            }
            guard done else { self.selection = selection; return }
        }
        if across {
            for (row, bounds) in pictures { carryPicture(row.id, from: selection.slot, to: target, bounds: bounds, back: row.bounds) }
            for (block, bounds) in texts { carryText(block.id, from: selection.slot, to: target, bounds: bounds, back: block.bounds) }
        } else if !rows.isEmpty || !boxes.isEmpty {
            let dx = offset.width / from.width, dy = offset.height / from.height
            for row in rows {
                let next = row.bounds.offsetBy(dx: dx, dy: dy)
                setPicture(row.id, slot: selection.slot, bounds: next, from: row.bounds)
            }
            for block in boxes {
                let x = min(max(0, block.bounds.minX + dx), max(0, 1 - block.bounds.width))
                let y = min(max(0, block.bounds.minY + dy), max(0, 1 - block.bounds.height))
                let moved = TypedBlock(id: block.id, slot: block.slot, bounds: CGRect(origin: CGPoint(x: x, y: y), size: block.bounds.size),
                                       text: block.text, createdAt: block.createdAt, rich: block.rich, isBody: block.isBody)
                save(moved, replacing: block, text: block.text)
            }
        }
        let count = editor.strokes(slot: target).count
        let keptImages = selection.images
        let keptTexts = selection.texts
        self.selection = InkSelection(slot: target, strokes: carried.isEmpty ? [] : Set((count - landed.count)..<count), images: keptImages,
                                      texts: keptTexts)
        if self.selection?.isEmpty == true { self.selection = nil }
    }

    private func carryPicture(_ id: String, from: Int, to: Int, bounds: CGRect, back: CGRect) {
        do { try editor.moveImage(id: id, from: from, to: to, bounds: bounds) } catch { notify(error.localizedDescription); return }
        undoManager?.registerUndo(withTarget: self) { t in
            t.selection = nil
            t.carryPicture(id, from: to, to: from, bounds: back, back: bounds)
        }
        undoManager?.setActionName(uiText("옮기기"))
        redraw([from, to])
        refreshUndo()
    }

    private func carryText(_ id: String, from: Int, to: Int, bounds: CGRect, back: CGRect) {
        do { try editor.moveText(id: id, from: from, to: to, bounds: bounds) } catch { notify(error.localizedDescription); return }
        undoManager?.registerUndo(withTarget: self) { t in
            t.selection = nil
            t.carryText(id, from: to, to: from, bounds: back, back: bounds)
        }
        undoManager?.setActionName(uiText("옮기기"))
        redraw([from, to])
        refreshUndo()
    }

    private func setPicture(_ id: String, slot: Int, bounds: CGRect, from old: CGRect, name: String = uiText("edit.move_photo")) {
        do { try editor.setImageBounds(id: id, slot: slot, bounds: bounds) } catch { notify(uiError(error)); return }
        undoManager?.registerUndo(withTarget: self) { target in target.setPicture(id, slot: slot, bounds: old, from: bounds, name: name) }
        undoManager?.setActionName(name)
        redraw([slot])
        refreshUndo()
    }

    func perform(_ action: EditAction) {
        guard !state.reading else {
            if case .copy = action { copyPick() }
            return
        }
        switch action {
        case .undo:
            if let textView { textView.undoManager?.undo(); return }
            undoManager?.undo(); refreshUndo(); overlay.needsDisplay = true
        case .redo:
            if let textView { textView.undoManager?.redo(); return }
            undoManager?.redo(); refreshUndo(); overlay.needsDisplay = true
        case .cut: cut(nil)
        case .copy: copy(nil)
        case .paste: paste(nil)
        case .delete: delete(nil)
        case .picture: choosePicture()
        case .textBox: insertTextBox()
        case .math, .calculator: break
        case .clearPage: clearPage()
        case .selectAll: selectAllMarks()
        case .addPage(let source): addPages(source, after: max(0, position(at: visibleRect)))
        }
    }

    override func copy(_ sender: Any?) {
        if copyPick() { return }
        _ = copySelection()
    }

    private func copySelection() -> Bool {
        guard let selection, let f = frame(of: selection.slot) else { return false }
        let chosen = editor.strokes(slot: selection.slot).enumerated().filter { selection.strokes.contains($0.offset) }.map(\.element)
        let boxes = editor.texts(slot: selection.slot).filter { selection.texts.contains($0.id) }
        let images = editor.images(slot: selection.slot).filter { selection.images.contains($0.id) }
        let item = NSPasteboardItem()
        let aspect = f.width / f.height
        if !boxes.isEmpty || !images.isEmpty {
            var bounds = (boxes.map(\.bounds) + images.map(\.bounds)).reduce(CGRect.null) { $0.union($1) }
            var pictures = [ClipboardObjects.Picture]()
            for row in images {
                guard let data = content.note.attachment(row.file) else { notify(uiText("edit.cannot_read_the_selected_photo")); return false }
                pictures.append(.init(bounds: row.bounds, data: data))
            }
            for stroke in chosen { for p in stroke.points {
                bounds = bounds.union(CGRect(origin: CGPoint(x: CGFloat(p.x), y: CGFloat(p.y)), size: .zero))
            } }
            let clip = ClipboardObjects(aspect: aspect, bounds: bounds, ink: Ink.encode(chosen), boxes: boxes, pictures: pictures)
            guard let data = try? PropertyListEncoder().encode(clip), item.setData(data, forType: Self.objectsType) else {
                notify(uiText("edit.cannot_copy_the_selection")); return false
            }
            if !boxes.isEmpty { item.setString(boxes.map(\.text).joined(separator: "\n\n"), forType: .string) }
            if chosen.isEmpty, boxes.isEmpty, images.count == 1, let row = images.first, let picture = pictures.first {
                item.setData(picture.data, forType: NSPasteboard.PasteboardType(row.file.hasSuffix(".png") ? "public.png" : "public.jpeg"))
            }
        }
        if !chosen.isEmpty {
            var l = Float.infinity, t = Float.infinity, r = -Float.infinity, b = -Float.infinity
            for s in chosen { for q in s.points { l = min(l, q.x); r = max(r, q.x); t = min(t, q.y); b = max(b, q.y) } }
            let cx = (l + r) / 2, cy = (t + b) / 2
            let relative = chosen.map { s in
                InkStroke(tool: s.tool, color: s.color, width: s.width, points: s.points.map {
                    InkPoint(x: $0.x - cx, y: ($0.y - cy) / Float(aspect), pressure: $0.pressure)
                }, brush: s.brush, at: s.at, gradient: s.gradient)
            }
            guard item.setData(Ink.encode(relative), forType: Self.inkType) else { return false }
        }
        guard !item.types.isEmpty else { return false }
        pasteboard.clearContents()
        guard pasteboard.writeObjects([item]) else { notify(uiText("edit.cannot_copy_the_selection")); return false }
        return true
    }

    @objc func cut(_ sender: Any?) {
        guard !state.reading else { return }
        if selectionLocked { notify(uiText("edit.locked")); return }
        guard copySelection() else { return }
        delete(sender)
    }

    @objc func delete(_ sender: Any?) {
        guard !state.reading, let selection else { return }
        if selectionLocked { notify(uiText("edit.locked")); return }
        let strokes = editor.strokes(slot: selection.slot)
        if !selection.strokes.isEmpty {
            let rest = strokes.enumerated().filter { !selection.strokes.contains($0.offset) }.map(\.element)
            change([selection.slot: rest], from: [selection.slot: strokes], name: uiText("pm.delete"))
        }
        for row in editor.images(slot: selection.slot) where selection.images.contains(row.id) {
            removePicture(row, slot: selection.slot)
        }
        for block in editor.texts(slot: selection.slot) where selection.texts.contains(block.id) {
            let blank = TypedBlock(id: block.id, slot: block.slot, bounds: block.bounds, text: "", createdAt: block.createdAt,
                                   rich: .plain, isBody: block.isBody)
            save(blank, replacing: block, text: "")
        }
        self.selection = nil
    }

    @objc func paste(_ sender: Any?) {
        guard !state.reading else { return }
        let board = pasteboard
        let at = menuPoint ?? visibleMiddle()
        menuPoint = nil
        guard let i = index(at: at, nearest: true) else { return }
        let f = frames[i], slot = content.order[i]
        let q = normal(at, f)
        if let data = board.data(forType: Self.objectsType) {
            do {
                let clip = try PropertyListDecoder().decode(ClipboardObjects.self, from: data)
                try paste(clip, slot: slot, at: q, aspect: f.width / f.height)
            } catch { notify(uiError(error)) }
            return
        }
        if let data = board.data(forType: Self.inkType), let relative = try? Ink.decode(data), !relative.isEmpty {
            let aspect = Float(f.width / f.height)
            let placed = relative.map { s in
                InkStroke(tool: s.tool, color: s.color, width: s.width, points: s.points.map {
                    InkPoint(x: Float(q.x) + $0.x, y: Float(q.y) + $0.y * aspect, pressure: $0.pressure)
                }, brush: s.brush, at: s.at, gradient: s.gradient)
            }
            let before = editor.strokes(slot: slot)
            change([slot: before + placed], from: [slot: before], name: uiText("tool.paste"))
            let count = before.count + placed.count
            selection = InkSelection(slot: slot, strokes: Set(before.count..<count), images: [])
            return
        }
        if let image = board.data(forType: .png) ?? board.data(forType: .tiff) {
            addPicture(image, at: at)
            return
        }
        if let text = board.string(forType: .string)?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty {
            pasteText(text, at: at)
            return
        }
        notify(uiText("edit.there_s_nothing_to_paste"))
    }

    private func paste(_ clip: ClipboardObjects, slot: Int, at: CGPoint, aspect: CGFloat) throws {
        let ink = try Ink.decode(clip.ink)
        let ky = aspect / clip.aspect
        let scale = min(1, 1 / clip.bounds.width, 1 / (clip.bounds.height * ky))
        let w = clip.bounds.width * scale, h = clip.bounds.height * scale * ky
        let left = min(max(0, at.x - w / 2), 1 - w), top = min(max(0, at.y - h / 2), 1 - h)
        let move = CGAffineTransform(a: scale, b: 0, c: 0, d: scale * ky,
                                     tx: left - clip.bounds.minX * scale, ty: top - clip.bounds.minY * scale * ky)
        let before = editor.strokes(slot: slot)
        let added = ink.map { s in
            InkStroke(tool: s.tool, color: s.color, width: s.width * Float(scale), points: s.points.map {
                let p = CGPoint(x: CGFloat($0.x), y: CGFloat($0.y)).applying(move)
                return InkPoint(x: Float(p.x), y: Float(p.y), pressure: $0.pressure)
            }, brush: s.brush, at: s.at, gradient: s.gradient)
        }
        var pictures = [PageImageRow](), boxes = [TypedBlock]()
        do {
            for picture in clip.pictures {
                pictures.append(try editor.addImage(picture.data, slot: slot, bounds: picture.bounds.applying(move), keepEncoding: true))
            }
            for original in clip.boxes {
                let box = TypedBlock(id: UUID().uuidString.lowercased(), slot: slot, bounds: original.bounds.applying(move),
                                     text: original.text, createdAt: original.createdAt, rich: original.rich, isBody: false)
                try editor.putText(box)
                boxes.append(box)
            }
            if !added.isEmpty { try editor.setStrokes(before + added, slot: slot) }
        } catch {
            for box in boxes { try editor.removeText(id: box.id, slot: slot) }
            for picture in pictures { try editor.removeImage(id: picture.id, slot: slot) }
            throw error
        }
        for row in pictures { undoManager?.registerUndo(withTarget: self) { $0.removePicture(row, slot: slot) } }
        for box in boxes { undoManager?.registerUndo(withTarget: self) { $0.restoreText(nil, current: box, slot: slot, id: box.id) } }
        if !added.isEmpty { recordUndo([slot: before + added], from: [slot: before], name: uiText("tool.paste")) }
        undoManager?.setActionName(uiText("tool.paste"))
        selection = InkSelection(slot: slot, strokes: Set(before.count..<(before.count + added.count)),
                                 images: Set(pictures.map(\.id)), texts: Set(boxes.map(\.id)))
        redraw([slot]); refreshUndo()
    }

    override func selectAll(_ sender: Any?) {
        if picksText, pickPage(at: nil) { selection = nil; return }
        if state.reading { return }
        selectAllMarks()
    }

    private func selectAllMarks() {
        pdfPick = nil
        let slot = content.order[min(max(0, position(at: visibleRect)), content.order.count - 1)]
        let strokes = editor.strokes(slot: slot)
        let pictures = Set(editor.images(slot: slot).map(\.id).filter { !isLocked($0) })
        let boxes = Set(editor.texts(slot: slot).filter { !$0.isBody && !isLocked($0.id) }.map(\.id))
        let all = InkSelection(slot: slot, strokes: Set(strokes.indices), images: pictures, texts: boxes)
        selection = all.isEmpty ? nil : all
        state.tool = .lasso
    }

    override func validateMenuItem(_ item: NSMenuItem) -> Bool {
        if MainWindows.shared.isCovered(window) { return false }
        switch item.action {
        case #selector(copy(_:)): return pdfPick != nil || !(selection?.isEmpty ?? true)
        case #selector(cut(_:)), #selector(delete(_:)): return !(selection?.isEmpty ?? true)
        case #selector(paste(_:)): return canPaste
        default: return true
        }
    }

    private var canPaste: Bool {
        let types = pasteboard.types ?? []
        return types.contains(Self.objectsType) || types.contains(Self.inkType) || types.contains(.string) || types.contains(.png) || types.contains(.tiff)
    }

    override func keyDown(with event: NSEvent) {
        if state.reading || MainWindows.shared.isCovered(window) { super.keyDown(with: event); return }
        switch event.keyCode {
        case 51, 117: if selection != nil { delete(nil) } else { super.keyDown(with: event) }
        case 53: if selection != nil { selection = nil } else { super.keyDown(with: event) }
        default: super.keyDown(with: event)
        }
    }

    private func visibleMiddle() -> CGPoint {
        let v = visibleRect
        return CGPoint(x: v.midX, y: v.minY + v.height * 0.4)
    }

    override func menu(for event: NSEvent) -> NSMenu? {
        let p = convert(event.locationInWindow, from: nil)
        if let picked = pickMenu(at: p, printed: state.reading) { return picked }
        if state.reading { return nil }
        if textView != nil { finishText() }
        menuPoint = p
        let menu = NSMenu()
        menu.autoenablesItems = false
        func item(_ title: String, enabled: Bool = true, _ run: @escaping () -> Void) {
            let entry = NSMenuItem(title: title, action: #selector(runItem(_:)), keyEquivalent: "")
            entry.target = self
            entry.representedObject = MenuRun(run)
            entry.isEnabled = enabled
            menu.addItem(entry)
        }
        if let box = selectionRect(), box.contains(p), let picked = selection {
            let objects = picked.images.union(picked.texts)
            if selectionLocked {
                item(uiText("chat.copy")) { [weak self] in self?.copy(nil) }
                menu.addItem(.separator())
                item(uiText("edit.unlock")) { [weak self] in self?.setLocked(objects, false) }
                return menu
            }
            item(uiText("tool.cut")) { [weak self] in self?.cut(nil) }
            item(uiText("chat.copy")) { [weak self] in self?.copy(nil) }
            item(uiText("pm.delete")) { [weak self] in self?.delete(nil) }
            if !objects.isEmpty { item(uiText("edit.lock")) { [weak self] in self?.setLocked(objects, true) } }
            menu.addItem(.separator())
            let single = picked.strokes.isEmpty && picked.texts.isEmpty && picked.images.count == 1
                ? editor.images(slot: picked.slot).first(where: { picked.images.contains($0.id) }) : nil
            if let row = single {
                addPictureTools(to: menu, row, slot: picked.slot)
                menu.addItem(.separator())
            }
            if !picked.strokes.isEmpty || !picked.images.isEmpty {
                let arrange = !picked.strokes.isEmpty || editor.images(slot: picked.slot).count > picked.images.count
                item(uiText("앞으로 가져오기"), enabled: arrange) { [weak self] in self?.reorder(front: true) }
                item(uiText("뒤로 보내기"), enabled: arrange) { [weak self] in self?.reorder(front: false) }
                if single == nil { item(uiText("텍스트 추출")) { [weak self] in self?.readSelection() } }
            }
            item(uiText("이미지 저장")) { [weak self] in self?.saveSelectionImage() }
            item(uiText("공유")) { [weak self] in self?.shareSelectionImage(at: box) }
            menu.addItem(.separator())
            let colors = NSMenu()
            for (ink, name) in zip(EditState.colors, [uiText("edit.black"), uiText("edit.red"), uiText("edit.blue"), uiText("edit.green"), uiText("edit.yellow")]) {
                let entry = NSMenuItem(title: name, action: #selector(runItem(_:)), keyEquivalent: "")
                entry.target = self
                entry.representedObject = MenuRun { [weak self] in self?.recolor(ink) }
                colors.addItem(entry)
            }
            let style = NSMenuItem(title: uiText("edit.change_color"), action: nil, keyEquivalent: "")
            style.submenu = colors
            menu.addItem(style)
            return menu
        }
        if let (slot, row) = picture(at: p) {
            let locked = isLocked(row.id)
            item(uiText("edit.select_photo")) { [weak self] in
                self?.selection = InkSelection(slot: slot, strokes: [], images: [row.id])
                self?.state.tool = .lasso
            }
            item(uiText("edit.delete_photo"), enabled: !locked) { [weak self] in self?.removePicture(row, slot: slot) }
            item(uiText(locked ? "edit.unlock" : "edit.lock")) { [weak self] in self?.setLocked([row.id], !locked) }
            menu.addItem(.separator())
            addPictureTools(to: menu, row, slot: slot)
            let arrange = !locked && editor.images(slot: slot).count > 1
            item(uiText("앞으로 가져오기"), enabled: arrange) { [weak self] in self?.reorderPictures([row.id], slot: slot, front: true) }
            item(uiText("뒤로 보내기"), enabled: arrange) { [weak self] in self?.reorderPictures([row.id], slot: slot, front: false) }
            menu.addItem(.separator())
        }
        item(uiText("tool.paste"), enabled: canPaste) { [weak self] in self?.paste(nil) }
        if let (block, _) = textBlock(at: p) {
            let locked = !block.isBody && isLocked(block.id)
            item(uiText("edit.edit_text"), enabled: !locked) { [weak self] in self?.state.tool = .text; self?.textAt(p) }
            if !block.isBody { item(uiText(locked ? "edit.unlock" : "edit.lock")) { [weak self] in self?.setLocked([block.id], !locked) } }
            if let f = frame(of: block.slot) {
                let spot = CGRect(x: f.minX + block.bounds.minX * f.width, y: f.minY + block.bounds.minY * f.height,
                                  width: block.bounds.width * f.width, height: min(block.bounds.height * f.height, 40))
                menu.addItem(.separator())
                addTextTools(to: menu, text: block.text, at: spot)
                menu.addItem(.separator())
            }
        } else {
            item(uiText("edit.add_text_box")) { [weak self] in self?.openBox(at: p) }
        }
        item(uiText("tool.image")) { [weak self] in self?.choosePicture() }
        item(uiText("edit.select_all_on_this_page")) { [weak self] in
            guard let self, let i = self.index(at: p, nearest: true) else { return }
            let slot = self.content.order[i]
            let all = InkSelection(slot: slot, strokes: Set(self.editor.strokes(slot: slot).indices),
                                   images: Set(self.editor.images(slot: slot).map(\.id).filter { !self.isLocked($0) }),
                                   texts: Set(self.editor.texts(slot: slot).filter { !$0.isBody && !self.isLocked($0.id) }.map(\.id)))
            self.selection = all.isEmpty ? nil : all
            self.state.tool = .lasso
        }
        if printedText(at: p) != nil {
            item(uiText("edit.select_all_pdf_text_on_this_page")) { [weak self] in
                guard let self else { return }
                self.selection = nil
                self.pickPage(at: p)
            }
        }
        if let i = index(at: p, nearest: true) {
            menu.addItem(.separator())
            let add = NSMenuItem(title: uiText("pm.add"), action: nil, keyEquivalent: "")
            let choices = NSMenu()
            for source in PageSource.choices(for: content.note.kind) {
                let entry = NSMenuItem(title: source.label, action: #selector(runItem(_:)), keyEquivalent: "")
                entry.target = self
                entry.representedObject = MenuRun { [weak self] in self?.addPages(source, after: i) }
                choices.addItem(entry)
            }
            add.submenu = choices
            menu.addItem(add)
            if content.note.kind == .note {
                item(uiText("edit.delete_this_page")) { [weak self] in self?.removePage(at: i) }
            }
        }
        return menu
    }

    @objc private func runItem(_ sender: NSMenuItem) { (sender.representedObject as? MenuRun)?.run() }

    private func recolor(_ ink: UInt32) {
        guard let selection, !selection.strokes.isEmpty else { return }
        let strokes = editor.strokes(slot: selection.slot)
        let after = strokes.enumerated().map { i, s in
            guard selection.strokes.contains(i) else { return s }
            let alpha = s.tool == .highlighter ? (s.color & 0xFF00_0000) : 0xFF00_0000
            return InkStroke(tool: s.tool, color: alpha | (ink & 0x00FF_FFFF), width: s.width, points: s.points, brush: s.brush, at: s.at)
        }
        change([selection.slot: after], from: [selection.slot: strokes], name: uiText("edit.change_color"))
    }

    func setPageOrder(_ order: [Int], focus slot: Int) {
        let previous = content.order, originalFocus = currentSlot ?? slot
        do { try editor.reorderPages(order) } catch { notify(uiError(error)); return }
        guard previous != content.order else { return }
        undoManager?.registerUndo(withTarget: self) { $0.setPageOrder(previous, focus: originalFocus) }
        undoManager?.setActionName(uiText("edit.reorder_pages"))
        replaceContent()
        if let index = content.order.firstIndex(of: slot) { bringToView(index) }
        refreshUndo()
    }

    func addPage(after position: Int, duplicate: Bool = false) {
        if duplicate { commitTyping() }
        do {
            _ = try editor.addPage(after: position, duplicating: duplicate ? content.order[position] : nil)
        } catch { notify(uiError(error)); return }
        replaceContent()
        bringToView(position + 1)
        notify(duplicate ? uiText("edit.duplicated_to_page", "\(position + 2)") : uiText("edit.added_page", "\(position + 2)"))
    }

    func addPages(_ source: PageSource, after position: Int) {
        switch source {
        case .blank, .duplicate:
            addPage(after: position, duplicate: source == .duplicate)
        case .images:
            let panel = NSOpenPanel()
            panel.allowedContentTypes = [.image]
            panel.allowsMultipleSelection = true
            panel.message = uiText("edit.choose_an_image_for_the_new_page")
            guard panel.runModal() == .OK, !panel.urls.isEmpty else { return }
            let pictures = panel.urls.compactMap { try? Data(contentsOf: $0) }
            insertPictures(pictures, after: position, unreadable: panel.urls.count - pictures.count)
        case .pdf:
            let panel = NSOpenPanel()
            panel.allowedContentTypes = [.pdf]
            panel.allowsMultipleSelection = false
            panel.message = uiText("edit.choose_a_pdf_to_insert")
            guard panel.runModal() == .OK, let url = panel.url else { return }
            notify(uiText("edit.preparing_pdf_pages"))
            Task { [weak self] in
                let rendered = await Task.detached(priority: .userInitiated) { PagePictures.renderPDF(url) }.value
                guard let self else { return }
                switch rendered {
                case .failure(let problem): self.notify(problem.message)
                case .success(let pages): self.insertPictures(pages, after: position, unreadable: 0)
                }
            }
        }
    }

    private func insertPictures(_ pictures: [Data], after position: Int, unreadable: Int) {
        var added = 0
        for data in pictures {
            guard let image = NSImage(data: data), image.size.width > 0, image.size.height > 0 else { continue }
            do {
                let slot = try editor.addPage(after: position + added)
                let bounds = PagePictures.fit(picture: image.size.width / image.size.height, page: content.aspect(slot: slot))
                _ = try editor.addImage(data, slot: slot, bounds: bounds)
                added += 1
            } catch { notify(uiError(error)); break }
        }
        guard added > 0 else { if unreadable > 0 { notify(uiText("edit.cannot_read_the_image")) }; return }
        replaceContent()
        let skipped = unreadable + pictures.count - added
        notify(skipped > 0 ? uiText("edit.pages_added_unreadable_files_skipped", "\(added)", "\(skipped)") : uiText("edit.added_pages_through", "\(position + 2)", "\(added)"))
    }

    func removePage(at position: Int) {
        guard content.order.indices.contains(position) else { return }
        guard content.order.count > 1 else { lastPage(); return }
        let slot = content.order[position]
        ask(uiText("edit.delete_page", "\(position + 1)"), uiText("edit.this_hides_the_page_on_all_devices_its_handwriting"),
            action: uiText("pm.delete")) { [weak self] in
            guard let self else { return }
            do { try self.editor.hidePage(slot: slot) } catch { self.notify(uiError(error)); return }
            self.selection = nil
            self.replaceContent()
        }
    }

    private func ask(_ title: String, _ message: String, action: String, run: @escaping () -> Void) {
        guard let dialog else {
            let alert = NSAlert()
            alert.messageText = title
            alert.informativeText = message
            alert.addButton(withTitle: action)
            alert.addButton(withTitle: uiText("c.cancel"))
            alert.buttons.first?.hasDestructiveAction = true
            if alert.runModal() == .alertFirstButtonReturn { run() }
            return
        }
        dialog(DialogSpec(title: title, message: message, icon: "ic_trash_2", tone: .danger,
                          buttons: [DialogButton(label: uiText("c.cancel"), role: .cancel) {}, DialogButton(label: action, role: .danger, run: run)]))
    }

    func lastPage() {
        let count = content.order.count
        guard let dialog else { notify(uiText("쪽이 하나는 남아 있어야 해요.")); return }
        let here = min(max(0, position(at: visibleRect)), max(0, count - 1)) + 1
        dialog(DialogSpec(title: uiText("마지막 한 쪽은 지울 수 없어요"), message: uiText("노트에는 최소 한 쪽이 필요해요.\n이 쪽을 지우려면 먼저 새 쪽을 추가하세요."),
                          icon: "ic_lock", content: LastPageLine.view(uiText("현재 %@ / %@쪽", "\(here)", "\(count)")),
                          buttons: [DialogButton(label: uiText("닫기"), role: .cancel) {},
                                    DialogButton(label: uiText("새 쪽 추가"), role: .primary, icon: "ic_plus") { [weak self] in
                                        guard let self else { return }
                                        self.addPage(after: max(0, self.content.order.count - 1))
                                    }]))
    }

    func duplicatePages(_ slots: [Int]) {
        commitTyping()
        let chosen = content.order.filter(Set(slots).contains)
        guard let last = chosen.last, var at = content.order.firstIndex(of: last) else { return }
        let first = at + 2
        var made = 0
        for slot in chosen {
            do { _ = try editor.addPage(after: at, duplicating: slot) } catch { notify(uiError(error)); break }
            at += 1; made += 1
        }
        guard made > 0 else { return }
        replaceContent()
        notify(made == 1 ? uiText("edit.duplicated_to_page", "\(first)") : uiText("페이지 %@개를 %@쪽부터 복제했어요.", "\(made)", "\(first)"))
    }

    func removePages(_ slots: [Int]) {
        let chosen = content.order.filter(Set(slots).contains)
        guard !chosen.isEmpty else { return }
        guard chosen.count < content.order.count else { lastPage(); return }
        let title = chosen.count == 1 ? uiText("edit.delete_page", "\((content.order.firstIndex(of: chosen[0]) ?? 0) + 1)")
            : uiText("페이지 %@개를 삭제할까요?", "\(chosen.count)")
        ask(title, uiText("edit.this_hides_the_page_on_all_devices_its_handwriting"), action: uiText("pm.delete")) { [weak self] in
            guard let self else { return }
            for slot in chosen {
                do { try self.editor.hidePage(slot: slot) } catch { self.notify(uiError(error)); break }
            }
            self.selection = nil
            self.replaceContent()
        }
    }

    func applyStyle(_ style: NoteStyle, layout: NoteLayout) {
        let before = content
        let shown = frames.isEmpty ? nil : position(at: enclosingScrollView?.contentView.bounds ?? visibleRect)
        do {
            if style.template != before.template { try editor.setTemplate(style.template) }
            if style.size != before.size { try editor.setPaperSize(style.size) }
            if (style.color ?? 0xFFFF_FFFF) != before.background { try editor.setPageColor(style.color) }
            if layout != (before.layout ?? .CONTINUOUS) { try editor.setLayout(layout) }
        } catch { notify(uiError(error)) }
        replaceContent()
        if content.layout != before.layout { refit(keeping: shown) }
        needsDisplay = true
    }

    private func replaceContent() {
        content = editor.content
        relayout()
        pagesChanged()
    }

    private func choosePicture() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.image]
        panel.allowsMultipleSelection = false
        panel.message = uiText("edit.choose_a_photo_for_this_page")
        let at = menuPoint ?? visibleMiddle()
        menuPoint = nil
        guard panel.runModal() == .OK, let url = panel.url, let data = try? Data(contentsOf: url) else { return }
        addPicture(data, at: at)
    }

    private func addPicture(_ data: Data, at: CGPoint) {
        guard let image = NSImage(data: data), image.size.width > 0, image.size.height > 0,
              let i = index(at: at, nearest: true) else { notify(uiText("edit.cannot_read_the_photo")); return }
        let f = frames[i], slot = content.order[i]
        let w: CGFloat = 0.4
        let h = w * f.width * image.size.height / image.size.width / f.height
        let q = normal(at, f)
        let bounds = CGRect(x: min(max(0, q.x - w / 2), 1 - w), y: min(max(0, q.y - h / 2), max(0, 1 - h)), width: w, height: h)
        do {
            let row = try editor.addImage(data, slot: slot, bounds: bounds)
            undoManager?.registerUndo(withTarget: self) { target in target.removePicture(row, slot: slot) }
            undoManager?.setActionName(uiText("edit.insert_photo"))
            redraw([slot])
            refreshUndo()
        } catch { notify(uiError(error)) }
    }

    private func restorePicture(_ data: Data, slot: Int, bounds: CGRect) {
        do {
            let row = try editor.addImage(data, slot: slot, bounds: bounds, keepEncoding: true)
            undoManager?.registerUndo(withTarget: self) { target in target.removePicture(row, slot: slot) }
            undoManager?.setActionName(uiText("edit.delete_photo"))
            redraw([slot])
            refreshUndo()
        } catch { notify(uiError(error)) }
    }

    private func removePicture(_ row: PageImageRow, slot: Int) {
        let data = content.note.attachment(row.file)
        do { try editor.removeImage(id: row.id, slot: slot) } catch { notify(uiError(error)); return }
        if let data {
            let bounds = row.bounds
            undoManager?.registerUndo(withTarget: self) { target in target.restorePicture(data, slot: slot, bounds: bounds) }
            undoManager?.setActionName(uiText("edit.delete_photo"))
        }
        if selection?.images.contains(row.id) == true { selection?.images.remove(row.id) }
        redraw([slot])
        refreshUndo()
    }

    private func addPictureTools(to menu: NSMenu, _ row: PageImageRow, slot: Int) {
        let locked = isLocked(row.id)
        func item(_ title: String, enabled: Bool = true, _ run: @escaping () -> Void) {
            let entry = NSMenuItem(title: title, action: #selector(runItem(_:)), keyEquivalent: "")
            entry.target = self
            entry.representedObject = MenuRun(run)
            entry.isEnabled = enabled
            menu.addItem(entry)
        }
        item(uiText("자르기"), enabled: !locked) { [weak self] in self?.cropPicture(row, slot: slot, freeform: false) }
        item(uiText("자유형 자르기"), enabled: !locked) { [weak self] in self?.cropPicture(row, slot: slot, freeform: true) }
        item(uiText("회전"), enabled: !locked) { [weak self] in self?.turnPicture(row, slot: slot) }
        item(uiText("텍스트 추출")) { [weak self] in
            guard let self, let image = self.pictureImage(row) else { return }
            self.read(image, near: row.bounds, slot: slot)
        }
        item(uiText("이미지 저장")) { [weak self] in
            guard let self, let data = self.content.note.attachment(row.file) else { return }
            ObjectTools.save(data, ext: (row.file as NSString).pathExtension.lowercased(), in: self.window) { [weak self] saved in
                self?.notify(uiText(saved ? "이미지를 저장했어요." : "이미지를 저장하지 못했어요."))
            }
        }
        item(uiText("공유")) { [weak self] in
            guard let self, let data = self.content.note.attachment(row.file),
                  let url = ObjectTools.temporaryFile(data, ext: (row.file as NSString).pathExtension.lowercased()) else { return }
            ObjectTools.share([url], from: self, rect: self.onScreen(row.bounds, slot: slot))
        }
    }

    private func onScreen(_ bounds: CGRect, slot: Int) -> CGRect {
        guard let f = frame(of: slot) else { return .zero }
        return CGRect(x: f.minX + bounds.minX * f.width, y: f.minY + bounds.minY * f.height, width: bounds.width * f.width, height: bounds.height * f.height)
    }

    private func pictureImage(_ row: PageImageRow) -> CGImage? {
        guard let data = content.note.attachment(row.file), let source = CGImageSourceCreateWithData(data as CFData, nil) else {
            notify(uiText("edit.cannot_read_the_photo")); return nil
        }
        let image = CGImageSourceCreateImageAtIndex(source, 0, [kCGImageSourceShouldCache: true] as CFDictionary)
        if image == nil { notify(uiText("edit.cannot_read_the_photo")) }
        return image
    }

    private func cropPicture(_ row: PageImageRow, slot: Int, freeform: Bool) {
        guard !isLocked(row.id), let window, let image = pictureImage(row) else { return }
        ObjectTools.crop(image, freeform: freeform, in: window) { [weak self] kept, part in
            let b = row.bounds
            self?.replacePicture(row, slot: slot, with: kept,
                                 bounds: CGRect(x: b.minX + part.minX * b.width, y: b.minY + part.minY * b.height,
                                                width: part.width * b.width, height: part.height * b.height),
                                 name: uiText(freeform ? "자유형 자르기" : "자르기"))
        }
    }

    private func turnPicture(_ row: PageImageRow, slot: Int) {
        guard !isLocked(row.id), let f = frame(of: slot), f.width > 0, f.height > 0,
              let image = pictureImage(row), let turned = ObjectTools.turned(image) else { return }
        let b = row.bounds
        var w = b.height * f.height / f.width, h = b.width * f.width / f.height
        let fit = min(1, 0.96 / w, 0.96 / h); w *= fit; h *= fit
        let x = min(max(b.midX - w / 2, 0.02), max(0.02, 0.98 - w)), y = min(max(b.midY - h / 2, 0.02), max(0.02, 0.98 - h))
        replacePicture(row, slot: slot, with: turned, bounds: CGRect(x: x, y: y, width: w, height: h), name: uiText("회전"))
    }

    private func replacePicture(_ row: PageImageRow, slot: Int, with image: CGImage, bounds: CGRect, name: String) {
        guard let data = ObjectTools.png(image) else { notify(uiText("그림을 바꾸지 못했어요.")); return }
        replacePicture(row, slot: slot, data: data, bounds: bounds, name: name)
    }

    private func replacePicture(_ row: PageImageRow, slot: Int, data: Data, bounds: CGRect, name: String) {
        guard let old = content.note.attachment(row.file) else { notify(uiText("edit.cannot_read_the_photo")); return }
        do {
            let added = try editor.replaceImage(id: row.id, slot: slot, data: data, bounds: bounds, keepEncoding: true)
            undoManager?.registerUndo(withTarget: self) { target in
                target.replacePicture(added, slot: slot, data: old, bounds: row.bounds, name: name)
            }
            undoManager?.setActionName(name)
            selection = InkSelection(slot: slot, strokes: [], images: [added.id])
            redraw([slot])
            refreshUndo()
        } catch { notify(uiError(error)) }
    }

    private func reorder(front: Bool) {
        guard let picked = selection else { return }
        if !picked.strokes.isEmpty { reorderInk(front: front) }
        if !picked.images.isEmpty { reorderPictures(picked.images, slot: picked.slot, front: front) }
    }

    private func reorderPictures(_ ids: Set<String>, slot: Int, front: Bool) {
        let before = editor.images(slot: slot).map(\.id)
        do { try editor.reorderImages(ids, slot: slot, front: front) } catch { notify(uiError(error)); return }
        undoManager?.registerUndo(withTarget: self) { target in target.restorePictures(before, slot: slot, ids: ids, front: front) }
        undoManager?.setActionName(uiText(front ? "앞으로 가져오기" : "뒤로 보내기"))
        redraw([slot])
        refreshUndo()
    }

    private func restorePictures(_ order: [String], slot: Int, ids: Set<String>, front: Bool) {
        do { for id in order { try editor.reorderImages([id], slot: slot, front: true) } } catch { notify(uiError(error)) }
        undoManager?.registerUndo(withTarget: self) { target in target.reorderPictures(ids, slot: slot, front: front) }
        undoManager?.setActionName(uiText(front ? "앞으로 가져오기" : "뒤로 보내기"))
        redraw([slot])
        refreshUndo()
    }

    private func reorderInk(front: Bool) {
        guard let picked = selection, !picked.strokes.isEmpty else { return }
        let slot = picked.slot
        let strokes = editor.strokes(slot: slot)
        let chosen = strokes.indices.filter { picked.strokes.contains($0) }.map { strokes[$0] }
        let rest = strokes.indices.filter { !picked.strokes.contains($0) }.map { strokes[$0] }
        let next = front ? rest + chosen : chosen + rest
        change([slot: next], from: [slot: strokes], name: uiText(front ? "앞으로 가져오기" : "뒤로 보내기"))
        selection = InkSelection(slot: slot, strokes: Set(front ? rest.count..<next.count : 0..<chosen.count),
                                 images: picked.images, texts: picked.texts)
    }

    func selectionPicture() -> CGImage? {
        guard let picked = selection, let box = selectionRect(), let f = frame(of: picked.slot), box.width > 0, box.height > 0 else { return nil }
        let scale = min(max(1600 / box.width, 2), 8)
        let w = Int(box.width * scale), h = Int(box.height * scale)
        guard let c = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                                space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        c.setFillColor(NSColor.white.cgColor)
        c.fill(CGRect(x: 0, y: 0, width: w, height: h))
        c.translateBy(x: 0, y: CGFloat(h))
        c.scaleBy(x: scale, y: -scale)
        c.translateBy(x: -box.minX, y: -box.minY)
        let previous = NSGraphicsContext.current
        NSGraphicsContext.current = NSGraphicsContext(cgContext: c, flipped: true)
        defer { NSGraphicsContext.current = previous }
        let rows = editor.images(slot: picked.slot).filter { picked.images.contains($0.id) }
        let boxes = editor.texts(slot: picked.slot).filter { picked.texts.contains($0.id) }
        content.drawObjects(pictures: rows.map { ($0.file, $0.bounds) }, texts: boxes, in: c, rect: f)
        let all = editor.strokes(slot: picked.slot)
        let ink = all.indices.filter { picked.strokes.contains($0) }.map { all[$0] }
        if !ink.isEmpty {
            let aspect = content.aspect(slot: picked.slot)
            StrokeRenderer.draw(ink, shapes: ink.map { StrokeRenderer.build($0, aspect: aspect) }, in: c, rect: f, visible: nil)
        }
        return c.makeImage()
    }

    private func saveSelectionImage() {
        guard let image = selectionPicture(), let data = ObjectTools.png(image) else { notify(uiText("이미지를 저장하지 못했어요.")); return }
        ObjectTools.save(data, ext: "png", in: window) { [weak self] saved in
            self?.notify(uiText(saved ? "이미지를 저장했어요." : "이미지를 저장하지 못했어요."))
        }
    }

    private func shareSelectionImage(at box: CGRect) {
        guard let image = selectionPicture(), let data = ObjectTools.png(image), let url = ObjectTools.temporaryFile(data, ext: "png") else {
            notify(uiText("이미지를 저장하지 못했어요.")); return
        }
        ObjectTools.share([url], from: self, rect: box)
    }

    private func readSelection() {
        guard let picked = selection, let image = selectionPicture() else { return }
        var near = CGRect.null
        if let f = frame(of: picked.slot), let box = selectionRect() {
            near = CGRect(x: (box.minX - f.minX) / f.width, y: (box.minY - f.minY) / f.height, width: box.width / f.width, height: box.height / f.height)
        }
        read(image, near: near, slot: picked.slot)
    }

    private func read(_ image: CGImage, near: CGRect, slot: Int) {
        notify(uiText("이 Mac에서 글자를 읽는 중이에요."))
        ObjectTools.readText(image) { [weak self] result in
            guard let self else { return }
            switch result {
            case .failure: self.notify(uiText("글자를 읽지 못했어요."))
            case .success(let text) where text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty:
                self.notify(uiText("읽을 수 있는 글자가 없어요."))
            case .success(let text):
                ObjectTools.showRead(text, in: self.window, insert: state.reading ? nil : { [weak self] words in
                    guard let self, let f = self.frame(of: slot) else { return }
                    let under = near.isNull ? CGPoint(x: f.midX, y: f.midY)
                        : CGPoint(x: f.minX + near.minX * f.width, y: f.minY + min(0.95, near.maxY + 0.01) * f.height)
                    self.pasteText(words, at: under)
                })
            }
        }
    }

    override func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        guard !state.reading else { return [] }
        return sender.draggingPasteboard.canReadObject(forClasses: [NSURL.self, NSImage.self],
                                               options: [.urlReadingContentsConformToTypes: [UTType.image.identifier]]) ? .copy : []
    }

    override func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        guard !state.reading else { return false }
        let at = convert(sender.draggingLocation, from: nil)
        let board = sender.draggingPasteboard
        if let urls = board.readObjects(forClasses: [NSURL.self], options: [.urlReadingContentsConformToTypes: [UTType.image.identifier]]) as? [URL],
           let url = urls.first, let data = try? Data(contentsOf: url) {
            addPicture(data, at: at)
            return true
        }
        if let data = board.data(forType: .png) ?? board.data(forType: .tiff) { addPicture(data, at: at); return true }
        return false
    }

    private func pasteText(_ text: String, at p: CGPoint) {
        guard let i = index(at: p, nearest: true), let logicalH = logical(content.order[i]) else { return }
        let f = frames[i], slot = content.order[i], q = normal(p, f)
        let h = (TextMeasure.height(text, rich: .plain, boxWidth: 450) + 1) / logicalH
        let top = min(max(0.01, q.y), max(0.01, 0.99 - h))
        let left = min(max(0.02, q.x), 0.53)
        let block = TypedBlock(id: UUID().uuidString.lowercased(), slot: slot, bounds: CGRect(x: left, y: top, width: 0.45, height: min(1 - top, h)),
                               text: text, createdAt: Int64(Date().timeIntervalSince1970 * 1000), rich: .plain, isBody: false)
        save(block, replacing: nil, text: text)
    }

    private func openBox(at p: CGPoint) {
        if state.tool != .text { state.tool = .text }
        guard let i = index(at: p, nearest: true), let logicalH = logical(content.order[i]) else { return }
        let f = frames[i], slot = content.order[i], q = normal(p, f)
        let tall = TextMeasure.height("가\n가", rich: .plain, boxWidth: 1000) / logicalH
        let top = min(max(0.01, q.y), max(0.01, 0.99 - tall))
        let left = min(max(0.02, q.x), 0.53)
        open(newBlock(slot: slot, bounds: CGRect(x: left, y: top, width: 0.45, height: min(1 - top, tall)), body: false),
             text: "", rich: .plain, isNew: true, caret: nil)
    }

    private func clearPage() {
        guard let slot = currentSlot else { return }
        let before = editor.strokes(slot: slot)
        guard !before.isEmpty else { notify(uiText("eraser.nothing")); return }
        ask(uiText("edit.clear_all_handwriting_on_page", "\((content.order.firstIndex(of: slot) ?? 0) + 1)"), uiText("eraser.clear_msg"),
            action: uiText("eraser.clear_ok")) { [weak self] in
            guard let self else { return }
            self.change([slot: []], from: [slot: self.editor.strokes(slot: slot)], name: uiText("eraser.clear_ok"))
        }
    }

    func layers(slot: Int) -> [PageLayers.Item] {
        PageLayers.list(notes: notesLayer.notes.filter { $0.slot == slot }, strokes: editor.strokes(slot: slot).count,
                        texts: editor.texts(slot: slot), images: editor.images(slot: slot))
    }

    func layerLocked(_ id: String) -> Bool { isLocked(id) }

    func setLayerLocked(_ id: String, _ locked: Bool) { setLocked([id], locked) }

    func selectLayer(_ item: PageLayers.Item, slot: Int) {
        commitTyping()
        guard let f = frame(of: slot) else { return }
        var shown: CGRect?
        switch item.kind {
        case .note:
            if let id = item.id { notesLayer.open(id) }
            shown = notesLayer.notes.first { $0.id == item.id }.map { CGRect(x: f.minX, y: f.minY + $0.y * f.height - 40, width: f.width, height: 80) }
        case .ink:
            let strokes = editor.strokes(slot: slot)
            selection = InkSelection(slot: slot, strokes: Set(strokes.indices), images: [])
            shown = selectionRect()
        case .text, .math:
            guard let id = item.id else { return }
            selection = InkSelection(slot: slot, strokes: [], images: [], texts: [id])
            shown = selectionRect()
        case .body:
            shown = editor.texts(slot: slot).first { $0.id == item.id }.map { rect($0.bounds, in: f) }
        case .picture:
            guard let id = item.id else { return }
            selection = InkSelection(slot: slot, strokes: [], images: [id])
            shown = selectionRect()
        }
        if let shown { scrollToVisible(shown.insetBy(dx: -24, dy: -24)) }
    }

    func reorderLayerPicture(_ id: String, slot: Int, front: Bool) { reorderPictures([id], slot: slot, front: front) }

    var currentSlot: Int? {
        guard !frames.isEmpty else { return nil }
        let at = position(at: visibleRect)
        return content.order.indices.contains(at) ? content.order[at] : nil
    }

    private func logical(_ slot: Int) -> CGFloat? { TextMeasure.logicalHeight(aspect: content.aspect(slot: slot)) }

    private func textAt(_ p: CGPoint) {
        guard let i = index(at: p, nearest: true) else { return }
        let f = frames[i], slot = content.order[i]
        let q = normal(p, f)
        let blocks = editor.texts(slot: slot)
        if let box = blocks.last(where: { !$0.isBody && $0.bounds.contains(q) }) {
            if isLocked(box.id) { selection = InkSelection(slot: slot, strokes: [], images: [], texts: [box.id]); return }
            open(box, text: box.text, rich: box.rich, isNew: false, caret: p); return
        }
        let body = blocks.first { $0.isBody }
        if let body, q.y <= body.bounds.maxY {
            open(body, text: body.text, rich: body.rich, isNew: false, caret: p); return
        }
        guard let logicalH = logical(slot) else { return }
        let pad = TextMeasure.pad
        let line = TextMeasure.height("가", rich: .plain, boxWidth: 1000) - 2 * pad
        let tapY = q.y * logicalH
        let bounds = body?.bounds ?? CGRect(x: TextChoices.bodyLeft, y: TextChoices.bodyTop,
                                            width: TextChoices.bodyRight - TextChoices.bodyLeft, height: 0.02)
        let breaks = body != nil ? Int(floor((tapY - (bounds.maxY * logicalH - pad)) / line)) + 1
            : Int(floor((tapY - (bounds.minY * logicalH + pad)) / line))
        let base = body?.text ?? ""
        let room = max(0, TypedBlock.maxTextPoints - base.unicodeScalars.count)
        let text = base + String(repeating: "\n", count: min(max(0, breaks), room))
        let block = body ?? newBlock(slot: slot, bounds: bounds, body: true)
        open(block, text: text, rich: body?.rich ?? .plain, isNew: body == nil, caret: nil)
    }

    private func bodyAtEnd(_ slot: Int) {
        guard textView == nil else { return }
        let body = editor.texts(slot: slot).first { $0.isBody }
        let bounds = body?.bounds ?? CGRect(x: TextChoices.bodyLeft, y: TextChoices.bodyTop,
                                            width: TextChoices.bodyRight - TextChoices.bodyLeft, height: 0.02)
        open(body ?? newBlock(slot: slot, bounds: bounds, body: true), text: body?.text ?? "", rich: body?.rich ?? .plain,
             isNew: body == nil, caret: nil)
    }

    private func newBlock(slot: Int, bounds: CGRect, body: Bool) -> TypedBlock {
        TypedBlock(id: UUID().uuidString.lowercased(), slot: slot, bounds: bounds, text: "",
                   createdAt: Int64(Date().timeIntervalSince1970 * 1000), rich: .plain, isBody: body)
    }

    func insertTextBox() {
        if state.tool != .text { state.tool = .text }
        var slot = currentSlot
        var y: CGFloat?
        if let view = textView, let f = frame(of: view.block.slot), let manager = view.layoutManager {
            slot = view.block.slot
            let sel = view.selectedRange()
            let glyph = manager.glyphIndexForCharacter(at: min(sel.location, max(0, (view.string as NSString).length - 1)))
            var line = (view.string as NSString).length == 0 ? CGRect.zero : manager.lineFragmentRect(forGlyphAt: glyph, effectiveRange: nil)
            if sel.location >= (view.string as NSString).length, !manager.extraLineFragmentRect.isEmpty { line = manager.extraLineFragmentRect }
            let caret = view.frame.minY + view.textContainerOrigin.y + line.maxY
            y = (caret - f.minY) / f.height
        }
        finishText()
        guard let slot, let f = frame(of: slot), let logicalH = logical(slot) else { return }
        let oneLine = TextMeasure.height("가", rich: .plain, boxWidth: 1000) / logicalH
        let tall = TextMeasure.height("가\n가", rich: .plain, boxWidth: 1000) / logicalH
        let seen = visibleRect.intersection(f)
        let visibleTop = seen.isNull ? 0 : (seen.minY + 24 - f.minY) / f.height
        let visibleBottom = seen.isNull ? 1 : min(1, (seen.maxY - f.minY) / f.height)
        let top0 = y ?? {
            let lowest = editor.texts(slot: slot).map(\.bounds.maxY).max()
            let under = (lowest ?? TextChoices.bodyTop) + oneLine * 0.5
            return under >= visibleTop && under <= visibleBottom - tall ? under : max(visibleTop, TextChoices.bodyTop)
        }()
        let top = min(max(0.01, top0), max(0.01, 0.99 - tall))
        let bounds = CGRect(x: TextChoices.bodyLeft, y: top, width: 0.45, height: min(1 - top, tall))
        open(newBlock(slot: slot, bounds: bounds, body: false), text: "", rich: .plain, isNew: true, caret: nil)
    }

    private func open(_ block: TypedBlock, text: String, rich: RichText, isNew: Bool, caret: CGPoint?) {
        finishText()
        if textView != nil { return }
        guard let f = frame(of: block.slot) else { return }
        let view = PageTextView(block: block, isNew: isNew, frame: rect(block.bounds, in: f), scale: f.width / 1000, dark: darkPage)
        view.load(text, rich: rich)
        if text.isEmpty { view.typingAttributes = view.attributes(textState.takeStart(), .plain) } else { textState.typingChosen = false }
        view.done = { [weak self] in self?.finishText() }
        view.changed = { [weak self] in self?.textChanged() }
        if !block.isBody {
            view.wantsLayer = true
            view.layer?.borderWidth = 1
            view.layer?.cornerRadius = 3
            view.layer?.borderColor = NSColor.controlAccentColor.cgColor
        }
        var hidden = content.hiddenTexts
        hidden.insert(block.id)
        content.hiddenTexts = hidden
        setNeedsDisplay(f)
        addSubview(view)
        textView = view
        textState.view = view
        window?.makeFirstResponder(view)
        let end = (view.string as NSString).length
        if let caret {
            let at = view.characterIndexForInsertion(at: view.convert(caret, from: self))
            view.setSelectedRange(NSRange(location: min(max(0, at), end), length: 0))
        } else {
            view.setSelectedRange(NSRange(location: end, length: 0))
        }
        fit(view)
        overlay.needsDisplay = true
        textState.refresh()
    }

    private func textChanged() {
        guard let view = textView else { return }
        typing.hold(editor.content.note)
        fit(view)
        textState.refresh()
    }

    private func fit(_ view: PageTextView) {
        let height = max(view.minHeight, view.neededHeight())
        if abs(view.frame.height - height) > 0.5 { view.setFrameSize(NSSize(width: view.frame.width, height: height)) }
        view.scrollRangeToVisible(view.selectedRange())
    }

    func commitTyping() { if textView != nil { finishText() } }

    func mathHere() -> MathHere? {
        guard let view = textView, let found = view.mathAtCursor() else { return nil }
        return MathHere(block: view.block.id, range: found.range, tex: found.tex, display: found.display)
    }

    func putMath(_ tex: String, display: Bool, here: MathHere?) {
        guard !state.reading else { return }
        if let here { reopen(here) }
        let same = here != nil && textView?.block.id == here?.block
        if textView == nil { insertTextBox() }
        textView?.insertMath(tex, display: display, replacing: same ? here?.range : nil)
    }

    private func reopen(_ here: MathHere) {
        guard textView?.block.id != here.block else { return }
        for slot in content.order {
            guard let block = editor.texts(slot: slot).first(where: { $0.id == here.block }) else { continue }
            guard MathText.holds(block.text, tex: here.tex, at: here.range), !isLocked(block.id) else { return }
            open(block, text: block.text, rich: block.rich, isNew: false, caret: nil)
            return
        }
    }

    func putText(_ value: String) {
        guard !state.reading else { return }
        if textView == nil { insertTextBox() }
        textView?.insertPlain(value)
    }

    private func finishText() {
        guard let view = textView else { return }
        textView = nil
        defer { if textView == nil { typing.release() } }
        textState.view = nil
        let (full, fullRich) = view.current()
        var text = full.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        while let last = text.last, last == "\n" || last == " " || last == "\t" { text.removeLast() }
        let rich = Self.clip(fullRich, to: text)
        view.removeFromSuperview()
        var hidden = content.hiddenTexts
        hidden.remove(view.block.id)
        content.hiddenTexts = hidden
        window?.makeFirstResponder(self)
        textState.refresh()
        overlay.needsDisplay = true
        let block = view.block
        defer { redraw([block.slot]) }
        guard let logicalH = logical(block.slot) else { return }
        let h = (TextMeasure.height(text.isEmpty ? " " : text, rich: rich, boxWidth: block.bounds.width * 1000) + 1) / logicalH
        var bottom = block.bounds.minY + h
        if !block.isBody { bottom = max(bottom, block.bounds.maxY) }
        bottom = min(bottom, 1)
        if bottom <= block.bounds.minY + 0.002 { bottom = min(1, block.bounds.minY + 0.01) }
        let bounds = CGRect(x: block.bounds.minX, y: block.bounds.minY, width: block.bounds.width, height: bottom - block.bounds.minY)
        if !text.isEmpty, bottom >= 1, h > 1 - block.bounds.minY {
            notify(uiText("edit.text_below_the_page_is_hidden_shorten_it_or"))
        }
        let saved = TypedBlock(id: block.id, slot: block.slot, bounds: bounds, text: text, createdAt: block.createdAt,
                               rich: rich, isBody: block.isBody)
        if !save(saved, replacing: view.isNew ? nil : block, text: text) {
            open(block, text: text, rich: rich, isNew: view.isNew, caret: nil)
        }
    }

    private static func sameAsSaved(_ old: TypedBlock, _ new: TypedBlock) -> Bool {
        func kept(_ r: RichText) -> RichText {
            var paragraphs = r.paragraphs
            while paragraphs.last == .plain { paragraphs.removeLast() }
            return RichText(runs: r.runs.filter { $0.style != .plain }, paragraphs: paragraphs)
        }
        func edges(_ r: CGRect) -> [Float] { [Float(r.minX), Float(r.minY), Float(r.maxX), Float(r.maxY)] }
        return old.text == new.text && kept(old.rich) == kept(new.rich) && edges(old.bounds) == edges(new.bounds)
    }

    private static func clip(_ rich: RichText, to text: String) -> RichText {
        let length = text.utf16.count
        let runs = rich.runs.compactMap { r -> StyleRun? in
            r.start < length ? StyleRun(start: r.start, end: min(r.end, length), style: r.style) : nil
        }
        let count = text.utf16.filter { $0 == 10 }.count + 1
        return RichText(runs: runs, paragraphs: Array(rich.paragraphs.prefix(count)))
    }

    @discardableResult private func save(_ block: TypedBlock, replacing old: TypedBlock?, text: String) -> Bool {
        let empty = text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        if empty && old == nil { return true }
        if let old, Self.sameAsSaved(old, block) { return true }
        do {
            if empty { try editor.removeText(id: block.id, slot: block.slot) } else { try editor.putText(block) }
        } catch { notify(uiError(error)); return false }
        let undoTo = old
        let now: TypedBlock? = empty ? nil : block
        undoManager?.registerUndo(withTarget: self) { target in target.restoreText(undoTo, current: now, slot: block.slot, id: block.id) }
        undoManager?.setActionName(uiText("edit.text"))
        redraw([block.slot])
        refreshUndo()
        return true
    }

    private func restoreText(_ block: TypedBlock?, current: TypedBlock?, slot: Int, id: String) {
        do {
            if let block { try editor.putText(block) } else { try editor.removeText(id: id, slot: slot) }
        } catch { notify(uiError(error)); return }
        undoManager?.registerUndo(withTarget: self) { target in target.restoreText(current, current: block, slot: slot, id: id) }
        undoManager?.setActionName(uiText("edit.text"))
        redraw([slot])
        refreshUndo()
    }

    private func drawOverlay(_ c: CGContext, _ dirty: NSRect) {
        NoteColors.drawing(dark: darkPage) { drawOverlayInk(c, dirty) }
    }

    private func drawOverlayInk(_ c: CGContext, _ dirty: NSRect) {
        if state.tool == .text {
            c.saveGState()
            c.setStrokeColor(NSColor(white: darkPage ? 1 : 0, alpha: 0.4).cgColor)
            c.setLineWidth(1)
            c.setLineDash(phase: 0, lengths: [4, 3])
            for (i, f) in frames.enumerated() where f.intersects(dirty) {
                for block in editor.texts(slot: content.order[i]) where !block.isBody && block.id != textView?.block.id {
                    c.addPath(CGPath(roundedRect: rect(block.bounds, in: f).insetBy(dx: -1, dy: -1), cornerWidth: 3, cornerHeight: 3, transform: nil))
                }
            }
            c.strokePath()
            c.restoreGState()
        }
        switch gesture {
        case .pen(let slot, let f, let points, let highlighter) where points.count > 0:
            let stroke = InkStroke(tool: highlighter ? .highlighter : .pen, color: state.inkColor(highlighter: highlighter),
                                   width: state.width(highlighter: highlighter), points: points,
                                   brush: highlighter ? .ballpoint : state.brush, gradient: state.inkGradient(highlighter: highlighter))
            let shape = StrokeRenderer.build(stroke, aspect: content.aspect(slot: slot))
            c.saveGState()
            c.clip(to: f)
            StrokeRenderer.draw([stroke], shapes: [shape], in: c, rect: f, visible: dirty)
            c.restoreGState()
        case .lasso(_, let path) where path.count > 1:
            c.setStrokeColor(NSColor.controlAccentColor.cgColor)
            c.setLineWidth(1.5)
            c.setLineDash(phase: 0, lengths: [6, 4])
            c.addLines(between: path)
            c.strokePath()
        case .move(let slot, _, _, _, let offset, let lifted, _, let carried, let rows, let boxes):
            guard lifted, let f = frame(of: slot) else { break }
            let moved = f.offsetBy(dx: offset.width, dy: offset.height)
            content.drawObjects(pictures: rows.map { ($0.file, $0.bounds) }, texts: boxes, in: c, rect: moved)
            if !carried.isEmpty {
                let aspect = content.aspect(slot: slot)
                StrokeRenderer.draw(carried, shapes: carried.map { StrokeRenderer.build($0, aspect: aspect) }, in: c, rect: moved, visible: nil)
            }
            if let box = groupRect(carried, rows, boxes, in: f) {
                c.setStrokeColor(NSColor.controlAccentColor.cgColor)
                c.setLineWidth(1.5)
                c.setLineDash(phase: 0, lengths: [5, 4])
                c.addPath(CGPath(roundedRect: box.offsetBy(dx: offset.width, dy: offset.height), cornerWidth: 4, cornerHeight: 4, transform: nil))
                c.strokePath()
            }
            return
        case .resize(let slot, let id, let picture, _, _, let now):
            guard let f = frame(of: slot) else { break }
            if picture, let row = editor.images(slot: slot).first(where: { $0.id == id }) {
                content.drawObjects(pictures: [(row.file, now)], texts: [], in: c, rect: f)
            } else if !picture, let block = editor.texts(slot: slot).first(where: { $0.id == id }) {
                let sized = TypedBlock(id: block.id, slot: block.slot, bounds: now, text: block.text, createdAt: block.createdAt,
                                       rich: block.rich, isBody: block.isBody)
                content.drawObjects(pictures: [], texts: [sized], in: c, rect: f)
            }
            let r = rect(now, in: f)
            c.setStrokeColor(NSColor.controlAccentColor.cgColor)
            c.setLineWidth(1.5)
            c.setLineDash(phase: 0, lengths: [5, 4])
            c.addPath(CGPath(roundedRect: r.insetBy(dx: -6, dy: -6), cornerWidth: 4, cornerHeight: 4, transform: nil))
            c.strokePath()
            drawHandles(c, r)
            return
        default:
            break
        }
        if let box = selectionRect() {
            c.setStrokeColor(NSColor.controlAccentColor.cgColor)
            c.setLineWidth(1.5)
            c.setLineDash(phase: 0, lengths: [5, 4])
            c.addPath(CGPath(roundedRect: box, cornerWidth: 4, cornerHeight: 4, transform: nil))
            c.strokePath()
            if selectionLocked { drawLockBadge(c, at: CGPoint(x: box.maxX, y: box.minY)) }
            else if let target = resizable() { drawHandles(c, rect(target.bounds, in: target.frame)) }
        }
    }

    private func drawHandles(_ c: CGContext, _ r: CGRect) {
        c.saveGState()
        c.setLineDash(phase: 0, lengths: [])
        c.setLineWidth(1.5)
        for p in Self.corners(r) {
            let dot = CGRect(x: p.x - 5, y: p.y - 5, width: 10, height: 10)
            c.setFillColor(NSColor.white.cgColor)
            c.fillEllipse(in: dot)
            c.setStrokeColor(NSColor.controlAccentColor.cgColor)
            c.strokeEllipse(in: dot)
        }
        c.restoreGState()
    }

    private func drawLockBadge(_ c: CGContext, at corner: CGPoint) {
        let badge = CGRect(x: corner.x - 11, y: corner.y - 11, width: 22, height: 22)
        c.saveGState()
        c.setFillColor(NSColor.controlAccentColor.cgColor)
        c.fillEllipse(in: badge)
        c.restoreGState()
        let look = NSImage.SymbolConfiguration(pointSize: 10, weight: .bold).applying(.init(paletteColors: [.white]))
        guard let lock = NSImage(systemSymbolName: "lock.fill", accessibilityDescription: nil)?.withSymbolConfiguration(look) else { return }
        let size = lock.size
        lock.draw(in: CGRect(x: badge.midX - size.width / 2, y: badge.midY - size.height / 2, width: size.width, height: size.height),
                  from: .zero, operation: .sourceOver, fraction: 1, respectFlipped: true, hints: nil)
    }
}

final class MenuRun: NSObject {
    let run: () -> Void
    init(_ run: @escaping () -> Void) { self.run = run }
}

extension EditablePageStack: PageNotesHost {
    func noteRect(slot: Int) -> CGRect? {
        guard let f = content.order.firstIndex(of: slot).flatMap({ frames.indices.contains($0) ? frames[$0] : nil }) else { return nil }
        return notesLayer.convert(f, from: self)
    }

    func noteSlot(atY y: CGFloat) -> Int? {
        let p = convert(CGPoint(x: 0, y: y), from: notesLayer)
        if sideways { return content.order.indices.contains(position(at: visibleRect)) ? content.order[position(at: visibleRect)] : nil }
        guard let i = frames.firstIndex(where: { p.y >= $0.minY && p.y <= $0.maxY }), content.order.indices.contains(i) else { return nil }
        return content.order[i]
    }

    var savedNote: LocalNote { editor.content.note }

    func saveNotes(_ notes: [PageNote]) -> Bool {
        do { try editor.setPageNotes(notes); return true } catch { notify(error.localizedDescription); return false }
    }

    func noteUndo(_ name: String, _ run: @escaping @MainActor @Sendable () -> UndoStep) {
        guard let undoManager else { return }
        UndoKeep.register(undoManager, target: self, name: name, later: { work in Task { @MainActor in work() } },
                          changed: { [weak self] in self?.refreshUndo() }, run: run)
    }

    func noteNotify(_ text: String) { notify(text) }
}
