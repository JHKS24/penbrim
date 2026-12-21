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
    func discardFresh(_ id: String, _ fresh: FreshNote) throws {
        guard try write({ try library.discardFresh(id: id, fresh) }) else { return }
        var marks = driveMarks
        marks.notes.remove(id)
        setDriveMarks(marks)
    }
    func newNote(title: String, in folder: String, style: NoteStyle) throws -> LocalNote {
        let note = try library.createNote(title: title, folder: folder, style: style)
        reloadNote(note.id)
        return note
    }
    func importPDF(_ file: URL, title: String, in folder: String) async throws -> LocalNote {
        try await library.cancellableImportPDF(file, title: title, folder: folder)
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
        .padding(.bottom, 8)
    }
}

@MainActor
struct LibraryFlows {
    let model: AppModel
    let overlays: Overlays
    let shelf: Binding<String>
    let open: (LocalNote) -> Void
    var importer: PDFImporter? = nil

    var folderHere: String { Shelf.here(shelf.wrappedValue) }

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
                                 buttons: [DialogButton(label: uiText("c.cancel"), role: .cancel) {}, DialogButton(label: action, role: .primary, keepOpen: true, run: press)]))
    }

    private func confirm(_ title: String, _ message: String, _ action: String, run: @escaping () -> Void) {
        overlays.show(DialogSpec(title: title, message: message, icon: "ic_trash_2", tone: .danger,
                                 buttons: [DialogButton(label: uiText("c.cancel"), role: .cancel) {}, DialogButton(label: action, role: .danger, run: run)]))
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
                    if Shelf.isFolder(here), FolderPath.within(here, path) { shelf.wrappedValue = FolderPath.rename(here, from: path, to: next) }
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
                if Shelf.isFolder(here), FolderPath.within(here, path) { shelf.wrappedValue = Shelf.up(path) }
            } catch { fail(error) }
        }
    }

    func newNote(style: NoteStyle? = nil) {
        let format = DateFormatter()
        format.locale = Locale(identifier: "ko_KR")
        format.dateFormat = "M월 d일 HH:mm"
        do {
            let note = try model.newNote(title: "노트 " + format.string(from: Date()), in: folderHere, style: style ?? NoteStyleDefaults.style)
            model.freshNotes[note.id] = FreshNote(note)
            open(note)
        } catch { fail(error) }
    }

    func newNoteStyled() {
        let choice = NoteStyleDefaults.choice()
        overlays.show(DialogSpec(title: uiText("새 노트 스타일"), width: 700, content: AnyView(NoteStylePicker(choice: choice)),
                                 buttons: [DialogButton(label: uiText("c.cancel"), role: .cancel) {},
                                           DialogButton(label: uiText("새 노트 만들기"), role: .primary) {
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
        if single, let importer {
            importer.start(files[0], folder: folder, model: model, overlays: overlays, open: open)
            return
        }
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

    func move(_ notes: [LocalNote], done: @escaping () -> Void = {}) {
        guard !notes.isEmpty else { return }
        let folders = model.folderTree
        let labels = [uiText("library.no_folder")] + folders.map(FolderPath.label) + [uiText("library.new_folder")]
        let model = self.model, overlays = self.overlays
        func moveTo(_ folder: String) {
            local(notes) { fresh in
                do {
                    try model.moveNotes(fresh.map(\.id), to: folder)
                    done()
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
            buttons: [DialogButton(label: uiText("c.cancel"), role: .cancel) {}]))
    }

    func moveInto(_ notes: [LocalNote], folder: String, done: @escaping () -> Void = {}) {
        local(notes) { fresh in
            do {
                try model.moveNotes(fresh.map(\.id), to: folder)
                done()
                toast(folder.isEmpty ? uiText("library.removed_from_folder") : uiText("library.moved_to", "\(FolderPath.name(folder))"))
            } catch { fail(error) }
        }
    }

    func trash(_ notes: [LocalNote], done: @escaping () -> Void = {}) {
        guard !notes.isEmpty else { return }
        let model = self.model, overlays = self.overlays
        func run() {
            do {
                try model.trashNotes(notes.map(\.id))
                done()
                let text = notes.count == 1 ? uiText("library.moved_to_trash", "\(notes[0].name)") : uiText("library.moved_notes_to_trash", Int64(notes.count))
                overlays.notify(text, action: uiText("되돌리기")) {
                    do {
                        try model.restoreNotes(notes.map(\.id))
                        overlays.notify(notes.count == 1 ? uiText("library.note_restored") : uiText("library.restored_notes", Int64(notes.count)))
                    } catch { overlays.notify(uiError(error)) }
                }
            } catch { fail(error) }
        }
        guard notes.count > 1 else { return run() }
        overlays.show(DialogSpec(title: uiText("노트 %@개를 휴지통으로 옮길까요?", "\(notes.count)"), message: uiText("휴지통에서 복원할 수 있어요."),
                                 icon: "ic_trash_2", tone: .danger, content: AnyView(NoteNameList(notes: notes)),
                                 buttons: [DialogButton(label: uiText("c.cancel"), role: .cancel) {},
                                           DialogButton(label: uiText("휴지통으로 이동"), role: .danger) { run() }]))
    }

    func restore(_ notes: [LocalNote], done: () -> Void = {}) {
        guard !notes.isEmpty else { return }
        do {
            try model.restoreNotes(notes.map(\.id))
            done()
            toast(notes.count == 1 ? uiText("library.note_restored") : uiText("library.restored_notes", Int64(notes.count)))
        } catch { fail(error) }
    }

    func purge(_ notes: [LocalNote], done: @escaping () -> Void = {}) {
        guard !notes.isEmpty else { return }
        confirm(notes.count == 1 ? uiText("library.delete_permanently") : uiText("library.permanently_delete_notes", Int64(notes.count)),
                uiText("library.this_deletes_the_notes_here_and_on_other_devices"), uiText("library.sel_purge")) {
            do { try model.purgeNotes(notes.map(\.id)); done() } catch { fail(error) }
        }
    }

    func savePDFs(_ notes: [LocalNote], done: @escaping () -> Void = {}) {
        guard !notes.isEmpty else { return }
        let overlays = self.overlays
        let flow = DriveOnlyFlow(model: model, overlays: overlays)
        guard notes.count > 1 else {
            return flow.withContent(notes[0]) { PDFSaver.save($0, notify: { overlays.notify($0) }, done: done) }
        }
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        panel.canCreateDirectories = true
        panel.prompt = uiText("저장")
        panel.message = uiText("노트 %@개를 PDF로 저장할 폴더를 고르세요.", "\(notes.count)")
        guard panel.runModal() == .OK, let folder = panel.url else { return }
        flow.withContents(notes) { ready, missed in
            overlays.notify(uiText("PDF %@개를 저장하는 중이에요.", "\(ready.count)"))
            Task.detached(priority: .userInitiated) {
                var saved: [URL] = [], failed = missed
                for note in ready {
                    let url = PDFFiles.free(folder, name: note.name)
                    do { try NoteContent(note: note).exportPDF(to: url); saved.append(url) } catch { failed += 1 }
                }
                await MainActor.run { [saved, failed] in
                    if failed == 0 { overlays.notify(uiText("PDF %@개를 저장했어요.", "\(saved.count)")); done() }
                    else { overlays.notify(uiText("PDF %1$@개를 저장했어요. %2$@개는 저장하지 못했어요.", "\(saved.count)", "\(failed)")) }
                    if !saved.isEmpty { NSWorkspace.shared.activateFileViewerSelecting(saved) }
                }
            }
        }
    }

    private func tagged(_ tag: String) -> [LocalNote] { LibraryTags.notes(with: tag, model: model) }

    func renameTag(_ tag: String) {
        let notes = tagged(tag)
        let model = self.model, overlays = self.overlays, shelf = self.shelf
        nameDialog(uiText("태그 이름 바꾸기"), hint: uiText("새 이름"), initial: tag, action: uiText("library.rename"),
                   check: { NoteTags.clean($0) == nil ? uiText("태그는 띄어쓰기 없이 24자까지 쓸 수 있어요.") : nil }) { name in
            guard let clean = NoteTags.clean(name), clean != tag else { return }
            DriveOnlyFlow(model: model, overlays: overlays).withContents(notes) { ready, missed in
                let failed = (try? model.library.renameTag(tag, to: clean, ids: ready.map(\.id))) ?? [:]
                model.reloadNotes()
                if Shelf.tagName(shelf.wrappedValue).map(NoteTags.key) == NoteTags.key(tag) { shelf.wrappedValue = Shelf.tag(clean) }
                Self.report(failed.count + missed, of: notes.count, overlays: overlays, done: uiText("태그 이름을 바꿨어요."), failure: failed.values.first)
            }
        }
    }

    func removeTag(_ tag: String) {
        let notes = tagged(tag)
        let model = self.model, overlays = self.overlays, shelf = self.shelf
        overlays.show(DialogSpec(title: uiText("#%@ 태그를 지울까요?", tag),
                                 message: uiText("노트 %@개에서 이 태그를 떼어요. 노트는 그대로 남아요.", "\(notes.count)"),
                                 icon: "ic_trash_2", tone: .danger,
                                 buttons: [DialogButton(label: uiText("c.cancel"), role: .cancel) {},
                                           DialogButton(label: uiText("태그 지우기"), role: .danger) {
            DriveOnlyFlow(model: model, overlays: overlays).withContents(notes) { ready, missed in
                let failed = model.library.removeTag(tag, ids: ready.map(\.id))
                model.reloadNotes()
                if Shelf.tagName(shelf.wrappedValue).map(NoteTags.key) == NoteTags.key(tag) { shelf.wrappedValue = Shelf.all }
                Self.report(failed.count + missed, of: notes.count, overlays: overlays, done: uiText("태그를 지웠어요."), failure: failed.values.first)
            }
        }]))
    }

    static func report(_ left: Int, of total: Int, overlays: Overlays, done: String, failure: Error? = nil) {
        if left == 0 { overlays.notify(done) }
        else if left == 1, let failure { overlays.notify(uiError(failure)) }
        else { overlays.notify(uiText("노트 %1$@개 중 %2$@개는 바꾸지 못했어요.", "\(total)", "\(left)")) }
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

struct NoteNameList: View {
    let notes: [LocalNote]

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            ForEach(notes.prefix(4), id: \.id) { note in
                HStack(spacing: 8) {
                    Icon(name: note.kind == .pdf ? "ic_file_text" : "ic_notebook_text", size: 15, tint: Pal.muted)
                    Text(note.name).font(.system(size: 13)).foregroundStyle(Pal.ink).lineLimit(1).truncationMode(.middle)
                }
            }
            if notes.count > 4 {
                Text(uiText("외 %@개", "\(notes.count - 4)")).font(.system(size: 13)).foregroundStyle(Pal.muted).padding(.leading, 23)
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 7).fill(Pal.bg))
        .padding(.horizontal, 24).padding(.bottom, 16)
        .fixedSize(horizontal: false, vertical: true)
    }
}

enum PDFFiles {
    static func free(_ folder: URL, name: String) -> URL {
        let base = name.replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-")
        var url = folder.appending(path: base + ".pdf")
        var n = 2
        while FileManager.default.fileExists(atPath: url.path) {
            url = folder.appending(path: "\(base) \(n).pdf")
            n += 1
        }
        return url
    }
}
