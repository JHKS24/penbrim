import AppKit
import ImageIO
import PenLensSync
import SwiftUI
import UniformTypeIdentifiers

@MainActor @Observable
final class ChatRunModel {
    var busy = false
    var status: String?
    var compacting = false
    @ObservationIgnored var task: Task<Void, Never>?
}

@MainActor @Observable
final class ChatPanelModel {
    let space: String
    let thread: String
    let run: ChatRunModel
    var open = false
    var provider: String? { didSet { AIEnvironment.defaults.set(provider, forKey: "ai-panel-provider") } }
    var shareScreen: Bool { didSet { AIEnvironment.defaults.set(shareScreen, forKey: "ai-share-screen") } }
    var shareNote: Bool { didSet { AIEnvironment.defaults.set(shareNote, forKey: "ai-share-note") } }
    var sharePdf: Bool { didSet { AIEnvironment.defaults.set(sharePdf, forKey: "ai-share-pdf") } }
    var scope: BrimScope {
        didSet {
            if let saved = scope.saved { AIEnvironment.defaults.set(saved, forKey: BrimScope.key) }
            if let pdf = scope.sharePdf, pdf != sharePdf { sharePdf = pdf }
        }
    }
    var payloadMore = false
    var notice: String?
    var heldFailure: AIModel.HeldAsk?
    var visualReference: AIImage?
    var referenceNote: String?
    var references = true
    var web = false
    var draft = ""
    var asking = false
    var failure: String?
    var focusTick = 0
    var pendingAsk: String?
    var quote: String?
    var quoteNote: String?
    var suggested: [String] = []
    var suggestKey: String?
    var suggesting = false
    var suggestFailure: String?
    @ObservationIgnored var suggestToken = 0
    var focusTurn: String?
    static let pageSize = 12
    var shownTurns = ChatPanelModel.pageSize
    struct SourcePage: Equatable { let note: String; let slot: Int }
    var sourcePage: SourcePage?
    var reply: ChatTurn?
    var attachments: [ChatAttachment] = []

    var busy: Bool { get { run.busy } set { run.busy = newValue } }
    var status: String? { get { run.status } set { run.status = newValue } }
    var compacting: Bool { get { run.compacting } set { run.compacting = newValue } }
    var task: Task<Void, Never>? { get { run.task } set { run.task = newValue } }

    var unsent: Bool {
        !draft.isEmpty || quote != nil || !attachments.isEmpty || visualReference != nil || pendingAsk != nil || failure != nil || heldFailure != nil
    }

    init(space: String, thread: String, run: ChatRunModel) {
        self.run = run
        self.space = space
        self.thread = thread
        let d = AIEnvironment.defaults
        provider = d.string(forKey: "ai-panel-provider")
        shareScreen = d.object(forKey: "ai-share-screen") as? Bool ?? true
        shareNote = d.object(forKey: "ai-share-note") as? Bool ?? true
        let start = BrimScope.start(saved: d.string(forKey: BrimScope.key), sharePdf: d.object(forKey: "ai-share-pdf") as? Bool ?? true)
        sharePdf = start.sharePdf
        scope = start.scope
    }

    struct Quick { let id: String, label: String, about: String, prompt: String }
    static var quick: [Quick] {
        let words: [String: (String, String)] = [
            "요약": ("짧게 요약", "제목 한 줄과 핵심 3~6개"),
            "번역": ("한국어로 옮기기", "한국어와 영어 사이로 자연스럽게"),
            "쉽게 설명": ("쉽게 풀어 설명", "처음 배우는 눈높이로"),
            "핵심 정리": ("핵심 개념 표로 정리", "시험에 나올 개념과 식을 표로"),
            "문제 풀이": ("단계별 풀이", "단계별 근거와 답"),
            "교정": ("맞춤법 고치기", "맞춤법과 문장 다듬기"),
            "퀴즈": ("확인 문제 5개", "확인 문제 5개와 해설"),
        ]
        return ChatContext.quickPrompts.map { q in
            let (label, about) = words[q.label] ?? (q.label, "")
            return Quick(id: q.label, label: uiText(label), about: about.isEmpty ? "" : uiText(about), prompt: q.prompt)
        }
    }
    static let startOrder = ["요약", "쉽게 설명", "핵심 정리", "퀴즈", "번역", "문제 풀이", "교정"]

    static func wordingKey(_ id: String) -> String { "quick-prompt." + id }
    static func prompt(of q: Quick) -> String { AIEnvironment.defaults.string(forKey: wordingKey(q.id)) ?? q.prompt }
}

private enum PanelCard: Equatable { case context, quick, models, usage, cost }

enum DrawerTab { case conversations, memos }

struct ChatPanel: View {
    let note: LocalNote
    let content: NoteContent?
    let position: Int
    let capture: PageCapture
    @Bindable var chat: ChatPanelModel
    @Binding var panelOnLeft: Bool
    let openRecordNote: (LocalNote) -> Void
    let insertAnswer: (_ turnID: String?, _ body: String, _ slot: Int?) -> Int?
    let close: () -> Void
    @Environment(Overlays.self) private var overlays
    @Environment(AIModel.self) private var ai
    @Environment(AppModel.self) private var model
    @Environment(\.panelWindow) private var panelWindow
    @State private var card: PanelCard?
    @State private var heldQuick: String?
    @State private var wordingTick = 0
    @State private var footHeight: CGFloat = 0
    @State private var thumb: CGImage?
    @State private var composeHeight: CGFloat = 38
    @State private var topY: CGFloat = 0
    @State private var endY: CGFloat = 0
    @State private var listHeight: CGFloat = 0
    @State private var contentHeight: CGFloat = 0
    @State private var stickToEnd = true
    @State private var place = ReadingPlace()
    @State private var jumpsAwake = false
    @State private var overJumps = false
    @State private var jumpsSleep: Task<Void, Never>?
    @State private var drawer: DrawerTab?
    @State private var againTurn: String?
    @State private var panelHeight: CGFloat = 0
    @State private var panelWidth: CGFloat = 0
    @State private var pageThumb: CGImage?

    var body: some View {
        ZStack {
            VStack(spacing: 0) {
                head
                Rectangle().fill(Pal.border).frame(height: 1)
                messages
                Rectangle().fill(Pal.border).frame(height: 1)
                if showsSuggestions && !isEmpty { suggestStrip }
                foot
            }
            .opacity(drawer == nil ? 1 : 0)
            .allowsHitTesting(drawer == nil)
            .accessibilityHidden(drawer != nil)
            if let drawer {
                ChatDrawer(note: note, space: chat.space, thread: chat.thread, tab: drawer,
                           switchTo: { tab in self.drawer = tab },
                           newChat: {
                               closeDrawer()
                               newChat()
                           },
                           openRecordNote: openRecordNote, close: closeDrawer)
                .escCloses("brim-drawer") { closeDrawer() }
                .transition(.move(edge: .trailing).combined(with: .opacity))
            }
        }
        .background(Pal.bg)
        .clipped()
        .overlay { cardLayer }
        .onGeometryChange(for: CGSize.self) { $0.size } action: { panelHeight = $0.height; panelWidth = $0.width }
        .onAppear {
            settleProvider()
            chat.focusTick += 1
        }
        .onChange(of: chat.pendingAsk, initial: true) { _, question in
            guard let question else { return }
            chat.pendingAsk = nil
            ask(question)
        }
        .onChange(of: chat.notice, initial: true) { _, notice in
            guard let notice else { return }
            chat.notice = nil
            overlays.notify(notice)
        }
        .task(id: "\(position)|\(isEmpty)") {
            pageThumb = isEmpty ? capture.page(position, longest: 240) : nil
        }
        .task(id: suggestTrigger) { await suggestSoon() }
    }

    private var conversation: ChatConversation? {
        ai.conversations.records(in: chat.space).first { $0.id == chat.thread }
    }

    private var isEmpty: Bool { (conversation?.turns ?? []).isEmpty }

    private var head: some View {
        let title = conversation?.interfaceTitle ?? uiText("chat.new_title")
        return HStack(spacing: 4) {
            Button { openDrawer(.conversations) } label: {
                HStack(spacing: 6) {
                    Text(uiText("브림")).font(.pen(13, true)).foregroundStyle(Pal.brim)
                    Text(title).font(.pen(12)).foregroundStyle(Pal.muted).lineLimit(1).truncationMode(.tail)
                    Icon(name: "ic_chevron_down", size: 16, tint: Pal.muted)
                }
                .padding(.horizontal, 11).frame(height: 30)
                .contentShape(Capsule())
            }
            .buttonStyle(PressStyle(radius: 15))
            .help(uiText("대화 바꾸기"))
            .accessibilityLabel(uiText("대화: %@. 눌러서 바꾸기", title))
            Spacer(minLength: 4)
            IconButton(icon: "ic_history", help: uiText("지난 대화"), tint: Pal.muted, box: 36, size: 16) { openDrawer(.conversations) }
            IconButton(icon: "ic_message_circle_plus", help: uiText("chat.new_title"), tint: Pal.muted, box: 36, size: 16) { newChat() }
            BrimMenuButton(icon: "ic_ellipsis", help: uiText("editor.more"), menu: headMenu)
            IconButton(icon: "ic_x", help: uiText("chat.close"), tint: Pal.muted, box: 36, size: 16, action: close)
        }
        .padding(.leading, 6).padding(.trailing, 8)
        .frame(height: 53)
    }

    private func headMenu(_ frame: CGRect) -> MenuSpec {
        let turns = conversation?.turns ?? []
        let sum = ChatTotals(turns)
        let answered = turns.contains { !$0.answer.isEmpty && ($0.status == nil || $0.status == .complete) }
        let side = panelOnLeft ? uiText("chat.move_ai_panel_right") : uiText("chat.move_ai_panel_left")
        return MenuSpec(anchor: frame, groups: [
            [MenuEntry(label: UsageWords.contextWords(sum, window: contextWindow), icon: "ic_gauge", more: true) { openCard(.usage) },
             MenuEntry(label: sum.hasBilled || sum.hasPlan ? uiText("이 대화 비용: %@", UsageWords.costWords(sum)) : uiText("이 대화 비용"),
                       icon: "ic_dollar_sign", more: true) { openCard(.cost) },
             MenuEntry(label: uiText("요약해서 새 대화로"), icon: "ic_brim", enabled: answered && !chat.busy && !chat.compacting) { compactConversation() }],
            [MenuEntry(label: uiText("대화 메모"), icon: "ic_sticky_note") { openDrawer(.memos) },
             MenuEntry(label: uiText("chat.export"), icon: "ic_share", enabled: !turns.isEmpty, more: true) { overlays.show(exportMenu(frame)) },
             MenuEntry(label: side, icon: panelOnLeft ? "ic_arrow_right" : "ic_arrow_left") { panelOnLeft.toggle() },
             MenuEntry(label: uiText("브림 설정"), icon: "ic_settings") { overlays.openSettings(.ai) }],
        ], width: 300)
    }

    private func exportMenu(_ frame: CGRect) -> MenuSpec {
        let session = ai.conversations.sessions(model.notes.filter { $0.id == chat.space }, includingEmptyIn: chat.space)
            .first { $0.chat.id == chat.thread }
        return MenuSpec(anchor: frame, groups: [ChatExportFormat.allCases.map { format in
            MenuEntry(label: format.label, enabled: session != nil) {
                if let session { ChatExporter.export(session, as: format, ai: ai, overlays: overlays) }
            }
        }], width: 300)
    }

    private var contextWindow: Int? { chat.provider.flatMap { ai.ready($0) ? ai.contextWindow($0) : nil } }

    private var effortLabel: String? {
        guard let p = chat.provider, ai.ready(p), !ai.model(p).isEmpty, ai.efforts(p).contains(where: { $0 != "auto" }) else { return nil }
        return AIModel.effortName(ai.effort(p), model: ai.metadata(p))
    }

    private var providerTitle: String {
        guard let p = chat.provider else { return uiText("set.sec_ai") }
        guard ai.ready(p) else { return uiText("chat.connect", "\(ai.shortName(p))") }
        let model = ai.modelLabel(p)
        return model.isEmpty ? ai.shortName(p) : p == ai.compatible ? model : "\(ai.shortName(p)): \(model)"
    }

    private var chipWords: String {
        guard let p = chat.provider else { return uiText("set.sec_ai") }
        guard ai.ready(p) else { return uiText("chat.connect", "\(ai.shortName(p))") }
        guard !ai.model(p).isEmpty else { return ai.shortName(p) }
        let label = ai.modelLabel(p)
        let effort = effortLabel == nil ? nil : ModelChip.effort(ai.effort(p))
        return [ModelChip.model(label.isEmpty ? ai.model(p) : label), effort].compactMap { $0 }.joined(separator: " ")
    }

    private func settleProvider() {
        if let p = chat.provider, ai.ready(p) { return }
        chat.provider = ai.providers.first(where: ai.ready) ?? chat.provider
    }

    private var messages: some View {
        let all = conversation?.turns ?? []
        let shown = min(all.count, chat.shownTurns)
        let first = all.count - shown
        let turns = Array(all.enumerated().suffix(shown))
        let earlier = first
        let empty = all.isEmpty && chat.failure == nil
        return ScrollViewReader { proxy in
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    Color.clear.frame(height: 1).id("top")
                        .onGeometryChange(for: CGFloat.self) { $0.frame(in: .named("answers")).minY } action: { topY = $0; place.scrolled(to: -$0) }
                    if needsSignIn { signInBanner.padding(.bottom, 10) }
                    if earlier > 0 {
                        PenButton(label: uiText("chat.show_earlier_messages", "\(earlier)"), style: .outline, size: 13, height: 36) {
                            let firstID = turns.first.map { Self.rowID($0.element, $0.offset) }
                            stickToEnd = false
                            chat.shownTurns += ChatPanelModel.pageSize
                            if let firstID { DispatchQueue.main.async { proxy.scrollTo(firstID, anchor: .top) } }
                        }
                        .padding(.bottom, 10)
                    }
                    ForEach(turns, id: \.offset) { index, turn in
                        let again = index > 0 && all[index - 1].question == turn.question && (turn.files ?? []).isEmpty
                        let pending = turn.status == .pending
                        VStack(alignment: .leading, spacing: 0) {
                            if !again {
                                if let replied = turn.replyTo.flatMap({ id in all.first { $0.id == id } }) {
                                    Text(uiText("chat.follow_up") + replied.question)
                                        .font(.pen(12)).foregroundStyle(Pal.quiet).lineLimit(1).truncationMode(.tail)
                                        .frame(maxWidth: .infinity, alignment: .trailing)
                                        .padding(.top, 4)
                                }
                                question(turn.question, pending: pending)
                                    .padding(.top, 4).padding(.bottom, (turn.files ?? []).isEmpty ? 8 : 6)
                                if let files = turn.files, !files.isEmpty { turnFiles(files).padding(.bottom, 8) }
                            }
                            if pending && turn.answer.isEmpty {
                                BrimWaiting(status: chat.status ?? uiText("chat.waiting"),
                                            stop: chat.busy && index == all.count - 1 ? { chat.task?.cancel() } : nil)
                                    .padding(.top, 8).padding(.bottom, 12)
                            }
                            if !turn.answer.isEmpty {
                                BrimAnswerHead(basis: basisWords(turn)).padding(.top, 10).padding(.bottom, 6)
                                if pending {
                                    Text(turn.answer).font(.pen(14)).foregroundStyle(Pal.ink).textSelection(.enabled)
                                        .fixedSize(horizontal: false, vertical: true)
                                        .padding(.trailing, 12).padding(.bottom, 4)
                                } else {
                                    AnswerBlock(markdown: turn.answer, zoom: showPicture, quote: { quote($0) })
                                        .padding(.trailing, 12).padding(.bottom, 2)
                                        .id("\(chat.thread)#\(turn.id ?? "\(index)")#\(turn.answer.hashValue)")
                                }
                            }
                            if pending {
                                if !turn.answer.isEmpty {
                                    Text(chat.status ?? uiText("chat.waiting")).font(.pen(13)).foregroundStyle(Pal.muted).frame(height: 28)
                                }
                            } else if let usage = turn.usage {
                                let words = UsageWords.line(usage)
                                Text(words).font(.pen(11.5)).foregroundStyle(Pal.quiet).textSelection(.enabled)
                                    .fixedSize(horizontal: false, vertical: true).padding(.bottom, 4)
                                    .accessibilityLabel(uiText("이 답의 사용량: %@", words))
                            }
                            if let error = turn.error, !error.isEmpty {
                                failureBox(turn, error: error, last: index == all.count - 1).padding(.top, 6).padding(.bottom, 10)
                            } else if turn.answer.isEmpty && turn.status == nil {
                                Text(uiText("chat.no_saved_answer")).font(.pen(12)).foregroundStyle(Pal.quiet).padding(.bottom, 4)
                            }
                            if !pending {
                                answerActions(turn)
                                    .padding(.bottom, 12)
                            }
                        }
                        .id(Self.rowID(turn, index))
                        .onGeometryChange(for: CGRect.self) { $0.frame(in: .named("list")) } action: { [place] frame in
                            place.moved(Self.rowID(turn, index), to: frame)
                        }
                    }
                    if let failure = chat.failure {
                        BrimFailure(reason: failure, note: chat.heldFailure == nil ? nil : uiText("다시 시도하면 처음 보낸 그림과 글, 파일을 그대로 다시 보내요."),
                                    retry: chat.heldFailure.map { held in { retry(held) } },
                                    signIn: needsSignIn ? { overlays.openSettings(.ai) } : nil)
                            .padding(.top, 6)
                    }
                    if empty { startScreen }
                    Color.clear.frame(height: 1).id("end")
                        .onGeometryChange(for: CGFloat.self) { $0.frame(in: .named("answers")).maxY } action: { endY = $0 }
                }
                .coordinateSpace(name: "list")
                .background(ScrollViewFinder { [place] in place.scrollView = $0 })
                .padding(.horizontal, 14).padding(.vertical, 10)
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { contentHeight = $0 }
            }
            .scrollIndicators(.automatic)
            .coordinateSpace(name: "answers")
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { listHeight = $0 }
            .overlay(alignment: .bottomTrailing) {
                let overflows = !empty && endY - topY > listHeight + 8
                let awake = jumpsAwake || overJumps
                let showTop = awake && overflows && (topY < -24 || earlier > 0)
                let showEnd = awake && overflows && endY > listHeight + 24
                VStack(spacing: 8) {
                    JumpButton(icon: "ic_arrow_up_to_line", help: uiText("chat.to_top"), shown: showTop, hover: hoverJumps) {
                        overJumps = false; wakeJumps()
                        stickToEnd = false
                        if earlier > 0 {
                            chat.shownTurns = all.count
                            DispatchQueue.main.async { withAnimation(.easeOut(duration: 0.25)) { proxy.scrollTo("top", anchor: .top) } }
                        } else {
                            withAnimation(.easeOut(duration: 0.25)) { proxy.scrollTo("top", anchor: .top) }
                        }
                    }
                    JumpButton(icon: "ic_arrow_down_to_line", help: uiText("chat.to_end"), shown: showEnd, hover: hoverJumps) {
                        overJumps = false; wakeJumps()
                        stickToEnd = true
                        withAnimation(.easeOut(duration: 0.25)) { proxy.scrollTo("end", anchor: .bottom) }
                    }
                }
                .animation(.easeOut(duration: showTop ? 0.15 : 0.3), value: showTop)
                .animation(.easeOut(duration: showEnd ? 0.15 : 0.3), value: showEnd)
                .padding(10)
            }
            .onAppear {
                if chat.focusTurn != nil { stickToEnd = false }
                else if empty { stickToEnd = false; proxy.scrollTo("top", anchor: .top) }
                else { stickToEnd = true; proxy.scrollTo("end", anchor: .bottom) }
            }
            .onChange(of: contentHeight) { _, _ in if stickToEnd && !empty { proxy.scrollTo("end", anchor: .bottom) } }
            .onChange(of: stickToEnd, initial: true) { _, stick in place.holding = !stick }
            .onChange(of: chat.thread) { _, _ in
                place.forget()
                if empty { stickToEnd = false; proxy.scrollTo("top", anchor: .top) }
                else if chat.focusTurn == nil { stickToEnd = true; proxy.scrollTo("end", anchor: .bottom) }
            }
            .onChange(of: topY) { _, top in
                if contentHeight > listHeight { stickToEnd = top + contentHeight <= listHeight + 24 }
                if !stickToEnd { wakeJumps() }
            }
            .onChange(of: chat.focusTurn, initial: true) { _, id in
                guard let id, let index = all.firstIndex(where: { $0.id == id }) else { return }
                stickToEnd = false
                chat.shownTurns = max(all.count - index, ChatPanelModel.pageSize)
                DispatchQueue.main.async {
                    chat.focusTurn = nil
                    stickToEnd = false
                    proxy.scrollTo(Self.rowID(all[index], index), anchor: .top)
                }
            }
            .onChange(of: all.count) { _, _ in if stickToEnd { proxy.scrollTo("end", anchor: .bottom) } }
            .onChange(of: chat.busy) { _, busy in
                if busy { stickToEnd = true }
                if stickToEnd { proxy.scrollTo("end", anchor: .bottom) }
            }
            .onChange(of: chat.failure) { _, _ in if stickToEnd { proxy.scrollTo("end", anchor: .bottom) } }
        }
    }

    private static func rowID(_ turn: ChatTurn, _ index: Int) -> String { "turn#" + (turn.id ?? "\(index)") }

    private func wakeJumps() {
        jumpsAwake = true
        jumpsSleep?.cancel()
        jumpsSleep = Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(1500))
            guard !Task.isCancelled else { return }
            jumpsAwake = false
        }
    }

    private func hoverJumps(_ on: Bool) {
        overJumps = on
        if !on { wakeJumps() }
    }

    private func question(_ text: String, pending: Bool) -> some View {
        let parts = Quotes.split(text)
        return HStack(spacing: 0) {
            Spacer(minLength: 40)
            VStack(alignment: .leading, spacing: 6) {
                if let quote = parts.quote { QuotedPassage(text: quote) }
                QuotableText(text: parts.question, bold: pending, color: pending ? Pal.accent : Pal.ink) { quote($0) }
            }
            .padding(.horizontal, 16).padding(.vertical, 12)
            .background(RoundedRectangle(cornerRadius: 12).fill(Pal.active))
        }
    }

    private func planInput(for p: String?) -> BrimPlan.Input {
        let memos = chat.references ? ai.memos(chat.space).filter(\.included).count : 0
        let history = chat.references && !ai.conversations.read(chat.space).history(for: chat.thread, replyTo: chat.reply?.id).isEmpty
        let picked = capture.selectedPage()
        let page = chat.scope == .selection ? picked ?? position + 1 : position + 1
        return BrimPlan.Input(scope: chat.scope, shareScreen: chat.shareScreen, shareNote: chat.shareNote, page: page,
                              visible: capture.visiblePositions().map { $0 + 1 }, hasSelection: picked != nil,
                              reference: reference?.label, pdfReceivable: p != ai.compatible,
                              pageCount: content?.pageCount ?? note.pages, attachments: chat.attachments.count, memos: memos, history: history)
    }

    private func plan(for p: String?) -> BrimPlan { BrimPlan.make(planInput(for: p)) }

    private var reference: AIImage? { BrimCarry.shown(from: chat.referenceNote, in: note.id) ? chat.visualReference : nil }

    private var quoted: String? { BrimCarry.shown(from: chat.quoteNote, in: note.id) ? chat.quote : nil }

    private func againPlan(_ turn: ChatTurn, for p: String) -> BrimAgain {
        var input = planInput(for: p)
        let source = turn.sourceNoteID ?? chat.space
        input.pdfReceivable = input.pdfReceivable && source == note.id
        input.history = chat.references && !ai.conversations.read(chat.space)
            .history(for: chat.thread, replyTo: turn.replyTo, revisionOf: turn.id).isEmpty
        return BrimAgain.make(input, original: turn.context)
    }

    private func suggestPlanInput() -> BrimPlan.Input {
        var input = planInput(for: chat.provider)
        input.pdfReceivable = false
        input.attachments = 0; input.memos = 0; input.history = false
        if !chat.shareScreen { input.reference = nil }
        return input
    }

    private struct Outgoing { let plan: BrimPlan; let image: AIImage?; let text: String? }

    private func outgoing(_ start: BrimPlan.Input, quiet: Bool = false) -> Outgoing {
        var input = start
        var plan = BrimPlan.make(input)
        var drawn = plan.picture.flatMap { picture($0) }
        if case .selection? = plan.picture, drawn == nil {
            input.hasSelection = false
            input.page = position + 1
            plan = BrimPlan.make(input)
            drawn = plan.picture.flatMap { picture($0) }
        }
        if plan.picture != nil, drawn == nil {
            if !quiet { overlays.notify(uiText("chat.cannot_capture_the_screen_only_text_will_be_sent")) }
            input.shareScreen = false
            input.reference = nil
            plan = BrimPlan.make(input)
        }
        var image: AIImage?
        if let kind = plan.picture, let drawn { image = AIImage(image: drawn, label: BrimPlan.label(kind)) }
        return Outgoing(plan: plan, image: image, text: plan.text.map(noteText))
    }

    private func picture(_ picture: BrimPlan.Picture, longest: CGFloat = 2048) -> CGImage? {
        switch picture {
        case .page(let n): capture.page(n - 1, longest: longest)
        case .selection: capture.selection?()
        case .screen: capture.snapshot(longest: longest)
        case .reference: reference?.image
        }
    }

    private func noteText(_ text: BrimPlan.Text) -> String {
        switch text {
        case .page(let n): describeNote([n])
        case .nameAndPage(let n): BrimPlan.nameAndPage(title: note.name, page: n)
        case .screen(let pages): describeNote(pages)
        }
    }

    private func basisWords(_ turn: ChatTurn) -> String? {
        guard let id = turn.id else { return nil }
        if let basis = ai.sentBasis[id] { return BrimWords.basis(basis) }
        guard turn.revisionOf == nil else { return nil }
        return BrimBasis.parse(context: turn.context).map(BrimWords.basis)
    }

    private var startScreen: some View {
        let plan = plan(for: chat.provider)
        let others = ai.conversations.records(in: note.id).filter { !$0.turns.isEmpty && $0.id != chat.thread }.count
        let connected = ai.providers.contains(where: ai.ready)
        let quick = ChatPanelModel.quick
        let asks = ChatPanelModel.startOrder.compactMap { id in quick.first { $0.id == id } }
        return VStack(alignment: .leading, spacing: 0) {
            BrimPageCard(picture: pageThumb, name: note.name,
                         pages: BrimWords.pages(capture.visiblePositions().map { $0 + 1 }, at: position + 1),
                         scope: uiText("함께 보낼 내용: %@", BrimWords.summary(plan))) { openCard(.context) }
                .padding(.top, 8)
            if !connected {
                VStack(alignment: .leading, spacing: 10) {
                    Text(uiText("브림을 쓰려면 AI 서비스를 먼저 연결해 주세요.")).font(.pen(13)).foregroundStyle(Pal.muted)
                        .fixedSize(horizontal: false, vertical: true)
                    ActionButton(label: uiText("연결하기"), kind: .primary) { overlays.openSettings(.ai) }
                }
                .padding(.top, 14)
            }
            if ai.suggestOn && (chat.suggesting || !chat.suggested.isEmpty || chat.suggestFailure != nil) {
                startSuggestions.padding(.top, 28)
            }
            Text(uiText("내 질문")).font(.pen(14, true)).foregroundStyle(Pal.ink).padding(.top, 28)
            FlowRows(spacing: 5, lineSpacing: 6) {
                ForEach(asks, id: \.id) { q in
                    BrimPill(label: q.label) { if heldQuick == q.id { heldQuick = nil } else { sendQuick(q) } }
                        .modifier(HoldToEdit(held: $heldQuick, id: q.id, prepare: { prepare(ChatPanelModel.prompt(of: q)) }) { editPrompt(q) })
                        .help(ownWording(q) ?? q.about)
                        .accessibilityLabel(q.label)
                        .accessibilityHint(ownWording(q) ?? q.about)
                }
                Button { askKeepingDraft(BrimCards.request) } label: {
                    Text(uiText("카드 만들기")).font(.pen(13, true)).foregroundStyle(Pal.brim)
                        .padding(.horizontal, 14).frame(height: 28)
                        .background(RoundedRectangle(cornerRadius: 8).fill(Pal.active))
                        .contentShape(RoundedRectangle(cornerRadius: 8))
                }
                .buttonStyle(PressStyle(radius: 8))
                .help(uiText("이 쪽으로 복습 카드를 만들어 달라고 물어요. 답 아래 카드 만들기로 노트에 넣어요."))
                Button { overlays.openSettings(.ai) } label: {
                    Text(uiText("브림 설정")).font(.pen(13, true)).foregroundStyle(Pal.ink)
                        .padding(.horizontal, 14).frame(height: 28).contentShape(Rectangle())
                }
                .buttonStyle(PressStyle(radius: 8))
            }
            .padding(.top, 12)
            Text(uiText("꾹 누르거나 오른쪽 클릭하면 보내는 문구를 고칠 수 있어요."))
                .font(.pen(12)).foregroundStyle(Pal.quiet).fixedSize(horizontal: false, vertical: true)
                .padding(.top, 10)
            if others > 0 {
                Button { openDrawer(.conversations) } label: {
                    HStack(spacing: 6) {
                        Icon(name: "ic_history", size: 16, tint: Pal.accent)
                        Text(uiText("이전 대화 %@개 보기", "\(others)")).font(.pen(13, true)).foregroundStyle(Pal.accent)
                    }
                    .padding(.horizontal, 8).frame(height: 32).contentShape(Rectangle())
                }
                .buttonStyle(PressStyle(radius: 8))
                .padding(.top, 14)
            }
        }
    }

    private var startSuggestions: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 6) {
                Text(uiText("필기에서 이어지는 질문")).font(.pen(14, true)).foregroundStyle(Pal.ink)
                Image(systemName: "info.circle").font(.system(size: 13)).foregroundStyle(Pal.quiet)
                    .help(suggestHelp).accessibilityLabel(suggestHelp)
                Spacer(minLength: 6)
                IconButton(icon: "ic_refresh_cw", help: uiText("추천 다시 받기"), tint: Pal.muted, box: 28, size: 14) { suggestAgain() }
                    .disabled(chat.suggesting)
            }
            if chat.suggesting {
                Text(uiText("화면을 보고 질문을 고르는 중")).font(.pen(13)).foregroundStyle(Pal.muted)
            } else if let failure = chat.suggestFailure {
                Text(uiText("추천 질문을 받지 못했어요: %@", failure)).font(.pen(13)).foregroundStyle(Pal.muted)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(Array(chat.suggested.enumerated()), id: \.offset) { index, question in
                        if index > 0 { Rectangle().fill(Pal.border.opacity(0.6)).frame(height: 1).padding(.horizontal, 14) }
                        HStack(alignment: .lastTextBaseline, spacing: 10) {
                            Text(question).font(.pen(14, true)).foregroundStyle(Pal.ink)
                                .fixedSize(horizontal: false, vertical: true)
                                .frame(maxWidth: .infinity, alignment: .leading)
                            Button { prepare(question) } label: {
                                Text(uiText("질문 쓰기")).font(.pen(12, true)).foregroundStyle(Pal.brim).contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                            .help(uiText("입력칸에 넣어 고친 뒤 보내요"))
                        }
                        .padding(.horizontal, 14).padding(.vertical, 12)
                        .contextMenu {
                            Button(uiText("바로 묻기")) { askSuggested(question) }
                            Button(uiText("입력칸에 넣기")) { prepare(question) }
                        }
                    }
                }
                .background(RoundedRectangle(cornerRadius: 10).fill(Pal.askFill))
            }
        }
    }

    private var suggestHelp: String {
        var parts = [BrimWords.summary(BrimPlan.make(suggestPlanInput()))]
        if quoted != nil { parts.append(uiText("인용한 글")) }
        if conversation?.history ?? true, !(conversation?.turns ?? []).isEmpty { parts.append(uiText("최근 질문")) }
        let receiver = ai.suggestReceiverName(panelProvider: chat.provider) ?? uiText("고른 AI")
        return uiText("질문 추천이 켜져 있으면 쪽을 넘기거나 답을 받을 때 보내기를 누르지 않아도 보내요. 보내는 것: %1$@. 받는 곳: %2$@. 입력칸 아래 추천 단추로 꺼요.",
                      parts.joined(separator: ", "), receiver)
    }

    private func turnFiles(_ files: [ChatTurnFile]) -> some View {
        TurnFiles(files: files, space: chat.space, conversations: ai.conversations, open: openTurnFile)
    }

    private func openTurnFile(_ file: ChatTurnFile, _ known: URL?) {
        let space = chat.space
        let conversations = ai.conversations
        Task {
            var found = known
            if found == nil { found = await conversations.fileURLs(space: space, files: [file])[file.file] }
            guard let local = found else {
                overlays.show(DialogSpec(title: file.name, message: uiText("이 첨부는 아직 이 Mac에 없어요. 동기화가 끝나면 열 수 있어요."),
                                         buttons: [DialogButton(label: uiText("range.close"), role: .cancel) {}]))
                return
            }
            func elsewhere() {
                Task {
                    guard let current = await conversations.fileURLs(space: space, files: [file])[file.file] else { return }
                    let copy = await Task.detached(priority: .userInitiated) { () -> URL? in
                        let manager = FileManager.default
                        let folder = OpenCopies.root.appending(path: file.file, directoryHint: .isDirectory)
                        ErrorLog.attempt("chat.file.open") { try manager.createDirectory(at: folder, withIntermediateDirectories: true) }
                        let copy = folder.appending(path: file.name.replacingOccurrences(of: "/", with: "-"))
                        ErrorLog.attempt("chat.file.open") { try manager.removeItem(at: copy) }
                        return ErrorLog.attempt("chat.file.open") { try manager.copyItem(at: current, to: copy) } ? copy : nil
                    }.value
                    NSWorkspace.shared.open(copy ?? current)
                }
            }
            guard file.kind == "picture" else { elsewhere(); return }
            guard let data = await Task.detached(operation: { try? Data(contentsOf: local) }).value else { return }
            let source = "data:image/jpeg;base64," + data.base64EncodedString()
            overlays.show(DialogSpec(title: file.name, width: 600, content: AnyView(AnswerPicture(source: source).frame(height: 460)),
                                     buttons: [DialogButton(label: uiText("다른 앱으로 열기"), run: elsewhere), DialogButton(label: uiText("range.close"), role: .cancel) {}]))
        }
    }

    private func showPicture(_ source: String, copy: @escaping () -> Void) {
        overlays.show(DialogSpec(title: uiText("chat.image"), width: 600, content: AnyView(AnswerPicture(source: source).frame(height: 460)),
                                 buttons: [DialogButton(label: uiText("answer.copy_image"), run: copy), DialogButton(label: uiText("range.close"), role: .cancel) {}]))
    }

    private var foot: some View {
        let goes = plan(for: chat.provider)
        let summary = BrimWords.summary(goes)
        let p = chat.provider
        let searchable = p.map { ai.ready($0) && ai.supportsSearch($0) } ?? false
        let ready = !chat.busy && !chat.draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        return VStack(alignment: .leading, spacing: 0) {
            if let reply = chat.reply {
                HStack(spacing: 6) {
                    Icon(name: "ic_message_square", size: 14, tint: Pal.accent)
                    Text(uiText("chat.follow_up") + reply.question).font(.pen(12)).foregroundStyle(Pal.ink)
                        .lineLimit(1).truncationMode(.tail)
                    Spacer(minLength: 6)
                    IconButton(icon: "ic_x", help: uiText("c.cancel"), tint: Pal.muted, box: 26, size: 14) { chat.reply = nil }
                }
                .padding(.leading, 10).padding(.trailing, 4).frame(height: 30)
                .background(RoundedRectangle(cornerRadius: 8).fill(Pal.active))
                .padding(.bottom, 6)
            }
            HStack(spacing: 6) {
                Text(uiText("함께 보낼 내용: %@", summary)).font(.pen(12, true)).foregroundStyle(Pal.muted)
                    .lineLimit(1).truncationMode(.tail)
                    .help(summary)
                Button { openCard(.context) } label: {
                    Text(uiText("바꾸기")).font(.pen(13, true)).foregroundStyle(Pal.accent)
                        .padding(.horizontal, 6).frame(height: 27).contentShape(Rectangle())
                }
                .buttonStyle(PressStyle(radius: 6))
                .help(uiText("이번 질문에 보낼 맥락 바꾸기"))
                .accessibilityLabel(uiText("함께 보낼 내용 바꾸기"))
                Spacer(minLength: 0)
            }
            VStack(spacing: 0) {
                if let quote = quoted { quoteStrip(quote) }
                ComposeField(text: $chat.draft, placeholder: BrimWords.placeholder(goes), enabled: !chat.busy,
                             focusTick: chat.focusTick, height: $composeHeight) { submit() }
                    .frame(height: composeHeight)
                    .padding(.vertical, 6)
            }
            .background(RoundedRectangle(cornerRadius: 12).fill(Pal.paper))
            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Pal.border, lineWidth: 1))
            .padding(.top, 6)
            composeBar(searchable: searchable, ready: ready).padding(.top, 8)
        }
        .padding(.horizontal, 10).padding(.top, 10).padding(.bottom, 10)
        .background(Pal.bg)
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { footHeight = $0 }
    }

    private func composeBar(searchable: Bool, ready: Bool) -> some View {
        ViewThatFits(in: .horizontal) {
            composeRow(searchable: searchable, ready: ready, chipIcon: true, gap: 4, box: 36)
            composeRow(searchable: searchable, ready: ready, chipIcon: false, gap: 4, box: 36)
            composeRow(searchable: searchable, ready: ready, chipIcon: false, gap: 0, box: 32)
        }
    }

    private func composeRow(searchable: Bool, ready: Bool, chipIcon: Bool, gap: CGFloat, box: CGFloat) -> some View {
        HStack(spacing: gap) {
            tool(chat.attachments.isEmpty ? "" : "\(chat.attachments.count)", icon: "ic_paperclip", on: !chat.attachments.isEmpty, box: box,
                 help: uiText("사진이나 파일(PDF, 텍스트)을 이 질문에 붙이기"),
                 spoken: chat.attachments.isEmpty ? uiText("첨부") : uiText("첨부 %@개", "\(chat.attachments.count)")) { pickAttachments() }
            tool("", icon: "ic_message_square", on: card == .quick, box: box,
                 help: uiText("질문") + ": " + ChatPanelModel.quick.map(\.label).joined(separator: ", "), spoken: uiText("질문")) {
                if card == .quick { card = nil } else { openCard(.quick) }
            }
            tool("", icon: "ic_globe", on: chat.web && searchable, enabled: searchable, box: box,
                 help: searchable ? uiText("답할 때 웹 검색 켜고 끄기") : uiText("이 모델은 웹 검색을 하지 않아요"), spoken: uiText("웹")) {
                chat.web.toggle()
            }
            tool("", icon: "ic_sparkles", on: ai.suggestOn, box: box,
                 help: ai.suggestOn ? uiText("질문 추천 끄기") : uiText("질문 추천 켜기: 쪽을 넘기면 화면을 AI에 보내 물어볼 만한 질문을 띄워요"),
                 spoken: uiText("질문 추천")) { turnSuggest() }
            modelChip(icon: chipIcon).padding(.leading, 2).layoutPriority(1)
            Spacer(minLength: 0)
            if chat.busy {
                Button { chat.task?.cancel() } label: {
                    RoundedRectangle(cornerRadius: 2.5).fill(Pal.ink).frame(width: 11, height: 11)
                        .frame(width: 34, height: 34)
                        .background(Circle().fill(Pal.neutral))
                        .contentShape(Circle())
                }
                .buttonStyle(PressStyle(radius: 17))
                .keyboardShortcut(".", modifiers: .command)
                .help(uiText("답 멈추기 (⌘.)"))
                .accessibilityLabel(uiText("chat.stop"))
            } else {
                Button { submit() } label: {
                    Icon(name: "ic_arrow_up", size: 20, tint: ready ? .white : Pal.quiet)
                        .frame(width: 34, height: 34)
                        .background(Circle().fill(ready ? Pal.action : Pal.neutral.opacity(0.7)))
                        .contentShape(Circle())
                }
                .buttonStyle(PressStyle(radius: 17))
                .help(uiText("chat.send"))
                .accessibilityLabel(uiText("chat.send.chat"))
            }
        }
    }

    private func turnSuggest() {
        ai.suggestOn.toggle()
        if ai.suggestOn { Task { await suggest(force: false) } }
    }

    private func quoteStrip(_ quote: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Text(quote).font(.pen(12.5)).foregroundStyle(Pal.muted).lineLimit(2).truncationMode(.tail)
                .lineSpacing(1)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.leading, 11)
                .overlay(alignment: .leading) {
                    RoundedRectangle(cornerRadius: 1.5).fill(Pal.accent).frame(width: 3).padding(.vertical, 2)
                }
                .help(quote.count > 600 ? String(quote.prefix(600)) + "\n…" : quote)
            IconButton(icon: "ic_x", help: uiText("인용 빼기"), tint: Pal.muted, box: 24, size: 13) {
                chat.quote = nil
                chat.focusTick += 1
            }
        }
        .padding(.leading, 12).padding(.trailing, 6).padding(.top, 8).padding(.bottom, 2)
        .accessibilityElement(children: .contain)
        .accessibilityLabel(uiText("인용한 글: %@", quote))
    }

    private var showsSuggestions: Bool {
        ai.suggestOn && (chat.suggesting || !chat.suggested.isEmpty || chat.suggestFailure != nil)
    }

    private var suggestTrigger: String {
        [suggestScreen, ai.suggestOn ? "on" : "off", chat.busy || chat.asking ? "busy" : ""].joined(separator: "|")
    }

    private var suggestScreen: String {
        [chat.space, chat.thread, "\(position)", "\(quoted?.hashValue ?? 0)", "\(conversation?.turns.count ?? 0)",
         chat.scope.rawValue, "\(chat.shareScreen)\(chat.shareNote)\(capture.selectedPage() ?? 0)\(reference?.label ?? "")"]
            .joined(separator: "|")
    }

    private func suggestSoon() async {
        guard ai.suggestOn else {
            chat.suggestToken += 1
            chat.suggested = []; chat.suggestFailure = nil; chat.suggestKey = nil; chat.suggesting = false
            return
        }
        guard !chat.busy, !chat.asking, chat.suggestKey != suggestScreen else { return }
        try? await Task.sleep(for: .milliseconds(1200))
        guard !Task.isCancelled else { return }
        await suggest(force: false)
    }

    private func suggest(force: Bool) async {
        guard ai.suggestOn, !chat.busy, !chat.asking else { return }
        if case .waiting = ai.suggestReceiver(panelProvider: chat.provider) { quietSuggestions(); return }
        let key = suggestScreen
        if !force && key == chat.suggestKey { return }
        let out = outgoing(suggestPlanInput(), quiet: true)
        let picture = out.image?.image
        let recent = (conversation?.turns ?? []).suffix(3).map { Quotes.question($0.question) }
        guard let send = BrimSuggest.outgoing(history: conversation?.history ?? true, picture: picture != nil, text: out.text,
                                              quote: quoted, recent: recent) else { quietSuggestions(); return }
        chat.suggestToken += 1
        let token = chat.suggestToken
        chat.suggestKey = key; chat.suggesting = true; chat.suggestFailure = nil
        do {
            let questions = try await ai.suggest(panelProvider: chat.provider, picture: picture, text: send.text, quote: send.quote,
                                                 recent: send.recent)
            guard token == chat.suggestToken else { return }
            chat.suggested = questions; chat.suggesting = false
        } catch {
            guard token == chat.suggestToken else { return }
            chat.suggesting = false; chat.suggestKey = nil
            if !(error is CancellationError) { chat.suggestFailure = AIModel.message(error, fallback: uiText("추천 질문을 받지 못했어요.")) }
        }
    }

    private func quietSuggestions() {
        chat.suggestToken += 1
        chat.suggested = []; chat.suggestFailure = nil; chat.suggestKey = nil; chat.suggesting = false
    }

    private func suggestAgain() { Task { await suggest(force: true) } }

    private func askSuggested(_ question: String) { askKeepingDraft(question) }

    private func askKeepingDraft(_ question: String) {
        guard !chat.busy, !chat.asking else { overlays.notify(uiText("앞 질문의 답을 기다리는 중이에요.")); return }
        let typed = chat.draft
        ask(question)
        if chat.busy, !typed.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { chat.draft = typed }
    }

    private var suggestStrip: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                Icon(name: "ic_sparkles", size: 15, tint: Pal.accent).padding(.trailing, 2).accessibilityHidden(true)
                if chat.suggesting {
                    Text(uiText("화면을 보고 질문을 고르는 중")).font(.pen(12.5)).foregroundStyle(Pal.muted)
                } else if let failure = chat.suggestFailure {
                    SuggestChip(text: String(uiText("추천 질문을 받지 못했어요: %@", failure).prefix(90)), color: Pal.muted,
                                spoken: uiText("추천 다시 받기"), held: $heldQuick, send: suggestAgain, prepare: nil)
                } else {
                    ForEach(chat.suggested, id: \.self) { question in
                        SuggestChip(text: question, color: Pal.ink, spoken: uiText("%@ 바로 묻기", question), held: $heldQuick,
                                    send: { askSuggested(question) }, prepare: { prepare(question) })
                    }
                    IconButton(icon: "ic_refresh_cw", help: uiText("추천 다시 받기"), tint: Pal.muted, box: 28, size: 14) { suggestAgain() }
                }
            }
            .padding(.horizontal, 10).padding(.vertical, 8)
        }
        .fixedSize(horizontal: false, vertical: true)
        .background(Pal.paper)
        .accessibilityElement(children: .contain)
        .accessibilityLabel(uiText("이 화면에서 물어볼 만한 것"))
    }

    func quote(_ text: String) {
        let passage = Quotes.clean(text)
        guard !passage.isEmpty else { return }
        chat.quote = passage
        chat.quoteNote = nil
        chat.focusTick += 1
    }

    private func tool(_ label: String, icon: String?, on: Bool, enabled: Bool = true, box: CGFloat = 36, help: String, spoken: String? = nil,
                      action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 4) {
                if let icon { Icon(name: icon, size: 16, tint: on ? Pal.accent : Pal.muted) }
                if !label.isEmpty { Text(label).font(.pen(12, on)).foregroundStyle(on ? Pal.accent : Pal.muted).lineLimit(1) }
            }
            .padding(.horizontal, label.isEmpty ? 0 : 8).frame(minWidth: box, minHeight: 36, maxHeight: 36)
            .background(RoundedRectangle(cornerRadius: 12).fill(on ? Pal.active : .clear))
            .contentShape(Rectangle())
            .fixedSize()
        }
        .buttonStyle(PressStyle(radius: 12))
        .disabled(!enabled || chat.busy).opacity(enabled ? 1 : 0.4)
        .help(help)
        .accessibilityLabel(spoken ?? label)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    private func modelChip(icon: Bool) -> some View {
        let words = chipWords
        let on = card == .models
        return Button { if on { dismissCard() } else { openCard(.models) } } label: {
            HStack(spacing: 4) {
                if needsSignIn { Circle().fill(Pal.warn).frame(width: 7, height: 7) }
                if icon { Icon(name: "ic_cpu", size: 14, tint: Pal.brim) }
                Text(words).font(.pen(12, true)).foregroundStyle(Pal.brim)
                    .lineLimit(1).truncationMode(.tail).layoutPriority(1)
                Icon(name: "ic_chevron_down", size: 13, tint: Pal.brim)
            }
            .padding(.horizontal, 6).frame(height: 30)
            .background(RoundedRectangle(cornerRadius: 8).fill(on ? Pal.active : .clear))
            .contentShape(Rectangle())
        }
        .buttonStyle(PressStyle(radius: 8))
        .disabled(chat.asking)
        .help(providerTitle)
        .accessibilityLabel(uiText("모델 %@. 눌러서 AI와 모델, 추론 바꾸기", words) + (needsSignIn ? ", " + uiText("연결 확인 필요") : ""))
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    private func openCard(_ which: PanelCard) {
        guard !chat.asking, which == .models || which == .usage || which == .cost || !chat.busy else { return }
        if which == .context { thumb = plan(for: chat.provider).picture.flatMap { picture($0, longest: 300) } }
        heldQuick = nil
        withAnimation(Motion.easeOut) { card = which }
    }

    @ViewBuilder private var cardLayer: some View {
        if let card {
            ZStack(alignment: .bottomLeading) {
                Color.black.opacity(0.001)
                    .contentShape(Rectangle())
                    .onTapGesture { dismissCard() }
                Group {
                    switch card {
                    case .context:
                        payloadCard.padding(.bottom, max(footHeight - 8, 0))
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom)
                    case .quick: quickCard.padding(.leading, 18).padding(.bottom, 48)
                    case .usage, .cost:
                        cardStyle(usageCard(cost: card == .cost))
                            .frame(width: min(340, max(panelWidth - 16, 0)))
                            .padding(.trailing, 8).padding(.top, 53 + 1 + 2)
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
                    case .models:
                        cardStyle(ModelPicker(chat: chat, manage: {
                            dismissCard()
                            overlays.openSettings(.ai)
                        }))
                        .frame(maxHeight: min(560, max(240, panelHeight - footHeight - (53 + 1 + 12) + 10 - 6)), alignment: .bottom)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.horizontal, 20).padding(.bottom, max(footHeight - 4, 0))
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom)
                    }
                }
                .transition(.opacity.combined(with: .offset(y: card == .usage || card == .cost ? -4 : 4)))
            }
            .escCloses("brim-card") { dismissCard() }
        }
    }

    private func dismissCard() { withAnimation(Motion.easeOut) { card = nil }; thumb = nil }

    private func openDrawer(_ tab: DrawerTab) {
        guard !chat.asking else { return }
        card = nil
        withAnimation(Motion.settle) { drawer = tab }
    }

    private func closeDrawer() {
        withAnimation(Motion.settle) { drawer = nil }
        chat.focusTick += 1
    }

    private var needsSignIn: Bool { chat.provider.map(ai.needsSignInAgain) ?? false }

    private var signInBanner: some View {
        HStack(spacing: 10) {
            Text(uiText("ChatGPT 로그인이 만료됐어요. 다시 로그인해 주세요.")).font(.pen(13)).foregroundStyle(Pal.ink)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 6)
            PenButton(label: uiText("chat.signin_settings"), style: .outline, size: 12, height: 30) { overlays.openSettings(.ai) }
        }
        .padding(.horizontal, 12).padding(.vertical, 9)
        .background(RoundedRectangle(cornerRadius: 10).fill(Pal.warnBg))
        .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(Pal.warnBorder, lineWidth: 1))
    }

    private func cardStyle<V: View>(_ content: V) -> some View {
        content
            .background(RoundedRectangle(cornerRadius: 16).fill(Pal.paper))
            .clipShape(RoundedRectangle(cornerRadius: 16))
            .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(Pal.border, lineWidth: 1))
            .shadow(color: .black.opacity(0.14), radius: 16, y: 6)
    }

    private var payloadCard: some View {
        let plan = plan(for: chat.provider)
        let page = position + 1
        let pickedPage = capture.selectedPage(), picked = pickedPage != nil
        let receivable = chat.provider != ai.compatible
        let pages = content?.pageCount ?? note.pages
        return PopCard(title: uiText("함께 보낼 내용"), width: max(0, min(468, panelWidth - 24)), done: { dismissCard() }) {
            VStack(alignment: .leading, spacing: 8) {
                Text(uiText("이번 질문과 함께 가는 것: %@", BrimWords.summary(plan))).font(.pen(13)).foregroundStyle(Pal.muted)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.bottom, 4)
                BrimScopeRow(title: uiText("현재 쪽"), detail: uiText("%@쪽", "\(page)"), chosen: chat.scope == .page) { pickScope(.page) }
                BrimScopeRow(title: uiText("선택 영역"), detail: picked ? uiText("%@쪽에서 고른 부분", "\(pickedPage ?? page)") : uiText("선택된 부분 없음"),
                             chosen: chat.scope == .selection, dim: !picked, enabled: picked || chat.scope == .selection,
                             reason: chat.scope == .selection && !picked ? uiText("고른 것이 없어 현재 쪽만 보내요.") : nil) { pickScope(.selection) }
                BrimScopeRow(title: uiText("노트 전체"), detail: uiText("%@쪽", "\(pages)"), chosen: chat.scope == .note, dim: !receivable,
                             reason: receivable ? nil : uiText("이 서비스는 노트 PDF를 받지 않아 보이는 화면만 보내요.")) { pickScope(.note) }
                Button { withAnimation(Motion.easeOut) { chat.payloadMore.toggle() } } label: {
                    HStack(spacing: 6) {
                        Text(uiText("editor.more")).font(.pen(13, true)).foregroundStyle(Pal.accent)
                        Icon(name: chat.payloadMore ? "ic_chevron_up" : "ic_chevron_down", size: 14, tint: Pal.accent)
                    }
                    .frame(height: 30).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(chat.payloadMore ? .isSelected : [])
                if chat.payloadMore {
                    ScrollView {
                        payloadMore(plan).padding(.trailing, 4)
                    }
                    .frame(maxHeight: max(160, panelHeight - footHeight - 330))
                    .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
    }

    private func pickScope(_ scope: BrimScope) {
        chat.scope = scope
        thumb = plan(for: chat.provider).picture.flatMap { picture($0, longest: 300) }
    }

    private func payloadMore(_ plan: BrimPlan) -> some View {
        let memos = ai.memos(chat.space)
        let picked = memos.filter(\.included).count
        let page = position + 1
        let screenAbout = switch plan.used {
        case .page: uiText("%@쪽 전체 그림 (필기 포함)", "\(page)")
        case .selection: uiText("올가미로 고른 부분의 그림")
        case .note: uiText("지금 보고 있는 화면 그림 (필기 포함)")
        }
        let folder = !note.folder.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let noteAbout = switch plan.used {
        case .page: folder ? uiText("노트 이름, 폴더 이름, 쪽 수와 %@쪽 글상자 글", "\(page)") : uiText("노트 이름, 쪽 수와 %@쪽 글상자 글", "\(page)")
        case .selection: uiText("노트 이름과 쪽 번호만")
        case .note: folder ? uiText("노트 이름, 폴더 이름, 쪽 수, 보는 쪽 번호와 글상자 글") : uiText("노트 이름, 쪽 수, 보는 쪽 번호와 글상자 글")
        }
        return VStack(alignment: .leading, spacing: 0) {
            if let reference {
                contextRow(reference.label, uiText("페이지에서 고른 그림이 범위의 그림 대신 가요. 끄면 범위의 그림으로 돌아가요."),
                           on: Binding(get: { true }, set: { if !$0 { chat.visualReference = nil; pickScope(chat.scope) } }),
                           picture: thumb)
            } else {
                contextRow(uiText("그림"), screenAbout, on: $chat.shareScreen, picture: chat.shareScreen ? thumb : nil)
            }
            contextRow(uiText("노트 정보"), noteAbout, on: $chat.shareNote)
            ForEach(chat.attachments) { item in
                contextRow(item.name, UsageWords.attachAbout(item.kind),
                           on: Binding(get: { true }, set: { if !$0 { chat.attachments.removeAll { $0.id == item.id } } }))
            }
            if !memos.isEmpty {
                contextRow(uiText("이 노트 메모 (%1$@/%2$@개 선택)", "\(picked)", "\(memos.count)"), uiText("체크한 메모만 질문에 참고 자료로 함께 가요"), on: nil)
                VStack(alignment: .leading, spacing: 2) {
                    ForEach(memos) { memo in
                        Toggle(isOn: Binding(get: { memo.included }, set: { ai.includeMemo(chat.space, memo.id, $0) })) {
                            Text(memo.text).font(.pen(13)).foregroundStyle(Pal.ink).lineLimit(2)
                        }
                        .toggleStyle(.checkbox)
                        .frame(maxWidth: .infinity, minHeight: 28, alignment: .leading)
                    }
                }
                .padding(.horizontal, 10).padding(.vertical, 6)
                .background(RoundedRectangle(cornerRadius: 10).fill(Pal.bg))
                .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(Pal.border, lineWidth: 1))
                .padding(.bottom, 6)
            }
            contextRow(uiText("이전 대화 이어서 보내기"), uiText("지금 대화의 앞 질문과 답을 문맥으로 함께 보내요"),
                       on: Binding(get: { conversation?.history ?? true },
                                   set: { try? ai.conversations.setHistory($0, for: chat.thread, in: chat.space) }))
            Text(ai.suggestOn ? uiText("질문 추천이 켜져 있어 쪽을 넘길 때도 같은 범위의 그림과 글이 가요. 입력칸 아래 추천 단추로 꺼요.")
                              : uiText("질문할 때만 고른 항목이 브림으로 가요."))
                .font(.pen(12)).foregroundStyle(Pal.quiet).fixedSize(horizontal: false, vertical: true)
                .padding(.top, 8)
        }
    }

    private func contextRow(_ name: String, _ about: String, on: Binding<Bool>?, picture: CGImage? = nil) -> some View {
        HStack(spacing: 12) {
            if let picture {
                Image(decorative: picture, scale: 1).resizable().interpolation(.medium).aspectRatio(contentMode: .fill)
                    .frame(width: 44, height: 32).clipShape(RoundedRectangle(cornerRadius: 6))
                    .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(Pal.border, lineWidth: 1))
            }
            VStack(alignment: .leading, spacing: 3) {
                Text(name).font(.pen(13.5, true)).foregroundStyle(Pal.ink)
                Text(about).font(.pen(12)).foregroundStyle(Pal.quiet).fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 8)
            if let on {
                Toggle("", isOn: on).toggleStyle(.switch).labelsHidden().controlSize(.small).tint(Pal.accent)
                    .accessibilityLabel(name)
            }
        }
        .padding(.vertical, 9)
        .contentShape(Rectangle())
        .onTapGesture { on?.wrappedValue.toggle() }
    }

    private var quickCard: some View {
        cardStyle(VStack(alignment: .leading, spacing: 0) {
            ForEach(ChatPanelModel.quick, id: \.id) { q in
                HStack(spacing: 2) {
                    Button { if heldQuick == q.id { heldQuick = nil } else { dismissCard(); sendQuick(q) } } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(q.label).font(.pen(13.5, true)).foregroundStyle(Pal.ink)
                            Text(ownWording(q) ?? q.about).font(.pen(12)).foregroundStyle(Pal.quiet).lineLimit(2)
                        }
                        .padding(.horizontal, 12).padding(.vertical, 6)
                        .frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                    }
                    .buttonStyle(RowStyle(radius: 8))
                    .modifier(HoldToEdit(held: $heldQuick, id: q.id) { dismissCard(); editPrompt(q) })
                    .accessibilityLabel("\(q.label): \(ownWording(q) ?? q.about)")
                    IconButton(icon: "ic_pencil", help: uiText("%@ 문구를 입력칸에 넣기", q.label), tint: Pal.muted, box: 32, size: 16) {
                        dismissCard(); prepare(ChatPanelModel.prompt(of: q))
                    }
                }
            }
            Text(uiText("꾹 누르거나 오른쪽 클릭하면 보내는 문구를 고칠 수 있어요."))
                .font(.pen(12)).foregroundStyle(Pal.quiet)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 12).padding(.top, 4).padding(.bottom, 2)
        }
        .padding(6)
        .frame(width: 264))
    }

    private func newChat() {
        guard !chat.asking else { return }
        if chat.space == note.id, conversation?.turns.isEmpty ?? false { chat.focusTick += 1; return }
        do {
            let thread = try ai.conversations.new(in: note.id)
            try ai.conversations.activate(thread, in: note.id)
            let panel = ai.panel(note.id, in: panelWindow)
            panel.open = true
            panel.focusTick += 1
        } catch {
            overlays.notify(AIModel.message(error, fallback: uiText("새 대화를 만들지 못했어요.")))
        }
    }

    private func answerActions(_ turn: ChatTurn) -> some View {
        let source = turn.sourceNoteID ?? chat.space
        let sourceName = source == note.id ? nil : model.notes.first { $0.id == source }?.name
        let line = answerLine(turn, note: sourceName, order: source == note.id ? content?.order : nil)
        let rowID = turn.id ?? ""
        return VStack(alignment: .leading, spacing: 10) {
            if !turn.answer.isEmpty {
                HStack(spacing: 8) {
                    ActionButton(label: uiText("노트에 넣기"), kind: .primary, height: 38,
                                 help: uiText("이 답을 질문한 쪽에 메모지로 넣어요")) { putInNote(turn) }
                    ActionButton(label: uiText("카드 만들기"), height: 38,
                                 help: uiText("이 답으로 복습 카드를 만들어 노트에 넣어요")) { makeCards(turn) }
                }
                .padding(.top, 12)
            }
            answerIcons(turn, rowID: rowID, source: source, line: line)
        }
    }

    private func answerIcons(_ turn: ChatTurn, rowID: String, source: String, line: (shown: String, full: String)) -> some View {
        let answered = !turn.answer.isEmpty
        return HStack(spacing: 0) {
            if answered {
                IconButton(icon: "ic_copy", help: uiText("chat.copy"), tint: Pal.muted, box: 30, size: 16) { copy(turn.answer) }
                IconButton(icon: "ic_sticky_note", help: uiText("chat.memo"), tint: Pal.muted, box: 30, size: 16) { memo(from: turn) }
            }
            IconButton(icon: "ic_refresh_cw", help: uiText("다시 묻기"), selected: againTurn == rowID, tint: Pal.muted, box: 30, size: 16) {
                guard !chat.busy, !chat.asking else { overlays.notify(uiText("앞 질문의 답을 기다리는 중이에요.")); return }
                againTurn = rowID
            }
            .popover(isPresented: Binding(get: { againTurn == rowID && !rowID.isEmpty }, set: { if !$0 { againTurn = nil } }), arrowEdge: .top) {
                againCard(turn).popoverPaper()
            }
            if answered {
                IconButton(icon: "ic_message_square", help: uiText("chat.reply"), selected: chat.reply?.id == turn.id, tint: Pal.muted, box: 30, size: 16) {
                    chat.reply = turn
                    chat.focusTick += 1
                }
                .disabled(chat.busy || turn.id == nil)
            }
            if let slot = turn.pageSlot {
                IconButton(icon: "ic_locate_fixed", help: uiText("chat.original_page"), tint: Pal.muted, box: 30, size: 16) {
                    goToPage(of: source, slot: slot)
                }
            }
            Spacer(minLength: 8)
            if !line.shown.isEmpty {
                Text(line.shown).font(.pen(12)).foregroundStyle(Pal.quiet).lineLimit(1).truncationMode(.tail)
                    .help(line.full)
            }
        }
        .padding(.leading, -6).padding(.trailing, 12)
    }

    private func goToPage(of source: String, slot: Int) {
        guard let target = model.notes.first(where: { $0.id == source }) else {
            overlays.notify(uiText("chat.cannot_find_the_original_note")); return
        }
        let destination = ai.panel(source, in: NoteWindows.showing(source, from: panelWindow, open: model.openNotes))
        destination.sourcePage = .init(note: source, slot: slot)
        if target.id != note.id { destination.open = true; openRecordNote(target) }
    }

    private func copy(_ markdown: String) {
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(Self.plain(markdown), forType: .string)
        overlays.notify(uiText("답을 복사했어요."))
    }

    private func insertSlot(_ turn: ChatTurn) -> Int? {
        (turn.sourceNoteID ?? chat.space) == note.id ? turn.pageSlot : nil
    }

    private func putInNote(_ turn: ChatTurn, text: String? = nil) {
        if let page = insertAnswer(turn.id, text ?? Self.plain(turn.answer), insertSlot(turn)) {
            overlays.notify(uiText("%@쪽에 넣었어요.", "\(page)"))
        } else {
            overlays.notify(uiText("노트에 넣지 못했어요."))
        }
    }

    private func makeCards(_ turn: ChatTurn) {
        let plain = Self.plain(turn.answer)
        ReviewCards.make(pairs: BrimCards.pairs(in: turn.answer),
                         front: Quotes.question(turn.question), back: BrimCards.back(from: plain),
                         slot: insertSlot(turn), note: note, editor: capture.editor, current: { [capture] in capture.editor },
                         library: model.library, overlays: overlays)
    }

    private func memo(from turn: ChatTurn) {
        let box = TextBox(text: Self.plain(turn.answer))
        let space = chat.space
        overlays.show(DialogSpec(title: uiText("chat.memo"),
                                 message: uiText("넣지 않을 부분은 지우고 넣어요. 노트에 넣으면 질문한 쪽에 메모지로 붙고, 대화 메모는 다음 질문에 참고 자료로 함께 가요."),
                                 width: 600, content: AnyView(TextBoxField(box: box, lines: 4...14)), buttons: [
            DialogButton(label: uiText("c.cancel"), role: .cancel) {},
            DialogButton(label: uiText("대화 메모로 저장"), keepOpen: true) {
                let text = box.text.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !text.isEmpty else { box.error = uiText("넣을 글이 없어요."); return }
                do {
                    try ai.addMemo(space, text)
                    overlays.dialog = nil
                    overlays.notify(uiText("대화 메모에 넣었어요."))
                } catch {
                    overlays.notify(AIModel.message(error, fallback: uiText("chat.cannot_save")))
                }
            },
            DialogButton(label: uiText("노트에 넣기"), role: .primary, keepOpen: true) {
                let text = box.text.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !text.isEmpty else { box.error = uiText("넣을 글이 없어요."); return }
                overlays.dialog = nil
                putInNote(turn, text: text)
            },
        ]))
    }

    private func againCard(_ turn: ChatTurn) -> some View {
        let now = chat.provider.flatMap { ai.ready($0) ? $0 : nil }
        let levels = now.map { p in ai.efforts(p).filter { $0 != "auto" } } ?? []
        let at = now.flatMap { p -> Int? in
            let current = ai.effort(p)
            let level = current == "auto" ? ai.metadata(p)?.defaultEffort : current
            return level.flatMap { levels.firstIndex(of: $0) }
        }
        let higher = at.flatMap { levels.indices.contains($0 + 1) ? levels[$0 + 1] : nil }
        let others = ai.providers.filter { ai.ready($0) && $0 != now }
        return VStack(alignment: .leading, spacing: 0) {
            Text(uiText("다시 묻기")).font(.pen(12, true)).foregroundStyle(Pal.muted).padding(.horizontal, 16).padding(.vertical, 4)
            if let now {
                let sends = againSends(turn, now)
                againEntry("ic_refresh_cw", uiText("같은 모델로 다시 묻기"), ai.answerer(now), sends: sends) { again(turn, now) }
                if let higher {
                    let level = AIModel.effortName(higher)
                    againEntry("ic_settings2", uiText("추론 강도 높여서 다시 묻기"), uiText("%@ 다시 계산", Self.korean ? Self.toward(level) : level),
                               sends: sends) {
                        ai.chooseEffort(now, higher)
                        again(turn, now)
                    }
                }
            }
            if !others.isEmpty {
                DottedRule().padding(.horizontal, 16).padding(.vertical, 6)
                Text(uiText("다른 연결한 모델로 다시")).font(.pen(12, true)).foregroundStyle(Pal.muted).padding(.horizontal, 16).padding(.vertical, 4)
                ForEach(others, id: \.self) { p in
                    againEntry(nil, ai.answerer(p), ai.model(p).isEmpty ? uiText("모델을 먼저 골라요") : nil,
                               sends: ai.model(p).isEmpty ? nil : againSends(turn, p)) { again(turn, p) }
                }
            }
            if now == nil && others.isEmpty {
                Text(uiText("연결한 AI가 없어요.")).font(.pen(13)).foregroundStyle(Pal.muted).padding(.horizontal, 16).padding(.vertical, 8)
            }
        }
        .padding(.vertical, 8)
        .frame(width: 280, alignment: .leading)
        .background(Pal.paper)
    }

    private func againSends(_ turn: ChatTurn, _ p: String) -> String {
        uiText("함께 보낼 내용: %@", BrimWords.summary(againPlan(turn, for: p).plan))
    }

    private func againEntry(_ icon: String?, _ title: String, _ about: String?, sends: String? = nil, run: @escaping () -> Void) -> some View {
        Button(action: run) {
            HStack(spacing: 10) {
                if let icon { Icon(name: icon, size: 16, tint: Pal.muted) }
                VStack(alignment: .leading, spacing: 1) {
                    Text(title).font(.pen(13.5)).foregroundStyle(Pal.ink).lineLimit(1).truncationMode(.tail)
                    if let about { Text(about).font(.pen(12)).foregroundStyle(Pal.quiet).lineLimit(1).truncationMode(.tail) }
                    if let sends { Text(sends).font(.pen(12)).foregroundStyle(Pal.quiet).lineLimit(2).truncationMode(.tail).help(sends) }
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 16).padding(.vertical, 7)
            .frame(minHeight: 40).contentShape(Rectangle())
        }
        .buttonStyle(RowStyle(radius: 0))
        .accessibilityLabel([title, about, sends].compactMap { $0 }.joined(separator: ", "))
    }

    private func again(_ turn: ChatTurn, _ p: String) {
        againTurn = nil
        guard !chat.busy, !chat.asking else { overlays.notify(uiText("앞 질문의 답을 기다리는 중이에요.")); return }
        deliver(p, turn.question, revision: turn)
    }

    private static var korean: Bool { InterfaceLanguage.shared.locale.language.languageCode?.identifier == "ko" }

    static func toward(_ word: String) -> String {
        guard let last = word.unicodeScalars.last, (0xAC00...0xD7A3).contains(last.value) else { return word + "으로" }
        let tail = (last.value - 0xAC00) % 28
        return word + (tail == 0 || tail == 8 ? "로" : "으로")
    }

    static func plain(_ markdown: String) -> String {
        func sub(_ text: String, _ pattern: String, _ with: String) -> String {
            text.replacingOccurrences(of: pattern, with: with, options: .regularExpression)
        }
        let lines = markdown.components(separatedBy: "\n").filter { line in
            let t = line.trimmingCharacters(in: .whitespaces)
            return t.range(of: #"^([-*_]\s*){3,}$"#, options: .regularExpression) == nil && !t.hasPrefix("```")
        }.map { line -> String in
            var l = sub(line, #"^\s{0,3}#{1,6}\s+"#, "")
            l = sub(l, #"^(\s*)[-*+]\s+"#, "$1• ")
            l = sub(l, #"^\s*>\s?"#, "")
            l = sub(l, #"\*\*(.+?)\*\*"#, "$1")
            l = sub(l, #"__(.+?)__"#, "$1")
            return l.replacingOccurrences(of: "`", with: "")
        }
        return sub(lines.joined(separator: "\n"), #"\n{3,}"#, "\n\n").trimmingCharacters(in: .whitespacesAndNewlines)
    }

    func ask(_ question: String) {
        chat.draft = question
        submit()
    }

    private func sendQuick(_ q: ChatPanelModel.Quick) {
        guard !chat.busy else { return }
        ask(ChatPanelModel.prompt(of: q))
    }

    private func ownWording(_ q: ChatPanelModel.Quick) -> String? {
        _ = wordingTick
        return AIEnvironment.defaults.string(forKey: ChatPanelModel.wordingKey(q.id))
    }

    private func prepare(_ question: String) {
        let typed = chat.draft.trimmingCharacters(in: .whitespacesAndNewlines)
        chat.draft = typed.isEmpty ? question : typed + "\n" + question
        chat.focusTick += 1
    }

    private func editPrompt(_ q: ChatPanelModel.Quick) {
        let key = ChatPanelModel.wordingKey(q.id)
        let box = TextBox(text: ChatPanelModel.prompt(of: q))
        var buttons: [DialogButton] = []
        if AIEnvironment.defaults.string(forKey: key) != nil {
            buttons.append(DialogButton(label: uiText("기본값")) {
                heldQuick = nil
                AIEnvironment.defaults.removeObject(forKey: key)
                wordingTick += 1
                overlays.notify(uiText("기본 문구로 되돌렸어요."))
            })
        }
        buttons.append(DialogButton(label: uiText("c.cancel"), role: .cancel) {})
        buttons.append(DialogButton(label: uiText("c.save"), role: .primary, keepOpen: true) {
            heldQuick = nil
            let value = box.text.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !value.isEmpty else { box.error = uiText("chat.enter_some_text"); return }
            if value == q.prompt { AIEnvironment.defaults.removeObject(forKey: key) } else { AIEnvironment.defaults.set(value, forKey: key) }
            wordingTick += 1
            overlays.dialog = nil
            overlays.notify(uiText("문구를 고쳤어요."))
        })
        overlays.show(DialogSpec(title: uiText("%@ 문구 고치기", q.label),
                                 message: uiText("누르면 이 문구로 바로 보내고, 연필을 누르면 입력칸에 넣어요."),
                                 width: 460, content: AnyView(TextBoxField(box: box, lines: 3...8)), buttons: buttons,
                                 closed: { heldQuick = nil }))
    }

    private func submit() {
        guard !chat.busy, !chat.asking else { return }
        let typed = chat.draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !typed.isEmpty else { overlays.notify(uiText("chat.enter_a_question")); return }
        guard let chosen = chosenProvider() else { return }
        let quote = Quotes.split(typed).quote == nil ? quoted : nil
        deliver(chosen, Quotes.compose(quote, typed), quote: quote)
    }

    private func chosenProvider() -> String? {
        settleProvider()
        guard let p = chat.provider, ai.ready(p) else {
            overlays.notify(uiText("chat.connect_an_ai_provider_first"))
            overlays.openSettings(.ai)
            return nil
        }
        if ai.model(p).isEmpty {
            overlays.notify(uiText("ai_settings.choose_a_model_for_your_questions"))
            openCard(.models)
            return nil
        }
        return p
    }

    private func deliver(_ p: String, _ query: String, revision: ChatTurn? = nil, quote: String? = nil, retryOf: ChatTurn? = nil) {
        if ai.model(p).isEmpty {
            overlays.notify(uiText("%@에 쓸 모델을 먼저 골라 주세요.", ai.shortName(p)))
            openCard(.models)
            return
        }
        let source = revision.map { $0.sourceNoteID ?? chat.space } ?? note.id
        let slot = content.flatMap { $0.order.indices.contains(position) ? $0.order[position] : nil }
        var image: AIImage?
        let notes: String?
        let pdf: Bool
        var basis: BrimBasis?
        if let revision {
            let again = againPlan(revision, for: p)
            notes = again.context
            pdf = again.plan.pdf
            let before = revision.id.flatMap { ai.sentBasis[$0] } ?? (revision.revisionOf == nil ? BrimBasis.parse(context: revision.context) : nil)
            basis = pdf ? .wholeNote : notes == nil || again.narrowed || before == .wholeNote ? nil : before
        } else {
            let out = outgoing(planInput(for: p))
            image = out.image
            notes = out.text
            pdf = out.plan.pdf
            basis = out.plan.basis
        }
        let replyTo = revision?.replyTo ?? retryOf?.replyTo ?? (retryOf == nil ? chat.reply?.id : nil)
        let request = AIRequest(provider: p, question: query, image: image, noteText: notes, pdf: pdf,
                                web: chat.web && ai.supportsSearch(p), includeHistory: chat.references, space: chat.space, thread: chat.thread,
                                sourceNoteID: source, pageSlot: revision == nil ? slot : revision?.pageSlot,
                                replyTo: replyTo, revision: revision,
                                attachments: revision == nil && retryOf == nil ? chat.attachments : [], basis: basis)
        confirm(request, quote: quote, retrying: retryOf != nil)
    }

    private func confirm(_ request: AIRequest, quote: String?, retrying: Bool = false) {
        let p = request.provider
        if ai.agreed(p) { go(request, quote: quote, retrying: retrying); return }
        chat.asking = true
        let remember = ConsentChoice()
        overlays.show(DialogSpec(title: uiText("chat.send_to", "\(ai.label(p))"), width: 600,
                                 content: AnyView(ConsentView(parts: ai.consentParts(request), image: request.image?.image, choice: remember)),
                                 buttons: [
                                     DialogButton(label: uiText("c.cancel"), role: .cancel) {},
                                     DialogButton(label: uiText("chat.send.chat"), role: .primary) {
                                         chat.asking = false
                                         if remember.on { ai.agree(p) }
                                         var agreed = request
                                         agreed.consented = true
                                         go(agreed, quote: quote, retrying: retrying)
                                     },
                                 ], closed: { chat.asking = false }))
    }

    private func retryTurn(_ turn: ChatTurn) {
        guard !chat.busy, !chat.asking else { overlays.notify(uiText("앞 질문의 답을 기다리는 중이에요.")); return }
        if let id = turn.id, let held = ai.held[id] { retry(held); return }
        guard let p = chosenProvider() else { return }
        deliver(p, turn.question, retryOf: turn)
    }

    private func retry(_ held: AIModel.HeldAsk) {
        guard !chat.busy, !chat.asking else { overlays.notify(uiText("앞 질문의 답을 기다리는 중이에요.")); return }
        chat.heldFailure = nil
        confirm(held.request, quote: held.quote, retrying: true)
    }

    private func failureBox(_ turn: ChatTurn, error: String, last: Bool) -> some View {
        let held = turn.id.flatMap { ai.held[$0] } != nil
        let again = last && turn.status != .pending
        return BrimFailure(reason: uiFailure(error),
                           note: again ? (held ? uiText("다시 시도하면 처음 보낸 그림과 글, 파일을 그대로 다시 보내요.")
                                               : uiText("처음 보낸 자료는 앱을 다시 켜며 사라졌어요. 다시 시도하면 지금 고른 범위로 물어요.")) : nil,
                           retry: again ? { retryTurn(turn) } : nil,
                           signIn: last && needsSignIn ? { overlays.openSettings(.ai) } : nil)
    }

    private func go(_ request: AIRequest, quote: String? = nil, retrying: Bool = false) {
        let typed = quote == nil ? request.question : Quotes.question(request.question)
        let asked = request.revision == nil
        let accepted: ChatAsk
        do { accepted = try ai.accept(request) }
        catch {
            chat.failure = AIModel.message(error)
            chat.heldFailure = AIModel.HeldAsk(request: request, quote: quote)
            return
        }
        model.freshNotes[request.sourceNoteID] = nil
        chat.failure = nil
        chat.heldFailure = nil
        chat.busy = true
        chat.status = nil
        if asked {
            if !retrying || chat.draft == typed { chat.draft = "" }
            if !retrying || chat.reply?.id == request.replyTo { chat.reply = nil }
            if quote != nil && chat.quote == quote { chat.quote = nil }
        }
        let note = note, content = content
        let requestID = accepted.acceptedID!
        if let basis = request.basis { ai.sentBasis[requestID] = basis }
        ai.held[requestID] = AIModel.HeldAsk(request: request, quote: quote)
        ai.conversations.preparing(request.space, request: requestID, busy: true)
        chat.task = Task {
            var temporaryPDF: URL?
            defer {
                if let temporaryPDF { try? FileManager.default.removeItem(at: temporaryPDF) }
                ai.conversations.preparing(request.space, request: requestID, busy: false)
            }
            var started = false
            do {
                var submission = accepted
                if request.pdf, let source = try await pdfSource(request.sourceNoteID, shown: note, content: content) {
                    let (pdfNote, pdfContent) = source
                    chat.status = uiText("chat.preparing_the_note_pdf")
                    submission.pdfPageOrder = pdfContent.order
                    if let reused = await ai.service.reusableNotePDF(for: submission, in: pdfContent) {
                        submission.pdf = reused
                    } else {
                        let made = try await AIModel.notePDF(note: pdfNote, content: pdfContent, requestID: requestID,
                                                             for: request.sourceNoteID)
                        temporaryPDF = made.url
                        submission.pdf = made.url
                        submission.pdfParts = made.parts
                    }
                    submission.onPDFSelection = { picked in
                        if picked.kind == .part {
                            chat.status = uiText("노트 PDF가 커서 %1$@쪽 중 %2$@쪽부터 %3$@쪽까지만 보내요", "\(picked.totalPages)",
                                                 "\(picked.firstPage)", "\(picked.lastPage)")
                        }
                    }
                    chat.status = nil
                }
                try Task.checkCancellation()
                started = true
                try await ai.ask(submission) { chat.status = $0 }
                chat.attachments.removeAll { request.attachments.contains($0) }
                ai.held[requestID] = nil
            } catch {
                if !started {
                    do { try ai.service.finishPreparation(accepted, error: error) }
                    catch {
                        chat.failure = AIModel.message(error)
                        chat.heldFailure = AIModel.HeldAsk(request: request, quote: quote)
                    }
                } else if !(error is CancellationError),
                          ai.conversations.read(request.space).conversations.first(where: { $0.id == request.thread })?.turns.first(where: { $0.id == accepted.acceptedID })?.error == nil {
                    chat.failure = AIModel.message(error)
                    chat.heldFailure = AIModel.HeldAsk(request: request, quote: quote)
                }
                if asked && chat.draft.isEmpty {
                    chat.draft = typed
                    if let quote, chat.quote == nil { chat.quote = quote; chat.quoteNote = note.id }
                }
            }
            chat.busy = false
            chat.status = nil
            chat.task = nil
        }
    }

    private func pdfSource(_ requested: String, shown: LocalNote, content: NoteContent?) async throws -> (LocalNote, NoteContent)? {
        if requested == shown.id { return content.map { (shown, $0) } }
        let other = try BrimPDFSource.other(requested, listed: model.notes)
        return (other, await Task.detached(priority: .userInitiated) { NoteContent(note: other) }.value)
    }

    private func pickAttachments() {
        guard !chat.busy, !chat.asking else { return }
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.image, .pdf, .text, .json]
        panel.allowsMultipleSelection = true
        panel.canChooseDirectories = false
        panel.message = uiText("이 질문에 붙일 사진이나 파일(PDF, 텍스트)을 골라요.")
        guard panel.runModal() == .OK, !panel.urls.isEmpty else { return }
        var list = chat.attachments
        var problems: [String] = []
        var over = false
        for url in panel.urls {
            guard let kind = ChatAttachment.kind(of: url) else { problems.append(uiText("%@: 보낼 수 없는 형식이에요.", url.lastPathComponent)); continue }
            let pictures = list.filter { $0.kind == .picture }.count, files = list.count - pictures
            if kind == .picture ? pictures >= ChatLimits.pictures : files >= ChatLimits.files { over = true; continue }
            do { list.append(try AttachmentCopies.copy(url, kind: kind)) }
            catch { problems.append(AIModel.message(error)) }
        }
        chat.attachments = list
        if over { problems.insert(uiText("사진은 %1$@장, 파일은 %2$@개까지 붙일 수 있어요.", "\(ChatLimits.pictures)", "\(ChatLimits.files)"), at: 0) }
        if !problems.isEmpty { overlays.notify(problems.joined(separator: "\n")) }
    }

    private func usageCard(cost: Bool) -> some View {
        let turns = conversation?.turns ?? []
        let sum = ChatTotals(turns)
        let window = contextWindow
        let pdfLimit = chat.provider.flatMap { ai.ready($0) ? ai.pdfLimit($0) : nil }
        let pdfPages = chat.provider.flatMap { ai.ready($0) ? ai.pdfPages($0) : nil }
        let webLimit = chat.provider.flatMap { p in
            ai.ready(p) && !ai.isChatGPT(p) && ai.supportsSearch(p) ? ChatLimits.webSearches : nil
        }
        let answered = turns.filter { !$0.answer.isEmpty && ($0.status == nil || $0.status == .complete) }.count
        let enabled = answered > 0 && !chat.busy && !chat.compacting
        return VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 0) {
                Text(cost ? uiText("이 대화 비용") : uiText("지금 맥락")).font(.pen(14, true)).foregroundStyle(Pal.ink)
                Spacer(minLength: 8)
                IconButton(icon: "ic_x", help: uiText("range.close"), tint: Pal.muted, box: 30, size: 18) { dismissCard() }
            }
            .padding(.leading, 16).padding(.trailing, 8).frame(height: 44)
            Rectangle().fill(Pal.border).frame(height: 1)
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    if cost {
                        usageSection(nil, UsageWords.costLines(sum))
                    } else {
                        usageSection(nil, UsageWords.contextLines(sum, window: window))
                        usageSection(uiText("한 질문에 보내는 양"), UsageWords.limitLines(pdfLimit: pdfLimit, pdfPages: pdfPages, window: window, webLimit: webLimit))
                    }
                }
                .padding(.horizontal, 16).padding(.top, 10).padding(.bottom, 2)
            }
            .frame(maxHeight: max(160, panelHeight - 47 - 200))
            .fixedSize(horizontal: false, vertical: true)
            if !cost { compactFoot(enabled: enabled) }
        }
    }

    private func compactFoot(enabled: Bool) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            Rectangle().fill(Pal.border).frame(height: 1)
            VStack(alignment: .leading, spacing: 8) {
                Text(uiText("AI가 이 대화를 요약하고, 그 요약을 첫 답으로 새 대화를 시작해요. 다음 질문부터는 긴 앞 대화 대신 요약이 가서 맥락과 비용이 줄어요. 요약에는 질문 한 번만큼 비용이 들어요."))
                    .font(.pen(12)).foregroundStyle(Pal.quiet).lineSpacing(2).fixedSize(horizontal: false, vertical: true)
                PenButton(label: chat.compacting ? uiText("대화를 요약하고 있어요.") : uiText("요약해서 새 대화로"), icon: "ic_brim",
                          style: .outline, size: 13, height: 32) { compactConversation() }
                    .disabled(!enabled).opacity(enabled ? 1 : 0.4)
            }
            .padding(.horizontal, 16).padding(.vertical, 12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Pal.bg)
        }
    }

    private func usageSection(_ title: String?, _ lines: [String]) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            if let title { Text(title).font(.pen(13, true)).foregroundStyle(Pal.ink) }
            Text(lines.joined(separator: "\n")).font(.pen(12.5)).foregroundStyle(Pal.muted).lineSpacing(3)
                .fixedSize(horizontal: false, vertical: true).textSelection(.enabled)
        }
        .padding(.top, 4).padding(.bottom, 10)
    }

    private func compactConversation() {
        guard !chat.busy, !chat.compacting, !chat.asking, let p = chosenProvider() else { return }
        dismissCard()
        if ai.agreed(p) { compact(p, consented: false); return }
        chat.asking = true
        let remember = ConsentChoice()
        let parts = [ChatConsent.Item.noImage, .history].map(BrimWords.consent)
        overlays.show(DialogSpec(title: uiText("chat.send_to", "\(ai.label(p))"), width: 600,
                                 content: AnyView(ConsentView(parts: parts, image: nil, choice: remember)),
                                 buttons: [
                                     DialogButton(label: uiText("c.cancel"), role: .cancel) {},
                                     DialogButton(label: uiText("chat.send.chat"), role: .primary) {
                                         chat.asking = false
                                         if remember.on { ai.agree(p) }
                                         compact(p, consented: true)
                                     },
                                 ], closed: { chat.asking = false }))
    }

    private func compact(_ p: String, consented: Bool) {
        let space = chat.space, thread = chat.thread, noteID = note.id, window = panelWindow
        let panel = chat
        panel.compacting = true
        overlays.notify(uiText("대화를 요약하고 있어요."))
        Task {
            defer { panel.compacting = false }
            do {
                let id = try await ai.compact(p, space: space, thread: thread, consented: consented)
                try ai.conversations.activate(id, in: space)
                let next = ai.panel(noteID, in: window)
                next.open = true
                next.focusTick += 1
            } catch {
                overlays.notify(AIModel.message(error, fallback: uiText("답을 받지 못했어요.")))
            }
        }
    }

    private func describeNote(_ numbers: [Int]) -> String {
        let pages = numbers.map { number -> ChatContext.Page in
            let at = number - 1
            let boxes = content.flatMap { c in c.order.indices.contains(at) ? c.textBoxes(slot: c.order[at]).map(\.text) : nil } ?? []
            return ChatContext.Page(number: number, textBoxes: boxes)
        }
        return ChatContext.describeNote(title: note.name, isPDF: note.kind == .pdf, pageCount: content?.pageCount ?? note.pages,
                                        folder: note.folder, pages: pages)
    }
}

@MainActor @Observable
final class ConsentChoice { var on = true }

struct ConsentView: View {
    let parts: [String]
    let image: CGImage?
    @Bindable var choice: ConsentChoice

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(parts.map { "• \($0)" }.joined(separator: "\n"))
                .font(.pen(14)).foregroundStyle(Pal.ink).lineSpacing(3)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.bottom, 8)
            if let image {
                Image(decorative: image, scale: 1).resizable().interpolation(.high).aspectRatio(contentMode: .fit)
                    .frame(maxWidth: .infinity).frame(height: 150)
                    .accessibilityLabel(uiText("chat.preview_of_the_screen_to_send"))
                    .padding(.bottom, 6)
            }
            Toggle(uiText("chat.send_without_asking_next_time"), isOn: $choice.on)
                .toggleStyle(.checkbox).font(.pen(14)).frame(minHeight: 40)
            Text(uiText("입력칸 맨 위 줄을 눌러 언제든 바꿀 수 있어요.")).font(.pen(13)).foregroundStyle(Pal.muted)
        }
        .padding(.horizontal, 24).padding(.bottom, 12)
    }
}

func answerLine(_ turn: ChatTurn, note: String?, order: [Int]?, now: Date = Date()) -> (shown: String, full: String) {
    var shown = [String]()
    if let note { shown.append(note) }
    if let slot = turn.pageSlot, let index = order?.firstIndex(of: slot) { shown.append(uiText("chat.page", "\(index + 1)")) }
    var flags = [String]()
    if turn.revisionOf != nil { flags.append(uiText("chat.regenerated")) }
    else if turn.replyTo != nil { flags.append(uiText("chat.reply")) }
    if turn.status == .interrupted { flags.append(uiText("chat.stopped")) }
    if turn.status == .failed { flags.append(uiText("chat.failed")) }
    var full = shown
    if let time = turn.createdAt {
        let date = Date(timeIntervalSince1970: Double(time) / 1000)
        let locale = InterfaceLanguage.shared.locale
        let calendar = Calendar.current
        let short: Date.FormatStyle = calendar.isDate(date, inSameDayAs: now) ? .dateTime.hour().minute()
            : calendar.isDate(date, equalTo: now, toGranularity: .year) ? .dateTime.month(.abbreviated).day().hour().minute()
            : .dateTime.year().month(.abbreviated).day()
        shown.append(date.formatted(short.locale(locale)))
        full.append(date.formatted(Date.FormatStyle(date: .abbreviated, time: .shortened, locale: locale)))
    }
    if let model = turn.by, !model.isEmpty { full.append(model) }
    return ((shown + flags).joined(separator: ", "), (full + flags).joined(separator: ", "))
}

func turnMetadata(_ turn: ChatTurn, order: [Int]? = nil) -> String {
    var parts = [String]()
    if let slot = turn.pageSlot, let index = order?.firstIndex(of: slot) { parts.append(uiText("chat.page", "\(index + 1)")) }
    if let time = turn.createdAt {
        let style = Date.FormatStyle(date: .abbreviated, time: .shortened, locale: InterfaceLanguage.shared.locale)
        parts.append(Date(timeIntervalSince1970: Double(time) / 1000).formatted(style))
    }
    if let model = turn.by, !model.isEmpty { parts.append(model) }
    if turn.revisionOf != nil { parts.append(uiText("chat.regenerated")) }
    else if turn.replyTo != nil { parts.append(uiText("chat.reply")) }
    if turn.status == .interrupted { parts.append(uiText("chat.stopped")) }
    if turn.status == .failed { parts.append(uiText("chat.failed")) }
    return parts.joined(separator: ", ")
}

struct ConversationSheet: View {
    let space: String?
    let window: UUID
    let reopen: () -> Void
    let open: (LocalNote, String, ChatTurn?) -> Void
    @Environment(AIModel.self) private var ai
    @Environment(AppModel.self) private var model
    @Environment(Overlays.self) private var overlays
    @State private var query = ""
    @State private var records: [ChatRecord] = []
    @State private var sessions: [ChatSessionRecord] = []
    @State private var wholeLibrary = true

    static func show(space: String?, ai: AIModel, model: AppModel, window: UUID, overlays: Overlays, openNote: @escaping (LocalNote) -> Void) {
        let sheet = ConversationSheet(space: space, window: window,
                                      reopen: { show(space: space, ai: ai, model: model, window: window, overlays: overlays, openNote: openNote) }) { note, thread, turn in
            do { try ai.conversations.activate(thread, in: note.id) }
            catch { overlays.notify(uiError(error)); return }
            let panel = ai.panel(note.id, in: NoteWindows.showing(note.id, from: window, open: model.openNotes))
            panel.focusTurn = turn?.id
            panel.open = true
            overlays.dialog = nil
            if space == nil || (ai.conversations.perNote && space != note.id) { openNote(note) }
        }
        overlays.show(DialogSpec(title: uiText("chat.sessions"), width: 600, content: AnyView(sheet), buttons: [DialogButton(label: uiText("range.close"), role: .cancel) {}]))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(uiText("chat.when_switching_notes")).font(.pen(13))
                Picker(uiText("chat.when_switching_notes"), selection: Binding(get: { ai.conversations.perNote }, set: { enabled in
                    ai.conversations.setPerNote(enabled, viewing: space)
                    if let space { ai.panel(space, in: window).open = true }
                })) {
                    Text(uiText("chat.mode_keep")).tag(false)
                    Text(uiText("chat.mode_note")).tag(true)
                }.pickerStyle(.segmented).labelsHidden()
            }
            if space != nil {
                Picker(uiText("chat.scope"), selection: $wholeLibrary) {
                    Text(uiText("chat.scope_all")).tag(true)
                    Text(uiText("chat.scope_note")).tag(false)
                }.pickerStyle(.segmented).labelsHidden()
            }
            TextField(uiText("chat.list_search"), text: $query)
                .textFieldStyle(.roundedBorder)
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 8) {
                    if sessions.isEmpty && records.isEmpty { Text(query.isEmpty ? uiText("chat.list_empty") : uiText("chat.list_none")) }
                    ForEach(sessions) { session in
                        HStack {
                            Button { open(session.note, session.chat.id, nil) } label: {
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(session.chat.interfaceTitle).font(.pen(14, true)).lineLimit(2)
                                    Text(uiText("chat.questions", "\(session.note.name)", Int64(session.chat.turns.count)))
                                        .font(.pen(11)).foregroundStyle(Pal.muted)
                                }.frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                            }.buttonStyle(.plain)
                            Menu {
                                Button(uiText("chat.rename")) {
                                    ask(uiText("chat.chat_name"), session.chat.displayTitle) { try ai.conversations.rename(session.chat.id, in: session.note.id, name: $0) }
                                }
                                Menu(uiText("chat.export")) {
                                    ForEach(ChatExportFormat.allCases, id: \.self) { format in
                                        Button(format.label) { ChatExporter.export(session, as: format, ai: ai, overlays: overlays) }
                                    }
                                }
                                Button(uiText("chat.delete_chat"), role: .destructive) {
                                    confirm(uiText("chat.delete_chat"), uiText("chat.delete_all_questions_and_answers_in", "\(session.chat.interfaceTitle)"), uiText("chat.delete")) {
                                        try ai.deleteSession(session.chat.id, in: session.note.id)
                                        if space == session.note.id { ai.panel(session.note.id, in: window).open = true }
                                    }
                                }
                            } label: { Image(systemName: "ellipsis.circle") }
                            .menuStyle(.borderlessButton).fixedSize().accessibilityLabel(uiText("chat.manage_chat", "\(session.chat.interfaceTitle)"))
                        }
                        Divider()
                    }
                    ForEach(records) { record in
                        Button { open(record.note, record.thread, record.turn) } label: {
                            VStack(alignment: .leading, spacing: 3) {
                                Text(record.turn.question).font(.pen(14, true)).lineLimit(2)
                                Text(record.turn.answer.isEmpty ? record.turn.error ?? "" : record.turn.answer)
                                    .font(.pen(13)).lineLimit(2)
                                Text([record.note.name, turnMetadata(record.turn)].filter { !$0.isEmpty }.joined(separator: ", "))
                                    .font(.pen(11)).foregroundStyle(Pal.muted)
                            }.frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                        }.buttonStyle(.plain)
                        .contextMenu {
                            Button(uiText("chat.delete_this_question"), role: .destructive) {
                                confirm(uiText("chat.delete_question_and_answer"), record.turn.question, uiText("chat.delete")) {
                                    try ai.conversations.removeTurn(record.turn.id!, in: record.note.id, thread: record.thread)
                                }
                            }
                        }
                        Divider()
                    }
                }
            }.frame(height: 300)
            if let space {
                let owner = ai.panel(space, in: window).space
                DisclosureGroup(uiText("chat.chat_context_and_memos")) {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 4) {
                            Toggle(uiText("chat.include_earlier_questions_and_answers_as_context"), isOn: Binding(get: { ai.conversation(owner).history }, set: { ai.setHistory(owner, $0) }))
                                .toggleStyle(.checkbox).font(.pen(14))
                            PenButton(label: uiText("chat.memo"), style: .outline) {
                                ask(uiText("chat.memo"), "") { text in try ai.addMemo(owner, text) }
                            }
                            ForEach(ai.memos(owner)) { memo in
                                HStack(spacing: 4) {
                                    Toggle(String(memo.text.prefix(110)), isOn: Binding(get: { memo.included }, set: { ai.includeMemo(owner, memo.id, $0) }))
                                        .toggleStyle(.checkbox).font(.pen(14)).frame(maxWidth: .infinity, alignment: .leading)
                                    PenButton(label: uiText("chat.edit"), style: .outline, size: 12, height: 38) {
                                        ask(uiText("chat.edit_memo"), memo.text) { text in try ai.editMemo(owner, memo.id, text) }
                                    }
                                    PenButton(label: uiText("chat.delete"), style: .outline, size: 12, height: 38) {
                                        confirm(uiText("chat.delete_memo"), uiText("chat.delete_this_memo_this_cannot_be_undone"), uiText("chat.delete")) { ai.removeMemo(owner, memo.id) }
                                    }
                                    .accessibilityLabel(uiText("chat.delete_memo.chat", "\(memo.text.prefix(40))"))
                                }
                                .padding(.top, 4)
                            }
                        }
                    }.frame(maxHeight: 145)
                }
            }
        }
        .padding(.horizontal, 24).padding(.bottom, 12)
        .onChange(of: query, initial: true) { refreshRecords() }
        .onChange(of: wholeLibrary) { refreshRecords() }
        .onChange(of: model.notes) { refreshRecords() }
        .onChange(of: ai.conversations.recordsRevision) { refreshRecords() }
    }

    private func refreshRecords() {
        let notes = space != nil && !wholeLibrary ? model.notes.filter { $0.id == space } : model.notes
        sessions = ai.conversations.sessions(notes, includingEmptyIn: space).filter {
            query.isEmpty || $0.chat.interfaceTitle.localizedCaseInsensitiveContains(query)
        }
        records = query.isEmpty ? [] : ai.conversations.records(notes, matching: query)
    }

    private func confirm(_ title: String, _ message: String, _ action: String, work: @escaping () async throws -> Void) {
        overlays.show(DialogSpec(title: title, message: message, icon: "ic_trash_2", tone: .danger, buttons: [
            DialogButton(label: uiText("c.cancel"), role: .cancel) { reopen() },
            DialogButton(label: action, role: .danger) {
                Task {
                    do { try await work() } catch { overlays.notify(AIModel.message(error, fallback: uiText("chat.cannot_save"))) }
                    reopen()
                }
            },
        ]))
    }

    private func ask(_ title: String, _ initial: String, save: @escaping (String) throws -> Void) {
        let box = TextBox(text: initial)
        overlays.show(DialogSpec(title: title, content: AnyView(TextBoxField(box: box)), buttons: [
            DialogButton(label: uiText("c.cancel"), role: .cancel) { reopen() },
            DialogButton(label: uiText("c.save"), role: .primary, keepOpen: true) {
                let value = box.text.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !value.isEmpty else { box.error = uiText("chat.enter_some_text"); return }
                do { try save(value) } catch { overlays.notify(AIModel.message(error, fallback: uiText("chat.cannot_save"))) }
                reopen()
            },
        ]))
    }
}

@MainActor
enum ChatExporter {
    static func export(_ session: ChatSessionRecord, as format: ChatExportFormat, ai: AIModel, overlays: Overlays) {
        let panel = NSSavePanel()
        panel.title = uiText("chat.export")
        panel.allowedContentTypes = [UTType(filenameExtension: format.rawValue) ?? .plainText]
        let filename = session.chat.displayTitle.replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: "\n", with: " ")
        panel.nameFieldStringValue = filename + "." + format.rawValue
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            guard let latest = ai.conversations.records(in: session.note.id).first(where: { $0.id == session.chat.id }) else {
                throw ChatProblem(.cht013)
            }
            try latest.exported(as: format, note: session.note.name, heading: uiMessage).write(to: url, options: .atomic)
            overlays.notify(uiText("chat.chat_exported"))
        } catch { overlays.notify(uiError(error)) }
    }
}

@MainActor @Observable
final class TextBox {
    var text: String
    var error: String?
    init(text: String) { self.text = text }
}

struct TextBoxField: View {
    @Bindable var box: TextBox
    var lines: ClosedRange<Int> = 1...5
    @FocusState private var focused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            TextField("", text: $box.text, axis: .vertical)
                .lineLimit(lines)
                .textFieldStyle(.plain).font(.pen(15)).foregroundStyle(Pal.ink)
                .focused($focused)
                .padding(.horizontal, 12).padding(.vertical, 10)
                .background(RoundedRectangle(cornerRadius: 10).fill(Pal.neutral))
                .onChange(of: box.text) { _, _ in box.error = nil }
            if let error = box.error { Text(error).font(.pen(13)).foregroundStyle(Pal.danger) }
        }
        .padding(.horizontal, 24).padding(.bottom, 8)
        .onAppear { DispatchQueue.main.async { focused = true } }
    }
}

private struct JumpButton: View {
    let icon: String
    let help: String
    let shown: Bool
    var hover: (Bool) -> Void = { _ in }
    let action: () -> Void
    @State private var hovering = false

    var body: some View {
        Button(action: action) {
            Icon(name: icon, size: 20)
                .frame(width: 40, height: 40)
                .background(Circle().fill(hovering ? Pal.hover : Pal.glass))
                .overlay(Circle().strokeBorder(Pal.border, lineWidth: 1))
                .shadow(color: .black.opacity(0.12), radius: 3, y: 1)
                .contentShape(Circle())
        }
        .buttonStyle(PressStyle(radius: 20))
        .onHover { hovering = $0; hover($0) }
        .help(help)
        .accessibilityLabel(help)
        .opacity(shown ? 1 : 0)
        .allowsHitTesting(shown)
        .accessibilityHidden(!shown)
    }
}

extension ChatConversation {
    var interfaceTitle: String {
        if turns.isEmpty, id == "first", name == "기본 대화" { return uiText("chat.default_title") }
        if turns.isEmpty && (name.isEmpty || name == "새 대화") { return uiText("chat.new_title") }
        return displayTitle
    }
}

private struct SuggestChip: View {
    let text: String
    let color: Color
    let spoken: String
    @Binding var held: String?
    let send: () -> Void
    let prepare: (() -> Void)?

    var body: some View {
        Button { if held == text { held = nil } else { send() } } label: {
            Text(text).font(.pen(13)).foregroundStyle(color).lineLimit(2).lineSpacing(1)
                .multilineTextAlignment(.leading)
                .frame(width: wordsWidth, alignment: .leading)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 12).padding(.vertical, 7)
                .background(Pal.paper)
                .clipShape(RoundedRectangle(cornerRadius: 15))
                .overlay(RoundedRectangle(cornerRadius: 15).strokeBorder(Pal.border, lineWidth: 1))
                .contentShape(RoundedRectangle(cornerRadius: 15))
        }
        .buttonStyle(.plain)
        .help(prepare == nil ? spoken : uiText("누르면 바로 묻고, 꾹 누르면 입력칸에 넣어 고칠 수 있어요."))
        .simultaneousGesture(LongPressGesture(minimumDuration: 0.5).onEnded { _ in
            guard let prepare else { return }
            held = text; prepare()
        })
        .contextMenu {
            if let prepare {
                Button(uiText("바로 묻기"), action: send)
                Button(uiText("입력칸에 넣기"), action: prepare)
            }
        }
        .accessibilityLabel(spoken)
    }

    private var wordsWidth: CGFloat {
        let line = (text as NSString).size(withAttributes: [.font: NSFont.systemFont(ofSize: 13)]).width
        return min(300, ceil(line) + 1)
    }
}

private struct HoldToEdit: ViewModifier {
    @Binding var held: String?
    let id: String
    var prepare: (() -> Void)? = nil
    let edit: () -> Void

    func body(content: Content) -> some View {
        content
            .simultaneousGesture(LongPressGesture(minimumDuration: 0.5).onEnded { _ in held = id; edit() })
            .contextMenu {
                Button(uiText("문구 고치기")) { edit() }
                if let prepare { Button(uiText("입력칸에 넣기"), action: prepare) }
            }
    }
}

private struct QuotedPassage: View {
    let text: String
    @State private var open = false

    var body: some View {
        Text(text).font(.pen(13)).foregroundStyle(Pal.muted)
            .lineSpacing(2)
            .lineLimit(open ? nil : 3)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.leading, 11)
            .overlay(alignment: .leading) { RoundedRectangle(cornerRadius: 1.5).fill(Pal.accent.opacity(0.6)).frame(width: 3) }
        .contentShape(Rectangle())
        .onTapGesture { open.toggle() }
        .accessibilityElement(children: .combine)
        .accessibilityLabel(uiText("chat.quoted") + text)
        .accessibilityAddTraits(.isButton)
    }
}

private struct QuotableText: NSViewRepresentable {
    let text: String
    let bold: Bool
    let color: Color
    let quote: (String) -> Void

    private var attributed: NSAttributedString {
        let paragraph = NSMutableParagraphStyle()
        paragraph.lineSpacing = 2
        return NSAttributedString(string: text, attributes: [
            .font: NSFont.systemFont(ofSize: 14, weight: bold ? .medium : .regular),
            .foregroundColor: NSColor(color),
            .paragraphStyle: paragraph,
        ])
    }

    func makeNSView(context: Context) -> QuoteTextView {
        let view = QuoteTextView(frame: .zero)
        view.isEditable = false
        view.isSelectable = true
        view.isRichText = false
        view.drawsBackground = false
        view.textContainerInset = .zero
        view.textContainer?.lineFragmentPadding = 0
        view.textContainer?.widthTracksTextView = true
        view.isVerticallyResizable = false
        view.isHorizontallyResizable = false
        view.setAccessibilityRole(.staticText)
        update(view)
        return view
    }

    func updateNSView(_ view: QuoteTextView, context: Context) { update(view) }

    private func update(_ view: QuoteTextView) {
        view.quote = quote
        let next = attributed
        if view.textStorage?.isEqual(to: next) != true { view.textStorage?.setAttributedString(next) }
        view.setAccessibilityValue(text)
    }

    func sizeThatFits(_ proposal: ProposedViewSize, nsView: QuoteTextView, context: Context) -> CGSize? {
        let room = max(40, proposal.width ?? 10_000)
        let box = attributed.boundingRect(with: CGSize(width: room, height: .greatestFiniteMagnitude),
                                          options: [.usesLineFragmentOrigin, .usesFontLeading])
        return CGSize(width: min(room, ceil(box.width) + 1), height: ceil(box.height))
    }
}

final class QuoteTextView: NSTextView {
    var quote: ((String) -> Void)?

    override func menu(for event: NSEvent) -> NSMenu? {
        let menu = super.menu(for: event) ?? NSMenu()
        let range = selectedRange()
        guard quote != nil, range.length > 0, NSMaxRange(range) <= (string as NSString).length else { return menu }
        let item = NSMenuItem(title: uiText("인용"), action: #selector(quotePicked(_:)), keyEquivalent: "")
        item.target = self
        item.representedObject = (string as NSString).substring(with: range)
        menu.insertItem(item, at: 0)
        menu.insertItem(.separator(), at: 1)
        return menu
    }

    @objc private func quotePicked(_ sender: NSMenuItem) {
        guard let picked = sender.representedObject as? String else { return }
        setSelectedRange(NSRange(location: selectedRange().location, length: 0))
        quote?(picked)
    }
}

@MainActor final class ReadingPlace {
    weak var scrollView: NSScrollView?
    var holding = false
    private var rows: [String: CGRect] = [:]
    private var row: String?
    private var into: CGFloat = 0
    private var top: CGFloat = 0

    func scrolled(to visibleTop: CGFloat) {
        top = visibleTop
        guard let hit = rows.first(where: { $0.value.minY <= visibleTop && $0.value.maxY > visibleTop }) else { return }
        row = hit.key
        into = hit.value.height > 0 ? (visibleTop - hit.value.minY) / hit.value.height : 0
    }

    func moved(_ id: String, to frame: CGRect) {
        rows[id] = frame
        guard holding, id == row, frame.height > 0, let view = scrollView, let document = view.documentView else { return }
        let delta = frame.minY + into * frame.height - top
        guard abs(delta) > 0.5 else { return }
        let clip = view.contentView
        var origin = clip.bounds.origin
        let room = max(0, document.frame.height - clip.bounds.height)
        origin.y = min(max(origin.y + (document.isFlipped ? delta : -delta), 0), room)
        clip.scroll(to: origin)
        view.reflectScrolledClipView(clip)
        top += delta
    }

    func forget() { rows = [:]; row = nil }
}

private struct ScrollViewFinder: NSViewRepresentable {
    let found: (NSScrollView) -> Void

    func makeNSView(context: Context) -> Probe { Probe(found) }
    func updateNSView(_ view: Probe, context: Context) {}

    final class Probe: NSView {
        let found: (NSScrollView) -> Void
        init(_ found: @escaping (NSScrollView) -> Void) { self.found = found; super.init(frame: .zero) }
        required init?(coder: NSCoder) { nil }
        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            if let view = enclosingScrollView { found(view) }
        }
    }
}

private enum OpenCopies {
    static let root: URL = {
        let root = FileManager.default.temporaryDirectory.appending(path: "PenLens-ai-files")
        ErrorLog.attempt("chat.file.temp") { try FileManager.default.removeItem(at: root) }
        return root
    }()
}

private struct TurnFiles: View {
    let files: [ChatTurnFile]
    let space: String
    let conversations: ChatConversations
    let open: (ChatTurnFile, URL?) -> Void
    @State private var urls: [String: URL] = [:]
    @State private var looked = false

    var body: some View {
        HStack(spacing: 6) {
            Spacer(minLength: 40)
            ForEach(Array(files.enumerated()), id: \.offset) { _, file in
                let local = urls[file.file]
                Button { open(file, local) } label: {
                    if file.kind == "picture" {
                        KeptThumb(url: local)
                            .frame(width: 56, height: 56)
                            .clipShape(RoundedRectangle(cornerRadius: 10))
                            .overlay(RoundedRectangle(cornerRadius: 10).stroke(Pal.borderSoft, lineWidth: 1))
                    } else {
                        HStack(spacing: 6) {
                            Icon(name: "ic_file_text", size: 14, tint: Pal.muted)
                            Text(file.name).font(.pen(12.5)).foregroundStyle(Pal.ink).lineLimit(1).truncationMode(.middle)
                                .frame(maxWidth: 180, alignment: .leading).fixedSize(horizontal: true, vertical: false)
                        }
                        .padding(.horizontal, 10).frame(height: 32)
                        .background(RoundedRectangle(cornerRadius: 10).fill(Pal.paper))
                        .overlay(RoundedRectangle(cornerRadius: 10).stroke(Pal.border, lineWidth: 1))
                    }
                }
                .buttonStyle(.plain)
                .opacity(looked && local == nil ? 0.45 : 1)
                .help(file.name)
                .accessibilityLabel(uiText(file.kind == "picture" ? "함께 보낸 사진 %@" : "함께 보낸 파일 %@", file.name))
            }
        }
        .task(id: Key(space: space, files: files.map(\.file), version: conversations.records(in: space).count)) {
            urls = await conversations.fileURLs(space: space, files: files)
            looked = true
        }
    }

    private struct Key: Equatable { let space: String; let files: [String]; let version: Int }
}

private struct KeptThumb: View {
    let url: URL?
    @State private var image: CGImage?

    var body: some View {
        ZStack {
            Pal.bg
            if let image { Image(decorative: image, scale: 2).resizable().scaledToFill() }
            else { Icon(name: "ic_image", size: 18, tint: Pal.quiet) }
        }
        .task(id: url) {
            guard let url else { return }
            image = await Task.detached(priority: .utility) {
                guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return nil }
                return CGImageSourceCreateThumbnailAtIndex(source, 0, [kCGImageSourceCreateThumbnailFromImageAlways: true,
                    kCGImageSourceThumbnailMaxPixelSize: 112, kCGImageSourceCreateThumbnailWithTransform: true] as CFDictionary)
            }.value
        }
    }
}
