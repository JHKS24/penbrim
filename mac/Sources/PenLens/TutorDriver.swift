import AppKit
import PenLensSync
import SwiftUI

@MainActor
final class TutorDriver: TutorOverlayHost {
    let overlay = TutorOverlay(frame: .zero)
    weak var stack: EditablePageStack?
    private let ai: AIModel
    private let window: UUID
    private let noteID: String
    private let folder: String
    private let logs: TutorLogStore
    let lectures: LectureTextStore
    private let allNoteIDs: () -> [String]
    private let sealed: () -> Bool?
    private var task: Task<Void, Never>?
    private var token = 0
    private var logCache: TutorLog?
    private var locateInput: LocateInput?

    private struct LocateInput { let slot: Int; let jpeg: String; let picture: Size; let band: Int; let page: Size; let grid: PenLensSync.Grid }

    init(ai: AIModel, window: UUID, root: URL, noteID: String, folder: String, allNoteIDs: @escaping () -> [String], sealed: @escaping () -> Bool?) {
        self.ai = ai; self.window = window; self.noteID = noteID; self.folder = folder; self.allNoteIDs = allNoteIDs; self.sealed = sealed
        logs = TutorLogStore(documents: root)
        lectures = LectureTextStore(documents: root)
        overlay.host = self
    }

    private var fake: Bool { TestMode.defaults.bool(forKey: "tutor.fake") }

    func tutorPageRect(slot: Int) -> CGRect? {
        guard let stack, let i = stack.content.order.firstIndex(of: slot), stack.frames.indices.contains(i) else { return nil }
        return overlay.convert(stack.frames[i], from: stack)
    }

    func tutorReveal(slot: Int, region: Region) {
        guard let stack, let i = stack.content.order.firstIndex(of: slot), stack.frames.indices.contains(i) else { return }
        let f = stack.frames[i]
        let box = CGRect(x: f.minX + CGFloat(region.left) * f.width, y: f.minY + CGFloat(region.top) * f.height,
                         width: CGFloat(region.right - region.left) * f.width, height: CGFloat(region.bottom - region.top) * f.height)
        stack.scrollToVisible(box.insetBy(dx: -60, dy: -120))
    }

    func tutorSlotInView() -> Int? { stack?.currentSlot }

    func tutorDarkPage() -> Bool { NoteDark.on }

    private func number(_ slot: Int) -> Int { (stack?.content.order.firstIndex(of: slot) ?? 0) + 1 }

    private func picture(_ slot: Int) -> CGImage? {
        guard let stack else { return nil }
        let aspect = stack.content.aspect(slot: slot)
        let longest: CGFloat = 1600
        let w = Int((aspect >= 1 ? longest : longest * aspect).rounded()), h = Int((aspect >= 1 ? longest / aspect : longest).rounded())
        guard w > 8, h > 8, let c = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                                              space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        c.setFillColor(.white); c.fill(CGRect(x: 0, y: 0, width: w, height: h))
        c.translateBy(x: 0, y: CGFloat(h)); c.scaleBy(x: 1, y: -1)
        stack.content.draw(slot: slot, in: c, rect: CGRect(x: 0, y: 0, width: w, height: h))
        return c.makeImage()
    }

    private struct Choice { let provider: ChatProvider; let model: String; let effort: String?; let p: String }

    private func choice() -> Choice? {
        if let picked = TutorChoices.choice, ai.ready(picked.provider), let provider = ChatProvider(rawValue: picked.provider) {
            return Choice(provider: provider, model: picked.model, effort: picked.effort.flatMap { $0 == "auto" ? nil : $0 }, p: picked.provider)
        }
        let panel = TestMode.defaults.string(forKey: "ai-panel-provider")
        let p = [panel].compactMap { $0 }.first { ai.ready($0) && !ai.model($0).isEmpty } ?? ai.providers.first { ai.ready($0) && !ai.model($0).isEmpty }
        guard let p, let provider = ChatProvider(rawValue: p) else { return nil }
        let level = ai.effort(p)
        return Choice(provider: provider, model: ai.model(p), effort: level == "auto" ? nil : level, p: p)
    }

    func tutorAsk(_ kind: TutorKind, typed: String) {
        guard let slot = tutorSlotInView() else { return }
        let choice = fake ? nil : choice()
        guard let choice else { ask(kind, typed: typed, slot: slot, choice: nil, plan: nil, consented: false); return }
        let plan = plan(slot: slot, choice: choice)
        if ai.agreed(choice.p) { ask(kind, typed: typed, slot: slot, choice: choice, plan: plan, consented: false); return }
        askConsent(kind, typed: typed, choice: choice, plan: plan)
    }

    private func plan(slot: Int, choice: Choice) -> TutorPlan {
        let chat = ai.panel(noteID, in: window)
        let space = ai.conversations.read(chat.space)
        let log = log()
        return TutorPlan.make(provider: choice.p, model: choice.model, effort: choice.effort, slot: slot,
                              sees: ai.service.tutorSees(provider: choice.provider, model: choice.model),
                              lecture: !((try? lectures.list(noteID)) ?? []).isEmpty, wholeNote: chat.scope.sendsWholeNote,
                              compatible: choice.provider == .compatible, references: chat.references,
                              historyOn: space.conversations.first { $0.id == chat.thread }?.history ?? true,
                              hasHistory: !space.history(for: chat.thread).isEmpty, hasMemos: !space.memos.isEmpty,
                              hasEarlier: log.keep == true && !log.sessions.isEmpty, hasMemory: !memory().isEmpty)
    }

    private func memory() -> String {
        TutorMemory.gather(ai.memos(noteID).filter(\.included).map(\.text), folder: folder, memory: logs.memoryEverywhere(allNoteIDs()))
    }

    private func askConsent(_ kind: TutorKind, typed: String, choice: Choice, plan: TutorPlan) {
        guard let show = stack?.dialog else { return }
        let page = plan.picture ? picture(plan.slot) : nil
        let parts = plan.items(page: uiText("%d쪽", number(plan.slot))).map(BrimWords.consent)
        let remember = ConsentChoice()
        show(DialogSpec(title: uiText("chat.send_to", "\(ai.label(choice.p))"), width: 600,
                        content: AnyView(ConsentView(parts: parts, image: page, choice: remember)), buttons: [
            DialogButton(label: uiText("c.cancel"), role: .cancel) {},
            DialogButton(label: uiText("chat.send.chat"), role: .primary) { [weak self] in
                guard let self else { return }
                guard let picked = self.choice() else { self.tutorAsk(kind, typed: typed); return }
                let now = self.plan(slot: plan.slot, choice: picked)
                guard now == plan else { self.askConsent(kind, typed: typed, choice: picked, plan: now); return }
                if remember.on { self.ai.agree(choice.p) }
                self.ask(kind, typed: typed, slot: plan.slot, choice: choice, plan: plan, consented: true)
            },
        ]))
    }

    private func ask(_ kind: TutorKind, typed: String, slot: Int, choice: Choice?, plan: TutorPlan?, consented: Bool) {
        guard let stack else { return }
        tutorStop()
        token += 1
        let asked = token
        overlay.preparing(slot: slot)
        guard fake || choice != nil else { overlay.finish(uiText("과외에 쓸 AI가 연결되어 있지 않아요. 설정에서 연결해 주세요.")); return }
        let sees = fake || plan?.picture == true
        let content = stack.content
        let isPDF = content.note.kind == .pdf
        let aspect = Float(content.aspect(slot: slot))
        let strokes = stack.editor.strokes(slot: slot)
        let typedBlocks = content.textBoxes(slot: slot).map(\.text)
        let page = picture(slot)
        let n = number(slot)
        Task { [weak self] in
            let lines: [(String, Region)] = isPDF ? content.pdfTextLines(slot: slot).map { ($0.0, Region(Float($0.1.minX), Float($0.1.minY), Float($0.1.maxX), Float($0.1.maxY))) } : []
            guard let self, asked == self.token else { return }
            let anchors = PageAnchors(number: n, printed: TutorAnchors.printed(lines),
                                      written: TutorAnchors.written(InkLines.group(strokes, aspect: aspect)), grid: PenLensSync.Grid.forAspect(aspect))
            var marked: CGImage?
            if let page, sees {
                marked = TutorPicture.mark(page, anchors: anchors)
                if let marked, !self.fake, let helper = TutorChoices.pointChoice, self.ai.ready(helper.provider), self.ai.agreed(helper.provider),
                   let jpeg = try? ChatService.tutorJPEG(marked) {
                    self.locateInput = LocateInput(slot: slot, jpeg: jpeg, picture: Size(width: marked.width, height: marked.height),
                                                   band: TutorPicture.band(page), page: Size(width: page.width, height: page.height), grid: anchors.grid)
                } else { self.locateInput = nil }
            }
            let question: String
            switch kind {
            case .explain: question = uiText("과외: %d쪽을 단계별로 설명해 줘.", n)
            case .check: question = uiText("과외: %d쪽에 내가 쓴 풀이를 봐 줘. 틀린 곳을 짚고 다음 단계 힌트를 줘.", n)
            case .ask: question = uiText("과외 (%d쪽): %@", n, typed)
            }
            let notice = [isPDF && anchors.printed.isEmpty ? uiText("이 쪽은 글자 위치를 몰라 격자로 가리켜요.") : nil,
                          sees ? nil : uiText("이 모델은 사진을 못 봐서 글자 줄만 보냈어요.")].compactMap { $0 }.joined(separator: "\n")
            self.overlay.begin(slot: slot, anchors: anchors, notice: notice.isEmpty ? nil : notice, kind: kind, question: question)
            let pageText = (lines.map(\.0) + typedBlocks).joined(separator: "\n")
            let context = [anchors.describe(picture: marked != nil), self.extra(slot: slot, pageText: pageText)].filter { !$0.isEmpty }.joined(separator: "\n\n")
            self.task = Task { [weak self] in
                guard let self else { return }
                var raw = ""
                var notePDF: URL?
                defer { if let notePDF { try? FileManager.default.removeItem(at: notePDF) } }
                do {
                    if self.fake {
                        for piece in TutorFake.pieces(TutorFake.script(anchors, korean: InterfaceLanguage.shared.locale.language.languageCode?.identifier != "en")) {
                            try await Task.sleep(nanoseconds: 60_000_000)
                            raw = piece
                            guard asked == self.token else { return }
                            self.overlay.receive(raw)
                        }
                    } else if let choice, let plan {
                        let chat = self.ai.panel(self.noteID, in: self.window)
                        var ask = ChatAsk(provider: choice.provider, model: choice.model, effort: choice.effort, question: question,
                                          image: marked.map { ChatImage(image: $0, label: uiText("%d쪽", n)) }, noteText: context, pdf: nil,
                                          web: false, includeHistory: chat.references, space: chat.space, conversationId: chat.thread,
                                          by: self.ai.answerer(choice.p))
                        ask.pageSlot = slot
                        ask.sourceNoteID = self.noteID
                        ask.tutorKind = kind.rawValue
                        ask.tutorSessionID = self.overlay.sessionID
                        ask.tutorLog = self.log()
                        ask.contextWindow = self.ai.models.metadata(choice.provider, choice.model)?.contextWindow
                        ask.tutorEarlier = plan.earlier
                        ask.consented = consented
                        if plan.pdf {
                            self.overlay.waiting(uiText("chat.preparing_the_note_pdf"))
                            ask.pdfPageOrder = content.order
                            if let reused = await self.ai.service.reusableNotePDF(for: ask, in: content) {
                                ask.pdf = reused
                            } else {
                                let made = try await AIModel.notePDF(note: content.note, content: content, requestID: self.overlay.sessionID,
                                                                     for: self.noteID)
                                notePDF = made.url; ask.pdf = made.url; ask.pdfParts = made.parts
                            }
                            guard asked == self.token else { return }
                            self.overlay.waiting(uiText("생각하는 중"))
                        }
                        let memos = plan.memory ? self.memory() : ""
                        for try await event in self.ai.service.tutor(ask, memos: memos) {
                            guard asked == self.token else { return }
                            switch event {
                            case .text(let piece): raw += piece; self.overlay.receive(raw)
                            case .done(let answer): raw = answer; self.overlay.receive(raw)
                            case .notice: break
                            }
                        }
                    }
                    guard asked == self.token else { return }
                    self.overlay.finish(nil)
                } catch {
                    guard asked == self.token else { return }
                    self.overlay.finish(error is CancellationError ? uiText("멈췄어요.") : AIModel.message(error))
                }
                if asked == self.token { self.task = nil }
            }
        }
    }

    private func extra(slot: Int, pageText: String) -> String {
        let files = (try? lectures.list(noteID)) ?? []
        let passages = files.isEmpty ? "" : LectureText.passagesFor(pageText: pageText, files: files)
        return [TutorPrefs.pictureLine(TutorChoices.picture),
                passages.isEmpty ? "" : "Lecture transcript passages for this page:\n" + passages].filter { !$0.isEmpty }.joined(separator: "\n\n")
    }

    func tutorStop() {
        task?.cancel(); task = nil
    }

    func detach() {
        token += 1
        tutorStop()
        try? ai.conversations.dropHeldTutorTurns(noteID)
        overlay.close()
        overlay.removeFromSuperview()
    }

    func tutorFindQuote(slot: Int, line: Region, quote: String) -> Region? {
        guard let content = stack?.content, content.note.kind == .pdf else { return nil }
        let h = line.bottom - line.top
        return content.findPDFText(slot: slot, quote).filter { b in
            let y = Float(b.midY)
            return y >= line.top - h * 0.5 && y <= line.bottom + h * 0.5
        }.min { $0.minX < $1.minX }.map { Region(Float($0.minX), Float($0.minY), Float($0.maxX), Float($0.maxY)) }
    }

    func tutorLocate(slot: Int, area: Region, from: String, to: String, said: String, found: @escaping (Region) -> Void) {
        guard let input = locateInput, input.slot == slot, let helper = TutorChoices.pointChoice, ai.agreed(helper.provider),
              let provider = ChatProvider(rawValue: helper.provider) else { return }
        let named = from == to ? "G:" + from : "G:\(from)-\(to)"
        Task { [weak self] in
            guard let self, let answer = try? await self.ai.service.locate(provider: provider, model: helper.model, effort: helper.effort,
                                                                           pictureJpeg: input.jpeg, area: named, said: said) else { return }
            if let box = TutorLocate.box(answer: answer, picture: input.picture, band: input.band, page: input.page,
                                         grid: input.grid, from: from, to: to) { found(box) }
        }
    }

    func tutorRemember(_ text: String, shared: Bool) {
        let tag: TutorMemory.Tag = shared || folder.isEmpty ? .shared : .topic(folder)
        do { try ai.addMemo(noteID, TutorMemory.compose(tag, body: text)); stack?.notify(uiText("기억해 둘게요.")) }
        catch { stack?.notify(error.localizedDescription) }
    }

    func tutorTopic() -> String { folder }

    private func log() -> TutorLog {
        if let logCache { return logCache }
        let read = logs.read(noteID)
        logCache = read
        return read
    }

    func tutorKeeps() -> Bool? { log().keep }

    func tutorSetKeeps(_ keep: Bool) {
        do {
            try logs.choose(noteID, keep: keep)
            if keep { try ai.conversations.keepHeldTutorTurns(noteID) } else { try ai.conversations.dropHeldTutorTurns(noteID) }
        } catch { stack?.notify(error.localizedDescription) }
        logCache = nil
    }

    func tutorSealed() -> Bool? { sealed() }

    func tutorFinished(_ record: TutorRecord, pin: Bool) {
        guard log().keep == true else { return }
        let session = TutorSession(id: record.id, at: record.at, slot: record.slot, page: number(record.slot), kind: record.kind.rawValue,
                                   question: record.question, by: choice().map { ai.answerer($0.p) } ?? "", raw: record.raw,
                                   steps: record.steps.map { TutorLogStep(region: $0.0, mark: $0.1?.rawValue ?? "none") }, pinned: pin)
        do { try logs.append(noteID, session: session) } catch { stack?.notify(error.localizedDescription) }
        logCache = nil
        if pin { stack?.notify(uiText("이 쪽 왼쪽 가장자리에 저장했어요. 누르면 다시 짚어 줘요.")) }
    }

    func tutorPinned(slot: Int) -> [TutorRecord] {
        let log = log()
        guard log.keep == true else { return [] }
        return log.sessions.filter { $0.pinned && $0.slot == slot }.map { s in
            TutorRecord(id: s.id, at: s.at, slot: s.slot, kind: TutorKind(rawValue: s.kind) ?? .explain, question: s.question, raw: s.raw,
                        steps: s.steps.map { ($0.region, TutorPointer.Mark(rawValue: $0.mark)) }, pinned: true)
        }
    }

    func tutorUnpin(_ record: TutorRecord) {
        do { try logs.pin(noteID, id: record.id, pinned: false) } catch { stack?.notify(error.localizedDescription) }
        logCache = nil
    }
}
