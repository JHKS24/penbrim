import AppKit
import PenLensSync
import SwiftUI
import UniformTypeIdentifiers

extension AppModel {
    var folderTree: [String] { folders }

    var trashed: [LocalNote] { trashedNotes }

    private func write<T>(_ run: () throws -> T) throws -> T {
        defer { reloadNotes() }
        return try run()
    }

    @discardableResult
    func addFolder(_ name: String, in parent: String) throws -> String { try write { try library.createFolder(name: name, in: parent) } }
    func renameFolder(_ path: String, to name: String) throws {
        try write { try library.renameFolder(path, to: name) }
        setDriveMarks(driveMarks.renamingFolder(path, to: FolderPath.child(FolderPath.parent(path), name.trimmingCharacters(in: .whitespacesAndNewlines))))
    }
    func removeFolder(_ path: String) throws {
        try write { try library.deleteFolder(path) }
        setDriveMarks(driveMarks.forgettingFolder(path))
    }
    func moveNotes(_ ids: [String], to folder: String) throws { try write { try library.moveNotes(ids: ids, to: folder) } }
    func renameNote(_ id: String, to title: String) throws { try library.renameNote(id: id, title: title) }
    func trashNotes(_ ids: [String]) throws { try write { for id in ids { try library.deleteNote(id: id) } } }
    func restoreNotes(_ ids: [String]) throws { try write { for id in ids { try library.restoreNote(id: id) } } }
    func purgeNotes(_ ids: [String]) throws {
        try write { for id in ids { try library.permanentlyDeleteNote(id: id) } }
        var marks = driveMarks
        marks.notes.subtract(ids)
        setDriveMarks(marks)
    }
    func newNote(title: String, in folder: String, style: NoteStyle) throws -> LocalNote {
        try library.createNote(title: title, folder: folder, style: style)
    }
    func importPDF(_ file: URL, title: String, in folder: String) async throws -> LocalNote {
        let library = library
        return try await Task.detached(priority: .userInitiated) {
            try library.importPDF(file, title: title, folder: folder)
        }.value
    }
}

@MainActor @Observable
final class NameInput {
    var text: String
    var problem: String?
    init(_ text: String) { self.text = text }
    var value: String? {
        let name = String(text.trimmingCharacters(in: .whitespacesAndNewlines).prefix(120))
        return name.isEmpty ? nil : name
    }
}

struct NameField: View {
    @Bindable var input: NameInput
    let hint: String
    let submit: () -> Void
    @FocusState private var focused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            TextField("", text: $input.text, prompt: Text(hint).foregroundStyle(Pal.quiet))
                .textFieldStyle(.plain)
                .font(.pen(16))
                .foregroundStyle(Pal.ink)
                .padding(.horizontal, 14)
                .frame(height: 44)
                .background(RoundedRectangle(cornerRadius: 12).fill(Pal.neutral))
                .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(input.problem == nil ? .clear : Pal.danger, lineWidth: 1))
                .focused($focused)
                .onSubmit(submit)
                .onChange(of: input.text) { input.problem = nil }
            if let problem = input.problem {
                Text(problem).font(.pen(13)).foregroundStyle(Pal.danger)
            }
        }
        .padding(.horizontal, 24).padding(.bottom, 12)
        .onAppear {
            DispatchQueue.main.async {
                focused = true
                DispatchQueue.main.async { NSApp.keyWindow?.firstResponder.flatMap { $0 as? NSTextView }?.selectAll(nil) }
            }
        }
    }
}

struct ItemRows: View {
    let items: [String]
    let pick: (Int) -> Void

    var body: some View {
        ScrollView {
            VStack(spacing: 0) {
                ForEach(Array(items.enumerated()), id: \.offset) { index, label in
                    Button { pick(index) } label: {
                        Text(label).font(.pen(17)).foregroundStyle(Pal.ink).lineLimit(1)
                            .frame(maxWidth: .infinity, minHeight: 48, alignment: .leading)
                            .padding(.horizontal, 24)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(RowStyle(radius: 0))
                }
            }
        }
        .frame(maxHeight: 360)
        .fixedSize(horizontal: false, vertical: true)
        .padding(.bottom, 8)
    }
}

@MainActor
struct LibraryFlows {
    let model: AppModel
    let overlays: Overlays
    let shelf: Binding<String>
    let open: (LocalNote) -> Void

    var folderHere: String {
        let here = shelf.wrappedValue
        return Shelf.reserved.contains(here) ? "" : here
    }

    private func toast(_ text: String) { overlays.notify(text) }

    private func fail(_ error: Error) { toast(uiError(error)) }

    private func nameDialog(_ title: String, hint: String, initial: String = "", action: String = uiText("library.add"),
                            check: @escaping (String) -> String? = { _ in nil }, submit: @escaping (String) -> Void) {
        let input = NameInput(initial)
        let overlays = self.overlays
        let press = {
            guard let name = input.value else { return }
            if let problem = check(name) { input.problem = problem; return }
            overlays.dialog = nil
            submit(name)
        }
        overlays.show(DialogSpec(title: title, content: AnyView(NameField(input: input, hint: hint, submit: press)),
                                 buttons: [DialogButton(label: uiText("c.cancel")) {}, DialogButton(label: action, keepOpen: true, run: press)]))
    }

    private func confirm(_ title: String, _ message: String, _ action: String, run: @escaping () -> Void) {
        overlays.show(DialogSpec(title: title, message: message,
                                 buttons: [DialogButton(label: uiText("c.cancel")) {}, DialogButton(label: action, run: run)]))
    }

    private func folderProblem(_ name: String, in parent: String, except: String? = nil) -> String? {
        if let problem = FolderPath.problem(name, in: parent) { return problem }
        if parent.isEmpty && Shelf.reservedNames.contains(name) { return uiText("library.choose_a_different_name") }
        let path = FolderPath.child(parent, name)
        if path != except && model.folderTree.contains(path) { return uiText("library.a_folder_with_that_name_already_exists") }
        return nil
    }

    func addFolder(in parent: String) {
        nameDialog(parent.isEmpty ? uiText("library.add_folder") : uiText("library.add_folder_in", "\(FolderPath.name(parent))"), hint: uiText("library.folder_name"),
                   check: { folderProblem($0, in: parent) }) { name in
            do { shelf.wrappedValue = try model.addFolder(name, in: parent) } catch { fail(error) }
        }
    }

    func renameFolder(_ path: String) {
        let parent = FolderPath.parent(path)
        nameDialog(uiText("library.rename_folder"), hint: uiText("library.new_name"), initial: FolderPath.name(path), action: uiText("library.rename"),
                   check: { folderProblem($0, in: parent, except: path) }) { name in
            let next = FolderPath.child(parent, name)
            guard next != path else { return }
            let away = (model.notes + model.trashedNotes).filter { $0.driveOnly && FolderPath.within($0.folder, path) }
            local(away) { _ in
                do {
                    try model.renameFolder(path, to: name)
                    let here = shelf.wrappedValue
                    if !Shelf.reserved.contains(here), FolderPath.within(here, path) { shelf.wrappedValue = FolderPath.rename(here, from: path, to: next) }
                } catch { fail(error) }
            }
        }
    }

    func removeFolder(_ path: String) {
        let nested = model.folderTree.contains { $0 != path && FolderPath.within($0, path) }
        confirm(uiText("library.delete_folder", "\(FolderPath.name(path))"),
                nested ? uiText("library.notes_in_this_folder_and_its_subfolders_will_move")
                    : uiText("library.notes_in_this_folder_will_move_to_trash_you"), uiText("library.delete_folder.library")) {
            do {
                try model.removeFolder(path)
                let here = shelf.wrappedValue
                if !Shelf.reserved.contains(here), FolderPath.within(here, path) { shelf.wrappedValue = Shelf.up(path) }
            } catch { fail(error) }
        }
    }

    func newNote(style: NoteStyle? = nil) {
        let format = DateFormatter()
        format.locale = Locale(identifier: "ko_KR")
        format.dateFormat = "M월 d일 HH:mm"
        do {
            let note = try model.newNote(title: "노트 " + format.string(from: Date()), in: folderHere, style: style ?? NoteStyleDefaults.style)
            model.freshNote = FreshNote(id: note.id, name: note.name)
            open(note)
        } catch { fail(error) }
    }

    func newNoteStyled() {
        let choice = NoteStyleDefaults.choice()
        overlays.show(DialogSpec(title: uiText("새 노트 스타일"), width: 700, content: AnyView(NoteStylePicker(choice: choice)),
                                 buttons: [DialogButton(label: uiText("c.cancel")) {},
                                           DialogButton(label: uiText("새 노트 만들기")) {
                                               if choice.keep { NoteStyleDefaults.keep(choice) }
                                               newNote(style: choice.style)
                                           }]))
    }

    func importPDFs() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.pdf]
        panel.allowsMultipleSelection = true
        panel.canChooseDirectories = true
        panel.message = uiText("PDF 파일이나 폴더를 고르세요. 폴더를 고르면 그 안의 PDF를 모두 가져와요.")
        panel.prompt = uiText("library.import")
        guard panel.runModal() == .OK, !panel.urls.isEmpty else { return }
        importFiles(panel.urls)
    }

    func importFiles(_ urls: [URL]) {
        let files = PDFImport.files(in: urls)
        guard !files.isEmpty else { toast(uiText("가져올 PDF가 없어요.")); return }
        let folder = folderHere, library = model.library
        let single = files.count == 1 && urls.count == 1 && !PDFImport.isFolder(urls[0])
        if files.count > 1 { toast(uiText("PDF %@개를 가져오는 중이에요.", "\(files.count)")) }
        Task.detached(priority: .userInitiated) {
            var made: [LocalNote] = []
            var failed: [(name: String, why: String)] = []
            for url in files {
                let title = url.deletingPathExtension().lastPathComponent
                do { made.append(try library.importPDF(url, title: title, folder: folder)) }
                catch { failed.append((url.lastPathComponent, uiError(error))) }
            }
            await MainActor.run { [made, failed] in self.imported(made, failed: failed, total: files.count, single: single) }
        }
    }

    private func imported(_ made: [LocalNote], failed: [(name: String, why: String)], total: Int, single: Bool) {
        model.reloadNotes()
        if single, let note = made.first { open(note); return }
        if failed.isEmpty { toast(uiText("library.imported_files", Int64(total))); return }
        let named = failed.prefix(3).map { "\($0.name) (\($0.why))" }.joined(separator: ", ")
            + (failed.count > 3 ? uiText(" 외 %@개", "\(failed.count - 3)") : "")
        if total == 1 { toast(uiText("가져오지 못했어요. %@", named)) }
        else if made.isEmpty { toast(uiText("파일 %1$@개를 가져오지 못했어요. %2$@", "\(total)", named)) }
        else { toast(uiText("파일 %1$@개 중 %2$@개를 가져왔어요. 못 가져온 파일: %3$@", "\(total)", "\(made.count)", named)) }
    }

    func markDrive(_ notes: [LocalNote], on: Bool) {
        var marks = model.driveMarks
        let own = notes.filter { marks.folderMark($0.folder) == nil }.map(\.id)
        if on { marks.notes.formUnion(own) } else { marks.notes.subtract(own) }
        changeMarks(marks, on: on, touched: notes)
    }

    func markDrive(folder: String, on: Bool) {
        guard !folder.isEmpty else { return }
        var marks = model.driveMarks
        if on { marks.folders.insert(folder) } else { marks.folders.remove(folder) }
        changeMarks(marks, on: on, touched: model.notes.filter { FolderPath.within($0.folder, folder) })
    }

    private func changeMarks(_ marks: DriveOnlyMarks, on: Bool, touched: [LocalNote]) {
        let before = model.driveMarks
        model.setDriveMarks(marks)
        if on { return toast(uiText("drive.mark_on")) }
        let back = touched.filter { $0.driveOnly && before.covers($0) && !marks.covers($0) }
        if !back.isEmpty { local(back) { _ in } }
    }

    private func local(_ notes: [LocalNote], then: @escaping ([LocalNote]) -> Void) {
        let flow = DriveOnlyFlow(model: model, overlays: overlays)
        func step(_ rest: ArraySlice<LocalNote>, _ done: [LocalNote]) {
            guard let next = rest.first else { return then(done) }
            flow.withContent(next) { back in step(rest.dropFirst(), done + [back]) }
        }
        step(notes[...], [])
    }

    func rename(_ note: LocalNote) {
        nameDialog(uiText("c.rename"), hint: uiText("editor.rename_title"), initial: note.name, action: uiText("c.save")) { name in
            guard name != note.name else { return }
            local([note]) { _ in
                do { try model.renameNote(note.id, to: name) } catch { fail(error) }
            }
        }
    }

    func move(_ notes: [LocalNote]) {
        guard !notes.isEmpty else { return }
        let folders = model.folderTree
        let labels = [uiText("library.no_folder")] + folders.map(FolderPath.label) + [uiText("library.new_folder")]
        let model = self.model, overlays = self.overlays
        func moveTo(_ folder: String) {
            local(notes) { fresh in
                do {
                    try model.moveNotes(fresh.map(\.id), to: folder)
                    overlays.notify(folder.isEmpty ? uiText("library.removed_from_folder") : uiText("library.moved_to", "\(FolderPath.name(folder))"))
                } catch { overlays.notify(uiError(error)) }
            }
        }
        let parent = folderHere
        overlays.show(DialogSpec(
            title: notes.count == 1 ? uiText("library.where_would_you_like_to_move_this_note") : uiText("library.where_would_you_like_to_move_these_notes", Int64(notes.count)),
            content: AnyView(ItemRows(items: labels) { index in
                overlays.dialog = nil
                if index == 0 { moveTo("") }
                else if index == labels.count - 1 {
                    nameDialog(parent.isEmpty ? uiText("library.new_folder") : uiText("library.new_folder_in", "\(FolderPath.name(parent))"), hint: uiText("library.folder_name"),
                               check: { folderProblem($0, in: parent) }) { name in
                        do { moveTo(try model.addFolder(name, in: parent)) } catch { fail(error) }
                    }
                } else { moveTo(folders[index - 1]) }
            }),
            buttons: [DialogButton(label: uiText("c.cancel")) {}]))
    }

    func moveInto(_ notes: [LocalNote], folder: String) {
        local(notes) { fresh in
            do {
                try model.moveNotes(fresh.map(\.id), to: folder)
                toast(folder.isEmpty ? uiText("library.removed_from_folder") : uiText("library.moved_to", "\(FolderPath.name(folder))"))
            } catch { fail(error) }
        }
    }

    func trash(_ notes: [LocalNote]) {
        guard !notes.isEmpty else { return }
        do {
            try model.trashNotes(notes.map(\.id))
            toast(notes.count == 1 ? uiText("library.moved_to_trash", "\(notes[0].name)") : uiText("library.moved_notes_to_trash", Int64(notes.count)))
        } catch { fail(error) }
    }

    func restore(_ notes: [LocalNote]) {
        guard !notes.isEmpty else { return }
        do {
            try model.restoreNotes(notes.map(\.id))
            toast(notes.count == 1 ? uiText("library.note_restored") : uiText("library.restored_notes", Int64(notes.count)))
        } catch { fail(error) }
    }

    func purge(_ notes: [LocalNote]) {
        guard !notes.isEmpty else { return }
        confirm(notes.count == 1 ? uiText("library.delete_permanently") : uiText("library.permanently_delete_notes", Int64(notes.count)),
                uiText("library.this_deletes_the_notes_here_and_on_other_devices"), uiText("library.sel_purge")) {
            do { try model.purgeNotes(notes.map(\.id)) } catch { fail(error) }
        }
    }

    func emptyTrash() {
        let ids = model.trashed.map(\.id)
        guard !ids.isEmpty else { return }
        confirm(uiText("library.empty_trash"), uiText("library.permanently_delete_notes_here_and_on_other_devices_at", Int64(ids.count)),
                uiText("library.delete_all_permanently")) {
            do { try model.purgeNotes(ids) } catch { fail(error) }
        }
    }
}
