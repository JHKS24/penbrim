import AppKit
import PenLensSync
import SwiftUI

struct ModelPicker: View {
    @Bindable var chat: ChatPanelModel
    let manage: () -> Void
    @Environment(AIModel.self) private var ai
    @State private var search = ""
    @State private var catalogs: [String: Catalog] = [:]
    @FocusState private var searching: Bool

    struct Catalog { let models: [AIModelRow]; let message: String }

    var body: some View {
        let connected = ai.providers.filter(ai.ready)
        VStack(spacing: 0) {
            if connected.isEmpty {
                none
            } else {
                searchField.padding(10)
                Rectangle().fill(Pal.border).frame(height: 1)
                ScrollView {
                    VStack(alignment: .leading, spacing: 0) { list(connected) }
                        .padding(.bottom, 8)
                }
                .frame(minHeight: 120)
                effortBox
                Rectangle().fill(Pal.border).frame(height: 1)
                HStack(spacing: 8) {
                    Text(uiText("연결한 AI의 모델만 보여요")).font(.pen(12)).foregroundStyle(Pal.quiet)
                    Spacer(minLength: 6)
                    Button(action: manage) {
                        Text(uiText("AI 연결 관리")).font(.pen(12, true)).foregroundStyle(Pal.accent)
                            .padding(.horizontal, 8).frame(height: 28).contentShape(Rectangle())
                    }
                    .buttonStyle(PressStyle(radius: 7))
                }
                .padding(.leading, 14).padding(.trailing, 6).frame(height: 40)
            }
        }
        .task {
            await withTaskGroup(of: Void.self) { group in
                for p in connected where catalogs[p] == nil {
                    group.addTask { @MainActor in
                        let read = await ai.catalog(p, refresh: false)
                        catalogs[p] = Catalog(models: read.models, message: read.message)
                    }
                }
            }
        }
        .onAppear { DispatchQueue.main.async { searching = true } }
    }

    private var none: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(uiText("연결한 AI가 아직 없어요.")).font(.pen(14, true)).foregroundStyle(Pal.ink)
            Text(uiText("설정의 AI 연결에서 API 키나 계정을 넣으면 여기서 모델을 골라요.")).font(.pen(13)).foregroundStyle(Pal.muted)
                .fixedSize(horizontal: false, vertical: true)
            PenButton(label: uiText("AI 연결 추가"), icon: "ic_plus", style: .primary, size: 13, height: 34, action: manage)
                .padding(.top, 8)
        }
        .padding(.horizontal, 16).padding(.vertical, 14)
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var searchField: some View {
        HStack(spacing: 8) {
            Icon(name: "ic_search", size: 15, tint: Pal.quiet)
            TextField("", text: $search, prompt: Text(uiText("추가한 AI 모델 검색")).foregroundStyle(Pal.quiet))
                .textFieldStyle(.plain).font(.pen(13.5)).foregroundStyle(Pal.ink)
                .focused($searching)
                .accessibilityLabel(uiText("모델 검색"))
        }
        .padding(.horizontal, 11).frame(height: 36)
        .background(RoundedRectangle(cornerRadius: 9).fill(Pal.paper))
        .overlay(RoundedRectangle(cornerRadius: 9).strokeBorder(searching ? Pal.accent : Pal.border, lineWidth: 1))
    }

    @ViewBuilder private func list(_ connected: [String]) -> some View {
        let words = search.trimmingCharacters(in: .whitespaces).lowercased()
        let groups = connected.flatMap { p -> [(p: String, name: String, models: [AIModelRow], loaded: Catalog?)] in
            guard let read = catalogs[p] else { return [(p, ai.label(p), [], nil)] }
            let catalog = Catalog(models: read.models.filter { Self.answers($0.id) }, message: read.message)
            guard p == ai.compatible else { return [(p, ai.label(p), catalog.models, catalog)] }
            var order: [String] = []
            var byName: [String: [AIModelRow]] = [:]
            for m in catalog.models {
                let name = Self.connection(of: m.label) ?? uiText("다른 API")
                if byName[name] == nil { order.append(name) }
                byName[name, default: []].append(m)
            }
            return order.isEmpty ? [(p, uiText("다른 API"), [], catalog)] : order.map { (p, $0, byName[$0] ?? [], catalog) }
        }
        let shown = groups.map { g -> (p: String, name: String, models: [AIModelRow], loaded: Catalog?) in
            guard !words.isEmpty, !g.name.lowercased().contains(words) else { return g }
            return (g.p, g.name, g.models.filter { $0.label.lowercased().contains(words) || $0.id.lowercased().contains(words) }, g.loaded)
        }
        .filter { words.isEmpty || !$0.models.isEmpty }
        if shown.isEmpty {
            Text(uiText("\"%@\"에 맞는 모델이 없어요.", search)).font(.pen(13)).foregroundStyle(Pal.quiet)
                .padding(.horizontal, 14).padding(.top, 14)
        }
        ForEach(shown.map { (key: $0.p + "|" + $0.name, group: $0) }, id: \.key) { item in
            let group = item.group
            Text(group.name).font(.pen(12, true)).foregroundStyle(Pal.muted)
                .padding(.horizontal, 14).padding(.top, 10).padding(.bottom, 3)
            if let loaded = group.loaded {
                if group.models.isEmpty {
                    Text(loaded.message.isEmpty ? uiText("불러온 모델이 없어요.") : loaded.message).font(.pen(13)).foregroundStyle(Pal.quiet)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.horizontal, 14).padding(.bottom, 6)
                }
                ForEach(rows(group.p, group.models), id: \.id) { m in row(group.p, group.name, m) }
            } else {
                Text(uiText("ai_settings.loading_models")).font(.pen(13)).foregroundStyle(Pal.quiet)
                    .padding(.horizontal, 14).frame(height: 32)
            }
        }
    }

    private func rows(_ p: String, _ models: [AIModelRow]) -> [AIModelRow] {
        if models.isEmpty, p != ai.compatible, !ai.model(p).isEmpty {
            return [AIModelRow(id: ai.model(p), label: ai.modelLabel(p))]
        }
        return Array(models.prefix(80))
    }

    private func row(_ p: String, _ group: String, _ m: AIModelRow) -> some View {
        let chosen = chat.provider == p && ai.model(p) == m.id
        let label = p == ai.compatible ? String(m.label.components(separatedBy: "  (").first ?? m.label) : m.label
        let abilities = [m.imageInput == true ? uiText("이미지") : m.imageInput == false ? uiText("글만") : nil,
                         p != ai.compatible && m.imageInput != false ? "PDF" : nil, m.webSearch == true ? uiText("웹 검색") : nil].compactMap { $0 }.joined(separator: ", ")
        return Button {
            chat.provider = p
            ai.choose(p, model: m.id)
            chat.web = chat.web && ai.supportsSearch(p)
        } label: {
            HStack(spacing: 8) {
                VStack(alignment: .leading, spacing: 1) {
                    Text(label).font(.pen(13.5, chosen)).foregroundStyle(chosen ? Pal.accent : Pal.ink)
                        .lineLimit(1).truncationMode(.tail)
                    if !abilities.isEmpty { Text(abilities).font(.pen(12)).foregroundStyle(Pal.quiet).lineLimit(1) }
                }
                Spacer(minLength: 6)
                if chosen { Icon(name: "ic_check", size: 16, tint: Pal.accent) }
            }
            .padding(.leading, 14).padding(.trailing, 12).padding(.vertical, 6)
            .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
            .background(chosen ? Pal.active : .clear)
            .contentShape(Rectangle())
        }
        .buttonStyle(RowStyle(radius: 0))
        .accessibilityLabel("\(group) \(label)" + (chosen ? uiText(", 사용 중") : ""))
    }

    @ViewBuilder private var effortBox: some View {
        if let p = chat.provider, ai.ready(p), !ai.model(p).isEmpty, ai.efforts(p).contains(where: { $0 != "auto" }) {
            let now = ai.effort(p), info = ai.metadata(p)
            Rectangle().fill(Pal.border).frame(height: 1)
            VStack(alignment: .leading, spacing: 6) {
                Text(uiText("추론 강도 (%@)", ai.modelLabel(p))).font(.pen(12, true)).foregroundStyle(Pal.muted)
                    .lineLimit(1).truncationMode(.tail)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 2) {
                        ForEach(ai.efforts(p), id: \.self) { e in
                            let on = e == now
                            Button { ai.chooseEffort(p, e) } label: {
                                Text(AIModel.effortName(e, model: info)).font(.pen(12, on)).foregroundStyle(on ? Pal.accent : Pal.muted)
                                    .padding(.horizontal, 9).frame(height: 28)
                                    .background(RoundedRectangle(cornerRadius: 8).fill(on ? Pal.paper : .clear))
                                    .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(on ? Pal.accent : .clear, lineWidth: 1))
                                    .contentShape(Rectangle())
                            }
                            .buttonStyle(PressStyle(radius: 8))
                            .help(AIModel.effortHelp(e, model: info))
                            .accessibilityLabel(uiText("추론 강도 %@", AIModel.effortName(e, model: info)) + (on ? uiText(", 사용 중") : ""))
                        }
                    }
                }
            }
            .padding(.horizontal, 14).padding(.vertical, 10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Pal.bg)
        }
    }

    static func answers(_ id: String) -> Bool {
        let name = id.lowercased()
        return !["transcribe", "tts", "whisper", "embedding", "moderation", "realtime", "audio", "dall-e", "gpt-image", "sora"]
            .contains { name.contains($0) }
    }

    static func connection(of label: String) -> String? {
        guard let open = label.range(of: "  (", options: .backwards), label.hasSuffix(")") else { return nil }
        let name = label[open.upperBound..<label.index(before: label.endIndex)]
        return name.isEmpty ? nil : String(name)
    }
}

struct ChatDrawer: View {
    let note: LocalNote
    let space: String
    let thread: String
    let tab: DrawerTab
    let switchTo: (DrawerTab) -> Void
    let newChat: () -> Void
    let openRecordNote: (LocalNote) -> Void
    let close: () -> Void
    @Environment(AIModel.self) private var ai
    @Environment(AppModel.self) private var model
    @Environment(Overlays.self) private var overlays
    @Environment(\.panelWindow) private var panelWindow
    @State private var adding = ""
    @State private var query = ""
    @State private var wholeLibrary = false
    @State private var sessions: [ChatSessionRecord] = []
    @State private var records: [ChatRecord] = []

    var body: some View {
        let memos = ai.memos(space)
        VStack(spacing: 0) {
            HStack(spacing: 4) {
                IconButton(icon: "ic_arrow_left", help: uiText("대화와 메모 닫기"), tint: Pal.muted, box: 34, size: 20, action: close)
                Text(uiText("대화와 메모")).font(.pen(15, true)).foregroundStyle(Pal.ink)
                Spacer(minLength: 6)
                if tab == .conversations {
                    PenButton(label: uiText("chat.new_title"), icon: "ic_plus", style: .active, size: 13, height: 30, action: newChat)
                }
            }
            .padding(.leading, 6).padding(.trailing, 10)
            .frame(height: 46)
            Rectangle().fill(Pal.border).frame(height: 1)
            HStack(spacing: 0) {
                segment(uiText("대화 목록 (%@)", "\(sessions.count)"), on: tab == .conversations) { switchTo(.conversations) }
                segment(uiText("이 노트 메모 (%@)", "\(memos.count)"), on: tab == .memos) { switchTo(.memos) }
            }
            .padding(3)
            .background(RoundedRectangle(cornerRadius: 10).fill(Pal.neutral))
            .padding(.horizontal, 14).padding(.vertical, 10)
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    if tab == .conversations { conversationList } else { memoList(memos) }
                }
                .padding(.horizontal, 14).padding(.bottom, 16)
            }
        }
        .background(Pal.paper)
        .onChange(of: query, initial: true) { refresh() }
        .onChange(of: wholeLibrary) { refresh() }
        .onChange(of: model.notes) { refresh() }
        .onChange(of: ai.conversations.recordsRevision) { refresh() }
    }

    private func refresh() {
        let notes = wholeLibrary ? model.notes : model.notes.filter { $0.id == note.id || $0.id == space }
        let words = query.trimmingCharacters(in: .whitespacesAndNewlines)
        sessions = ai.conversations.sessions(notes, includingEmptyIn: note.id).filter {
            words.isEmpty || $0.chat.interfaceTitle.localizedCaseInsensitiveContains(words)
        }
        records = words.isEmpty ? [] : ai.conversations.records(notes, matching: words)
    }

    private func segment(_ label: String, on: Bool, go: @escaping () -> Void) -> some View {
        Button { if !on { go() } } label: {
            Text(label).font(.pen(13, on)).foregroundStyle(on ? Pal.accent : Pal.muted).lineLimit(1)
                .frame(maxWidth: .infinity).frame(height: 30)
                .background(RoundedRectangle(cornerRadius: 8).fill(on ? Pal.paper : .clear))
                .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(on ? Pal.border : .clear, lineWidth: 1))
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    private func card<C: View>(@ViewBuilder _ content: () -> C) -> some View {
        VStack(spacing: 0, content: content)
            .background(Pal.paper)
            .clipShape(RoundedRectangle(cornerRadius: 14))
            .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(Pal.border, lineWidth: 1))
    }

    private var conversationList: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Icon(name: "ic_search", size: 15, tint: Pal.quiet)
                TextField("", text: $query, prompt: Text(uiText("chat.list_search")).foregroundStyle(Pal.quiet))
                    .textFieldStyle(.plain).font(.pen(13.5)).foregroundStyle(Pal.ink)
                    .accessibilityLabel(uiText("chat.list_search"))
                if !query.isEmpty {
                    IconButton(icon: "ic_x", help: uiText("검색어 지우기"), tint: Pal.muted, box: 26, size: 14) { query = "" }
                }
            }
            .padding(.leading, 11).padding(.trailing, 4).frame(height: 36)
            .background(RoundedRectangle(cornerRadius: 9).fill(Pal.bg))
            .overlay(RoundedRectangle(cornerRadius: 9).strokeBorder(Pal.border, lineWidth: 1))
            HStack(spacing: 0) {
                segment(uiText("chat.scope_note"), on: !wholeLibrary) { wholeLibrary = false }
                segment(uiText("chat.scope_all"), on: wholeLibrary) { wholeLibrary = true }
            }
            .padding(3)
            .background(RoundedRectangle(cornerRadius: 10).fill(Pal.neutral))
            if sessions.isEmpty && records.isEmpty {
                Text(query.isEmpty ? uiText("chat.list_empty") : uiText("chat.list_none")).font(.pen(13)).foregroundStyle(Pal.muted)
                    .padding(.vertical, 6)
            }
            if !sessions.isEmpty {
                card {
                    ForEach(Array(sessions.enumerated()), id: \.element.id) { i, session in
                        if i > 0 { Rectangle().fill(Pal.border).frame(height: 1) }
                        sessionRow(session)
                    }
                }
            }
            if !records.isEmpty {
                Text(uiText("맞는 질문")).font(.pen(12, true)).foregroundStyle(Pal.muted).padding(.top, 4)
                card {
                    ForEach(Array(records.enumerated()), id: \.element.id) { i, record in
                        if i > 0 { Rectangle().fill(Pal.border).frame(height: 1) }
                        recordRow(record)
                    }
                }
            }
            VStack(alignment: .leading, spacing: 6) {
                Text(uiText("chat.when_switching_notes")).font(.pen(12, true)).foregroundStyle(Pal.muted)
                Picker(uiText("chat.when_switching_notes"), selection: Binding(get: { ai.conversations.perNote }, set: { enabled in
                    ai.conversations.setPerNote(enabled, viewing: note.id)
                    ai.panel(note.id, in: panelWindow).open = true
                })) {
                    Text(uiText("chat.mode_keep")).tag(false)
                    Text(uiText("chat.mode_note")).tag(true)
                }
                .pickerStyle(.segmented).labelsHidden().controlSize(.small)
            }
            .padding(.top, 6)
            Text(uiText("대화를 지우면 OpenAI에 보관한 사본도 함께 지워요.")).font(.pen(12)).foregroundStyle(Pal.quiet)
        }
    }

    private func sessionRow(_ session: ChatSessionRecord) -> some View {
        let on = session.note.id == space && session.chat.id == thread
        let title = session.chat.interfaceTitle
        let count = session.chat.turns.count
        return HStack(spacing: 2) {
            Button { open(session.note, session.chat.id, nil) } label: {
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).font(.pen(14, true)).foregroundStyle(on ? Pal.accent : Pal.ink)
                        .lineLimit(1).truncationMode(.tail)
                    Text(uiText("chat.questions", session.note.name, Int64(count)) + (on ? uiText(", 지금 대화") : ""))
                        .font(.pen(12)).foregroundStyle(Pal.quiet).lineLimit(1).truncationMode(.middle)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.leading, 14).padding(.vertical, 10)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(uiText("chat.questions", "\(title), \(session.note.name)", Int64(count)) + (on ? uiText(", 지금 대화") : ""))
            IconButton(icon: "ic_pencil", help: uiText("이름 바꾸기: %@", title), tint: Pal.muted, box: 32, size: 16) { rename(session) }
            Menu {
                ForEach(ChatExportFormat.allCases, id: \.self) { format in
                    Button(format.label) { ChatExporter.export(session, as: format, ai: ai, overlays: overlays) }
                }
            } label: {
                Icon(name: "ic_share", size: 16, tint: Pal.muted)
            }
            .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
            .frame(width: 32, height: 32)
            .help(uiText("chat.export"))
            .accessibilityLabel(uiText("chat.export"))
            IconButton(icon: "ic_trash_2", help: uiText("대화 지우기: %@", title), tint: Pal.muted, box: 32, size: 16) { remove(session) }
                .padding(.trailing, 6)
        }
        .frame(minHeight: 58)
        .background(on ? Pal.active : .clear)
    }

    private func recordRow(_ record: ChatRecord) -> some View {
        Button { open(record.note, record.thread, record.turn) } label: {
            VStack(alignment: .leading, spacing: 3) {
                Text(record.turn.question).font(.pen(13.5, true)).foregroundStyle(Pal.ink).lineLimit(2)
                Text(record.turn.answer.isEmpty ? record.turn.error ?? "" : ChatPanel.plain(record.turn.answer))
                    .font(.pen(12.5)).foregroundStyle(Pal.muted).lineLimit(2)
                Text([record.note.name, turnMetadata(record.turn)].filter { !$0.isEmpty }.joined(separator: ", "))
                    .font(.pen(11.5)).foregroundStyle(Pal.quiet).lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 14).padding(.vertical, 9)
            .contentShape(Rectangle())
        }
        .buttonStyle(RowStyle(radius: 0))
        .contextMenu {
            Button(uiText("chat.delete_this_question"), role: .destructive) {
                overlays.show(DialogSpec(title: uiText("chat.delete_question_and_answer"), message: record.turn.question, icon: "ic_trash_2", tone: .danger, buttons: [
                    DialogButton(label: uiText("c.cancel"), role: .cancel) {},
                    DialogButton(label: uiText("chat.delete"), role: .danger) {
                        do { try ai.conversations.removeTurn(record.turn.id!, in: record.note.id, thread: record.thread) }
                        catch { overlays.notify(AIModel.message(error, fallback: uiText("지우지 못했어요."))) }
                    },
                ]))
            }
        }
    }

    private func open(_ owner: LocalNote, _ thread: String, _ turn: ChatTurn?) {
        do { try ai.conversations.activate(thread, in: owner.id) }
        catch { overlays.notify(uiError(error)); return }
        let leaves = ai.conversations.perNote && owner.id != note.id
        let panel = ai.panel(owner.id, in: leaves ? NoteWindows.showing(owner.id, from: panelWindow, open: model.openNotes) : panelWindow)
        panel.focusTurn = turn?.id
        panel.open = true
        close()
        if leaves { openRecordNote(owner) }
    }

    private func rename(_ session: ChatSessionRecord) {
        let box = TextBox(text: session.chat.displayTitle)
        overlays.show(DialogSpec(title: uiText("chat.chat_name"), content: AnyView(TextBoxField(box: box)), buttons: [
            DialogButton(label: uiText("c.cancel"), role: .cancel) {},
            DialogButton(label: uiText("c.save"), role: .primary, keepOpen: true) {
                let name = box.text.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !name.isEmpty else { box.error = uiText("이름을 써 주세요."); return }
                do {
                    try ai.rename(session.note.id, id: session.chat.id, name: name)
                    overlays.dialog = nil
                } catch {
                    overlays.notify(AIModel.message(error, fallback: uiText("chat.cannot_save")))
                }
            },
        ]))
    }

    private func remove(_ session: ChatSessionRecord) {
        let title = session.chat.interfaceTitle
        overlays.show(DialogSpec(title: uiText("chat.delete_chat"),
                                 message: uiText("\"%1$@\"의 질문 %2$@개와 답을 이 Mac에서 지워요. OpenAI에 보관한 대화였다면 그쪽 사본도 지워요. 되돌릴 수 없어요.",
                                                 title, "\(session.chat.turns.count)"),
                                 icon: "ic_trash_2", tone: .danger,
                                 buttons: [
                                     DialogButton(label: uiText("c.cancel"), role: .cancel) {},
                                     DialogButton(label: uiText("chat.delete"), role: .danger) {
                                         do {
                                             try ai.deleteSession(session.chat.id, in: session.note.id)
                                             ai.panel(note.id, in: panelWindow).open = true
                                         } catch {
                                             overlays.notify(AIModel.message(error, fallback: uiText("지우지 못했어요.")))
                                         }
                                     },
                                 ]))
    }

    private func memoList(_ memos: [AIMemo]) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(uiText("체크한 메모만 다음 질문에 참고 자료로 함께 가요.")).font(.pen(12)).foregroundStyle(Pal.quiet)
            if memos.isEmpty {
                Text(uiText("아직 메모가 없어요. 답 아래 메모 단추나 아래 칸으로 넣을 수 있어요.")).font(.pen(13)).foregroundStyle(Pal.muted)
                    .lineSpacing(2).fixedSize(horizontal: false, vertical: true)
            } else {
                card {
                    ForEach(Array(memos.enumerated()), id: \.element.id) { i, memo in
                        if i > 0 { Rectangle().fill(Pal.border).frame(height: 1) }
                        HStack(alignment: .top, spacing: 4) {
                            Toggle("", isOn: Binding(get: { memo.included }, set: { ai.includeMemo(space, memo.id, $0) }))
                                .toggleStyle(.checkbox).labelsHidden()
                                .padding(.top, 9)
                                .accessibilityLabel(uiText("질문과 함께 보내기: %@", String(memo.text.prefix(40))))
                            Button { edit(memo) } label: {
                                Text(memo.text).font(.pen(13)).foregroundStyle(Pal.ink).lineSpacing(3).lineLimit(6)
                                    .multilineTextAlignment(.leading)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                    .padding(.horizontal, 4).padding(.vertical, 8)
                                    .contentShape(Rectangle())
                            }
                            .buttonStyle(PressStyle(radius: 6))
                            .help(uiText("chat.edit_memo"))
                            .accessibilityLabel(uiText("메모 고치기: %@", String(memo.text.prefix(40))))
                            IconButton(icon: "ic_trash_2", help: uiText("chat.delete_memo"), tint: Pal.muted, box: 32, size: 16) { remove(memo) }
                                .padding(.top, 2)
                        }
                        .padding(.leading, 10).padding(.trailing, 6).padding(.vertical, 2)
                    }
                }
            }
            HStack(alignment: .bottom, spacing: 6) {
                TextField("", text: $adding, prompt: Text(uiText("새 메모 추가")).foregroundStyle(Pal.quiet), axis: .vertical)
                    .lineLimit(1...4)
                    .textFieldStyle(.plain).font(.pen(13)).foregroundStyle(Pal.ink)
                    .padding(.horizontal, 12).padding(.vertical, 9)
                    .background(RoundedRectangle(cornerRadius: 10).fill(Pal.bg))
                    .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(Pal.border, lineWidth: 1))
                    .accessibilityLabel(uiText("새 메모"))
                    .onSubmit(add)
                let empty = adding.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                PenButton(label: uiText("추가"), style: .primary, size: 13, height: 36, action: add)
                    .disabled(empty).opacity(empty ? 0.4 : 1)
            }
        }
    }

    private func add() {
        let text = adding.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        do {
            try ai.addMemo(space, text)
            adding = ""
        } catch {
            overlays.notify(AIModel.message(error, fallback: uiText("chat.cannot_save")))
        }
    }

    private func edit(_ memo: AIMemo) {
        let box = TextBox(text: memo.text)
        overlays.show(DialogSpec(title: uiText("chat.edit_memo"), width: 520, content: AnyView(TextBoxField(box: box, lines: 3...12)), buttons: [
            DialogButton(label: uiText("c.cancel"), role: .cancel) {},
            DialogButton(label: uiText("c.save"), role: .primary, keepOpen: true) {
                let text = box.text.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !text.isEmpty else { box.error = uiText("chat.enter_some_text"); return }
                do {
                    try ai.editMemo(space, memo.id, text)
                    overlays.dialog = nil
                } catch {
                    overlays.notify(AIModel.message(error, fallback: uiText("chat.cannot_save")))
                }
            },
        ]))
    }

    private func remove(_ memo: AIMemo) {
        overlays.show(DialogSpec(title: uiText("chat.delete_memo"), message: uiText("chat.delete_this_memo_this_cannot_be_undone"),
                                 icon: "ic_trash_2", tone: .danger, buttons: [
            DialogButton(label: uiText("c.cancel"), role: .cancel) {},
            DialogButton(label: uiText("chat.delete"), role: .danger) { ai.removeMemo(space, memo.id) },
        ]))
    }
}
