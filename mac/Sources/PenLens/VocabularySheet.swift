import AppKit
import PenLensSync
import SwiftUI
import UniformTypeIdentifiers

struct VocabularySheet: View {
    let note: LocalNote
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var sessions: [DictationSession] = []
    @State private var tab = 0
    @State private var query = ""
    @State private var selected: Entry?
    @State private var adding = false
    @State private var term = VocabularyTerm(word: "")
    @State private var text = ""
    @State private var originalDraft = ""
    @State private var discard: (() -> Void)?
    @State private var deleting = false
    @State private var issue: String?
    @State private var externalChange = false
    @State private var saved = false
    @State private var revision = 0
    @State private var preferred: String?

    private struct Entry: Identifiable {
        let session: DictationSession
        let term: VocabularyTerm?
        var id: String { session.id + "/" + (term?.heard.lowercased() ?? "") }
    }

    private var dirty: Bool {
        if adding { return !term.word.isEmpty || !term.alternate.isEmpty || !term.meaning.isEmpty }
        if let entry = selected?.term { return term != entry }
        return text != originalDraft
    }

    private var entries: [Entry] {
        if tab == 2 { return sessions.map { Entry(session: $0, term: nil) } }
        let all = sessions.flatMap { session in session.latest.map { Entry(session: session, term: $0) } }
        if tab == 0 { return all.filter { $0.term?.action == "suggest" || $0.term?.action == "lookup" } }
        var seen = Set<String>()
        return all.sorted { ($0.term?.at ?? 0) > ($1.term?.at ?? 0) }.filter {
            guard let term = $0.term, term.action == "save" else { return false }
            return seen.insert(term.word.lowercased()).inserted
        }
    }

    private var filtered: [Entry] {
        let key = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if key.isEmpty { return entries }
        return entries.filter { row in
            if let word = row.term {
                return [word.heard, word.title, word.meaning, word.sentence].contains { $0.localizedCaseInsensitiveContains(key) }
            }
            let session = row.session
            return session.original.localizedCaseInsensitiveContains(key) || session.revised.localizedCaseInsensitiveContains(key)
                || session.origin.localizedCaseInsensitiveContains(key) || session.latest.contains { $0.title.localizedCaseInsensitiveContains(key) }
        }
    }

    private var linked: Bool { if case .connected = model.link { return true }; return false }

    private var status: String {
        if let issue { return issue }
        if externalChange { return uiText("vocab.remote") }
        if dirty { return uiText("vocab.draft") }
        if !linked { return uiText("vocab.local") }
        if let wait = model.syncWaitReason { return wait }
        if let activity = model.syncActivity { return activity }
        if let message = model.message { return message }
        if model.notes.first(where: { $0.id == note.id })?.edited == true { return uiText("vocab.pending") }
        if let last = model.lastSync { return uiText("vocab.last", stamp(Int64(last.timeIntervalSince1970 * 1000))) }
        return saved ? uiText("vocab.changed") : uiText("vocab.sync")
    }

    var body: some View {
        let area = NSScreen.main?.visibleFrame.size ?? CGSize(width: 960, height: 760)
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                Icon(name: "ic_book_open", size: 21, tint: Pal.accent)
                Text(uiText("vocab.title")).font(.pen(17, true)).fixedSize()
                Text(note.name).font(.pen(13)).foregroundStyle(Pal.muted).lineLimit(1)
                Spacer()
                IconButton(icon: "ic_file_down", help: uiText("vocab.export"), box: 34, size: 19) { export() }
                    .disabled(sessions.isEmpty)
                PenButton(label: uiText("c.done"), style: .outline, height: 32) { leave { dismiss() } }
                    .keyboardShortcut(.cancelAction)
            }.padding(.horizontal, 18).frame(height: 60)
            Divider()
            HSplitView {
                sidebar.frame(minWidth: 242, idealWidth: 296, maxWidth: 334)
                detail.frame(minWidth: 386, maxWidth: .infinity, maxHeight: .infinity)
            }
            Divider()
            HStack(spacing: 8) {
                if linked {
                    IconButton(icon: "ic_refresh_cw", help: uiText("vocab.sync"), tint: Pal.accent, box: 30, size: 17) {
                        Task { await model.refresh(); revision += 1 }
                    }.disabled(model.syncing)
                }
                Text(status).font(.pen(12)).lineLimit(2).foregroundStyle(issue == nil ? Pal.muted : Pal.danger)
                Spacer(minLength: 6)
                if externalChange {
                    PenButton(label: uiText("vocab.updated"), height: 30) { leave { choose(nil); revision += 1 } }
                }
            }.padding(.horizontal, 14).frame(height: 42)
        }
        .foregroundStyle(Pal.ink).background(Pal.paper).tint(Pal.accent)
        .frame(width: max(660, min(920, area.width - 70)), height: max(438, min(670, area.height - 112)))
        .interactiveDismissDisabled(dirty)
        .task(id: revision) { await reload() }
        .onChange(of: model.lastSync) { revision += 1 }
        .onChange(of: query) { if !dirty && !adding { choose(filtered.first) } }
        .alert(uiText("vocab.unsaved"), isPresented: Binding(get: { discard != nil }, set: { if !$0 { discard = nil } })) {
            Button(uiText("vocab.discard"), role: .destructive) { discard?(); discard = nil }
            Button(uiText("c.cancel"), role: .cancel) {}
        }
        .alert(uiText("vocab.delete"), isPresented: $deleting) {
            Button(uiText("pm.delete"), role: .destructive) { commit(.remove) }
            Button(uiText("c.cancel"), role: .cancel) {}
        } message: { Text(uiText("vocab.remove")) }
    }

    private var sidebar: some View {
        let rows = filtered
        return VStack(spacing: 10) {
            Picker(uiText("vocab.title"), selection: Binding(get: { tab }, set: { value in
                leave { tab = value; query = ""; choose(entries.first) }
            })) {
                Text(uiText("vocab.review")).tag(0)
                Text(uiText("vocab.book")).tag(1)
                Text(uiText("vocab.log")).tag(2)
            }.pickerStyle(.segmented).labelsHidden().padding(.horizontal, 12)
            HStack(spacing: 7) {
                Icon(name: "ic_search", size: 16, tint: Pal.muted)
                TextField(uiText("vocab.query"), text: $query).textFieldStyle(.plain)
                if !query.isEmpty {
                    IconButton(icon: "ic_x", help: uiText("c.cancel"), box: 19, size: 14) { query = "" }
                } else { Text("\(rows.count)").font(.pen(12, true)).foregroundStyle(Pal.muted) }
            }.padding(.horizontal, 10).frame(height: 34).background(Pal.paper, in: RoundedRectangle(cornerRadius: 8))
                .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Pal.border)).padding(.horizontal, 12)
            ScrollView {
                LazyVStack(spacing: 3) {
                    ForEach(rows) { row in
                        Button { leave { choose(row) } } label: {
                            VStack(alignment: .leading, spacing: 5) {
                                Text(row.term?.title ?? "\(stamp(row.session.at))  \(row.session.origin)")
                                    .font(.pen(14, true)).lineLimit(1)
                                let sub = row.term.map { $0.meaning.isEmpty ? $0.sentence : $0.meaning }
                                    ?? (row.session.original.isEmpty ? row.session.latest.first?.title ?? "" : row.session.revised)
                                if !sub.isEmpty { Text(sub).font(.pen(12)).foregroundStyle(Pal.muted).lineLimit(2) }
                            }.padding(11).frame(maxWidth: .infinity, alignment: .leading)
                                .background(selected?.id == row.id ? Pal.active : .clear, in: RoundedRectangle(cornerRadius: 10))
                                .contentShape(Rectangle())
                        }.buttonStyle(RowStyle(radius: 10))
                    }
                }.padding(.horizontal, 8)
            }.frame(maxHeight: .infinity)
            Divider()
            PenButton(label: uiText("vocab.add"), icon: "ic_plus", style: .plain, height: 34, leading: true) {
                leave { choose(nil); adding = true }
            }.padding(.horizontal, 12).padding(.bottom, 10)
        }.padding(.top, 15).background(Pal.bg)
    }

    @ViewBuilder private var detail: some View {
        if adding || selected?.term != nil {
            let blank = term.word.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            VStack(alignment: .leading, spacing: 0) {
                ScrollView {
                    VStack(alignment: .leading, spacing: 15) {
                        if let row = selected {
                            HStack {
                                Text(uiText("vocab.heard")).font(.pen(12, true)).foregroundStyle(Pal.muted)
                                Text(term.heard).font(.pen(16, true)).lineLimit(1).textSelection(.enabled)
                                Spacer()
                                PenButton(label: uiText("vocab.back"), size: 13, height: 30) {
                                    leave { tab = 2; query = ""; choose(Entry(session: row.session, term: nil)) }
                                }
                            }
                            if !term.sentence.isEmpty {
                                Text(term.sentence).lineSpacing(4).textSelection(.enabled)
                                    .frame(maxWidth: .infinity, alignment: .leading).padding(13)
                                    .background(Pal.neutral, in: RoundedRectangle(cornerRadius: 10))
                            }
                        } else { Text(uiText("vocab.add")).font(.pen(18, true)) }
                        input(uiText("vocab.word"), $term.word)
                        input(uiText("vocab.alternate"), $term.alternate)
                        editor(uiText("vocab.meaning"), $term.meaning, height: 100)
                        if let url = term.link, term.word == selected?.term?.word {
                            Link("Wikidata  \(term.source)", destination: url).foregroundStyle(Pal.accent)
                        } else if term.source == "note" || term.source == "transcript" {
                            Text(term.source == "note" ? uiText("chat.ctx_note") : uiText("vocab.raw")).foregroundStyle(Pal.muted)
                        }
                    }.padding(22)
                }
                Divider()
                HStack {
                    if adding {
                        PenButton(label: uiText("c.cancel")) { leave { choose(filtered.first) } }
                    } else {
                        PenButton(label: uiText("vocab.hold")) { saveTerm("hold") }.disabled(blank).opacity(blank ? 0.5 : 1)
                    }
                    Spacer()
                    PenButton(label: selected?.term?.action == "save" ? uiText("c.save") : uiText("vocab.approve"),
                              icon: "ic_check", style: .primary) { saveTerm("save") }
                        .disabled(blank).opacity(blank ? 0.5 : 1)
                        .keyboardShortcut("s", modifiers: .command)
                }.padding(.horizontal, 18).frame(height: 62)
            }.font(.pen(14))
        } else if let row = selected {
            transcript(row.session)
        } else {
            VStack(spacing: 12) {
                Icon(name: "ic_book_open", size: 34, tint: Pal.muted)
                Text(!query.isEmpty ? uiText("vocab.noHits") : tab == 0 ? uiText("vocab.empty") :
                         tab == 1 ? uiText("vocab.emptyBook") : uiText("vocab.emptyLog"))
                    .font(.pen(15)).foregroundStyle(Pal.muted)
            }
        }
    }

    private func transcript(_ session: DictationSession) -> some View {
        let canSave = dirty && !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        return VStack(spacing: 0) {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text("\(stamp(session.at))  \(session.origin)").font(.pen(15, true))
                    if !session.original.isEmpty {
                        editor(uiText("vocab.text"), $text, height: 154)
                        HStack {
                            Text(uiText("vocab.raw")).font(.pen(13, true)).foregroundStyle(Pal.accent)
                            Spacer()
                            PenButton(label: uiText("vocab.restore"), size: 12, height: 28) { leave { text = session.original } }
                        }
                        Text(session.original).lineSpacing(4).textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading).padding(13)
                            .background(Pal.neutral, in: RoundedRectangle(cornerRadius: 10))
                    }
                    if !session.edits.isEmpty {
                        Text(uiText("vocab.edits")).font(.pen(13, true)).foregroundStyle(Pal.accent)
                        ForEach(session.edits.indices.reversed(), id: \.self) { index in
                            let edit = session.edits[index]
                            VStack(alignment: .leading, spacing: 4) {
                                HStack {
                                    Text(stamp(edit.at)).font(.pen(12)).foregroundStyle(Pal.muted)
                                    Spacer()
                                    PenButton(label: uiText("vocab.load"), size: 12, height: 28) { leave { text = edit.text } }
                                }
                                Text(edit.text).lineLimit(3).textSelection(.enabled)
                            }
                            Divider()
                        }
                    }
                    Text(uiText("vocab.decisions")).font(.pen(13, true)).foregroundStyle(Pal.accent)
                    ForEach(session.history.indices.reversed(), id: \.self) { index in
                        let event = session.history[index]
                        Button { leave { choose(Entry(session: session, term: event)) } } label: {
                            VStack(alignment: .leading, spacing: 5) {
                                Text("\(stamp(event.at))  \(action(event))").font(.pen(12)).foregroundStyle(Pal.muted)
                                Text(event.corrected ? "\(event.heard)  →  \(event.title)" : event.title).font(.pen(15, true))
                                if !event.meaning.isEmpty { Text(event.meaning).foregroundStyle(Pal.muted) }
                            }.padding(8).frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                        }.buttonStyle(RowStyle(radius: 9))
                    }
                }.padding(22)
            }.id(session.id)
            Divider()
            HStack {
                IconButton(icon: "ic_trash_2", help: uiText("pm.delete"), tint: Pal.danger, box: 34, size: 18) {
                    deleting = true
                }
                Spacer()
                if !session.original.isEmpty {
                    IconButton(icon: "ic_copy", help: uiText("vocab.copy"), box: 32, size: 17) {
                        NSPasteboard.general.clearContents()
                        NSPasteboard.general.setString(text, forType: .string)
                    }
                    PenButton(label: uiText("vocab.reviewed"), icon: "ic_check", style: .primary) {
                        commit(.revise(text))
                    }.disabled(!canSave).opacity(canSave ? 1 : 0.5)
                        .keyboardShortcut("s", modifiers: .command)
                }
            }.padding(.horizontal, 18).frame(height: 62)
        }.font(.pen(14))
    }

    private func input(_ label: String, _ value: Binding<String>) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(label).font(.pen(13, true)).foregroundStyle(Pal.muted)
            TextField(label, text: value).textFieldStyle(.plain).font(.pen(15)).padding(10)
                .overlay(RoundedRectangle(cornerRadius: 9).strokeBorder(Pal.border))
        }
    }

    private func editor(_ label: String, _ value: Binding<String>, height: CGFloat) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(label).font(.pen(13, true)).foregroundStyle(Pal.muted)
            TextEditor(text: value).scrollContentBackground(.hidden).font(.pen(15)).lineSpacing(4)
                .padding(8).frame(height: height).accessibilityLabel(label)
                .overlay(RoundedRectangle(cornerRadius: 9).strokeBorder(Pal.border))
        }
    }

    private func action(_ event: VocabularyTerm) -> String {
        switch event.action {
        case "hold": return uiText("vocab.held")
        case "save": return uiText("vocab.save")
        case "lookup", "search": return uiText("vocab.lookup")
        default: return uiText("vocab.suggest")
        }
    }

    private func stamp(_ at: Int64) -> String {
        Date(timeIntervalSince1970: Double(at) / 1000).formatted(.dateTime.year().month().day().hour().minute().locale(InterfaceLanguage.shared.locale))
    }

    private func leave(_ next: @escaping () -> Void) {
        if dirty { discard = next } else { next() }
    }

    private func choose(_ row: Entry?) {
        adding = false
        externalChange = false
        selected = row
        term = row?.term ?? VocabularyTerm(word: "")
        originalDraft = row?.term == nil ? row?.session.revised ?? "" : ""
        text = originalDraft
    }

    private func reload() async {
        let library = model.library, id = note.id
        do {
            let result = try await Task.detached(priority: .userInitiated) { try library.dictations(id: id) }.value
            if Task.isCancelled { return }
            let first = sessions.isEmpty && selected == nil
            sessions = result.sessions
            issue = result.damaged ? uiCoded(.trn010, [], suffix: "") : nil
            if dirty || adding {
                if let selected { externalChange = sessions.first { $0.id == selected.session.id } != selected.session }
                return
            }
            if first && tab == 0 && entries.isEmpty && !sessions.isEmpty {
                tab = 1
                if entries.isEmpty { tab = 2 }
            }
            if preferred == nil, let selected, selected.session == sessions.first(where: { $0.id == selected.session.id }) { return }
            let wanted = preferred ?? selected?.id
            let list = filtered
            preferred = nil
            choose(list.first { $0.id == wanted } ?? list.first)
        } catch { issue = uiError(error) }
    }

    private func saveTerm(_ action: String) {
        var value = term
        value.word = value.word.trimmingCharacters(in: .whitespacesAndNewlines)
        value.meaning = value.meaning.trimmingCharacters(in: .whitespacesAndNewlines)
        value.alternate = value.alternate.trimmingCharacters(in: .whitespacesAndNewlines)
        if value.word != selected?.term?.word { value.source = "" }
        if adding { value = VocabularyTerm(word: value.word, alternate: value.alternate, meaning: value.meaning) }
        value.action = action
        commit(.term(value))
    }

    private func commit(_ decision: DictationDecision) {
        do {
            if adding, case .term(let value) = decision {
                let id = try model.library.addVocabulary(id: note.id, term: value, origin: uiText("vocab.manual"))
                tab = 1
                query = ""
                preferred = id + "/" + value.heard.lowercased()
            } else if let selected {
                try model.library.review(id: note.id, session: selected.session, decision)
                preferred = tab == 2 ? selected.session.id + "/" : selected.id
            }
            saved = true
            choose(nil)
            revision += 1
        } catch { issue = uiError(error) }
    }

    private func export() {
        let panel = NSSavePanel()
        panel.allowedContentTypes = [.json]
        panel.nameFieldStringValue = uiText("vocab.file") + ".json"
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            try DictationSession.export(sessions).write(to: url, options: .atomic)
        } catch { issue = uiError(error) }
    }
}
