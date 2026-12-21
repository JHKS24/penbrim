import AppKit
import AVFoundation
import PDFKit
import PenLensSync
import SwiftUI
import UniformTypeIdentifiers

struct NoteScreen: View {
    let note: LocalNote
    var startAt: Int? = nil
    let openRecordNote: (LocalNote) -> Void
    let back: () -> Void
    @Environment(Overlays.self) private var overlays
    @Environment(AppModel.self) private var model
    @Environment(\.backRouter) private var backRouter
    @Environment(\.panelWindow) private var panelWindow
    @Environment(\.titleInset) private var titleInset
    @AppStorage("page-rail") private var railOpen = false
    @AppStorage(NoteDark.key) private var noteDark = true
    @Environment(\.colorScheme) private var scheme
    @State private var content: NoteContent?
    @Environment(AIModel.self) private var ai
    @State private var capture = PageCapture()
    @State private var tutor: TutorDriver?
    @State private var editor: NoteEditor?
    @State private var editState = EditState()
    @State private var translating: TranslatePick?
    @State private var bridge = EditBridge()
    @State private var pageTick = 0
    @State private var pageManager: PageManagerModel?
    @State private var recordingOpen = false
    @State private var vocabularyOpen = false
    @State private var magnification: CGFloat = 1
    @State private var position = 0
    @State private var scrollTick = 0
    @State private var pillShown = false
    @State private var searching = false
    @State private var query = ""
    @State private var hits: [SearchHit] = []
    @State private var hit = 0
    @State private var searched = false
    @State private var finding = false
    @State private var jump: Int?
    @State private var resume = ReadingSpot?.none
    @State private var startedAt = false
    @State private var bookmarks: Set<Int> = []
    @State private var cardCount: (stamp: String, count: Int)?
    @State private var audio = RecordingPlayer()
    @FocusState private var searchFocused: Bool
    @AppStorage("ai-panel-width") private var panelWidth: Double = PanelEdge.standard
    @AppStorage("ai-panel-left") private var panelOnLeft = false
    @Environment(\.layoutDirection) private var readingDirection
    @State private var rowWidth: CGFloat = 0
    private var panelRange: ClosedRange<CGFloat> { 300...max(301, rowWidth - (railOpen ? 139 : 10) - 320) }

    var body: some View {
        screen
        .disabled(pageManager != nil)
        .overlay { overviewLayer }
        .task(id: note.id + String(note.received.timeIntervalSince1970) + (note.driveOnly ? "d" : "")) {
            let note = note
            editor = nil
            if !note.driveOnly {
                do {
                    let made = try NoteEditor(note: note, library: model.library)
                    editor = made
                    content = made.content
                } catch {
                    overlays.notify(uiError(error))
                }
            }
            if editor == nil { content = await Task.detached(priority: .userInitiated) { NoteContent(note: note) }.value }
            if content?.orderDamaged == true { overlays.notify(uiText("note.cannot_read_the_saved_page_order_showing_the_original")) }
            bookmarks = content?.note.bookmarks() ?? []
            if let startAt, !startedAt, let content, content.order.indices.contains(startAt) { startedAt = true; jump = startAt }
            flashPill()
            if let live = content?.note {
                cardCount = await Task.detached(priority: .utility) { (live.cardStamp, live.reviewCards().count) }.value
            }
        }
        .onChange(of: ai.panel(note.id, in: panelWindow).sourcePage, initial: true) { _, _ in jumpToRecord() }
        .onChange(of: content?.order) { _, _ in jumpToRecord() }
        .onChange(of: ai.conversations.session(for: note.id)) { old, new in ai.follow(old, to: new, in: panelWindow) }
        .task(id: query) { await find() }
        .onAppear {
            bridge.openTurn = { [note] turnID in ai.showTurn(turnID, note: note, in: panelWindow) }
            bridge.findTurn = { noteID in answerTurn(for: noteID) }
            bridge.dialog = { [overlays] spec in overlays.show(spec) }
            capture.selection = { [bridge] in bridge.stack?.selectionPicture() }
            capture.selectedPage = { [bridge, editState] in editState.hasSelection ? bridge.stack?.selectedPage : nil }
            if startAt == nil, let spot = ReadingSpot.load(note.id) {
                resume = spot
                magnification = min(max(CGFloat(spot.zoom), PagesView.minZoom), PagesView.maxZoom)
            }
            if let source = ai.panel(note.id, in: panelWindow).sourcePage, source.note == note.id {
                resume = ReadingSpot(slot: source.slot, x: 0.5, y: 0, zoom: Double(magnification))
            }
            backRouter?.set("note") {
                if searching { closeSearch() } else if ai.panel(note.id, in: panelWindow).open { toggleChat() } else { back() }
                return true
            }
        }
        .onDisappear { backRouter?.remove("note"); audio.stop(); tutor?.detach(); tutor = nil; overlays.overview = false }
        .onChange(of: pageManager != nil) { _, shown in overlays.overview = shown }
        .onChange(of: editor.map(ObjectIdentifier.init)) { syncTutor() }
        .onReceive(NotificationCenter.default.publisher(for: TutorChoices.changed)) { _ in syncTutor() }
        .onChange(of: scrollTick) { _, _ in flashPill() }
        .onChange(of: pageTick) { _, _ in
            if let now = bridge.stack?.content, now !== content { content = now }
            pageManager?.refresh(bridge.stack?.content ?? content, position: position)
        }
        .onChange(of: position) { _, now in pageManager?.refresh(nil, position: now) }
        .background { shortcuts }
        .sheet(isPresented: $vocabularyOpen) { VocabularySheet(note: note) }
    }

    @ViewBuilder private var overviewLayer: some View {
        if let pageManager {
            GeometryReader { window in
                ZStack {
                    Pal.scrim.onTapGesture { closeOverview() }.accessibilityHidden(true)
                    overview(pageManager, window: window.size)
                }
            }
            .transition(.opacity)
        }
    }

    private var screen: some View {
        VStack(spacing: 0) {
            Group { if searching { searchBar } else { header } }
                .frame(height: 56)
                .padding(.leading, 6).padding(.trailing, 8)
                .padding(.top, titleInset)
                .background(Pal.paper)
            Rectangle().fill(Pal.border).frame(height: 1)
            if editor != nil && !editState.reading {
                EditToolbar(state: editState, act: { action in
                    switch action {
                    case .math: openMath()
                    case .calculator: openCalculator()
                    default: bridge.perform(action)
                    }
                }, insertMore: { frame in insertMore(frame) }, layers: { close in
                    AnyView(LayerCard(model: LayerListModel(stack: bridge.stack), close: close))
                }, recording: { close in recordingCard(close) }, recordingOpen: $recordingOpen, covered: pageManager != nil)
                Rectangle().fill(Pal.border).frame(height: 1)
            }
            HStack(spacing: 0) {
                if railOpen, let content {
                    let _ = pageTick
                    PageRail(content: content, order: content.order, position: position, bookmarks: bookmarks,
                             move: editor == nil || editState.reading ? nil : { order, slot in
                                 bridge.stack?.setPageOrder(order, focus: slot)
                             }, go: { jump = $0 })
                        .frame(width: 128)
                    Rectangle().fill(Pal.border).frame(width: 1)
                }
                HStack(spacing: 0) {
                    canvas.environment(\.layoutDirection, readingDirection)
                    if ai.panel(note.id, in: panelWindow).open {
                        PanelEdge(width: $panelWidth, range: panelRange, onLeft: panelOnLeft).zIndex(1)
                        ChatPanel(note: note, content: content, position: position, capture: capture, chat: ai.panel(note.id, in: panelWindow),
                                  panelOnLeft: $panelOnLeft, openRecordNote: openRecordNote,
                                  insertAnswer: insertAnswer) { ai.panel(note.id, in: panelWindow).open = false }
                            .id(ObjectIdentifier(ai.panel(note.id, in: panelWindow)))
                            .environment(\.layoutDirection, readingDirection)
                            .frame(width: min(max(CGFloat(panelWidth), panelRange.lowerBound), panelRange.upperBound))
                            .transition(.move(edge: .trailing))
                    }
                }
                .environment(\.layoutDirection, panelOnLeft ? .rightToLeft : .leftToRight)
            }
            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { rowWidth = $0 }
        }
        .background(Pal.bg)
    }

    private var shortcuts: some View {
            Group {
                Button("") { openSearch() }.keyboardShortcut("f")
                Button("") { toggleRail() }.keyboardShortcut("s", modifiers: [.control, .command])
                Button("") { step(1) }.keyboardShortcut("g")
                Button("") { step(-1) }.keyboardShortcut("g", modifiers: [.command, .shift])
                Button("") { back() }.keyboardShortcut("[")
                Button("") { magnification = min(PagesView.maxZoom, magnification * 1.25) }.keyboardShortcut("=")
                Button("") { magnification = min(PagesView.maxZoom, magnification * 1.25) }.keyboardShortcut("+")
                Button("") { magnification = max(PagesView.minZoom, magnification / 1.25) }.keyboardShortcut("-")
                Button("") { magnification = 1 }.keyboardShortcut("0")
                Button("") { toggleChat() }.keyboardShortcut("j")
                Button("") { toggleBookmark() }.keyboardShortcut("d")
                Button("") { undoKey(redo: false) }.keyboardShortcut("z")
                Button("") { undoKey(redo: true) }.keyboardShortcut("z", modifiers: [.command, .shift])
            }
            .disabled(pageManager != nil)
            .opacity(0)
            .allowsHitTesting(false)
    }

    private func insertAnswer(_ turnID: String?, _ body: String, _ slot: Int?) -> Int? {
        guard let stack = bridge.stack else { return nil }
        let order = stack.content.order
        if let turnID {
            let id = BrimNoteID.make(turnID)
            let there = stack.notesLayer.notes.first { $0.id == id }?.slot
            let target = there ?? slot.flatMap { order.contains($0) ? $0 : nil } ?? stack.currentSlot
            if let target, target != stack.currentSlot, let index = order.firstIndex(of: target) { jump = index }
            return stack.insertAnswerNote(turnID: turnID, body: body, slot: target)
        }
        let target = slot.flatMap { order.contains($0) ? $0 : nil } ?? stack.currentSlot
        if let target, target != stack.currentSlot, let index = order.firstIndex(of: target) { jump = index }
        return stack.tuckPageNote(title: uiText("브림 답"), body: body, slot: target)
    }

    private func answerTurn(for noteID: String) -> String? { ai.answerTurn(for: noteID, note: note) }

    private func openMath() {
        guard let stack = bridge.stack else { return }
        let here = stack.mathHere()
        let model = MathEditModel(here: here)
        let overlays = overlays
        func insert() {
            let tex = model.source.text.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !tex.isEmpty else { model.problem = true; return }
            MathStore.formulas.used(tex: tex)
            overlays.dialog = nil
            stack.putMath(tex, display: model.display, here: here)
        }
        overlays.show(DialogSpec(title: uiText(here == nil ? "수식" : "수식 고치기"), width: 640,
                                 content: AnyView(MathEditor(model: model, close: { overlays.dialog = nil }, insert: insert)), buttons: [
            DialogButton(label: uiText("c.cancel"), role: .cancel) {},
            DialogButton(label: uiText(here == nil ? "넣기" : "바꾸기"), role: .primary, keepOpen: true, run: insert),
        ]))
    }

    private func openCalculator() {
        let model = CalculatorModel()
        let overlays = overlays
        let stack = bridge.stack
        func put(_ withSum: Bool) {
            let sum: String, shown: String
            if model.settled, let last = model.last {
                (sum, shown) = last
            } else {
                let r = model.result
                guard let value = r.value else { model.problem = r.error.map(CalculatorModel.message); return }
                (sum, shown) = (CalculatorModel.spelled(model.expression.text.trimmingCharacters(in: .whitespaces), ans: CalculatorModel.ans), Calculator.format(value))
            }
            overlays.dialog = nil
            stack?.putText(withSum ? sum + " = " + shown : shown)
        }
        overlays.show(DialogSpec(title: uiText("공학용 계산기"), width: 680,
                                 content: AnyView(CalculatorPanel(model: model, close: { overlays.dialog = nil })), buttons: [
            DialogButton(label: uiText("닫기"), role: .cancel) {},
            DialogButton(label: uiText("식과 함께 넣기"), keepOpen: true) { put(true) },
            DialogButton(label: uiText("결과 넣기"), role: .primary, keepOpen: true) { put(false) },
        ]))
    }

    private func jumpToRecord() {
        let panel = ai.panel(note.id, in: panelWindow)
        guard let source = panel.sourcePage, source.note == note.id, let content else { return }
        panel.sourcePage = nil
        if let index = content.order.firstIndex(of: source.slot) { jump = index }
        else { overlays.notify(uiText("chat.page_missing")) }
    }

    private func editPDFAsk() {
        let key = PageStack.pdfAskKey
        let box = TextBox(text: PageStack.pdfAsk)
        var buttons: [DialogButton] = []
        if UserDefaults.standard.string(forKey: key) != nil {
            buttons.append(DialogButton(label: uiText("기본값")) {
                UserDefaults.standard.removeObject(forKey: key)
                overlays.notify(uiText("기본 문구로 되돌렸어요."))
            })
        }
        buttons.append(DialogButton(label: uiText("c.cancel"), role: .cancel) {})
        buttons.append(DialogButton(label: uiText("c.save"), role: .primary, keepOpen: true) {
            let value = box.text.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !value.isEmpty else { box.error = uiText("chat.enter_some_text"); return }
            if value == PageStack.pdfQuestion { UserDefaults.standard.removeObject(forKey: key) } else { UserDefaults.standard.set(value, forKey: key) }
            overlays.dialog = nil
            overlays.notify(uiText("문구를 고쳤어요."))
        })
        overlays.show(DialogSpec(title: uiText("AI에게 묻기 문구 고치기"),
                                 message: uiText("고른 PDF 글이 인용으로 가고, 그 아래에 이 질문이 붙어요."),
                                 width: 460, content: AnyView(TextBoxField(box: box, lines: 3...8)), buttons: buttons))
    }

    private func syncTutor() {
        if TutorChoices.on, editor != nil {
            guard tutor == nil else { return }
            tutor = TutorDriver(ai: ai, window: panelWindow, root: model.library.root, noteID: note.id, folder: note.folder,
                                allNoteIDs: { [weak model] in model?.notes.map(\.id) ?? [] },
                                sealed: { nil })
        } else {
            tutor?.detach(); tutor = nil
        }
    }

    private var canvas: some View {
        ZStack {
            let _ = pageTick
            Pal.canvas
            if let content {
                PagesView(content: content, hits: hits, current: hits.indices.contains(hit) ? hit : nil, capture: capture,
                          magnification: $magnification, position: $position, scrollTick: $scrollTick, jump: $jump,
                          editor: editor, editState: editState, bridge: bridge,
                          notify: { overlays.notify($0) }, pagesChanged: { pageTick &+= 1 },
                          askAI: { [id = note.id] question in
                              let panel = ai.panel(id, in: panelWindow)
                              panel.pendingAsk = question
                              withAnimation(.easeOut(duration: 0.2)) { panel.open = true }
                          },
                          quoteAI: { [id = note.id] text in
                              let panel = ai.panel(id, in: panelWindow)
                              let passage = Quotes.clean(text)
                              guard !passage.isEmpty else { return }
                              panel.quote = passage
                              panel.quoteNote = id
                              panel.focusTick += 1
                              withAnimation(.easeOut(duration: 0.2)) { panel.open = true }
                          },
                          editAsk: { editPDFAsk() },
                          translate: { text, spot in translating = TranslatePick(text: text, rect: spot) },
                          audio: audio, resume: resume, bookmarks: bookmarks, left: { [id = note.id] in $0.save(id) },
                          tutor: editState.reading ? nil : tutor)
                .modifier(TranslatePopover(pick: $translating))
            } else {
                ProgressView()
            }
            if let content, content.pageCount > 0 {
                Text("\(position + 1) / \(content.pageCount)")
                    .font(.pen(13, true)).foregroundStyle(Pal.ink)
                    .padding(.horizontal, 14).frame(height: 34)
                    .background(Capsule().fill(Pal.glass))
                    .overlay(Capsule().strokeBorder(Pal.border, lineWidth: 1))
                    .shadow(color: .black.opacity(0.12), radius: 3, y: 1)
                    .opacity(pillShown ? 1 : 0)
                    .animation(.easeOut(duration: 0.2), value: pillShown)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
                    .padding(.trailing, 16).padding(.bottom, 16 + 42 + 10)
                    .allowsHitTesting(false)
            }
            if let url = audio.playing, !recordingOpen {
                ReplayBar(audio: audio, name: note.recordingItems().first { $0.url == url }?.interfaceName ?? uiText("note.recording"))
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom)
                    .padding(.bottom, 16)
            }
            if content != nil {
                ZoomBox(magnification: $magnification, fitPage: fitPage)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
                    .padding(16)
            }
        }
    }

    private func fitPage() {
        guard let stack = bridge.pages, !stack.sideways, stack.frames.indices.contains(position), stack.viewportHeight > 0 else {
            magnification = 1; return
        }
        let height = stack.frames[position].height + 2 * PageStack.gap
        magnification = min(PagesView.maxZoom, max(PagesView.minZoom, stack.viewportHeight / max(height, 1)))
        jump = position
    }

    private var header: some View {
        HStack(spacing: 0) {
            IconButton(icon: "ic_arrow_left", help: uiText("note.back_to_library"), box: 36, size: 20, action: back)
            IconButton(icon: "ic_panel_left", help: railOpen ? uiText("페이지 목록 숨기기 (⌃⌘S)") : uiText("페이지 목록 보기 (⌃⌘S)"),
                       selected: railOpen, box: 36, size: 20, action: toggleRail)
                .padding(.leading, 4)
            VStack(alignment: .leading, spacing: 0) {
                Button(action: renameNote) {
                    Text(note.name).font(.system(size: 15, weight: .semibold)).foregroundStyle(Pal.ink).lineLimit(1)
                        .padding(.horizontal, 6).frame(height: 25).contentShape(Rectangle())
                }
                .buttonStyle(PressStyle(radius: 6))
                .help(uiText("c.rename"))
                Text(note.folder.isEmpty ? uiText("폴더 없음") : FolderPath.label(note.folder))
                    .font(.system(size: 11)).foregroundStyle(Pal.quiet).lineLimit(1)
                    .padding(.horizontal, 6)
            }
            .padding(.leading, 4).padding(.trailing, 8)
            Spacer(minLength: 0)
            if let content, content.pageCount > 0 {
                pageBox(content)
                    .padding(.trailing, 8)
            }
            if let slot = slotInView {
                let marked = bookmarks.contains(slot)
                IconButton(icon: marked ? "ic_bookmark_filled" : "ic_bookmark", help: marked ? uiText("note.remove_bookmark_d") : uiText("note.bookmark_this_page_d"),
                           selected: marked, box: 36, size: 20) { toggleBookmark() }
            }
            if editor != nil {
                IconButton(icon: "ic_book_open", help: editState.reading ? uiText("editor.read_off") : uiText("editor.read"),
                           selected: editState.reading, box: 36, size: 20) { toggleRead() }
            }
            let open = ai.panel(note.id, in: panelWindow).open
            Button { toggleChat() } label: {
                BrimMark(size: 20, tint: open ? Pal.brim : Pal.ink)
                    .frame(width: 48, height: 36)
                    .background(RoundedRectangle(cornerRadius: 8).fill(open ? Pal.active : Pal.neutral))
                    .contentShape(RoundedRectangle(cornerRadius: 8))
            }
            .buttonStyle(PressStyle(radius: 8))
            .help(uiText("브림 ⌘J"))
            .accessibilityLabel(uiText("editor.ai_mac"))
            .accessibilityAddTraits(open ? .isSelected : [])
            .padding(.horizontal, 4)
            MenuButton(icon: "ic_ellipsis_vertical", help: uiText("editor.more"), box: 36) { frame in moreMenu(frame) }
        }
    }

    private func pageBox(_ content: NoteContent) -> some View {
        HStack(spacing: 2) {
            IconButton(icon: "ic_layout_grid", help: uiText("한눈에 보기"), box: 36, size: 18) { showPageManager() }
            Button { showPageManager() } label: {
                Text("\(min(position + 1, content.pageCount)) / \(content.pageCount)")
                    .font(.system(size: 13, weight: .semibold)).foregroundStyle(Pal.ink).monospacedDigit()
                    .frame(minWidth: 64).frame(height: 32)
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressStyle(radius: 6))
            .help(uiText("한눈에 보기"))
        }
        .padding(.horizontal, 2)
        .frame(height: 40)
        .background(RoundedRectangle(cornerRadius: 8).fill(Pal.neutral))
    }

    private func renameNote() {
        guard let editor else {
            LibraryFlows(model: model, overlays: overlays, shelf: .constant(""), open: { _ in }).rename(note)
            return
        }
        let input = NameInput(note.name)
        let overlays = overlays, model = model
        let press = {
            guard let name = input.value else { return }
            overlays.dialog = nil
            guard name != note.name else { return }
            bridge.stack?.commitTyping()
            do { try editor.rename(name); model.reloadNotes() } catch { overlays.notify(uiError(error)) }
        }
        overlays.show(DialogSpec(title: uiText("c.rename"), content: AnyView(NameField(input: input, hint: uiText("editor.rename_title"), submit: press)),
                                 buttons: [DialogButton(label: uiText("c.cancel"), role: .cancel) {},
                                           DialogButton(label: uiText("c.save"), role: .primary, keepOpen: true, run: press)]))
    }

    private var searchBar: some View {
        HStack(spacing: 0) {
            IconButton(icon: "ic_arrow_left", help: uiText("library.close_search")) { closeSearch() }
            HStack(spacing: 0) {
                Icon(name: "ic_search", size: 18, tint: Pal.quiet)
                TextField("", text: $query, prompt: Text(uiText("search.ph")).foregroundStyle(Pal.quiet))
                    .textFieldStyle(.plain).font(.pen(16)).foregroundStyle(Pal.ink)
                    .focused($searchFocused)
                    .onSubmit { step(NSEvent.modifierFlags.contains(.shift) ? -1 : 1) }
                    .onExitCommand { closeSearch() }
                    .padding(.leading, 8)
                IconButton(icon: "ic_x", help: uiText("search.clear"), tint: Pal.quiet, box: 36) { query = ""; searchFocused = true }
                    .opacity(query.isEmpty ? 0 : 1)
            }
            .padding(.leading, 14).padding(.trailing, 4)
            .frame(height: 44)
            .background(RoundedRectangle(cornerRadius: 22).fill(Pal.neutral))
            .padding(.leading, 2).padding(.trailing, 8)
            if finding { ProgressView().controlSize(.small).frame(width: 18, height: 18).padding(.trailing, 8) }
            Text(countText).font(.pen(14)).foregroundStyle(Pal.muted).monospacedDigit().padding(.trailing, 2)
            IconButton(icon: "ic_chevron_up", help: uiText("search.prev")) { step(-1) }.disabled(hits.isEmpty).opacity(hits.isEmpty ? 0.35 : 1)
            IconButton(icon: "ic_chevron_down", help: uiText("search.next")) { step(1) }.disabled(hits.isEmpty).opacity(hits.isEmpty ? 0.35 : 1)
        }
        .onAppear { searchFocused = true }
    }

    private var countText: String {
        if query.trimmingCharacters(in: .whitespaces).isEmpty { return "" }
        if hits.isEmpty { return searched ? uiText("search.none") : "" }
        return "\(hit + 1)/\(hits.count)"
    }

    private func openSearch() { searching = true; searchFocused = true }

    private func closeSearch() {
        searching = false
        query = ""
        hits = []
    }

    private func find() async {
        let words = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !words.isEmpty else { hits = []; searched = false; finding = false; return }
        try? await Task.sleep(for: .milliseconds(280))
        guard !Task.isCancelled, let content else { return }
        finding = true
        let found = await Task.detached(priority: .userInitiated) { content.search(words) }.value
        guard !Task.isCancelled else { return }
        finding = false
        searched = true
        hits = found
        hit = 0
        if let first = found.first { jump = first.position }
    }

    private func step(_ delta: Int) {
        guard !hits.isEmpty else { return }
        hit = (hit + delta + hits.count) % hits.count
        jump = hits[hit].position
    }

    private func flashPill() {
        pillShown = true
        let tick = scrollTick
        Task { @MainActor in
            try? await Task.sleep(for: .seconds(1.5))
            if tick == scrollTick { pillShown = false }
        }
    }

    private func undoKey(redo: Bool) {
        if let text = NSApp.keyWindow?.firstResponder as? NSText, let steps = text.undoManager {
            if redo { steps.redo() } else { steps.undo() }
            return
        }
        bridge.perform(redo ? .redo : .undo)
    }

    private func toggleRead() {
        editState.reading.toggle()
        overlays.notify(editState.reading
            ? (note.kind == .pdf ? uiText("editor.read_on_pdf") : uiText("editor.read_on_note"))
            : uiText("editor.read_off_toast"))
    }

    private func toggleRail() { railOpen.toggle() }

    private func toggleChat() {
        let panel = ai.panel(note.id, in: panelWindow)
        withAnimation(.easeOut(duration: 0.2)) { panel.open.toggle() }
        if panel.open { panel.focusTick += 1 }
    }

    private func moreMenu(_ frame: CGRect) -> MenuSpec {
        MenuSpec(anchor: frame, groups: [
            [MenuEntry(label: uiText("search.ph"), icon: "ic_search") { openSearch() },
             MenuEntry(label: uiText("북마크와 메모지"), icon: "ic_bookmark") { showBookmarks(frame) },
             MenuEntry(label: uiText("이 쪽에 메모지 붙이기"), icon: "ic_sticky_note", enabled: editor != nil && !editState.reading) {
                 bridge.stack?.addPageNote()
             },
             MenuEntry(label: uiText("menu.ask_ai"), icon: "ic_brim") { if !ai.panel(note.id, in: panelWindow).open { toggleChat() } }]
            + (tutor != nil ? [MenuEntry(label: uiText("강의 자막 넣기"), icon: "ic_captions") { showLectures() }] : []),
            reviewEntries(),
            [MenuEntry(label: uiText("menu.fullscreen"), icon: "ic_maximize") { (NSApp.mainWindow ?? NSApp.keyWindow)?.toggleFullScreen(nil) },
             MenuEntry(label: uiText("menu.show_rail"), icon: "ic_panel_left", checked: railOpen) { toggleRail() },
             MenuEntry(label: uiText("한눈에 보기"), icon: "ic_layout_grid") { showPageManager() },
             MenuEntry(label: uiText("페이지 설정"), icon: "ic_settings") { showPageSettings() }]
            + (scheme == .dark ? [MenuEntry(label: uiText("menu.note_invert"), icon: "ic_contrast", checked: noteDark) { NoteDark.set(!noteDark) }] : [])
            + [MenuEntry(label: uiText("menu.zoom_in"), icon: "ic_zoom_in") { magnification = min(PagesView.maxZoom, magnification * 1.25) },
             MenuEntry(label: uiText("menu.zoom_out"), icon: "ic_zoom_out") { magnification = max(PagesView.minZoom, magnification / 1.25) },
             MenuEntry(label: uiText("menu.fit"), icon: "ic_square_dashed", enabled: abs(magnification - 1) > 0.005) { magnification = 1 },
             MenuEntry(label: uiText("쪽 맞춤"), icon: "ic_maximize") { fitPage() }],
            [MenuEntry(label: uiText("pm.add"), icon: "ic_file_plus", enabled: editor != nil && !editState.reading) {
                 overlays.show(pageMenu(frame))
             },
             MenuEntry(label: uiText("menu.media"), icon: "ic_paperclip") { showMedia() }],
        ], icons: [
            MenuEntry(label: uiText("menu.save_pdf"), icon: "ic_file_down") { bridge.stack?.commitTyping(); PDFSaver.save(content?.note ?? note) { overlays.notify($0) } },
            MenuEntry(label: uiText("menu.share"), icon: "ic_share") { bridge.stack?.commitTyping(); PDFSaver.share(content?.note ?? note, at: frame) { overlays.notify($0) } },
            MenuEntry(label: uiText("menu.print"), icon: "ic_printer") { bridge.stack?.commitTyping(); PDFSaver.print(content?.note ?? note) { overlays.notify($0) } },
            MenuEntry(label: uiText("set.title"), icon: "ic_settings") { overlays.openSettings() },
        ])
    }

    private func showLectures() {
        guard let tutor else { return }
        let list = LectureListModel(store: tutor.lectures, noteID: note.id)
        list.notify = { overlays.notify($0) }
        overlays.show(DialogSpec(title: uiText("강의 자막"), width: 480, content: AnyView(LectureList(model: list)),
                                 buttons: [DialogButton(label: uiText("닫기"), role: .cancel) {},
                                           DialogButton(label: uiText("파일 넣기"), role: .primary, keepOpen: true) { list.add() }]))
    }

    private var slotInView: Int? {
        guard let content, !content.order.isEmpty else { return nil }
        return content.order[min(max(0, position), content.order.count - 1)]
    }

    private func toggleBookmark() {
        guard let slot = slotInView else { return }
        guard let editor else { overlays.notify(uiText("note.download_the_note_to_this_mac_to_bookmark_a")); return }
        var next = bookmarks
        let marking = !next.contains(slot)
        if marking { next.insert(slot) } else { next.remove(slot) }
        do {
            try editor.setBookmarks(next)
            bookmarks = next
            overlays.notify(marking ? uiText("note.bookmarked_page", "\(position + 1)") : uiText("note.removed_bookmark_from_page", "\(position + 1)"))
        } catch {
            overlays.notify(uiError(error))
        }
    }

    private func showBookmarks(_ frame: CGRect) {
        let notes = bridge.stack?.notesLayer.notes ?? note.pageNotes()
        let order = content?.order ?? []
        let pages = order.enumerated().filter { entry in bookmarks.contains(entry.element) || notes.contains { $0.slot == entry.element } }
        guard !pages.isEmpty else {
            overlays.notify(uiText("북마크와 메모지가 없어요. 북마크 버튼이나 더 보기 > 이 쪽에 메모지 붙이기로 남겨요.")); return
        }
        overlays.show(MenuSpec(anchor: frame, groups: [pages.flatMap { index, slot in
            (bookmarks.contains(slot) ? [MenuEntry(label: uiText("chat.page", "\(index + 1)"), icon: "ic_bookmark_filled") { jump = index }] : [])
                + notes.filter { $0.slot == slot }.map { n in
                    MenuEntry(label: uiText("chat.page", "\(index + 1)") + " " + n.label.prefix(40), icon: "ic_sticky_note") {
                        jump = index
                        bridge.stack?.openPageNote(n.id)
                    }
                }
        }], width: 280))
    }

    private func showPageSettings() {
        guard let content = bridge.stack?.content ?? content else { return }
        guard let stack = bridge.stack, editor != nil, !editState.reading else {
            overlays.notify(uiText("note.download_the_note_to_this_mac_to_bookmark_a")); return
        }
        let choice = NoteStyleChoice(template: content.template, size: content.size, layout: content.layout ?? .CONTINUOUS,
                                     color: content.background)
        let pdf = note.kind == .pdf
        let picker = pdf ? AnyView(PdfTurnPicker(choice: choice))
            : AnyView(NoteStylePicker(choice: choice, sizeEditable: content.isBlank, showsColor: true, showsKeep: false))
        overlays.show(DialogSpec(title: uiText("페이지 설정"), width: pdf ? 440 : 700, content: picker,
                                 buttons: [DialogButton(label: uiText("c.cancel"), role: .cancel) {},
                                           DialogButton(label: uiText("적용"), role: .primary) {
                                               stack.applyStyle(choice.style, layout: choice.layout)
                                           }]))
    }

    private func showPageManager() {
        guard let content = bridge.stack?.content ?? content else { return }
        bridge.stack?.commitTyping()
        withAnimation(Motion.easeOut) { pageManager = PageManagerModel(content: content, position: position) }
    }

    private func closeOverview() { withAnimation(Motion.easeOut) { pageManager = nil } }

    private func overview(_ model: PageManagerModel, window: CGSize) -> some View {
        let writable = editor != nil && !editState.reading
        return PageOverview(model: model, editable: writable, deletable: writable && note.kind != .pdf, bookmarks: bookmarks, window: window,
                            go: { index in jump = index; closeOverview() },
                            move: { order, slot in bridge.stack?.setPageOrder(order, focus: slot) },
                            duplicate: { bridge.stack?.duplicatePages($0) },
                            remove: { bridge.stack?.removePages($0) },
                            add: { bridge.stack?.addPage(after: max(0, (bridge.stack?.content.order.count ?? 1) - 1)) },
                            close: closeOverview)
    }

    private func reviewEntries() -> [MenuEntry] {
        let live = content?.note ?? note
        let stamp = live.cardStamp
        let count = cardCount?.stamp == stamp ? cardCount?.count ?? 0 : live.reviewCards().count
        cardCount = (stamp, count)
        return [MenuEntry(label: uiText("태그"), icon: "ic_tag") { NoteTagsView.show(notes: [live], model: model, overlays: overlays) },
                MenuEntry(label: uiText("vocab.title"), icon: "ic_book_open", enabled: !note.driveOnly) {
                    bridge.stack?.commitTyping()
                    vocabularyOpen = true
                },
                MenuEntry(label: uiText("복습 카드 (%@)", "\(count)"), icon: "ic_notebook_text", enabled: count > 0) {
                    ReviewCards.show(note: live, editor: editor, current: { editor }, overlays: overlays) { jump = $0 }
                }]
    }

    private func insertMore(_ frame: CGRect) -> [MenuEntry] {
        [MenuEntry(label: uiText("메모지"), icon: "ic_sticky_note") { bridge.stack?.addPageNote() },
         MenuEntry(label: uiText("note.import_image_or_visualization"), icon: "ic_paperclip") { importVisual() },
         MenuEntry(label: uiText("pm.add"), icon: "ic_file_plus", more: true) { overlays.show(pageMenu(frame)) }]
        + (tutor != nil ? [MenuEntry(label: uiText("강의 자막 넣기"), icon: "ic_captions") { showLectures() }] : [])
    }

    private func recordingCard(_ close: @escaping () -> Void) -> AnyView {
        guard let content else { return AnyView(EmptyView()) }
        let slot = bridge.stack?.currentSlot ?? slotInView
        return AnyView(RecordingCard(note: content.note, content: content, audio: audio, slot: slot,
                                     page: (slot.flatMap { content.order.firstIndex(of: $0) } ?? position) + 1,
                                     openMedia: { close(); showMedia() }, close: close))
    }

    private func pageMenu(_ frame: CGRect) -> MenuSpec {
        MenuSpec(anchor: frame, groups: [PageSource.choices(for: note.kind).map { source in
            MenuEntry(label: source.label, icon: source.icon) { bridge.perform(.addPage(source)) }
        }], width: 220)
    }

    private func showMedia() {
        let live = content?.note ?? note
        let audio = audio, overlays = overlays
        overlays.show(DialogSpec(title: uiText("note.recordings_and_attachments"), width: 680,
                                 content: AnyView(MediaList(note: live, desk: model.transcriptionDesk(), audio: audio,
                                                            preview: { name in previewVisual(name, in: live) }) { url in
                                     audio.play(url)
                                     overlays.dialog = nil
                                 }),
                                 buttons: [DialogButton(label: uiText("note.import_image_or_visualization"), enabled: editor != nil, keepOpen: true) {
                                     importVisual()
                                 }, DialogButton(label: uiText("tool.paste"), enabled: editor != nil, keepOpen: true) {
                                     pasteVisual()
                                 }, DialogButton(label: uiText("range.close"), role: .cancel) {}]))
    }

    private func importVisual() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = VisualAttachment.extensions.compactMap { UTType(filenameExtension: $0) }
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            try saveVisual(Data(contentsOf: url, options: .mappedIfSafe), name: url.lastPathComponent)
        } catch { overlays.notify(uiError(error)) }
    }

    private func pasteVisual() {
        let board = NSPasteboard.general
        do {
            if let file = (board.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL])?.first {
                try saveVisual(Data(contentsOf: file, options: .mappedIfSafe), name: file.lastPathComponent)
            } else if let markup = board.string(forType: .string), markup.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix("<") {
                try saveVisual(Data(markup.utf8), name: "붙여넣은 시각화.html")
            } else if let image = NSImage(pasteboard: board), let tiff = image.tiffRepresentation,
                      let png = NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:]) {
                try saveVisual(png, name: "붙여넣은 이미지.png")
            } else if let html = board.data(forType: .html) {
                try saveVisual(html, name: "붙여넣은 시각화.html")
            } else { overlays.notify(uiText("note.copy_an_image_or_html_svg_code_first")) }
        } catch { overlays.notify(uiError(error)) }
    }

    private func saveVisual(_ data: Data, name: String) throws {
        guard let editor else { return }
        let preview = try VisualAttachment(file: data, name: name)
        let stored = try editor.attachVisual(data, name: name)
        showVisual(preview, name: MediaList.displayName(stored))
    }

    private func previewVisual(_ name: String, in note: LocalNote) {
        do {
            guard let source = note.attachmentURL(name) else { throw CocoaError(.fileNoSuchFile) }
            let preview = try VisualAttachment(file: Data(contentsOf: source, options: .mappedIfSafe), name: name)
            showVisual(preview, name: MediaList.displayName(name))
        } catch { overlays.notify(uiError(error)) }
    }

    private func showVisual(_ visual: VisualAttachment, name: String) {
        overlays.show(DialogSpec(title: name, width: 680, content: AnyView(VisualPreview(attachment: visual) { picture in
            let panel = ai.panel(note.id, in: panelWindow)
            panel.visualReference = AIImage(image: picture, label: name)
            panel.referenceNote = note.id
            panel.open = true
            panel.focusTick += 1
            overlays.dialog = nil
        }), buttons: [DialogButton(label: uiText("note.attachments")) { showMedia() }, DialogButton(label: uiText("range.close"), role: .cancel) {}]))
    }
}

struct PageRail: View {
    let content: NoteContent
    let order: [Int]
    let position: Int
    let bookmarks: Set<Int>
    let move: (([Int], Int) -> Void)?
    let go: (Int) -> Void
    @State private var selection: Set<Int> = []
    @State private var anchor: Int?
    @State private var insertion: Int?
    @State private var clicked: Date?
    @Environment(\.accessibilityReduceMotion) private var still

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(Array(order.enumerated()), id: \.element) { index, slot in
                        row(index, slot).id(slot)
                    }
                }
            }
            .scrollIndicators(.never)
            .onAppear { if order.indices.contains(position) { proxy.scrollTo(order[position], anchor: .center) } }
            .onChange(of: position) { _, now in
                guard order.indices.contains(now) else { return }
                if let clicked, Date().timeIntervalSince(clicked) < 0.6 { return }
                clicked = nil
                withAnimation(still ? nil : .easeOut(duration: 0.2)) { proxy.scrollTo(order[now], anchor: .center) }
            }
        }
        .background(Pal.neutral)
    }

    @ViewBuilder private func row(_ index: Int, _ slot: Int) -> some View {
        let thumb = PageThumb(content: content, slot: slot, number: index + 1,
                              chosen: selection.isEmpty ? index == position : selection.contains(slot),
                              marked: bookmarks.contains(slot)) {
            if move != nil, NSEvent.modifierFlags.contains(.shift), let anchor, let start = order.firstIndex(of: anchor) {
                selection = Set(order[min(index, start)...max(index, start)])
            } else if move != nil, NSEvent.modifierFlags.contains(.command) {
                if selection.isEmpty, order.indices.contains(position) { selection.insert(order[position]) }
                if !selection.insert(slot).inserted { selection.remove(slot) }
                anchor = slot
            } else { selection = []; anchor = slot; clicked = Date(); go(index) }
        }
        if let move {
            thumb.onDrag {
                let picked = selection.contains(slot) ? order.filter(selection.contains) : [slot]
                selection = Set(picked)
                let drag = RailDrag(note: content.note.id, slots: picked, source: slot)
                let item = NSItemProvider()
                item.registerDataRepresentation(forTypeIdentifier: RailDrag.type.identifier, visibility: .ownProcess) { done in
                    do { done(try JSONEncoder().encode(drag), nil) } catch { done(nil, error) }
                    return nil
                }
                return item
            }
            .onDrop(of: [RailDrag.type], delegate: RailDrop(index: index, height: (96 / content.aspect(slot: slot)).rounded() + 34,
                insertion: $insertion) { drag, boundary in
                guard drag.note == content.note.id, !drag.slots.contains(slot) else { return }
                let moved = Set(drag.slots), current = content.order
                guard let currentIndex = current.firstIndex(of: slot) else { return }
                let gap = currentIndex + (boundary > index ? 1 : 0)
                var next = current.filter { !moved.contains($0) }
                next.insert(contentsOf: current.filter(moved.contains), at: current.prefix(gap).filter { !moved.contains($0) }.count)
                move(next, drag.source)
            })
            .overlay(alignment: insertion == index ? .top : .bottom) {
                if insertion == index || insertion == index + 1 { Rectangle().fill(Pal.accent).frame(height: 2).allowsHitTesting(false) }
            }
            .help(uiText("note.drag_to_reorder_click_for_multiple_pages_click_for"))
        } else { thumb }
    }
}

struct RailDrag: Codable {
    static let type = UTType(exportedAs: "kr.penlens.page-slots", conformingTo: .json)
    let note: String
    let slots: [Int]
    let source: Int
}

private struct RailDrop: DropDelegate {
    let index: Int
    let height: CGFloat
    @Binding var insertion: Int?
    let move: (RailDrag, Int) -> Void

    func dropUpdated(info: DropInfo) -> DropProposal? {
        insertion = index + (info.location.y >= height / 2 ? 1 : 0)
        return DropProposal(operation: .move)
    }
    func dropExited(info: DropInfo) { insertion = nil }
    func performDrop(info: DropInfo) -> Bool {
        let gap = index + (info.location.y >= height / 2 ? 1 : 0)
        insertion = nil
        guard let item = info.itemProviders(for: [RailDrag.type]).first else { return false }
        item.loadDataRepresentation(forTypeIdentifier: RailDrag.type.identifier) { data, _ in
            guard let data, let drag = try? JSONDecoder().decode(RailDrag.self, from: data) else { return }
            DispatchQueue.main.async { move(drag, gap) }
        }
        return true
    }
}

struct PageThumb: View {
    let content: NoteContent
    let slot: Int
    let number: Int
    let chosen: Bool
    var marked = false
    var current = false
    var width: CGFloat = 96
    let open: () -> Void
    @State private var image: NSImage?
    @State private var edits = 0
    @Environment(\.colorScheme) private var scheme
    @AppStorage(NoteDark.key) private var noteDark = true
    private var dark: Bool { scheme == .dark && noteDark }

    var body: some View {
        let aspect = max(0.05, content.aspect(slot: slot))
        VStack(spacing: 0) {
            ZStack {
                RoundedRectangle(cornerRadius: 4).fill(Pal.paper)
                if let image { Image(nsImage: image).resizable().interpolation(.high).aspectRatio(contentMode: .fit) }
                RoundedRectangle(cornerRadius: 4).strokeBorder(Pal.border, lineWidth: 1)
                if current { RoundedRectangle(cornerRadius: 4).strokeBorder(Pal.accent, lineWidth: 2) }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            HStack(spacing: 4) {
                Text("\(number)").font(.pen(width > 120 ? 14 : 12, true)).foregroundStyle(chosen ? Pal.accent : Pal.muted)
                if marked { Icon(name: "ic_bookmark_filled", size: 12, tint: Pal.accent) }
                if current { Text(uiText("현재")).font(.system(size: width > 120 ? 13 : 11, weight: .semibold)).foregroundStyle(Pal.accent) }
            }
            .frame(height: width > 120 ? 26 : 20, alignment: .bottom)
        }
        .padding(6)
        .frame(height: (width / aspect).rounded() + (width > 120 ? 40 : 34))
        .background {
            if chosen {
                RoundedRectangle(cornerRadius: 10).fill(Pal.active)
                RoundedRectangle(cornerRadius: 10).strokeBorder(Pal.chosen, lineWidth: 1)
            }
        }
        .contentShape(Rectangle())
        .onTapGesture(perform: open)
        .accessibilityElement(children: .ignore)
        .accessibilityAddTraits(.isButton)
        .accessibilityAction { open() }
        .accessibilityLabel(marked ? uiText("note.page_bookmarked", "\(number)") : uiText("chat.page", "\(number)"))
        .onReceive(NotificationCenter.default.publisher(for: EditablePageStack.pagesEdited)) { note in
            if (note.object as AnyObject?) === content, (note.userInfo?["slots"] as? [Int])?.contains(slot) == true { edits &+= 1 }
        }
        .task(id: "\(ObjectIdentifier(content))/\(slot)/\(dark)/\(Int(width))/\(edits)") {
            if edits > 0 { try? await Task.sleep(for: .milliseconds(400)); if Task.isCancelled { return } }
            let content = content, slot = slot, dark = dark, pixels = Int(width * 2)
            let cg = await Task.detached(priority: .utility) { content.image(slot: slot, width: pixels, dark: dark) }.value
            if !Task.isCancelled, let cg { image = NSImage(cgImage: cg, size: CGSize(width: CGFloat(cg.width) / 2, height: CGFloat(cg.height) / 2)) }
        }
    }
}

struct MediaList: View {
    let note: LocalNote
    let desk: TranscriptionDesk?
    let audio: RecordingPlayer
    let preview: (String) -> Void
    let play: (URL) -> Void
    @State private var open: String?

    var body: some View {
        let items = note.recordingItems()
        let linked = Set(items.flatMap { $0.transcripts.map(\.attachment) })
        VStack(spacing: 0) {
            ForEach(items) { item in
                RecordingRow(note: note, item: item, desk: desk, audio: audio, play: play, open: $open)
            }
            ForEach(Self.userFiles(note).filter { !linked.contains($0) }, id: \.self) { name in
                let visual = VisualAttachment.extensions.contains((name as NSString).pathExtension.lowercased())
                row(icon: "ic_paperclip", title: Self.displayName(name), detail: uiText("note.attachment")) {
                    if visual { preview(name) } else { open(name) }
                }.contextMenu { Button(uiText("note.open_original_file")) { open(name) } }
            }
        }
        .padding(.bottom, 8)
    }

    private func row(icon: String, title: String, detail: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 14) {
                Icon(name: icon, size: 22, tint: Pal.ink)
                VStack(alignment: .leading, spacing: 3) {
                    Text(title).font(.pen(17)).foregroundStyle(Pal.ink).lineLimit(1)
                    Text(detail).font(.pen(13)).foregroundStyle(Pal.muted)
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 24).padding(.vertical, 12)
            .frame(minHeight: 48)
            .contentShape(Rectangle())
        }
        .buttonStyle(RowStyle(radius: 0))
    }

    static func userFiles(_ note: LocalNote) -> [String] {
        note.attachmentNames().filter { name in
            !(name.hasPrefix("penlens-") || name.hasPrefix("image-") && name.hasSuffix(".tmp"))
        }
    }

    static func displayName(_ name: String) -> String {
        guard let dash = name.firstIndex(of: "-") else { return name }
        let head = name[..<dash]
        return head.count >= 10 && head.allSatisfy(\.isNumber) ? String(name[name.index(after: dash)...]) : name
    }

    static func recordingTitle(_ url: URL) -> String {
        let millis = Double(url.deletingPathExtension().lastPathComponent) ?? 0
        return Date(timeIntervalSince1970: millis / 1000).formatted(.dateTime.year().month().day().hour().minute().locale(InterfaceLanguage.shared.locale))
    }

    static func duration(_ url: URL) -> String {
        guard let player = try? AVAudioPlayer(contentsOf: url) else { return "" }
        let seconds = Int(player.duration.rounded())
        return String(format: "%d:%02d", seconds / 60, seconds % 60)
    }

    private func open(_ name: String) {
        guard let source = note.attachmentURL(name) else { return }
        let folder = FileManager.default.temporaryDirectory.appending(path: "PenLens-\(note.id)")
        ErrorLog.attempt("note.attachment.open") { try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true) }
        let copy = folder.appending(path: Self.displayName(name).replacingOccurrences(of: "/", with: "-"))
        ErrorLog.attempt("note.attachment.open") { try FileManager.default.removeItem(at: copy) }
        if ErrorLog.attempt("note.attachment.open", { try FileManager.default.copyItem(at: source, to: copy) }) { NSWorkspace.shared.open(copy) }
    }
}

@MainActor
enum PDFSaver {
    private static func fileName(_ note: LocalNote) -> String { note.name.replacingOccurrences(of: "/", with: "-") + ".pdf" }

    private static func export(_ note: LocalNote, to url: URL) async throws {
        try await Task.detached(priority: .userInitiated) { _ = try NoteContent(note: note).exportPDF(to: url) }.value
    }

    private static func temporary(_ note: LocalNote) async throws -> URL {
        let folder = FileManager.default.temporaryDirectory.appending(path: "PenLens-out-\(note.id)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let url = folder.appending(path: fileName(note))
        ErrorLog.attempt("note.export") { try FileManager.default.removeItem(at: url) }
        try await export(note, to: url)
        return url
    }

    static func save(_ note: LocalNote, notify: ((String) -> Void)? = nil, done: (() -> Void)? = nil) {
        let panel = NSSavePanel()
        panel.allowedContentTypes = [.pdf]
        panel.nameFieldStringValue = fileName(note)
        guard panel.runModal() == .OK, let url = panel.url else { return }
        Task {
            do {
                try await export(note, to: url)
                notify?(uiText("note.pdf_exported"))
                done?()
                NSWorkspace.shared.activateFileViewerSelecting([url])
            } catch {
                notify?(uiError(error))
            }
        }
    }

    static func share(_ note: LocalNote, at anchor: CGRect, notify: @escaping (String) -> Void) {
        Task {
            do {
                let url = try await temporary(note)
                guard let view = NSApp.keyWindow?.contentView else { return }
                let y = view.isFlipped ? anchor.minY : view.bounds.height - anchor.maxY
                let rect = CGRect(x: anchor.minX, y: y, width: anchor.width, height: anchor.height)
                NSSharingServicePicker(items: [url]).show(relativeTo: rect, of: view, preferredEdge: .minY)
            } catch {
                notify(uiError(error))
            }
        }
    }

    static func print(_ note: LocalNote, notify: @escaping (String) -> Void) {
        Task {
            do {
                let url = try await temporary(note)
                guard let document = PDFDocument(url: url), let window = NSApp.keyWindow,
                      let operation = document.printOperation(for: NSPrintInfo.shared, scalingMode: .pageScaleToFit, autoRotate: true)
                else { notify(uiText("note.cannot_prepare_the_print_job")); return }
                operation.runModal(for: window, delegate: nil, didRun: nil, contextInfo: nil)
            } catch {
                notify(uiError(error))
            }
        }
    }
}

private struct ReplayBar: View {
    let audio: RecordingPlayer
    let name: String

    var body: some View {
        HStack(spacing: 12) {
            Text(name).font(.pen(14, true)).foregroundStyle(Pal.ink).lineLimit(1).frame(maxWidth: 140, alignment: .leading)
            Button(audio.running ? uiText("note.pause") : uiText("note.play")) { audio.pauseOrResume() }.controlSize(.small)
            Text(PlayClock.text(audio.position)).font(.pen(13)).monospacedDigit().foregroundStyle(Pal.muted)
            Slider(value: Binding(get: { audio.position }, set: { audio.seek(to: $0, play: false) }),
                   in: 0...max(audio.duration, 0.1))
                .controlSize(.small).frame(width: 260)
                .accessibilityLabel(uiText("note.recording_playback_position"))
            Text(PlayClock.text(audio.duration)).font(.pen(13)).monospacedDigit().foregroundStyle(Pal.muted)
            Button(uiText("range.close")) { audio.stop() }.controlSize(.small)
        }
        .padding(.horizontal, 18).frame(height: 48)
        .background(Capsule().fill(Pal.glass))
        .overlay(Capsule().strokeBorder(Pal.border, lineWidth: 1))
        .shadow(color: .black.opacity(0.12), radius: 3, y: 1)
    }
}

private struct ZoomBox: View {
    @Binding var magnification: CGFloat
    let fitPage: () -> Void

    var body: some View {
        HStack(spacing: 2) {
            IconButton(icon: "ic_minus", help: uiText("menu.zoom_out"), box: 36, size: 16) {
                magnification = max(PagesView.minZoom, magnification / 1.25)
            }
            Button { magnification = 1 } label: {
                Text("\(Int((magnification * 100).rounded()))%")
                    .font(.system(size: 12, weight: .semibold)).foregroundStyle(Pal.ink).monospacedDigit()
                    .frame(width: 52, height: 30).contentShape(Rectangle())
            }
            .buttonStyle(PressStyle(radius: 6))
            .help(uiText("menu.fit"))
            IconButton(icon: "ic_plus", help: uiText("menu.zoom_in"), box: 36, size: 16) {
                magnification = min(PagesView.maxZoom, magnification * 1.25)
            }
            Rectangle().fill(Pal.border).frame(width: 1, height: 24).padding(.horizontal, 2)
            Button(action: fitPage) {
                Text(uiText("쪽 맞춤")).font(.system(size: 13, weight: .semibold)).foregroundStyle(Pal.accent)
                    .padding(.horizontal, 6).frame(height: 27).contentShape(Rectangle())
            }
            .buttonStyle(PressStyle(radius: 6))
            .help(uiText("한 쪽이 창 높이에 다 보이게 해요"))
        }
        .padding(.horizontal, 3)
        .frame(height: 42)
        .background(RoundedRectangle(cornerRadius: 12).fill(Pal.paper))
        .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Pal.border, lineWidth: 1))
        .shadow(color: .black.opacity(0.12), radius: 4, y: 1)
    }
}

struct PanelEdge: View {
    static let standard: Double = 400
    @Binding var width: Double
    let range: ClosedRange<CGFloat>
    let onLeft: Bool
    @State private var start: Double?
    @State private var hovering = false

    var body: some View {
        let active = start != nil || hovering
        ZStack(alignment: .leading) {
            Pal.paper
            Rectangle().fill(Pal.border).frame(width: 1)
            Capsule().fill(active ? Pal.accent : Pal.border).frame(width: 4, height: 40).frame(maxWidth: .infinity)
        }
        .frame(width: 10)
        .contentShape(Rectangle())
        .onHover { inside in
            guard inside != hovering else { return }
            hovering = inside
            if inside { NSCursor.resizeLeftRight.push() } else { NSCursor.pop() }
        }
        .onTapGesture(count: 2) { width = Self.standard }
        .gesture(DragGesture(minimumDistance: 1, coordinateSpace: .global)
            .onChanged { drag in
                let from = start ?? min(max(width, Double(range.lowerBound)), Double(range.upperBound))
                if start == nil { start = from }
                width = min(max(from + (onLeft ? drag.translation.width : -drag.translation.width), Double(range.lowerBound)), Double(range.upperBound))
            }
            .onEnded { _ in start = nil })
        .accessibilityElement()
        .accessibilityLabel(uiText("note.resize_ai_panel"))
    }
}
