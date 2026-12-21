import PenLensSync
import SwiftUI

@MainActor
struct CardStore {
    let note: LocalNote
    let editor: NoteEditor?
    let library: NoteLibrary
    var current: (() -> NoteEditor?)? = nil

    private var live: NoteEditor? { current.map { $0() } ?? editor }

    func cards() -> [ReviewCard] { note.reviewCards() }

    func order() -> [Int] { live?.content.order ?? NoteContent(note: note).order }

    func save(_ card: ReviewCard, previous: ReviewCard? = nil) throws {
        if let editor = live { try editor.saveCard(card, previous: previous) } else { try library.saveCard(id: note.id, card, previous: previous) }
    }

    func remove(_ card: ReviewCard) throws {
        if let editor = live { try editor.removeCard(card) } else { try library.removeCard(id: note.id, card) }
    }
}

enum ReviewCards {
    @MainActor static func show(note: LocalNote, editor: NoteEditor?, current: (() -> NoteEditor?)? = nil, overlays: Overlays,
                                goTo: @escaping (Int) -> Void) {
        let library = NoteLibrary(root: note.directory.deletingLastPathComponent())
        show(store: CardStore(note: note, editor: editor, library: library, current: current), at: 0, overlays: overlays, goTo: goTo)
    }

    @MainActor static func show(store: CardStore, at index: Int, overlays: Overlays, goTo: @escaping (Int) -> Void) {
        let cards = store.cards()
        guard !cards.isEmpty else { overlays.notify(uiText("아직 복습 카드가 없어요. 브림의 답 아래 카드 만들기로 만들어요.")); return }
        let deck = CardDeck(cards: cards, index: min(max(0, index), cards.count - 1), order: store.order())
        overlays.show(DialogSpec(title: nil, width: 548, content: AnyView(CardViewer(deck: deck, store: store, goTo: goTo))))
    }

    @MainActor static func make(pairs: [BrimCards.Pair], front: String, back: String, slot: Int?, note: LocalNote,
                                editor: NoteEditor?, current: (() -> NoteEditor?)? = nil, library: NoteLibrary, overlays: Overlays) {
        let store = CardStore(note: note, editor: editor, library: library, current: current)
        if pairs.isEmpty {
            edit(nil, front: front, back: back, slot: slot, store: store, overlays: overlays) {
                overlays.notify(uiText("복습 카드를 저장했어요."))
            }
            return
        }
        let picks = CardPicks(pairs: pairs)
        func buttons(_ picks: CardPicks) -> [DialogButton] {
            let count = picks.chosen.count
            return [DialogButton(label: uiText("c.cancel"), role: .cancel) {},
                    DialogButton(label: uiText("카드 %@장 저장", "\(count)"), role: .primary, enabled: count > 0) {
                        save(picks.chosen, slot: slot, store: store, overlays: overlays)
                    }]
        }
        picks.changed = { [weak picks] in if let picks { overlays.dialog?.buttons = buttons(picks) } }
        overlays.show(DialogSpec(title: uiText("복습 카드 만들기"),
                                 message: uiText("답에서 앞면과 뒷면 %@쌍을 찾았어요. 저장할 카드만 남겨 주세요.", "\(pairs.count)"),
                                 width: 560, content: AnyView(CardPickList(picks: picks)), buttons: buttons(picks)))
    }

    @MainActor private static func save(_ chosen: [BrimCards.Pair], slot: Int?, store: CardStore, overlays: Overlays) {
        var saved = 0
        var problem: String?
        for pair in chosen {
            let card = ReviewCard.make(front: String(pair.front.prefix(ReviewCardFiles.maxFront)),
                                       back: String(pair.back.prefix(ReviewCardFiles.maxBack)), slot: slot)
            do { try store.save(card); saved += 1 } catch { problem = uiError(error); break }
        }
        if let problem {
            overlays.notify(saved > 0 ? uiText("카드 %1$@장을 저장하고 멈췄어요: %2$@", "\(saved)", problem) : problem)
        } else {
            overlays.notify(uiText("복습 카드 %@장을 저장했어요.", "\(saved)"))
        }
    }

    @MainActor static func edit(_ card: ReviewCard?, front: String, back: String, slot: Int?, store: CardStore, overlays: Overlays,
                                done: @escaping () -> Void) {
        let frontBox = TextBox(text: front)
        let backBox = TextBox(text: back)
        let clash = CardClashModel()
        let cancel = DialogButton(label: uiText("c.cancel"), role: .cancel) {}
        func draft(over base: ReviewCard?) -> ReviewCard? {
            let f = frontBox.text.trimmingCharacters(in: .whitespacesAndNewlines)
            let b = backBox.text.trimmingCharacters(in: .whitespacesAndNewlines)
            let next = ReviewCardClash.mine(front: f, back: b, over: base ?? ReviewCard.make(front: f, back: b, slot: slot))
            if let problem = ReviewCardFiles.problem(next) { frontBox.error = uiMessage(problem); return nil }
            return next
        }
        func write(_ next: ReviewCard, previous: ReviewCard?, tried: Bool = false) {
            do {
                try store.save(next, previous: previous)
                overlays.dialog = nil
                done()
            } catch {
                switch ReviewCardClash.after(ErrorCode.of(error), card: card, in: store.cards(), tried: tried) {
                case .again: write(next, previous: previous, tried: true)
                case .clash: if let card { met(card) }
                case .error: frontBox.error = uiError(error)
                }
            }
        }
        func met(_ card: ReviewCard) {
            switch ReviewCardClash.find(card, in: store.cards()) {
            case .changed(let latest):
                clash.latest = latest
                frontBox.error = uiText("이 카드가 다른 곳에서 바뀌었어요. 쓰던 글은 그대로 있어요.")
                overlays.dialog?.buttons = [
                    cancel,
                    DialogButton(label: uiText("바뀐 것 보기"), keepOpen: true) { clash.shown.toggle() },
                    DialogButton(label: uiText("내 것으로 저장"), role: .primary, keepOpen: true) {
                        if let next = draft(over: latest) { write(next, previous: latest) }
                    },
                ]
            case .gone:
                clash.latest = nil
                frontBox.error = uiText("이 카드는 다른 곳에서 지워졌어요. 새 카드로 저장할까요?")
                overlays.dialog?.buttons = [
                    cancel,
                    DialogButton(label: uiText("새 카드로 저장"), role: .primary, keepOpen: true) {
                        if let next = draft(over: card) { write(next, previous: nil) }
                    },
                ]
            }
        }
        overlays.show(DialogSpec(title: card == nil ? uiText("복습 카드 만들기") : uiText("카드 고치기"), width: 560,
                                 content: AnyView(CardFields(front: frontBox, back: backBox, clash: clash)), buttons: [
            cancel,
            DialogButton(label: uiText("c.save"), role: .primary, keepOpen: true) {
                if let next = draft(over: card) { write(next, previous: card) }
            },
        ]))
    }
}

@MainActor @Observable
final class CardClashModel {
    var latest: ReviewCard?
    var shown = false
}

@MainActor @Observable
final class CardDeck {
    var cards: [ReviewCard]
    var index: Int
    var back = false
    let order: [Int]
    init(cards: [ReviewCard], index: Int, order: [Int]) { self.cards = cards; self.index = index; self.order = order }
    var card: ReviewCard { cards[index] }
    func move(_ by: Int) {
        let next = index + by
        guard cards.indices.contains(next) else { return }
        index = next
        back = false
    }
}

private struct CardViewer: View {
    @Bindable var deck: CardDeck
    let store: CardStore
    let goTo: (Int) -> Void
    @Environment(Overlays.self) private var overlays
    @FocusState private var focused: Bool

    var body: some View {
        let card = deck.card
        let side = deck.back ? card.back : card.front
        let parts = side.split(separator: "\n", maxSplits: 1, omittingEmptySubsequences: false).map(String.init)
        let rest = parts.count > 1 ? parts[1].trimmingCharacters(in: .whitespacesAndNewlines) : ""
        let position = card.slot.flatMap { deck.order.firstIndex(of: $0) }
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                Button {
                    if let position { overlays.dialog = nil; goTo(position) }
                } label: {
                    Text(position.map { uiText("%1$@  /  %2$@쪽", store.note.name, "\($0 + 1)") } ?? store.note.name)
                        .font(.pen(14, true)).foregroundStyle(Pal.muted).lineLimit(1).truncationMode(.middle)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .disabled(position == nil)
                .help(position == nil ? "" : uiText("이 쪽으로 가기"))
                Spacer(minLength: 8)
                ActionButton(label: uiText("range.close"), height: 32) { overlays.dialog = nil }
            }
            .padding(.horizontal, 24).frame(height: 62)
            Rectangle().fill(Pal.border).frame(height: 1).padding(.horizontal, 24)
            VStack(spacing: 10) {
                Text(deck.back ? uiText("뒷면") : uiText("앞면")).font(.pen(12, true)).foregroundStyle(Pal.brim)
                CardText(text: parts.first ?? "", size: 21, bold: true)
                    .multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
                    .textSelection(.enabled)
                if !rest.isEmpty {
                    ScrollView {
                        CardText(text: rest, size: 15, italic: !deck.back, muted: true)
                            .multilineTextAlignment(.center).frame(maxWidth: .infinity)
                            .textSelection(.enabled)
                    }
                    .frame(maxHeight: 180)
                    .fixedSize(horizontal: false, vertical: true)
                }
                ActionButton(label: deck.back ? uiText("앞면 보기") : uiText("정답 보기"), kind: .primary, height: 42,
                             help: uiText("Space 키로도 뒤집어요")) { deck.back.toggle() }
                    .frame(minWidth: 150)
                    .padding(.top, 18)
            }
            .padding(.horizontal, 32).padding(.top, 22).padding(.bottom, 20)
            HStack(spacing: 6) {
                IconButton(icon: "ic_chevron_left", help: uiText("이전 카드 (←)"), tint: Pal.muted, box: 32, size: 16) { deck.move(-1) }
                    .disabled(deck.index == 0).opacity(deck.index == 0 ? 0.4 : 1)
                Text(verbatim: "\(deck.index + 1) / \(deck.cards.count)").font(.pen(13)).foregroundStyle(Pal.muted).monospacedDigit()
                IconButton(icon: "ic_chevron_right", help: uiText("다음 카드 (→)"), tint: Pal.muted, box: 32, size: 16) { deck.move(1) }
                    .disabled(deck.index == deck.cards.count - 1).opacity(deck.index == deck.cards.count - 1 ? 0.4 : 1)
                Spacer(minLength: 8)
                ActionButton(label: uiText("고치기"), height: 30) { edit(card) }
                ActionButton(label: uiText("지우기"), kind: .danger, height: 30) { remove(card) }
            }
            .padding(.horizontal, 20).padding(.bottom, 16)
        }
        .focusable()
        .focusEffectDisabled()
        .focused($focused)
        .onAppear { focused = true }
        .onKeyPress(.space) { deck.back.toggle(); return .handled }
        .onKeyPress(.leftArrow) { deck.move(-1); return .handled }
        .onKeyPress(.rightArrow) { deck.move(1); return .handled }
    }

    private func edit(_ card: ReviewCard) {
        let index = deck.index
        let store = store, overlays = overlays, goTo = goTo
        ReviewCards.edit(card, front: card.front, back: card.back, slot: card.slot, store: store, overlays: overlays) {
            ReviewCards.show(store: store, at: index, overlays: overlays, goTo: goTo)
        }
    }

    private func remove(_ card: ReviewCard) {
        let store = store, overlays = overlays
        do {
            try store.remove(card)
        } catch {
            overlays.notify(uiError(error)); return
        }
        deck.cards.removeAll { $0.name == card.name }
        if deck.cards.isEmpty {
            overlays.dialog = nil
        } else {
            deck.index = min(deck.index, deck.cards.count - 1)
            deck.back = false
        }
        overlays.notify(uiText("카드를 지웠어요."), action: uiText("되돌리기")) { [deck] in
            do { try store.save(card) } catch { overlays.notify(uiError(error)); return }
            let back = ReviewCardClash.restored(card, into: deck.cards)
            deck.cards = back.cards
            deck.index = back.index
            deck.back = false
        }
    }
}

@MainActor @Observable
final class CardPicks {
    let pairs: [BrimCards.Pair]
    var kept: [Bool] { didSet { changed?() } }
    @ObservationIgnored var changed: (() -> Void)?
    init(pairs: [BrimCards.Pair]) { self.pairs = pairs; kept = pairs.map { _ in true } }
    var chosen: [BrimCards.Pair] { zip(pairs, kept).filter(\.1).map(\.0) }
}

private struct CardPickList: View {
    @Bindable var picks: CardPicks

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            ForEach(picks.pairs.indices, id: \.self) { i in
                Toggle(isOn: $picks.kept[i]) {
                    VStack(alignment: .leading, spacing: 3) {
                        CardText(text: picks.pairs[i].front, size: 14, bold: true).lineLimit(3)
                        CardText(text: picks.pairs[i].back, size: 13, muted: true).lineLimit(3)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .toggleStyle(.checkbox)
                .padding(10)
                .background(RoundedRectangle(cornerRadius: 8).fill(Pal.neutral))
            }
        }
        .padding(.horizontal, 24).padding(.bottom, 12)
    }
}

private struct CardFields: View {
    @Bindable var front: TextBox
    @Bindable var back: TextBox
    let clash: CardClashModel

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(uiText("앞면")).font(.pen(12, true)).foregroundStyle(Pal.brim).padding(.horizontal, 24)
            TextBoxField(box: front, lines: 2...5)
            Text(uiText("뒷면")).font(.pen(12, true)).foregroundStyle(Pal.brim).padding(.horizontal, 24).padding(.top, 4)
            TextBoxField(box: back, lines: 3...10)
            if clash.shown, let latest = clash.latest {
                VStack(alignment: .leading, spacing: 6) {
                    Text(uiText("바뀐 카드")).font(.pen(12, true)).foregroundStyle(Pal.muted)
                    Text(latest.front).font(.pen(14, true)).foregroundStyle(Pal.ink).textSelection(.enabled)
                        .fixedSize(horizontal: false, vertical: true)
                    ScrollView {
                        Text(latest.back).font(.pen(13)).foregroundStyle(Pal.ink).textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .frame(maxHeight: 140)
                }
                .padding(12)
                .background(RoundedRectangle(cornerRadius: 10).fill(Pal.bg))
                .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(Pal.border, lineWidth: 1))
                .padding(.horizontal, 24).padding(.top, 8)
            }
        }
        .padding(.bottom, 4)
    }
}

struct CardText: View {
    let text: String
    let size: CGFloat
    var bold = false
    var italic = false
    var muted = false
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        let font = Font.system(size: size, weight: bold ? .bold : .regular)
        styled(words(), font: font)
    }

    private func styled(_ t: Text, font: Font) -> some View {
        t.font(font).italic(italic).foregroundStyle(muted ? Pal.muted : Pal.ink)
    }

    private func words() -> Text {
        let text = LooseMath.marked(text)
        guard MathDraw.mayHave(text) else { return Text(verbatim: text) }
        let math = MathText.parse(text).math
        guard !math.isEmpty else { return Text(verbatim: text) }
        let source = text as NSString
        var out = Text(verbatim: "")
        var at = 0
        for m in math {
            if m.start > at { out = out + Text(verbatim: source.substring(with: NSRange(location: at, length: m.start - at))) }
            let tex = source.substring(with: NSRange(location: m.texStart, length: m.texEnd - m.texStart))
            if let picture = picture(tex, display: m.kind == .display) {
                out = out + Text(Image(nsImage: picture.image)).baselineOffset(-picture.descent)
            } else {
                out = out + Text(verbatim: source.substring(with: NSRange(location: m.start, length: m.end - m.start)))
            }
            at = m.end
        }
        if at < source.length { out = out + Text(verbatim: source.substring(from: at)) }
        return out
    }

    private func picture(_ tex: String, display: Bool) -> (image: NSImage, descent: CGFloat)? {
        let dark = scheme == .dark
        let ink: CGFloat = dark ? 0.9 : 0.13
        let color = CGColor(gray: ink, alpha: muted ? 0.72 : 1)
        guard let built = MathDraw.build(tex, size: size, color: color, display: display) else { return nil }
        let height = built.ascent + built.descent
        let image = NSImage(size: NSSize(width: ceil(built.width), height: ceil(height)), flipped: true) { _ in
            guard let c = NSGraphicsContext.current?.cgContext else { return false }
            MathDraw.draw(built, in: c, x: 0, baseline: built.ascent)
            return true
        }
        return (image, built.descent)
    }
}
