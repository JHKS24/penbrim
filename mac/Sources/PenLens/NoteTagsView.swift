import PenLensSync
import SwiftUI

enum NoteTagsView {
    @MainActor static func show(notes: [LocalNote], model: AppModel, overlays: Overlays) {
        guard !notes.isEmpty else { return }
        let edit = TagEdit(notes: notes, model: model)
        let title = notes.count == 1 ? uiText("태그") : uiText("노트 %@개의 태그", "\(notes.count)")
        overlays.show(DialogSpec(title: title, icon: "ic_tag", content: AnyView(TagEditor(edit: edit)),
                                 buttons: [DialogButton(label: uiText("c.cancel"), role: .cancel) {},
                                           DialogButton(label: uiText("c.done"), role: .primary, keepOpen: true) {
                                               guard edit.commitInput() else { return }
                                               overlays.dialog = nil
                                               edit.apply(overlays: overlays)
                                           }]))
    }
}

@MainActor @Observable
final class TagEdit {
    let notes: [LocalNote]
    private let model: AppModel
    let library: [String]
    private(set) var draft: TagDraft
    var input = ""
    var problem: String?

    init(notes: [LocalNote], model: AppModel) {
        self.notes = notes
        self.model = model
        draft = TagDraft(tags: notes.map { model.noteTags[$0.id] ?? [] })
        library = LibraryTags.counts(model: model).map(\.name)
    }

    var shown: [String] { draft.shown }

    var others: [String] {
        let here = Set(shown.map(NoteTags.key))
        return library.filter { !here.contains(NoteTags.key($0)) }
    }

    func partial(_ tag: String) -> Bool { draft.partial(tag) }

    func add(_ raw: String) {
        switch draft.add(raw) {
        case .done: problem = nil
        case .invalid: problem = uiText("태그는 띄어쓰기 없이 24자까지 쓸 수 있어요.")
        case .full: problem = uiText("태그는 노트마다 20개까지 붙일 수 있어요.")
        }
    }

    func remove(_ tag: String) {
        draft.remove(tag)
        problem = nil
    }

    @discardableResult
    func commitInput() -> Bool {
        let pieces = input.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
        input = ""
        for piece in pieces {
            add(piece)
            if problem != nil { input = piece; return false }
        }
        return true
    }

    func apply(overlays: Overlays) {
        let add = draft.added
        let remove = draft.removals
        guard !add.isEmpty || !remove.isEmpty else { return }
        let model = self.model
        DriveOnlyFlow(model: model, overlays: overlays).withContents(notes) { ready, missed in
            let failed = model.library.changeTags(ids: ready.map(\.id), add: add, remove: remove)
            model.reloadNotes()
            let left = failed.count + missed
            guard left > 0 else { return }
            if failed.count == 1, missed == 0, let error = failed.values.first, ready.count == 1 {
                overlays.notify(uiError(error))
            } else {
                overlays.notify(uiText("노트 %@개는 태그를 바꾸지 못했어요.", "\(left)"))
            }
        }
    }
}

struct TagEditor: View {
    @Bindable var edit: TagEdit
    @FocusState private var focused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            if !edit.shown.isEmpty {
                TagFlow(spacing: 6) {
                    ForEach(edit.shown, id: \.self) { tag in
                        TagToken(name: tag, sign: "ic_x", faint: edit.partial(tag),
                                 help: edit.partial(tag) ? uiText("일부 노트에만 있어요. 누르면 모두에서 빠져요.") : uiText("누르면 빠져요.")) {
                            edit.remove(tag)
                        }
                    }
                }
            }
            VStack(alignment: .leading, spacing: 6) {
                TextField("", text: $edit.input, prompt: Text(uiText("새 태그")).foregroundStyle(Pal.quiet))
                    .textFieldStyle(.plain)
                    .font(.pen(14))
                    .foregroundStyle(Pal.ink)
                    .padding(.horizontal, 12)
                    .frame(height: 36)
                    .background(RoundedRectangle(cornerRadius: 8).fill(Pal.neutral))
                    .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(edit.problem == nil ? .clear : Pal.danger, lineWidth: 1))
                    .focused($focused)
                    .onSubmit { edit.commitInput() }
                    .onChange(of: edit.input) { _, text in
                        if text.contains(",") { edit.commitInput() } else if edit.problem != nil, text.isEmpty { edit.problem = nil }
                    }
                Text(edit.problem ?? uiText("Return이나 쉼표로 더해요."))
                    .font(.pen(12)).foregroundStyle(edit.problem == nil ? Pal.quiet : Pal.danger)
            }
            if !edit.others.isEmpty {
                VStack(alignment: .leading, spacing: 8) {
                    Text(uiText("이 보관함의 다른 태그")).font(.system(size: 11, weight: .bold)).foregroundStyle(Pal.quiet)
                    ScrollView {
                        TagFlow(spacing: 6) {
                            ForEach(edit.others, id: \.self) { tag in
                                TagToken(name: tag, sign: "ic_plus", faint: false, help: uiText("누르면 더해져요.")) { edit.add(tag) }
                            }
                        }
                    }
                    .frame(maxHeight: 132)
                    .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
        .padding(.horizontal, 24).padding(.bottom, 16)
        .fixedSize(horizontal: false, vertical: true)
        .onAppear { DispatchQueue.main.async { focused = true } }
    }
}

private struct TagToken: View {
    let name: String
    let sign: String
    let faint: Bool
    let help: String
    let run: () -> Void
    @State private var hovering = false
    @Environment(AppModel.self) private var model

    var body: some View {
        Button(action: run) {
            HStack(spacing: 6) {
                RoundedRectangle(cornerRadius: 2).fill(Pal.tagDot(name, model.tagColors)).frame(width: 8, height: 8)
                Text(name).font(.system(size: 12, weight: .medium)).foregroundStyle(faint ? Pal.muted : Pal.ink).lineLimit(1)
                Icon(name: sign, size: 12, tint: Pal.quiet)
            }
            .padding(.horizontal, 10)
            .frame(height: 28)
            .background(RoundedRectangle(cornerRadius: 8).fill(hovering ? Pal.press : Pal.neutral))
            .contentShape(RoundedRectangle(cornerRadius: 8))
        }
        .buttonStyle(PressStyle(radius: 8))
        .onHover { hovering = $0 }
        .help(help)
        .accessibilityLabel("#" + name)
        .accessibilityHint(help)
    }
}

struct TagFlow: Layout {
    var spacing: CGFloat = 6

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? .infinity
        var x: CGFloat = 0, y: CGFloat = 0, line: CGFloat = 0, widest: CGFloat = 0
        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x > 0, x + size.width > width { y += line + spacing; x = 0; line = 0 }
            x += size.width + spacing
            line = max(line, size.height)
            widest = max(widest, x - spacing)
        }
        return CGSize(width: min(widest, width), height: y + line)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var x = bounds.minX, y = bounds.minY, line: CGFloat = 0
        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x > bounds.minX, x + size.width > bounds.maxX { y += line + spacing; x = bounds.minX; line = 0 }
            view.place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
            x += size.width + spacing
            line = max(line, size.height)
        }
    }
}
