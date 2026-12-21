import AppKit
import PenLensSync
import SwiftUI

enum TutorKind: String, CaseIterable { case explain, check, ask }

struct TutorRecord {
    var id: String
    var at: Int64
    var slot: Int
    var kind: TutorKind
    var question: String
    var raw: String
    var steps: [(Region?, TutorPointer.Mark?)]
    var pinned: Bool
}

@MainActor
protocol TutorOverlayHost: AnyObject {
    func tutorPageRect(slot: Int) -> CGRect?
    func tutorReveal(slot: Int, region: Region)
    func tutorSlotInView() -> Int?
    func tutorAsk(_ kind: TutorKind, typed: String)
    func tutorStop()
    func tutorFindQuote(slot: Int, line: Region, quote: String) -> Region?
    func tutorRemember(_ text: String, shared: Bool)
    func tutorTopic() -> String
    func tutorDarkPage() -> Bool
    func tutorKeeps() -> Bool?
    func tutorSetKeeps(_ keep: Bool)
    func tutorSealed() -> Bool?
    func tutorFinished(_ record: TutorRecord, pin: Bool)
    func tutorPinned(slot: Int) -> [TutorRecord]
    func tutorUnpin(_ record: TutorRecord)
    func tutorLocate(slot: Int, area: Region, from: String, to: String, said: String, found: @escaping (Region) -> Void)
}

@MainActor @Observable
final class TutorCardModel {
    var title = ""
    var badge: Int?
    var badgeColor = Color.accentColor
    var body = ""
    var streaming = false
    var notes: [String] = []
    var canPrev = false
    var canNext = false
    var done = false
    var running = false
    var showAuto = false
    var autoPlay = false
    var showPin = false
    var pinned = false
    var showFollow = false
    var folded = AIEnvironment.defaults.bool(forKey: "tutor.card.fold")
    var paper = AIEnvironment.defaults.object(forKey: "tutor.card.paper") as? Double ?? 1
    var dimWhileWriting = AIEnvironment.defaults.object(forKey: "tutor.card.dimWriting") as? Bool ?? true
    var width = CGFloat(AIEnvironment.defaults.object(forKey: "tutor.card.w") as? Double ?? 400)
    var fixedHeight = CGFloat(AIEnvironment.defaults.object(forKey: "tutor.card.h") as? Double ?? 0)
    var bodyCap: CGFloat = 360
    var contentHeight: CGFloat = 40
    var proposals: [(index: Int, text: String, shared: Bool)] = []
    var topic = ""
    var keepAsk: String?

    @ObservationIgnored var prev: () -> Void = {}
    @ObservationIgnored var next: () -> Void = {}
    @ObservationIgnored var stop: () -> Void = {}
    @ObservationIgnored var close: () -> Void = {}
    @ObservationIgnored var toggleAuto: () -> Void = {}
    @ObservationIgnored var pin: () -> Void = {}
    @ObservationIgnored var follow: () -> Void = {}
    @ObservationIgnored var keep: (Bool) -> Void = { _ in }
    @ObservationIgnored var remember: (Int, Bool?) -> Void = { _, _ in }
    @ObservationIgnored var drag: (CGSize, Bool) -> Void = { _, _ in }
    @ObservationIgnored var resize: (CGSize, Bool) -> Void = { _, _ in }
    @ObservationIgnored var changed: () -> Void = {}

    func setFolded(_ fold: Bool) { folded = fold; AIEnvironment.defaults.set(fold, forKey: "tutor.card.fold"); changed() }
    func setPaper(_ value: Double) { paper = min(1, max(0.3, value)); AIEnvironment.defaults.set(paper, forKey: "tutor.card.paper") }
    func setDimWhileWriting(_ on: Bool) { dimWhileWriting = on; AIEnvironment.defaults.set(on, forKey: "tutor.card.dimWriting") }
}

struct TutorCard: View {
    @Bindable var model: TutorCardModel
    @State private var glass = false
    @State private var resizing = false

    var body: some View {
        VStack(spacing: 0) {
            Capsule().fill(Pal.ink.opacity(0.25)).frame(width: 32, height: 4).frame(maxWidth: .infinity).frame(height: 10)
                .contentShape(Rectangle()).gesture(mover)
            header
            if !model.folded {
                ScrollView {
                    content
                        .background(GeometryReader { g in Color.clear.preference(key: TutorHeightKey.self, value: g.size.height) })
                }
                .frame(height: bodyHeight)
                .onPreferenceChange(TutorHeightKey.self) { h in
                    MainActor.assumeIsolated { if abs(model.contentHeight - h) > 0.5 { model.contentHeight = h; model.changed() } }
                }
                footer
            }
        }
        .frame(width: model.folded ? nil : model.width)
        .background(RoundedRectangle(cornerRadius: 14).fill(Pal.paper.opacity(model.paper)))
        .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(Pal.border, lineWidth: 1))
        .overlay(alignment: .bottomTrailing) { if !model.folded { grip } }
        .shadow(color: .black.opacity(0.14), radius: 10, y: 3)
    }

    private var bodyHeight: CGFloat {
        if model.fixedHeight > 0 { return max(60, model.fixedHeight - 10 - 44 - (model.badge != nil || model.running ? 54 : 0)) }
        return min(model.contentHeight, model.bodyCap)
    }

    private var mover: some Gesture {
        DragGesture(minimumDistance: 3, coordinateSpace: .global)
            .onChanged { model.drag($0.translation, false) }
            .onEnded { model.drag($0.translation, true) }
    }

    private var header: some View {
        HStack(spacing: 2) {
            if let n = model.badge {
                Text("\(n)").font(.pen(12, true)).foregroundStyle(.white)
                    .frame(width: 22, height: 22).background(Circle().fill(model.badgeColor)).padding(.trailing, 6)
            }
            Text(model.title).font(.pen(13, true)).foregroundStyle(model.folded ? Pal.ink : Pal.muted).lineLimit(1)
                .frame(maxWidth: model.folded ? 260 : .infinity, alignment: .leading)
                .contentShape(Rectangle()).gesture(mover)
                .onTapGesture { model.setFolded(!model.folded) }
            if !model.folded {
                if model.showFollow { IconButton(icon: "ic_locate_fixed", help: uiText("가리키는 곳 옆으로"), tint: Pal.muted, box: 32, size: 18) { model.follow() } }
                if model.showPin {
                    IconButton(icon: "ic_pin", help: uiText(model.pinned ? "쪽에서 빼기" : "쪽에 저장"), selected: model.pinned, tint: Pal.muted, box: 32, size: 18) { model.pin() }
                }
                IconButton(icon: "ic_blend", help: uiText("배경 투명도"), tint: Pal.muted, box: 32, size: 18) { glass.toggle() }
                    .popover(isPresented: $glass, arrowEdge: .bottom) { glassCard.popoverPaper() }
            }
            IconButton(icon: model.folded ? "ic_chevron_down" : "ic_chevron_up", help: uiText(model.folded ? "펼치기" : "접기"),
                       tint: Pal.muted, box: 32, size: 18) { model.setFolded(!model.folded) }
            IconButton(icon: "ic_x", help: uiText("닫기"), tint: Pal.muted, box: 32, size: 18) { model.close() }
        }
        .padding(.leading, 14).padding(.trailing, 6).frame(height: 40)
    }

    private var glassCard: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(uiText("배경 %d%%", Int((model.paper * 100).rounded()))).font(.pen(13, false)).foregroundStyle(Pal.ink)
            Slider(value: Binding(get: { model.paper }, set: { model.setPaper($0) }), in: 0.3...1).frame(width: 220)
            HStack(spacing: 6) {
                ForEach([100, 80, 60, 40], id: \.self) { v in
                    PenButton(label: "\(v)%", style: .outline, size: 12, height: 28) { model.setPaper(Double(v) / 100) }
                }
            }
            Toggle(uiText("펜으로 쓸 때 흐리게"), isOn: Binding(get: { model.dimWhileWriting }, set: { model.setDimWhileWriting($0) }))
                .toggleStyle(.checkbox).font(.pen(13, false)).foregroundStyle(Pal.ink).padding(.top, 2)
        }.padding(14)
    }

    @ViewBuilder private var content: some View {
        VStack(alignment: .leading, spacing: 8) {
            if model.body.isEmpty == false {
                if model.streaming {
                    Text(model.body).font(.pen(15, false)).foregroundStyle(Pal.ink).lineSpacing(4)
                        .frame(maxWidth: .infinity, alignment: .leading).textSelection(.enabled)
                } else {
                    AnswerBlock(markdown: model.body)
                }
            }
            ForEach(model.notes, id: \.self) { line in
                Text(line).font(.pen(13, false)).foregroundStyle(Pal.quiet).frame(maxWidth: .infinity, alignment: .leading)
            }
            ForEach(model.proposals, id: \.index) { p in
                VStack(alignment: .leading, spacing: 6) {
                    Text(uiText("기억할까요?")).font(.pen(13, true)).foregroundStyle(Pal.muted)
                    Text(p.text).font(.pen(14, false)).foregroundStyle(Pal.ink).frame(maxWidth: .infinity, alignment: .leading)
                    if !model.topic.isEmpty && !p.shared { Text(uiText("주제: %@", model.topic)).font(.pen(12, false)).foregroundStyle(Pal.quiet) }
                    HStack(spacing: 6) {
                        let sharedFirst = p.shared || model.topic.isEmpty
                        if !model.topic.isEmpty {
                            PenButton(label: uiText("이 주제에 저장"), style: sharedFirst ? .outline : .primary, size: 13, height: 32) { model.remember(p.index, false) }
                        }
                        PenButton(label: uiText("공통으로 저장"), style: sharedFirst ? .primary : .outline, size: 13, height: 32) { model.remember(p.index, true) }
                        PenButton(label: uiText("버리기"), size: 13, height: 32) { model.remember(p.index, nil) }
                    }
                }
                .padding(EdgeInsets(top: 10, leading: 12, bottom: 8, trailing: 8))
                .background(RoundedRectangle(cornerRadius: 10).fill(Pal.neutral))
            }
            if let ask = model.keepAsk {
                VStack(alignment: .leading, spacing: 6) {
                    Text(uiText("이 노트의 과외 기록을 남길까요?")).font(.pen(13, true)).foregroundStyle(Pal.muted)
                    Text(ask).font(.pen(13, false)).foregroundStyle(Pal.muted).frame(maxWidth: .infinity, alignment: .leading)
                    HStack(spacing: 6) {
                        PenButton(label: uiText("남기기"), style: .primary, size: 13, height: 32) { model.keep(true) }
                        PenButton(label: uiText("남기지 않기"), size: 13, height: 32) { model.keep(false) }
                    }
                }
                .padding(EdgeInsets(top: 10, leading: 12, bottom: 8, trailing: 8))
                .background(RoundedRectangle(cornerRadius: 10).fill(Pal.neutral))
            }
        }
        .padding(.leading, 14).padding(.trailing, 12).padding(.bottom, 4)
    }

    @ViewBuilder private var footer: some View {
        if model.badge != nil || model.running {
            HStack(spacing: 6) {
                if model.badge != nil {
                    PenButton(label: uiText("이전"), style: .outline, size: 13, height: 34) { model.prev() }
                        .disabled(!model.canPrev).opacity(model.canPrev ? 1 : 0.4)
                }
                Spacer()
                if model.running { PenButton(label: uiText("멈춤"), size: 13, height: 34) { model.stop() } }
                if model.showAuto {
                    IconButton(icon: model.autoPlay ? "ic_pause" : "ic_play", help: uiText(model.autoPlay ? "자동 넘기기 멈추기" : "자동으로 넘기기"),
                               tint: Pal.muted, box: 34, size: 18) { model.toggleAuto() }
                }
                if model.badge != nil {
                    if model.done { PenButton(label: uiText("닫기"), style: .primary, size: 13, height: 34) { model.close() } }
                    else {
                        PenButton(label: uiText("다음"), style: .primary, size: 13, height: 34) { model.next() }
                            .disabled(!model.canNext).opacity(model.canNext ? 1 : 0.4)
                    }
                }
            }
            .padding(.horizontal, 10).padding(.top, 4).padding(.bottom, 10)
        }
    }

    private var grip: some View {
        Canvas { c, size in
            for i in 1...3 {
                let d = CGFloat(i) * 4
                var p = Path(); p.move(to: CGPoint(x: size.width - 6 - d, y: size.height - 6)); p.addLine(to: CGPoint(x: size.width - 6, y: size.height - 6 - d))
                c.stroke(p, with: .color(Pal.ink.opacity(0.35)), lineWidth: 1.4)
            }
        }
        .frame(width: 22, height: 22).contentShape(Rectangle())
        .gesture(DragGesture(minimumDistance: 1, coordinateSpace: .global)
            .onChanged { model.resize($0.translation, false) }
            .onEnded { model.resize($0.translation, true) })
        .help(uiText("크기 조절"))
        .onHover { inside in if inside { NSCursor.resizeLeftRight.push() } else { NSCursor.pop() } }
    }
}

private struct TutorHeightKey: PreferenceKey {
    static let defaultValue: CGFloat = 0
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) { value = max(value, nextValue()) }
}

@MainActor @Observable
final class TutorBarModel {
    var typed = ""
    var picture = TutorChoices.picture
    @ObservationIgnored var ask: (TutorKind, String) -> Void = { _, _ in }
    @ObservationIgnored var close: () -> Void = {}
}

struct TutorBar: View {
    @Bindable var model: TutorBarModel
    @FocusState private var focused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if model.picture == nil {
                VStack(alignment: .leading, spacing: 8) {
                    Text(uiText("설명할 때 그림이나 도표를 그려 줄까요?")).font(.pen(14, false)).foregroundStyle(Pal.ink)
                    HStack(spacing: 6) {
                        ForEach(TutorChoices.pictures, id: \.self) { value in
                            PenButton(label: TutorChoices.pictureName(value), style: .outline, size: 13, height: 32) {
                                TutorChoices.picture = value; model.picture = value
                            }
                        }
                    }
                }
                .padding(EdgeInsets(top: 10, leading: 14, bottom: 10, trailing: 10))
                .background(RoundedRectangle(cornerRadius: 14).fill(Pal.paper))
                .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(Pal.border, lineWidth: 1))
            }
            HStack(spacing: 6) {
                PenButton(label: uiText("이 쪽 설명"), style: .primary, size: 14, height: 36) { model.ask(.explain, "") }
                PenButton(label: uiText("내 풀이 봐줘"), style: .outline, size: 14, height: 36) { model.ask(.check, "") }
                TextField(uiText("이 쪽에 대해 묻기"), text: $model.typed)
                    .textFieldStyle(.plain).font(.pen(14, false)).focused($focused)
                    .padding(.horizontal, 10).frame(height: 36)
                    .background(RoundedRectangle(cornerRadius: 10).fill(Pal.neutral))
                    .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(Pal.border, lineWidth: 1))
                    .onSubmit(send)
                IconButton(icon: "ic_send", help: uiText("보내기"), tint: Pal.accent, box: 36, size: 20, action: send)
                IconButton(icon: "ic_x", help: uiText("과외 닫기"), box: 36, size: 20) { model.close() }
            }
            .padding(8)
            .background(RoundedRectangle(cornerRadius: 14).fill(Pal.paper))
            .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(Pal.border, lineWidth: 1))
            .shadow(color: .black.opacity(0.12), radius: 8, y: 2)
        }
    }

    private func send() {
        let text = model.typed.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        model.typed = ""
        model.ask(.ask, text)
    }
}

enum TutorChoices {
    static let pictures = ["often", "helps", "words"]
    static var picture: String? {
        get { AIEnvironment.defaults.string(forKey: "tutor.visual").flatMap { pictures.contains($0) ? $0 : nil } }
        set { AIEnvironment.defaults.set(newValue, forKey: "tutor.visual") }
    }
    static func pictureName(_ value: String?) -> String {
        switch value {
        case "often": uiText("자주 그려 줘요")
        case "helps": uiText("필요할 때만")
        case "words": uiText("글과 식으로만")
        default: uiText("아직 안 정함")
        }
    }
    static var on: Bool {
        get { AIEnvironment.defaults.bool(forKey: "tutor.on") }
        set { AIEnvironment.defaults.set(newValue, forKey: "tutor.on"); NotificationCenter.default.post(name: changed, object: nil) }
    }
    static var choice: ChatSuggestChoice? {
        get { AIEnvironment.defaults.string(forKey: "tutor.choice").flatMap { ChatSuggestChoice(encoded: $0) } }
        set { if let newValue { AIEnvironment.defaults.set(newValue.encoded, forKey: "tutor.choice") } else { AIEnvironment.defaults.removeObject(forKey: "tutor.choice") } }
    }
    static var pointChoice: ChatSuggestChoice? {
        get { AIEnvironment.defaults.string(forKey: "tutor.point.choice").flatMap { ChatSuggestChoice(encoded: $0) } }
        set { if let newValue { AIEnvironment.defaults.set(newValue.encoded, forKey: "tutor.point.choice") } else { AIEnvironment.defaults.removeObject(forKey: "tutor.point.choice") } }
    }
    static let changed = Notification.Name("kr.penlens.tutor-changed")
}

@MainActor
final class TutorOverlay: NSView {
    weak var host: TutorOverlayHost?

    private var open = false
    private var cardOn = false
    private var dimmed = false
    private var undim: DispatchWorkItem?
    private var running = false
    private var session = 0
    private var slot = -1
    private var kind = TutorKind.explain
    private var question = ""
    private var anchors: PageAnchors?
    private var raw = ""
    private var script: Script?
    private var index = -1
    private var status: String?
    private var note: String?
    private var answered = Set<Int>()
    private var replaying: TutorRecord?
    private var recorded = false
    private var pinnedNow = false
    private var recordId = TutorOverlay.newId()
    var sessionID: String { replaying?.id ?? recordId }
    private var places: [Int: (Region, TutorPointer.Mark)] = [:]
    private var seen = Set<Int>()
    private var located = Set<Int>()
    private var style = PointerStyle.load()
    private var pointerFrom: CGPoint?
    private var pointerTo: CGPoint?
    private var pointerT: CGFloat = 1
    private var tapT: CGFloat = 1
    private var animation: Timer?
    private var advance: DispatchWorkItem?
    private var tabs: [Int: [TutorRecord]] = [:]
    private var hits: [(CGRect, String, () -> Void)] = []
    private var keys: Any?

    private let cardModel = TutorCardModel()
    private let barModel = TutorBarModel()
    private lazy var card = CardHost(rootView: TutorCard(model: cardModel))
    private lazy var bar = NSHostingView(rootView: TutorBar(model: barModel))
    private lazy var launcher = NSHostingView(rootView: TutorLauncher { [weak self] in self?.openBar() })
    private var placed = AIEnvironment.defaults.bool(forKey: "tutor.card.placed")
    private var share = CGPoint(x: CGFloat(AIEnvironment.defaults.object(forKey: "tutor.card.x") as? Double ?? 0.5),
                                y: CGFloat(AIEnvironment.defaults.object(forKey: "tutor.card.y") as? Double ?? 0.5))
    private var dragStart: CGPoint?
    private var resizeStart: CGSize?

    override var isFlipped: Bool { true }

    override init(frame: NSRect) {
        super.init(frame: frame)
        card.onSize = { [weak self] in self?.placeCard() }
        addSubview(launcher); addSubview(bar); addSubview(card)
        bar.isHidden = true; card.isHidden = true
        barModel.ask = { [weak self] kind, typed in self?.host?.tutorAsk(kind, typed: typed) }
        barModel.close = { [weak self] in self?.close() }
        wireCard()
        NotificationCenter.default.addObserver(self, selector: #selector(styleChanged), name: PointerStyle.changed, object: nil)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    @objc private func styleChanged() { style = PointerStyle.load(); needsDisplay = true }

    override func hitTest(_ point: NSPoint) -> NSView? {
        let local = convert(point, from: superview)
        for view in [card, bar, launcher] where !view.isHidden && !(dimmed && view === card) && view.frame.contains(local) {
            return view.hitTest(point) ?? view
        }
        return hits.contains(where: { $0.0.contains(local) }) ? self : nil
    }

    private var tapElements: [TapElement] = []

    override func accessibilityChildren() -> [Any]? {
        guard let window else { return super.accessibilityChildren() }
        tapElements = hits.map { rect, label, action in
            let element = TapElement(action)
            element.setAccessibilityRole(.button)
            element.setAccessibilityLabel(label)
            element.setAccessibilityParent(self)
            element.setAccessibilityFrame(window.convertToScreen(convert(rect, to: nil)))
            return element
        }
        return (super.accessibilityChildren() ?? []) + tapElements
    }

    override func mouseDown(with event: NSEvent) {
        let p = convert(event.locationInWindow, from: nil)
        hits.last(where: { $0.0.contains(p) })?.2()
    }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        if window == nil { if let keys { NSEvent.removeMonitor(keys) }; keys = nil; return }
        guard keys == nil else { return }
        keys = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
            guard let self, self.cardOn, event.window === self.window, !MainWindows.shared.isCovered(self.window),
                  !(self.window?.firstResponder is NSTextView) else { return event }
            switch event.keyCode {
            case 123: self.autoPlay(false); self.show(self.index - 1); return nil
            case 124: self.autoPlay(false); self.show(self.index + 1); return nil
            case 49 where self.cardModel.showAuto: self.autoPlay(!self.cardModel.autoPlay); return nil
            case 53: self.cardModel.setFolded(true); return nil
            default: return event
            }
        }
    }

    var isOpen: Bool { open }

    func preparing(slot: Int) {
        recordId = Self.newId()
        reset()
        open = true; cardOn = true; running = true
        self.slot = slot
        status = uiText("쪽을 읽는 중")
        paintCard(); place()
    }

    func begin(slot: Int, anchors: PageAnchors, notice: String?, kind: TutorKind, question: String) {
        self.slot = slot; self.anchors = anchors; note = notice; self.kind = kind; self.question = question
        status = uiText("생각하는 중")
        paintCard(); place()
    }

    func receive(_ text: String) {
        guard running else { return }
        raw = text
        let before = script
        let next = TutorScript.parse(text, finished: false)
        script = next
        next.steps.indices.forEach(prefetch)
        if index < 0 && !next.steps.isEmpty { status = nil; show(0) }
        else if before?.steps.count != next.steps.count || before?.steps[safe: index]?.complete != next.steps[safe: index]?.complete { paintCard() }
        else if let step = next.steps[safe: index] { cardModel.body = step.body }
    }

    func waiting(_ text: String) {
        guard running, script?.steps.isEmpty ?? true else { return }
        status = text; paintCard()
    }

    func finish(_ failure: String?) {
        guard running else { return }
        running = false
        if !raw.isEmpty { script = TutorScript.parse(raw, finished: true) }
        let steps = script?.steps ?? []
        status = failure ?? (steps.isEmpty ? uiText("가리킬 곳 없이 답이 왔어요.") : nil)
        if failure == nil && !steps.isEmpty { record(pin: false) }
        if index < 0 && !steps.isEmpty { show(0) } else { paintCard(); place() }
    }

    func replay(_ record: TutorRecord) {
        if running { host?.tutorStop() }
        reset()
        open = true; cardOn = true
        replaying = record; recorded = true; pinnedNow = record.pinned
        slot = record.slot; kind = record.kind; question = record.question; raw = record.raw; recordId = record.id
        script = TutorScript.parse(record.raw, finished: true)
        for (i, step) in record.steps.enumerated() { if let r = step.0, let m = step.1 { places[i] = (r, m) } }
        if script?.steps.isEmpty ?? true { status = uiText("가리킬 곳 없이 답이 왔어요."); paintCard(); place() } else { show(0) }
    }

    func close() {
        if running { host?.tutorStop() }
        reset()
        open = false
        place()
    }

    func pagesInView(_ slots: [Int]) {
        var next: [Int: [TutorRecord]] = [:]
        for s in slots { let list = host?.tutorPinned(slot: s) ?? []; if !list.isEmpty { next[s] = list } }
        tabs = next
        needsDisplay = true
    }

    override func setFrameSize(_ newSize: NSSize) {
        let changed = newSize != frame.size
        super.setFrameSize(newSize)
        if changed { place() }
    }

    func writing(_ on: Bool) {
        undim?.cancel(); undim = nil
        if on {
            guard cardOn, !card.isHidden, cardModel.dimWhileWriting, !dimmed else { return }
            dimmed = true
            NSAnimationContext.runAnimationGroup { $0.duration = 0.12; card.animator().alphaValue = 0.28 }
        } else if dimmed {
            let work = DispatchWorkItem { [weak self] in
                guard let self else { return }
                self.dimmed = false
                NSAnimationContext.runAnimationGroup { $0.duration = 0.22; self.card.animator().alphaValue = 1 }
            }
            undim = work
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.9, execute: work)
        }
    }

    func place() {
        launcher.isHidden = open
        bar.isHidden = !(open && !cardOn)
        card.isHidden = !cardOn
        let m: CGFloat = 16
        let ls = launcher.fittingSize
        launcher.frame = CGRect(x: m, y: bounds.height - m - ls.height, width: ls.width, height: ls.height)
        let bw = min(640, bounds.width - 32)
        bar.frame.size.width = bw
        let bh = bar.fittingSize.height
        bar.frame = CGRect(x: m, y: bounds.height - m - bh, width: bw, height: bh)
        if cardOn { placeCard() }
        needsDisplay = true
    }

    private func reset() {
        animation?.invalidate(); animation = nil
        advance?.cancel(); advance = nil
        session += 1
        running = false; cardOn = false
        anchors = nil; raw = ""; script = nil; index = -1; status = nil; note = nil; question = ""
        replaying = nil; recorded = false; pinnedNow = false
        answered.removeAll(); places.removeAll(); located.removeAll(); seen.removeAll()
        pointerFrom = nil; pointerTo = nil
        cardModel.autoPlay = false
    }

    private func show(_ i: Int) {
        guard let steps = script?.steps, steps.indices.contains(i) else { return }
        index = i
        seen.insert(i)
        advance?.cancel()
        if let target = place(i) {
            point(at: target.0, mark: target.1)
            if let box = onScreen(target.0), !bounds.contains(box) { host?.tutorReveal(slot: slot, region: target.0) }
            refine(i)
        } else { pointerFrom = nil; pointerTo = nil }
        paintCard(); place()
        if cardModel.autoPlay { schedule(steps[i].body) }
    }

    private func schedule(_ body: String) {
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.cardModel.autoPlay else { return }
            if self.index < (self.script?.steps.count ?? 0) - 1 { self.show(self.index + 1) } else { self.autoPlay(false) }
        }
        advance = item
        DispatchQueue.main.asyncAfter(deadline: .now() + min(16, 3.5 + Double(body.count) * 0.045), execute: item)
    }

    private func autoPlay(_ on: Bool) {
        cardModel.autoPlay = on
        advance?.cancel()
        if on, let step = script?.steps[safe: index] { schedule(step.body) }
        paintCard()
    }

    private func place(_ i: Int) -> (Region, TutorPointer.Mark)? {
        if let p = places[i] { return p }
        guard replaying == nil, let step = script?.steps[safe: i], let a = anchors else { return nil }
        var found: (Region, TutorPointer.Mark)?
        switch step.target {
        case .anchor(let id, let quote):
            guard let anchor = a.anchor(id) else { return nil }
            if id.hasPrefix("H") { found = (anchor.region, .ink) }
            else { found = ((quote.flatMap { TutorAnchors.quoteSpan(anchor, quote: $0) }) ?? anchor.region, .text) }
        case .grid(let from, let to):
            found = a.grid.region(from: from, to: to).map { ($0, .area) }
        case .none:
            found = nil
        }
        if let found { places[i] = found }
        return found
    }

    private func refine(_ i: Int) {
        guard replaying == nil, let step = script?.steps[safe: i], case .anchor(let id, let quote?) = step.target, !quote.isEmpty,
              id.hasPrefix("T"), let line = anchors?.anchor(id),
              let found = host?.tutorFindQuote(slot: slot, line: line.region, quote: quote) else { return }
        places[i] = (found, .text)
        if index == i { point(at: found, mark: .text) }
    }

    private func prefetch(_ i: Int) {
        guard replaying == nil, !located.contains(i), let step = script?.steps[safe: i], step.complete,
              case .grid(let from, let to) = step.target, let area = anchors?.grid.region(from: from, to: to) else { return }
        located.insert(i)
        let asked = session
        host?.tutorLocate(slot: slot, area: area, from: from, to: to, said: step.body) { [weak self] box in
            guard let self, asked == self.session else { return }
            self.places[i] = (box, .area)
            if self.index == i { self.point(at: box, mark: .area) }
            if self.recorded && !self.running { self.record(pin: self.pinnedNow) }
        }
    }

    private func point(at region: Region, mark: TutorPointer.Mark) {
        guard let box = onScreen(region) else { return }
        movePointer(to: TutorPointer.tip(box, mark: mark, shape: style.shape))
    }

    private func movePointer(to tip: CGPoint) {
        guard let page = host?.tutorPageRect(slot: slot) else { return }
        let share = CGPoint(x: (tip.x - page.minX) / max(1, page.width), y: (tip.y - page.minY) / max(1, page.height))
        let from = pointerNow() ?? share
        pointerFrom = from; pointerTo = share; pointerT = 0; tapT = 1
        animation?.invalidate()
        if NSWorkspace.shared.accessibilityDisplayShouldReduceMotion { pointerT = 1; needsDisplay = true; return }
        let start = Date()
        animation = Timer.scheduledTimer(withTimeInterval: 1 / 60, repeats: true) { [weak self] timer in
            MainActor.assumeIsolated {
                guard let self else { timer.invalidate(); return }
                let v = CGFloat(Date().timeIntervalSince(start) / 0.8) * 1.6
                let t = min(1, v / 0.7)
                self.pointerT = 1 - pow(1 - t, 3)
                self.tapT = v < 0.7 ? 1 : min(1, (v - 0.7) / 0.9)
                self.needsDisplay = true
                if v >= 1.6 { timer.invalidate() }
            }
        }
    }

    private func pointerNow() -> CGPoint? {
        guard let to = pointerTo else { return nil }
        guard let from = pointerFrom else { return to }
        return CGPoint(x: from.x + (to.x - from.x) * pointerT, y: from.y + (to.y - from.y) * pointerT)
    }

    private func onScreen(_ r: Region) -> CGRect? {
        guard let page = host?.tutorPageRect(slot: slot) else { return nil }
        return CGRect(x: page.minX + CGFloat(r.left) * page.width, y: page.minY + CGFloat(r.top) * page.height,
                      width: CGFloat(r.right - r.left) * page.width, height: CGFloat(r.bottom - r.top) * page.height)
    }

    private func color(_ i: Int) -> NSColor { TutorColors.step(max(0, i), darkPage: host?.tutorDarkPage() ?? false) }

    override func draw(_ dirtyRect: NSRect) {
        guard let c = NSGraphicsContext.current?.cgContext else { return }
        hits.removeAll()
        drawTabs(c)
        guard cardOn else { return }
        for i in seen.sorted() where i != index { if let p = places[i] { drawMark(c, p.0, p.1, i, faint: true) } }
        if let p = places[index] { drawMark(c, p.0, p.1, index, faint: false) }
        guard let share = pointerNow(), let page = host?.tutorPageRect(slot: slot) else { return }
        let at = CGPoint(x: page.minX + share.x * page.width, y: page.minY + share.y * page.height)
        TutorPointer.draw(c, style, at: at, color: style.color(forStep: color(index)), tap: tapT)
    }

    private func drawMark(_ c: CGContext, _ region: Region, _ mark: TutorPointer.Mark, _ i: Int, faint: Bool) {
        guard var box = onScreen(region) else { return }
        let col = color(i)
        let a: CGFloat = faint ? 0.45 : 1
        switch mark {
        case .text:
            box = box.insetBy(dx: -3, dy: -2)
            if !faint { c.setFillColor(col.withAlphaComponent(0.15).cgColor); c.addPath(CGPath(roundedRect: box, cornerWidth: 4, cornerHeight: 4, transform: nil)); c.fillPath() }
            c.setFillColor(col.withAlphaComponent(a).cgColor)
            c.fill(CGRect(x: box.minX, y: box.maxY - 2.5, width: box.width, height: 2.5))
        case .ink:
            box = box.insetBy(dx: -6, dy: -6)
            let path = CGPath(roundedRect: box, cornerWidth: 8, cornerHeight: 8, transform: nil)
            if !faint { c.setFillColor(col.withAlphaComponent(0.09).cgColor); c.addPath(path); c.fillPath() }
            c.setStrokeColor(col.withAlphaComponent(a).cgColor); c.setLineWidth(faint ? 1.2 : 2); c.addPath(path); c.strokePath()
        case .area:
            if !faint {
                let r = max(box.width, box.height) * 0.75 + 12, center = CGPoint(x: box.midX, y: box.midY)
                let colors = [col.withAlphaComponent(0.22).cgColor, col.withAlphaComponent(0.09).cgColor, col.withAlphaComponent(0).cgColor] as CFArray
                if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0, 0.6, 1]) {
                    c.drawRadialGradient(g, startCenter: center, startRadius: 0, endCenter: center, endRadius: r, options: [])
                }
            }
            c.setStrokeColor(col.withAlphaComponent(faint ? 0.38 : 0.56).cgColor); c.setLineWidth(1.5)
            c.addPath(CGPath(roundedRect: box, cornerWidth: 10, cornerHeight: 10, transform: nil)); c.strokePath()
        }
        guard faint else { return }
        let r: CGFloat = 9
        let center = CGPoint(x: box.minX - r - 2, y: box.minY + min(box.height / 2, r + 2))
        c.setFillColor(col.withAlphaComponent(0.8).cgColor)
        c.fillEllipse(in: CGRect(x: center.x - r, y: center.y - r, width: 2 * r, height: 2 * r))
        let label = NSAttributedString(string: "\(i + 1)", attributes: [.font: NSFont.systemFont(ofSize: 11, weight: .bold), .foregroundColor: NSColor.white])
        let size = label.size()
        NSGraphicsContext.current.map { _ in label.draw(at: CGPoint(x: center.x - size.width / 2, y: center.y - size.height / 2)) }
        hits.append((CGRect(x: center.x - r - 6, y: center.y - r - 6, width: 2 * r + 12, height: 2 * r + 12), uiText("%d단계 보기", i + 1), { [weak self] in
            self?.autoPlay(false); self?.show(i)
        }))
    }

    private func drawTabs(_ c: CGContext) {
        for (s, records) in tabs {
            guard let page = host?.tutorPageRect(slot: s) else { continue }
            for (k, record) in records.enumerated() {
                let y0 = CGFloat(record.steps.compactMap(\.0).first?.top ?? Float(0.08 + Double(k) * 0.06))
                let h: CGFloat = 28, w: CGFloat = 24
                let top = min(max(page.minY, page.minY + y0 * page.height + CGFloat(k) * 4), page.maxY - h)
                let tab = CGRect(x: page.minX - w, y: top, width: w + 2, height: h)
                guard tab.intersects(bounds) else { continue }
                let path = CGPath(roundedRect: tab, cornerWidth: 7, cornerHeight: 7, transform: nil)
                c.saveGState()
                c.setShadow(offset: CGSize(width: 0, height: 1), blur: 3, color: NSColor.black.withAlphaComponent(0.2).cgColor)
                c.setFillColor(NSColor(Pal.paper).cgColor); c.addPath(path); c.fillPath()
                c.restoreGState()
                c.setStrokeColor(NSColor(Pal.border).cgColor); c.setLineWidth(1); c.addPath(path); c.strokePath()
                if let icon = NSImage.icon("ic_graduation_cap", size: 15, tint: color(0)) {
                    icon.draw(in: CGRect(x: tab.midX - 8.5, y: tab.midY - 7.5, width: 15, height: 15))
                }
                hits.append((tab.insetBy(dx: -4, dy: -2), uiText("저장한 과외 다시 보기"), { [weak self] in self?.replay(record) }))
            }
        }
    }

    private func record(pin: Bool) {
        guard let steps = script?.steps, !steps.isEmpty else { return }
        let record = TutorRecord(id: recordId, at: replaying?.at ?? Int64(Date().timeIntervalSince1970 * 1000), slot: slot, kind: kind,
                                 question: question, raw: raw, steps: steps.indices.map { i in place(i).map { ($0.0, $0.1) } ?? (nil, nil) }, pinned: pin)
        recorded = true
        host?.tutorFinished(record, pin: pin)
        if pin { pagesInView(Array(Set(tabs.keys).union([slot]))) }
    }

    private func pin() {
        guard !(script?.steps.isEmpty ?? true) else { return }
        guard host?.tutorKeeps() == true else { askKeep { [weak self] in self?.pin() }; return }
        if pinnedNow, let record = replaying {
            host?.tutorUnpin(record); pinnedNow = false; pagesInView(Array(tabs.keys)); paintCard(); return
        }
        pinnedNow = true
        record(pin: true)
        paintCard()
    }

    private func whereKept() -> String {
        switch host?.tutorSealed() {
        case true?: uiText("기록은 노트와 함께 Drive에 암호화되어 올라가, 다른 기기에서도 볼 수 있어요.")
        case false?: uiText("기록은 노트와 함께 Drive에 올라가, 다른 기기에서도 볼 수 있어요.")
        case nil: uiText("기록은 이 노트 안에 남아요. Drive를 연결하면 다른 기기에서도 볼 수 있어요.")
        }
    }

    private func askKeep(then: @escaping () -> Void) {
        let alert = NSAlert()
        alert.messageText = uiText("이 노트의 과외 기록을 남길까요?")
        alert.informativeText = uiText("남기면 이 노트에서 받은 설명을 다시 볼 수 있고, 다음 질문 때 과외 선생이 앞서 한 설명을 이어서 해요. 노트마다 따로 정해요.") + "\n\n" + whereKept()
        alert.addButton(withTitle: uiText("남기기")); alert.addButton(withTitle: uiText("남기지 않기"))
        guard let window else { return }
        alert.beginSheetModal(for: window) { [weak self] answer in
            MainActor.assumeIsolated {
                guard let self else { return }
                let keep = answer == .alertFirstButtonReturn
                self.host?.tutorSetKeeps(keep)
                if keep { if !self.running && self.replaying == nil { self.record(pin: false) }; then() }
                self.paintCard()
            }
        }
    }

    private func openBar() { open = true; barModel.picture = TutorChoices.picture; place() }

    private func wireCard() {
        cardModel.prev = { [weak self] in self?.autoPlay(false); self.map { $0.show($0.index - 1) } }
        cardModel.next = { [weak self] in self?.autoPlay(false); self.map { $0.show($0.index + 1) } }
        cardModel.stop = { [weak self] in self?.host?.tutorStop() }
        cardModel.close = { [weak self] in self?.closeCard() }
        cardModel.toggleAuto = { [weak self] in self.map { $0.autoPlay(!$0.cardModel.autoPlay) } }
        cardModel.pin = { [weak self] in self?.pin() }
        cardModel.follow = { [weak self] in
            self?.placed = false; AIEnvironment.defaults.set(false, forKey: "tutor.card.placed"); self?.paintCard(); self?.placeCard()
        }
        cardModel.keep = { [weak self] keep in
            guard let self else { return }
            self.host?.tutorSetKeeps(keep)
            if keep { self.record(pin: false) }
            self.paintCard()
        }
        cardModel.remember = { [weak self] i, shared in
            guard let self, let proposal = self.script?.proposals[safe: i] else { return }
            self.answered.insert(i)
            if let shared { self.host?.tutorRemember(proposal.text, shared: shared) }
            self.paintCard()
        }
        cardModel.changed = { [weak self] in self?.placeCard() }
        cardModel.drag = { [weak self] t, ended in
            guard let self else { return }
            if self.dragStart == nil { self.dragStart = self.card.frame.origin }
            guard let start = self.dragStart else { return }
            let m: CGFloat = 8
            let x = min(max(m, start.x + t.width), max(m, self.bounds.width - self.card.frame.width - m))
            let y = min(max(m, start.y + t.height), max(m, self.bounds.height - self.card.frame.height - m))
            self.card.setFrameOrigin(CGPoint(x: x, y: y))
            self.needsDisplay = true
            if ended {
                self.dragStart = nil
                self.placed = true
                self.savePlace()
                self.paintCard()
            }
        }
        cardModel.resize = { [weak self] t, ended in
            guard let self else { return }
            if self.resizeStart == nil { self.resizeStart = self.card.frame.size }
            guard let start = self.resizeStart else { return }
            let m: CGFloat = 8
            self.cardModel.width = min(max(300, start.width + t.width), max(300, self.bounds.width - self.card.frame.minX - m))
            self.cardModel.fixedHeight = min(max(140, start.height + t.height), max(140, self.bounds.height - self.card.frame.minY - m))
            if ended {
                AIEnvironment.defaults.set(Double(self.cardModel.width), forKey: "tutor.card.w")
                AIEnvironment.defaults.set(Double(self.cardModel.fixedHeight), forKey: "tutor.card.h")
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    self.resizeStart = nil
                    self.placed = true
                    self.savePlace()
                    self.paintCard()
                }
            }
        }
    }

    private func savePlace() {
        let m: CGFloat = 8
        let roomX = bounds.width - card.frame.width - 2 * m, roomY = bounds.height - card.frame.height - 2 * m
        share = CGPoint(x: roomX > 0 ? min(1, max(0, (card.frame.minX - m) / roomX)) : 0.5,
                        y: roomY > 0 ? min(1, max(0, (card.frame.minY - m) / roomY)) : 0.5)
        let d = AIEnvironment.defaults
        d.set(true, forKey: "tutor.card.placed"); d.set(Double(share.x), forKey: "tutor.card.x"); d.set(Double(share.y), forKey: "tutor.card.y")
    }

    private func placeCard() {
        guard cardOn, dragStart == nil else { return }
        cardModel.bodyCap = max(120, min(420, bounds.height * 0.42))
        let size = card.fittingSize
        let m: CGFloat = 8
        let roomX = max(0, bounds.width - size.width - 2 * m), roomY = max(0, bounds.height - size.height - 2 * m)
        var origin = CGPoint(x: (bounds.width - size.width) / 2, y: bounds.height - size.height - 72)
        if resizeStart != nil { origin = card.frame.origin }
        else if placed { origin = CGPoint(x: m + share.x * roomX, y: m + share.y * roomY) }
        else if let box = places[index].flatMap({ onScreen($0.0) }) {
            let gap: CGFloat = 26
            if box.maxY + gap + size.height <= bounds.height - m { origin = CGPoint(x: box.midX - size.width / 2, y: box.maxY + gap) }
            else if box.minY - gap - size.height >= m { origin = CGPoint(x: box.midX - size.width / 2, y: box.minY - gap - size.height) }
            else if box.minX - gap - size.width >= m { origin = CGPoint(x: box.minX - gap - size.width, y: box.midY - size.height / 2) }
            else if box.maxX + gap + size.width <= bounds.width - m { origin = CGPoint(x: box.maxX + gap, y: box.midY - size.height / 2) }
        }
        origin.x = min(max(m, origin.x), m + roomX); origin.y = min(max(m, origin.y), m + roomY)
        card.frame = CGRect(origin: origin, size: size)
    }

    private func paintCard() {
        let steps = script?.steps ?? []
        let finished = script?.finished == true && !running
        let step = steps[safe: index]
        cardModel.badge = step == nil ? nil : index + 1
        cardModel.badgeColor = Color(nsColor: color(index))
        cardModel.title = step == nil ? uiText("과외 선생") : (cardModel.folded ? uiText("과외 %d/%d", index + 1, steps.count) : "\(index + 1)/\(steps.count)")
        cardModel.body = step?.body ?? (finished && !raw.isEmpty ? TutorScript.plain(raw) : "")
        cardModel.streaming = step.map { !$0.complete } ?? false
        cardModel.notes = [note, step == nil ? status : nil, step != nil ? status : nil].compactMap { $0 }.reduce(into: [String]()) { if !$1.isEmpty && !$0.contains($1) { $0.append($1) } }
        if step == nil, let status { cardModel.notes = [status] + (note.map { [$0] } ?? []) }
        let last = index >= steps.count - 1
        cardModel.canPrev = index > 0
        cardModel.canNext = !last
        cardModel.done = finished && last
        cardModel.running = running
        cardModel.showAuto = step != nil && !last && finished
        cardModel.showPin = step != nil && finished
        cardModel.pinned = pinnedNow
        cardModel.showFollow = placed
        cardModel.topic = host?.tutorTopic() ?? ""
        let showEnd = finished && last && replaying == nil
        cardModel.proposals = showEnd ? (script?.proposals ?? []).enumerated().filter { !answered.contains($0.offset) }
            .map { (index: $0.offset, text: $0.element.text, shared: $0.element.shared) } : []
        cardModel.keepAsk = showEnd && host?.tutorKeeps() == nil ? whereKept() : nil
        needsDisplay = true
        DispatchQueue.main.async { [weak self] in self?.placeCard() }
    }

    private func closeCard() {
        if running { host?.tutorStop() }
        reset()
        recordId = Self.newId()
        place()
    }

    private static func newId() -> String { UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased() }
}

final class TapElement: NSAccessibilityElement {
    private let action: () -> Void
    init(_ action: @escaping () -> Void) { self.action = action; super.init() }
    override func accessibilityPerformPress() -> Bool { action(); return true }
}

final class CardHost: NSHostingView<TutorCard> {
    var onSize: (() -> Void)?
    private var laidOut = NSSize.zero
    override func invalidateIntrinsicContentSize() {
        super.invalidateIntrinsicContentSize()
        DispatchQueue.main.async { [weak self] in self?.onSize?() }
    }
    override func layout() {
        super.layout()
        guard frame.size != laidOut else { return }
        laidOut = frame.size
        DispatchQueue.main.async { [weak self] in self?.onSize?() }
    }
}

struct TutorLauncher: View {
    let action: () -> Void
    var body: some View {
        Button(action: action) {
            HStack(spacing: 8) {
                Icon(name: "ic_graduation_cap", size: 20, tint: Pal.accent)
                Text(uiText("과외")).font(.pen(15, true)).foregroundStyle(Pal.ink)
            }
            .padding(.leading, 12).padding(.trailing, 16).frame(height: 40)
            .background(Capsule().fill(Pal.paper))
            .overlay(Capsule().strokeBorder(Pal.border, lineWidth: 1))
            .shadow(color: .black.opacity(0.12), radius: 6, y: 2)
        }
        .buttonStyle(PressStyle(radius: 20))
        .help(uiText("과외 선생 열기"))
    }
}

private extension Array {
    subscript(safe i: Int) -> Element? { indices.contains(i) ? self[i] : nil }
}
