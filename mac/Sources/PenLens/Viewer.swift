import AppKit
import AVFoundation
import PenLensSync
import SwiftUI

struct PagesView: NSViewRepresentable {
    let content: NoteContent
    let hits: [SearchHit]
    let current: Int?
    var capture: PageCapture? = nil
    @Binding var magnification: CGFloat
    @Binding var position: Int
    @Binding var scrollTick: Int
    @Binding var jump: Int?
    var editor: NoteEditor? = nil
    var editState: EditState? = nil
    var bridge: EditBridge? = nil
    var notify: (String) -> Void = { _ in }
    var pagesChanged: () -> Void = {}
    var askAI: ((String) -> Void)? = nil
    var quoteAI: ((String) -> Void)? = nil
    var editAsk: (() -> Void)? = nil
    var translate: ((String, CGRect) -> Void)? = nil
    var audio: RecordingPlayer? = nil
    var resume: ReadingSpot? = nil
    var bookmarks: Set<Int> = []
    var left: (ReadingSpot) -> Void = { _ in }
    var tutor: TutorDriver? = nil

    static let minZoom: CGFloat = 0.25
    static let maxZoom: CGFloat = 16

    static func fit(_ stack: PageStack, in scroll: NSScrollView) {
        func room(bar: AnyClass?, across: AnyClass? = nil) -> NSSize {
            NSScrollView.contentSize(forFrameSize: scroll.frame.size, horizontalScrollerClass: across, verticalScrollerClass: bar,
                                     borderType: scroll.borderType, controlSize: .regular, scrollerStyle: scroll.scrollerStyle)
        }
        if stack.sideways {
            let many = stack.content.order.count > 1 && scroll.scrollerStyle == .legacy
            let open = room(bar: nil, across: many ? NSScroller.self : nil)
            stack.viewportHeight = open.height
            stack.layout(width: open.width)
            return
        }
        let open = room(bar: nil)
        stack.viewportHeight = open.height
        stack.layout(width: open.width)
        if scroll.scrollerStyle == .legacy, stack.frame.height * scroll.magnification > open.height {
            stack.layout(width: room(bar: NSScroller.self).width)
        }
    }

    func makeNSView(context: Context) -> NSScrollView {
        let scroll = PagesScrollView()
        scroll.contentView = CenteringClipView()
        scroll.hasVerticalScroller = true
        scroll.hasHorizontalScroller = true
        scroll.autohidesScrollers = true
        scroll.scrollerStyle = .legacy
        scroll.allowsMagnification = true
        scroll.minMagnification = Self.minZoom
        scroll.maxMagnification = Self.maxZoom
        scroll.backgroundColor = Pal.canvasNS
        scroll.drawsBackground = true
        let stack: PageStack
        if let editor, let editState {
            let editable = EditablePageStack(editor: editor, state: editState)
            editable.pagesChanged = pagesChanged
            bridge?.stack = editable
            editable.tutor = tutor
            stack = editable
        } else {
            stack = PageStack(content: content)
        }
        bridge?.pages = stack
        stack.notify = notify
        stack.askAI = askAI
        stack.quoteAI = quoteAI
        stack.editAsk = editAsk
        stack.translate = translate
        scroll.documentView = stack
        scroll.contentView.postsBoundsChangedNotifications = true
        context.coordinator.attach(scroll, stack)
        capture?.attach(scroll)
        context.coordinator.listen(to: audio)
        return scroll
    }

    func sizeThatFits(_ proposal: ProposedViewSize, nsView: NSScrollView, context: Context) -> CGSize? {
        CGSize(width: proposal.width ?? 400, height: proposal.height ?? 400)
    }

    func updateNSView(_ scroll: NSScrollView, context: Context) {
        context.coordinator.parent = self
        guard let stack = scroll.documentView as? PageStack else { return }
        stack.notify = notify
        stack.askAI = askAI
        stack.quoteAI = quoteAI
        stack.editAsk = editAsk
        stack.translate = translate
        let editable = stack as? EditablePageStack
        if let editable, editable.tutor !== tutor { editable.tutor = tutor }
        let newEditor = editable != nil && editor != nil && editable?.editor !== editor
        if newEditor || stack.content.note.sha != content.note.sha {
            let origin = scroll.contentView.bounds.origin
            if let editable, let editor, newEditor { editable.use(editor) } else { stack.content = content }
            Self.fit(stack, in: scroll)
            scroll.contentView.scroll(to: CGPoint(x: origin.x, y: min(origin.y, max(0, stack.frame.height - scroll.contentView.bounds.height))))
            scroll.reflectScrolledClipView(scroll.contentView)
        }
        if context.coordinator.audio !== audio { context.coordinator.listen(to: audio) }
        if stack.bookmarks != bookmarks { stack.bookmarks = bookmarks; stack.needsDisplay = true }
        if stack.hits != hits || stack.current != current {
            stack.hits = hits
            stack.current = current
            stack.needsDisplay = true
        }
        if !context.coordinator.pinching, abs(scroll.magnification - magnification) > 0.001 {
            let visible = scroll.contentView.bounds
            scroll.setMagnification(magnification, centeredAt: CGPoint(x: visible.midX, y: visible.midY))
        }
        if let target = jump {
            DispatchQueue.main.async { jump = nil }
            context.coordinator.show(position: target, hit: current.flatMap { hits.indices.contains($0) ? hits[$0] : nil })
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    static func dismantleNSView(_ scroll: NSScrollView, coordinator: Coordinator) { coordinator.keepSpot() }

    @MainActor
    final class Coordinator: NSObject {
        var parent: PagesView
        weak var scroll: NSScrollView?
        weak var stack: PageStack?

        init(_ parent: PagesView) { self.parent = parent }

        private(set) weak var audio: RecordingPlayer?
        private var marks: [(at: Int64, slot: Int, y: CGFloat)] = []
        private var marksFor: InkReplay?
        private var followed = -1

        func listen(to audio: RecordingPlayer?) {
            self.audio?.onChange = nil
            self.audio = audio
            audio?.onChange = { [weak self] in self?.replayChanged() }
            replayChanged()
        }

        private func replayChanged() {
            guard let stack else { return }
            var replay: InkReplay?
            if let audio, let url = audio.playing {
                replay = InkReplay.of(recordingName: url.lastPathComponent, durationMillis: Int64((audio.duration * 1000).rounded()))?
                    .at(position: Int64((audio.position * 1000).rounded()))
            }
            stack.replay = replay
            stack.replayTap = { [weak self] at in
                guard let self, let audio = self.audio, let replay = self.stack?.replay else { return }
                audio.seek(to: Double(replay.position(for: at)) / 1000, play: true)
            }
            follow(replay)
        }

        private func follow(_ replay: InkReplay?) {
            guard let replay, let scroll, let stack else { marks = []; marksFor = nil; followed = -1; return }
            if marksFor?.start != replay.start || marksFor?.end != replay.end {
                marks = stack.content.recorded(during: replay)
                marksFor = replay
                followed = -1
            }
            var lo = 0, hi = marks.count
            while lo < hi { let mid = (lo + hi) / 2; if marks[mid].at <= replay.now { lo = mid + 1 } else { hi = mid } }
            let heard = lo - 1
            guard heard != followed else { return }
            followed = heard
            guard audio?.follows != false else { return }
            guard heard >= 0, let position = stack.content.order.firstIndex(of: marks[heard].slot),
                  stack.frames.indices.contains(position) else { return }
            if stack.sideways {
                if stack.position(at: scroll.contentView.bounds) != position { stack.turnTo(position, animated: true) }
                return
            }
            let page = stack.frames[position]
            let y = page.minY + marks[heard].y * page.height
            let visible = scroll.contentView.bounds
            guard y < visible.minY + 24 || y > visible.maxY - 72 else { return }
            let target = CGPoint(x: visible.minX, y: min(max(0, y - visible.height / 3), max(0, stack.frame.height - visible.height)))
            NSAnimationContext.runAnimationGroup { context in
                context.duration = 0.25
                context.allowsImplicitAnimation = true
                scroll.contentView.animator().setBoundsOrigin(target)
            }
            scroll.reflectScrolledClipView(scroll.contentView)
        }

        func attach(_ scroll: NSScrollView, _ stack: PageStack) {
            self.scroll = scroll
            self.stack = stack
            resuming = parent.resume
            NotificationCenter.default.addObserver(self, selector: #selector(scrolled), name: NSView.boundsDidChangeNotification, object: scroll.contentView)
            NotificationCenter.default.addObserver(self, selector: #selector(resized), name: NSView.frameDidChangeNotification, object: scroll)
            NotificationCenter.default.addObserver(self, selector: #selector(pinchStarted), name: NSScrollView.willStartLiveMagnifyNotification, object: scroll)
            NotificationCenter.default.addObserver(self, selector: #selector(magnified), name: NSScrollView.didEndLiveMagnifyNotification, object: scroll)
            NotificationCenter.default.addObserver(self, selector: #selector(scrollerStyleChanged), name: NSScroller.preferredScrollerStyleDidChangeNotification, object: nil)
            scroll.postsFrameChangedNotifications = true
            DispatchQueue.main.async { self.resized() }
        }

        @objc func scrollerStyleChanged() {
            DispatchQueue.main.async { [weak self] in
                guard let self, let scroll = self.scroll else { return }
                scroll.scrollerStyle = .legacy
                self.resized()
            }
        }

        @objc func resized() {
            guard let scroll, let stack else { return }
            let clip = scroll.contentView
            let before = clip.bounds
            let spot = stack.spot(at: CGPoint(x: before.midX, y: before.midY))
            let page = stack.frames.isEmpty ? nil : stack.position(at: before)
            PagesView.fit(stack, in: scroll)
            if stack.sideways, scroll.magnification < 1.01, resuming == nil, let page {
                stack.turnTo(page, animated: false)
                return
            }
            if let pending = resuming, scroll.contentSize.width > 40, !stack.frames.isEmpty {
                resuming = nil
                if let page = stack.content.order.firstIndex(of: pending.slot) {
                    if stack.sideways, scroll.magnification < 1.01 { stack.turnTo(page, animated: false); return }
                    center(PageStack.Spot(page: page, x: pending.x, y: pending.y))
                    return
                }
            }
            guard let spot else { return }
            center(spot)
        }

        private func center(_ spot: PageStack.Spot) {
            guard let scroll, let stack else { return }
            let clip = scroll.contentView
            let size = clip.bounds.size
            let middle = stack.point(at: spot)
            let wanted = NSRect(x: middle.x - size.width / 2, y: middle.y - size.height / 2, width: size.width, height: size.height)
            clip.setBoundsOrigin(clip.constrainBoundsRect(wanted).origin)
            scroll.reflectScrolledClipView(clip)
        }

        private var resuming: ReadingSpot?
        private var keeping: Task<Void, Never>?

        func keepSpot() {
            keeping?.cancel(); keeping = nil
            guard resuming == nil, let scroll, let stack else { return }
            let bounds = scroll.contentView.bounds
            guard let spot = stack.spot(at: CGPoint(x: bounds.midX, y: bounds.midY)),
                  stack.content.order.indices.contains(spot.page) else { return }
            parent.left(ReadingSpot(slot: stack.content.order[spot.page], x: min(max(Double(spot.x), 0), 1),
                                    y: min(max(Double(spot.y), 0), 1), zoom: Double(scroll.magnification)))
        }

        private func keepSoon() {
            guard resuming == nil else { return }
            keeping?.cancel()
            keeping = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .milliseconds(500))
                guard !Task.isCancelled else { return }
                self?.keepSpot()
            }
        }

        private(set) var pinching = false

        @objc func pinchStarted() { pinching = true }

        @objc func magnified() {
            pinching = false
            guard let scroll else { return }
            if abs(parent.magnification - scroll.magnification) > 0.001 { parent.magnification = scroll.magnification }
        }

        @objc func scrolled() {
            guard let scroll, let stack else { return }
            if abs(parent.magnification - scroll.magnification) > 0.001 { parent.magnification = scroll.magnification }
            parent.scrollTick &+= 1
            let at = stack.position(at: scroll.contentView.bounds)
            if at != parent.position { parent.position = at }
            keepSoon()
        }

        func show(position: Int, hit: SearchHit?, animated: Bool = true) {
            guard let scroll, let stack, stack.frames.indices.contains(position) else { return }
            if stack.sideways { stack.turnTo(position, animated: animated); return }
            let page = stack.frames[position]
            var target = CGPoint(x: scroll.contentView.bounds.minX, y: page.minY - PageStack.gap)
            if let hit, let box = hit.boxes.first {
                let y = page.minY + box.minY * page.height
                target.y = max(0, y - scroll.contentView.bounds.height / 3)
            }
            target.y = min(target.y, max(0, stack.frame.height - scroll.contentView.bounds.height))
            if animated {
                NSAnimationContext.runAnimationGroup { context in
                    context.duration = 0.25
                    context.allowsImplicitAnimation = true
                    scroll.contentView.animator().setBoundsOrigin(target)
                }
            } else {
                scroll.contentView.setBoundsOrigin(target)
            }
            scroll.reflectScrolledClipView(scroll.contentView)
        }
    }
}

struct ReadingSpot: Codable, Equatable {
    var slot: Int
    var x: Double
    var y: Double
    var zoom: Double

    private static func key(_ id: String) -> String { "reading-spot-" + id }

    static func load(_ id: String) -> ReadingSpot? {
        guard let data = UserDefaults.standard.data(forKey: key(id)),
              var spot = try? JSONDecoder().decode(ReadingSpot.self, from: data),
              spot.slot >= 0, spot.x.isFinite, spot.y.isFinite, spot.zoom.isFinite, spot.zoom > 0 else { return nil }
        spot.x = min(max(spot.x, 0), 1)
        spot.y = min(max(spot.y, 0), 1)
        return spot
    }

    func save(_ id: String) {
        if let data = try? JSONEncoder().encode(self) { UserDefaults.standard.set(data, forKey: Self.key(id)) }
    }
}

final class PagesScrollView: NSScrollView {
    static let notch: CGFloat = 1.1
    let turn = PageTurn()

    override func scrollWheel(with event: NSEvent) {
        guard allowsMagnification, !event.modifierFlags.intersection([.command, .control]).isEmpty else {
            if let stack = documentView as? PageStack, stack.sideways, magnification < 1.01 { turnPage(event, stack); return }
            super.scrollWheel(with: event)
            return
        }
        guard event.momentumPhase.isEmpty else { return }
        let delta = event.isDirectionInvertedFromDevice ? -event.scrollingDeltaY : event.scrollingDeltaY
        guard delta != 0 else { return }
        let lines = event.hasPreciseScrollingDeltas ? delta / 10 : delta
        let target = min(max(magnification * pow(Self.notch, lines), minMagnification), maxMagnification)
        guard abs(target - magnification) > 0.0001 else { return }
        setMagnification(target, centeredAt: contentView.convert(event.locationInWindow, from: nil))
    }
}

extension PagesScrollView {
    fileprivate func turnPage(_ event: NSEvent, _ stack: PageStack) {
        let clip = contentView
        guard event.hasPreciseScrollingDeltas else {
            let d = abs(event.scrollingDeltaX) > abs(event.scrollingDeltaY) ? event.scrollingDeltaX : event.scrollingDeltaY
            guard d != 0, Date().timeIntervalSince(turn.last) > 0.18 else { return }
            turn.last = Date()
            stack.turn(d < 0 ? 1 : -1)
            return
        }
        guard event.momentumPhase.isEmpty else { return }
        if event.phase.contains(.began) || event.phase.contains(.mayBegin) {
            turn.travel = 0
            turn.startX = clip.bounds.minX
            turn.page = stack.position(at: clip.bounds)
        } else if event.phase.contains(.changed) {
            turn.travel += abs(event.scrollingDeltaX) >= abs(event.scrollingDeltaY) ? event.scrollingDeltaX : event.scrollingDeltaY
            var bounds = clip.bounds
            bounds.origin.x = turn.startX - turn.travel
            clip.setBoundsOrigin(clip.constrainBoundsRect(bounds).origin)
            reflectScrolledClipView(clip)
        } else if event.phase.contains(.ended) || event.phase.contains(.cancelled) {
            let step = turn.travel < -48 ? 1 : turn.travel > 48 ? -1 : 0
            stack.turnTo(min(max(0, turn.page + step), max(0, stack.frames.count - 1)), animated: true)
        }
    }
}

final class PageTurn {
    var travel: CGFloat = 0
    var startX: CGFloat = 0
    var page = 0
    var last = Date.distantPast
}

final class CenteringClipView: NSClipView {
    override func constrainBoundsRect(_ proposedBounds: NSRect) -> NSRect {
        var rect = super.constrainBoundsRect(proposedBounds)
        if let document = documentView?.frame, rect.width > document.width {
            rect.origin.x = document.minX - (rect.width - document.width) / 2
        }
        return rect
    }
}

class PageStack: NSView, EscapeConsumer {
    var content: NoteContent
    private(set) var laidOutWidth: CGFloat = 0
    private(set) var frames: [CGRect] = []
    var hits: [SearchHit] = []
    var current: Int?
    static let gap: CGFloat = 18
    var viewportHeight: CGFloat = 0
    var sideways: Bool { content.layout == .SINGLE && viewportHeight > 0 }
    private(set) var lane: CGFloat = 0

    init(content: NoteContent) {
        self.content = content
        super.init(frame: .zero)
        NotificationCenter.default.addObserver(self, selector: #selector(noteDarkChanged), name: NoteDark.changed, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(noteDarkChanged), name: TextFace.changed, object: nil)
    }

    required init?(coder: NSCoder) { fatalError() }

    @objc private func noteDarkChanged() { needsDisplay = true }

    var replay: InkReplay? {
        didSet {
            guard oldValue != replay else { return }
            for (position, frame) in frames.enumerated() where frame.intersects(visibleRect) {
                if content.turns(slot: content.order[position], from: oldValue, to: replay) { setNeedsDisplay(frame) }
            }
        }
    }
    var replayTap: ((Int64) -> Void)?

    func replayHit(at p: CGPoint) -> Int64? {
        guard let replay, let i = frames.firstIndex(where: { $0.contains(p) }) else { return nil }
        let frame = frames[i]
        let point = CGPoint(x: (p.x - frame.minX) / frame.width, y: (p.y - frame.minY) / frame.height)
        return content.replayHit(slot: content.order[i], point: point, reach: 10 * StrokeRenderer.unit / frame.width, replay: replay)
    }

    private var pressedAt: CGPoint?
    override func mouseDown(with event: NSEvent) {
        let p = convert(event.locationInWindow, from: nil)
        if beginPick(at: p, clicks: event.clickCount) { window?.makeFirstResponder(self); return }
        pdfPick = nil
        pressedAt = p
    }
    override func mouseDragged(with event: NSEvent) {
        guard isPicking else { return }
        dragPick(to: convert(event.locationInWindow, from: nil))
        autoscroll(with: event)
    }
    override func mouseUp(with event: NSEvent) {
        let p = convert(event.locationInWindow, from: nil)
        if isPicking {
            if !endPick(), let at = replayHit(at: p) { replayTap?(at) }
            return
        }
        defer { pressedAt = nil }
        guard let start = pressedAt, hypot(p.x - start.x, p.y - start.y) < 4, let at = replayHit(at: p) else { return }
        replayTap?(at)
    }

    override var acceptsFirstResponder: Bool { true }

    var notify: (String) -> Void = { _ in }
    var askAI: ((String) -> Void)?
    var quoteAI: ((String) -> Void)?
    var translate: ((String, CGRect) -> Void)?

    var pdfPick: PDFTextPick? {
        didSet {
            guard oldValue != pdfPick else { return }
            for pick in [oldValue, pdfPick].compactMap({ $0 }) { if let f = pageFrame(of: pick.slot) { setNeedsDisplay(f) } }
        }
    }
    private var picking: (slot: Int, anchor: CGPoint, unit: NoteContent.PDFTextUnit, start: CGPoint)?
    var isPicking: Bool { picking != nil }

    var picksText: Bool { true }
    var idleCursor: NSCursor { .arrow }

    func pageFrame(of slot: Int) -> CGRect? {
        content.order.firstIndex(of: slot).flatMap { frames.indices.contains($0) ? frames[$0] : nil }
    }

    func printedText(at p: CGPoint) -> (slot: Int, at: CGPoint)? {
        guard content.note.kind == .pdf, let i = frames.firstIndex(where: { $0.contains(p) }) else { return nil }
        let f = frames[i], slot = content.order[i]
        let q = CGPoint(x: (p.x - f.minX) / f.width, y: (p.y - f.minY) / f.height)
        return content.hasPDFText(slot: slot, at: q) ? (slot, q) : nil
    }

    func beginPick(at p: CGPoint, clicks: Int) -> Bool {
        guard picksText, let (slot, q) = printedText(at: p) else { return false }
        let unit: NoteContent.PDFTextUnit = clicks >= 3 ? .line : clicks == 2 ? .word : .character
        pdfPick = unit == .character ? nil : content.pickPDFText(slot: slot, from: q, to: q, unit: unit)
        picking = (slot, q, unit, p)
        return true
    }

    func dragPick(to p: CGPoint) {
        guard let picking, let f = pageFrame(of: picking.slot) else { return }
        if picking.unit == .character, hypot(p.x - picking.start.x, p.y - picking.start.y) < 3 { return }
        let x = min(max(p.x, f.minX), f.maxX), y = min(max(p.y, f.minY), f.maxY)
        pdfPick = content.pickPDFText(slot: picking.slot, from: picking.anchor,
                                      to: CGPoint(x: (x - f.minX) / f.width, y: (y - f.minY) / f.height), unit: picking.unit)
    }

    @discardableResult func endPick() -> Bool {
        picking = nil
        guard pdfPick != nil else { return false }
        if !UserDefaults.standard.bool(forKey: "pdf-pick-hint") {
            UserDefaults.standard.set(true, forKey: "pdf-pick-hint")
            notify(uiText("viewer.press_c_to_copy_selected_text_right_click_to"))
        }
        return true
    }

    @discardableResult func pickPage(at p: CGPoint?) -> Bool {
        guard content.note.kind == .pdf, !frames.isEmpty else { return false }
        let i = p.flatMap { point in frames.firstIndex { $0.contains(point) } } ?? min(max(0, position(at: visibleRect)), frames.count - 1)
        guard let pick = content.pickPDFPage(slot: content.order[i]) else { return false }
        pdfPick = pick
        return true
    }

    @discardableResult func copyPick() -> Bool {
        guard let text = pdfPick?.text else { return false }
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(text, forType: .string)
        notify(uiText("viewer.text_copied"))
        return true
    }

    func askAboutPick() {
        guard let text = pdfPick?.text else { return }
        askAI?(Quotes.compose(Quotes.clean(text), Self.pdfAsk))
    }

    func quotePick() {
        guard let text = pdfPick?.text else { return }
        quoteAI?(text)
    }

    static let pdfQuestion = "이 부분을 설명해 줘. 이 쪽에서 무엇을 말하려는 글인지 한두 문장으로 먼저 말하고, 나오는 용어와 기호의 뜻을 " +
        "풀어 준 뒤, 앞뒤 내용과 어떻게 이어지는지 짚어 줘. 필요하면 짧은 예를 하나 들어 줘."
    static let pdfAskKey = "quick-prompt.pdf_ask"
    static var pdfAsk: String { UserDefaults.standard.string(forKey: pdfAskKey) ?? pdfQuestion }
    var editAsk: (() -> Void)?

    private func pickRects(_ pick: PDFTextPick) -> [CGRect] {
        guard let f = pageFrame(of: pick.slot) else { return [] }
        return pick.boxes.map { CGRect(x: f.minX + $0.minX * f.width, y: f.minY + $0.minY * f.height,
                                       width: $0.width * f.width, height: $0.height * f.height) }
    }

    func pickMenu(at p: CGPoint, printed: Bool) -> NSMenu? {
        let menu = NSMenu()
        menu.autoenablesItems = false
        func item(_ title: String, _ run: @escaping () -> Void) {
            let entry = NSMenuItem(title: title, action: #selector(runPickItem(_:)), keyEquivalent: "")
            entry.target = self
            entry.representedObject = MenuRun(run)
            menu.addItem(entry)
        }
        if let pick = pdfPick, pickRects(pick).contains(where: { $0.insetBy(dx: -3, dy: -3).contains(p) }) {
            item(uiText("chat.copy")) { [weak self] in self?.copyPick() }
            item(uiText("pm.all")) { [weak self] in self?.pickPage(at: p) }
            if quoteAI != nil || askAI != nil { menu.addItem(.separator()) }
            if quoteAI != nil { item(uiText("인용")) { [weak self] in self?.quotePick() } }
            if askAI != nil { item(uiText("menu.ask_ai")) { [weak self] in self?.askAboutPick() } }
            if askAI != nil, editAsk != nil { item(uiText("AI에게 묻기 문구 고치기")) { [weak self] in self?.editAsk?() } }
            menu.addItem(.separator())
            let spot = pickRects(pick).reduce(CGRect.null) { $0.union($1) }
            addTextTools(to: menu, text: pick.text, at: spot)
            return menu
        }
        guard printed, printedText(at: p) != nil else { return nil }
        item(uiText("edit.select_all_pdf_text_on_this_page")) { [weak self] in self?.pickPage(at: p) }
        return menu
    }

    @objc private func runPickItem(_ sender: NSMenuItem) { (sender.representedObject as? MenuRun)?.run() }

    func addTextTools(to menu: NSMenu, text: String, at spot: CGRect) {
        func item(_ title: String, _ run: @escaping () -> Void) {
            let entry = NSMenuItem(title: title, action: #selector(runPickItem(_:)), keyEquivalent: "")
            entry.target = self
            entry.representedObject = MenuRun(run)
            menu.addItem(entry)
        }
        let words = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !words.isEmpty else { return }
        if translate != nil, TranslatePopover.available {
            item(uiText("번역")) { [weak self] in self?.translateText(words, at: spot) }
        }
        item(uiText("찾아보기")) { [weak self] in self?.lookUp(words, at: spot) }
        item(uiText("웹에서 검색")) { ObjectTools.webSearch(words) }
        item(uiText("공유")) { [weak self] in
            guard let self else { return }
            ObjectTools.share([words], from: self, rect: spot)
        }
    }

    func translateText(_ text: String, at spot: CGRect) {
        guard let scroll = enclosingScrollView else { return }
        var r = convert(spot, to: scroll)
        if !scroll.isFlipped { r.origin.y = scroll.bounds.height - r.maxY }
        translate?(String(text.prefix(5000)), r)
    }

    func lookUp(_ text: String, at spot: CGRect) {
        let shown = NSAttributedString(string: String(text.prefix(300)), attributes: [.font: NSFont.systemFont(ofSize: 15)])
        showDefinition(for: shown, at: CGPoint(x: spot.minX, y: spot.isNull ? 0 : spot.maxY))
    }

    override func menu(for event: NSEvent) -> NSMenu? {
        pickMenu(at: convert(event.locationInWindow, from: nil), printed: true)
    }

    @objc func copy(_ sender: Any?) { copyPick() }

    override func selectAll(_ sender: Any?) { pickPage(at: nil) }

    @objc func validateMenuItem(_ item: NSMenuItem) -> Bool {
        switch item.action {
        case #selector(copy(_:)): return pdfPick != nil
        case #selector(selectAll(_:)): return content.note.kind == .pdf
        default: return true
        }
    }

    func consumeEscape() -> Bool {
        guard pdfPick != nil else { return false }
        pdfPick = nil
        return true
    }

    private var hoverArea: NSTrackingArea?
    override func updateTrackingAreas() {
        super.updateTrackingAreas()
        if let hoverArea { removeTrackingArea(hoverArea) }
        let area = NSTrackingArea(rect: .zero, options: [.mouseMoved, .activeInKeyWindow, .inVisibleRect], owner: self)
        addTrackingArea(area)
        hoverArea = area
    }

    override func mouseMoved(with event: NSEvent) {
        guard picksText, content.note.kind == .pdf, !isPicking else { return }
        (printedText(at: convert(event.locationInWindow, from: nil)) != nil ? NSCursor.iBeam : idleCursor).set()
    }
    var darkPage: Bool { NoteDark.active(effectiveAppearance) }

    override func viewDidChangeEffectiveAppearance() {
        super.viewDidChangeEffectiveAppearance()
        needsDisplay = true
    }

    override var isFlipped: Bool { true }
    override var isOpaque: Bool { false }

    static func margin(for width: CGFloat) -> CGFloat { width > 700 ? 28 : 12 }

    func layout(width available: CGFloat) {
        laidOutWidth = available
        let margin = Self.margin(for: available)
        if sideways {
            lane = available
            let roomWidth = max(160, available - 2 * margin), roomHeight = max(160, viewportHeight - 2 * margin)
            frames = content.order.enumerated().map { index, slot in
                let aspect = content.aspect(slot: slot)
                var width = roomWidth, height = (roomWidth / aspect).rounded()
                if height > roomHeight { height = roomHeight; width = (roomHeight * aspect).rounded() }
                return CGRect(x: (CGFloat(index) * available + (available - width) / 2).rounded(),
                              y: ((viewportHeight - height) / 2).rounded(), width: width, height: height)
            }
            setFrameSize(CGSize(width: CGFloat(max(1, frames.count)) * available, height: viewportHeight))
            needsDisplay = true
            return
        }
        lane = 0
        let width = max(160, (available - 2 * margin).rounded())
        var y = margin
        frames = content.order.map { slot in
            let height = (width / content.aspect(slot: slot)).rounded()
            let x = ((available - width) / 2).rounded()
            defer { y += height + Self.gap }
            return CGRect(x: x, y: y, width: width, height: height)
        }
        let total = (frames.last?.maxY ?? 0) + margin
        setFrameSize(CGSize(width: max(available, width + 2 * margin), height: total))
        needsDisplay = true
    }

    func relayout() { if laidOutWidth > 0 { layout(width: laidOutWidth) } }

    func refit(keeping index: Int? = nil) {
        guard let scroll = enclosingScrollView else { relayout(); return }
        let page = index.map { min(max(0, $0), max(0, frames.count - 1)) } ?? (frames.isEmpty ? 0 : position(at: scroll.contentView.bounds))
        PagesView.fit(self, in: scroll)
        if sideways { turnTo(page, animated: false) } else { bringToView(page) }
    }

    func bringToView(_ index: Int) {
        guard frames.indices.contains(index) else { return }
        if sideways { turnTo(index, animated: true); return }
        let page = frames[index]
        scrollToVisible(CGRect(x: page.midX, y: page.minY, width: 1, height: min(page.height, visibleRect.height)))
    }

    func turn(_ step: Int) {
        guard sideways, let scroll = enclosingScrollView, !frames.isEmpty else { return }
        turnTo(min(max(0, position(at: scroll.contentView.bounds) + step), frames.count - 1), animated: true)
    }

    func turnTo(_ index: Int, animated: Bool) {
        guard let scroll = enclosingScrollView, frames.indices.contains(index) else { return }
        let clip = scroll.contentView, size = clip.bounds.size, page = frames[index]
        let origin = clip.constrainBoundsRect(NSRect(x: page.midX - size.width / 2, y: page.midY - size.height / 2,
                                                     width: size.width, height: size.height)).origin
        if animated && !NSWorkspace.shared.accessibilityDisplayShouldReduceMotion {
            NSAnimationContext.runAnimationGroup { context in
                context.duration = 0.22
                context.timingFunction = CAMediaTimingFunction(name: .easeOut)
                context.allowsImplicitAnimation = true
                clip.animator().setBoundsOrigin(origin)
            }
        } else {
            clip.setBoundsOrigin(origin)
        }
        scroll.reflectScrolledClipView(clip)
    }

    override func keyDown(with event: NSEvent) {
        guard sideways, !MainWindows.shared.isCovered(window),
              event.modifierFlags.intersection([.command, .control, .option]).isEmpty else { super.keyDown(with: event); return }
        switch event.keyCode {
        case 123, 116: turn(-1)
        case 124, 121: turn(1)
        default: super.keyDown(with: event)
        }
    }

    struct Spot { let page: Int; let x: CGFloat; let y: CGFloat }

    func spot(at point: CGPoint) -> Spot? {
        if sideways, lane > 0, !frames.isEmpty {
            let page = min(max(0, Int(point.x / lane)), frames.count - 1), frame = frames[page]
            return Spot(page: page, x: (point.x - frame.minX) / frame.width, y: (point.y - frame.minY) / frame.height)
        }
        guard let page = frames.firstIndex(where: { $0.maxY + Self.gap / 2 >= point.y }) ?? (frames.isEmpty ? nil : frames.count - 1)
        else { return nil }
        let frame = frames[page]
        return Spot(page: page, x: (point.x - frame.minX) / frame.width, y: (point.y - frame.minY) / frame.height)
    }

    func point(at spot: Spot) -> CGPoint {
        guard !frames.isEmpty else { return .zero }
        let frame = frames[min(spot.page, frames.count - 1)]
        return CGPoint(x: frame.minX + spot.x * frame.width, y: frame.minY + spot.y * frame.height)
    }

    var bookmarks: Set<Int> = []

    static func ribbon(on frame: CGRect, in context: CGContext) {
        let right = frame.maxX - 20, left = right - 16, top = frame.minY
        let path = CGMutablePath()
        path.move(to: CGPoint(x: left, y: top)); path.addLine(to: CGPoint(x: right, y: top))
        path.addLine(to: CGPoint(x: right, y: top + 24)); path.addLine(to: CGPoint(x: left + 8, y: top + 18))
        path.addLine(to: CGPoint(x: left, y: top + 24)); path.closeSubpath()
        context.addPath(path)
        context.setFillColor(NSColor(Pal.accent).cgColor)
        context.fillPath()
    }

    func position(at visible: CGRect) -> Int {
        guard !frames.isEmpty else { return 0 }
        if sideways, lane > 0 { return min(max(0, Int(visible.midX / lane)), frames.count - 1) }
        let y = visible.minY + visible.height * 0.35
        var lo = 0, hi = frames.count - 1
        while lo < hi {
            let mid = (lo + hi) / 2
            if frames[mid].maxY + Self.gap / 2 < y { lo = mid + 1 } else { hi = mid }
        }
        return lo
    }

    override func draw(_ dirtyRect: NSRect) {
        guard let context = NSGraphicsContext.current?.cgContext else { return }
        for (position, frame) in frames.enumerated() where frame.insetBy(dx: -4, dy: -4).intersects(dirtyRect) {
            context.setFillColor(CGColor(srgbRed: 0x1D / 255, green: 0x23 / 255, blue: 0x33 / 255, alpha: 0x1A / 255))
            let shadow = CGRect(x: frame.minX - 0.5, y: frame.minY + 1.5, width: frame.width + 1, height: frame.height + 1.5)
            context.addPath(CGPath(roundedRect: shadow, cornerWidth: 3, cornerHeight: 3, transform: nil))
            context.fillPath()
            context.setFillColor(NSColor.white.cgColor)
            context.fill(frame)
            content.draw(slot: content.order[position], in: context, rect: frame, visible: dirtyRect, dark: darkPage, replay: replay)
            if bookmarks.contains(content.order[position]) { Self.ribbon(on: frame, in: context) }
            for (index, hit) in hits.enumerated() where hit.position == position {
                let focus = index == current
                for box in hit.boxes {
                    let rect = CGRect(x: frame.minX + box.minX * frame.width, y: frame.minY + box.minY * frame.height,
                                      width: box.width * frame.width, height: box.height * frame.height).insetBy(dx: -1, dy: -1)
                    context.setFillColor(focus ? CGColor(srgbRed: 1, green: 0x8A / 255, blue: 0, alpha: 0x66 / 255)
                                               : CGColor(srgbRed: 1, green: 0xC2 / 255, blue: 0x1A / 255, alpha: 0x4D / 255))
                    context.fill(rect)
                    if focus {
                        context.setStrokeColor(CGColor(srgbRed: 0xEF / 255, green: 0x7D / 255, blue: 0, alpha: 1))
                        context.setLineWidth(2)
                        context.stroke(rect)
                    }
                }
            }
            if let pick = pdfPick, pick.slot == content.order[position] {
                context.saveGState()
                context.setBlendMode(.multiply)
                context.setFillColor(NSColor.controlAccentColor.withAlphaComponent(0.3).cgColor)
                for rect in pickRects(pick) { context.fill(rect.insetBy(dx: -1, dy: -1)) }
                context.restoreGState()
            }
        }
    }
}

@MainActor @Observable
final class RecordingPlayer: NSObject, AVAudioPlayerDelegate {
    private(set) var playing: URL?
    private(set) var running = false
    private(set) var position: TimeInterval = 0
    private(set) var duration: TimeInterval = 0
    var follows = true
    private var player: AVAudioPlayer?
    @ObservationIgnored private var timer: Timer?
    @ObservationIgnored var onChange: (() -> Void)?

    func toggle(_ url: URL) { if playing == url { stop() } else { play(url) } }

    func play(_ url: URL) {
        stop()
        guard let player = try? AVAudioPlayer(contentsOf: url) else { return }
        player.delegate = self
        guard player.play() else { return }
        self.player = player
        playing = url
        running = true
        duration = player.duration
        position = 0
        let timer = Timer(timeInterval: 0.1, repeats: true) { [weak self] _ in MainActor.assumeIsolated { self?.tick() } }
        RunLoop.main.add(timer, forMode: .common)
        self.timer = timer
        onChange?()
    }

    func pauseOrResume() {
        guard let player else { return }
        if player.isPlaying {
            player.pause()
            running = false
            position = player.currentTime
        } else {
            if position >= duration - 0.05 { player.currentTime = 0; position = 0 }
            running = player.play()
        }
        onChange?()
    }

    func seek(to time: TimeInterval, play: Bool) {
        guard let player else { return }
        player.currentTime = min(max(time, 0), duration)
        position = player.currentTime
        if play && !player.isPlaying { running = player.play() }
        onChange?()
    }

    func stop() {
        timer?.invalidate()
        timer = nil
        player?.stop()
        player = nil
        let was = playing != nil
        playing = nil
        running = false
        position = 0
        duration = 0
        if was { onChange?() }
    }

    private func tick() {
        guard let player, player.isPlaying else { return }
        position = player.currentTime
        onChange?()
    }

    nonisolated func audioPlayerDidFinishPlaying(_ finished: AVAudioPlayer, successfully flag: Bool) {
        let id = ObjectIdentifier(finished)
        Task { @MainActor in
            guard let player = self.player, ObjectIdentifier(player) == id else { return }
            self.running = false
            self.position = self.duration
            self.onChange?()
        }
    }
}
