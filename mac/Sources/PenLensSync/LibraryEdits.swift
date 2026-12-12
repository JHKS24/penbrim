import Foundation
import PDFKit

extension NoteLibrary {
    public static let didEdit = Notification.Name("PenLensNoteDidEdit")
    public func edited(id: String) {
        NotificationCenter.default.post(name: Self.didEdit, object: nil, userInfo: ["root": root.path, "id": id])
    }

    var managementURL: URL { root.appending(path: ".library.json") }
    struct Management: Codable {
        var folders: [String] = []
        var trash: Set<String> = []
        var deleted: [String: String] = [:]
        var clocks: [String: DeltaClock] = [:]
    }
    func management() throws -> Management {
        guard FileManager.default.fileExists(atPath: managementURL.path) else { return Management() }
        return try JSONDecoder().decode(Management.self, from: Data(contentsOf: managementURL))
    }
    func saveManagement(_ value: Management) throws { try NoteFiles.atomic(JSONEncoder().encode(value), to: managementURL) }
    var trashedIDs: Set<String> { (try? management().trash) ?? [] }

    public func listing() -> (notes: [LocalNote], folders: [String], trash: [LocalNote]) {
        let state = (try? management()) ?? Management(), all = allNotes()
        let visible = all.filter { !state.trash.contains($0.id) }
        return (visible, FolderPath.tree(state.folders + visible.map(\.folder)), all.filter { state.trash.contains($0.id) })
    }

    public func folders(visibleNotes: [LocalNote]? = nil) -> [String] {
        FolderPath.tree(((try? management().folders) ?? []) + (visibleNotes ?? notes()).map(\.folder))
    }
    public func createFolder(name: String, in parent: String = "") throws -> String {
        try NoteFiles.lock.withLock {
            try Self.checkFolder(parent)
            if let problem = FolderPath.problem(name, in: parent) { throw NoteEditError(problem) }
            let path = FolderPath.child(parent, name.trimmingCharacters(in: .whitespacesAndNewlines))
            try Self.checkFolder(path)
            var state = try management(); state.folders = FolderPath.tree(state.folders + [path]); try saveManagement(state)
            return path
        }
    }
    public func renameFolder(_ path: String, to name: String) throws {
        try NoteFiles.lock.withLock {
            guard !path.isEmpty else { throw NoteEditError("폴더를 선택해 주세요.") }
            let parent = FolderPath.parent(path)
            if let problem = FolderPath.problem(name, in: parent) { throw NoteEditError(problem) }
            let to = FolderPath.child(parent, name.trimmingCharacters(in: .whitespacesAndNewlines))
            try Self.checkFolder(to)
            let affected = allNotes().filter { FolderPath.within($0.folder, path) }
            for note in affected { try Self.checkFolder(FolderPath.rename(note.folder, from: path, to: to)); try requireEditable(note.id) }
            for note in affected { try updateNotebook(id: note.id, folder: FolderPath.rename(note.folder, from: path, to: to)) }
            var state = try management()
            state.folders = FolderPath.tree(state.folders.map { FolderPath.rename($0, from: path, to: to) } + [to])
            try saveManagement(state)
        }
    }
    public func moveNotes(ids: [String], to folder: String) throws {
        try NoteFiles.lock.withLock {
            try Self.checkFolder(folder)
            for id in ids { try requireEditable(id) }
            for id in ids { try updateNotebook(id: id, folder: folder) }
        }
    }
    public func renameNote(id: String, title: String) throws {
        try NoteFiles.lock.withLock { try updateNotebook(id: id, title: title) }
    }
    public func deleteFolder(_ path: String) throws {
        try NoteFiles.lock.withLock {
            guard !path.isEmpty else { throw NoteEditError("폴더를 선택해 주세요.") }
            var state = try management()
            state.trash.formUnion(allNotes().filter { FolderPath.within($0.folder, path) }.map(\.id))
            state.folders.removeAll { FolderPath.within($0, path) }; try saveManagement(state)
        }
    }
    public func deleteNote(id: String) throws {
        try NoteFiles.lock.withLock {
            guard note(id: id) != nil else { throw NoteEditError("노트를 찾지 못했어요.") }
            var state = try management(); state.trash.insert(id); try saveManagement(state)
        }
    }
    public func trashedNotes() -> [LocalNote] { let ids = trashedIDs; return allNotes().filter { ids.contains($0.id) } }
    public func restoreNote(id: String) throws {
        try NoteFiles.lock.withLock {
            var state = try management(); state.trash.remove(id); try saveManagement(state)
        }
    }
    public func permanentlyDeleteNote(id: String) throws {
        try NoteFiles.lock.withLock {
            guard let note = note(id: id) else { throw NoteEditError("노트를 찾지 못했어요.") }
            var state = try management()
            if meta(id: id)?["new"] as? Bool == true, try !everCaptured(id) {
                state.deleted[id] = nil; state.clocks[id] = nil
            } else {
                state.deleted[id] = (try LocalEdits.read(in: note.directory))?.base ?? note.sha
                state.clocks[id] = deltaManifest(id: id)?.clock ?? [:]
            }
            state.trash.remove(id)
            try saveManagement(state)
            try OpenAIConversationDeletions.library(root).enqueueAttachment(note.attachment(ConversationWire.name))
            try NoteFiles.remove(note.directory)
            edited(id: id)
        }
    }
    private func everCaptured(_ id: String) throws -> Bool {
        let writers = root.deletingLastPathComponent().appending(path: "SyncWriter")
        let accounts: [URL]
        do { accounts = try FileManager.default.contentsOfDirectory(at: writers, includingPropertiesForKeys: nil) }
        catch CocoaError.fileReadNoSuchFile { return false }
        return accounts.contains { FileManager.default.fileExists(atPath: $0.appending(path: id + ".paths.json").path) }
    }
    public func createNote(title: String, folder: String = "") throws -> LocalNote {
        try createNote(title: title, folder: folder, style: NoteStyle())
    }
    public func createNote(title: String, folder: String = "", style: NoteStyle) throws -> LocalNote {
        try create(title: title, folder: folder, pdf: nil, pages: 1, style: style)
    }
    public func importPDF(_ file: URL, title: String, folder: String = "") throws -> LocalNote {
        guard let document = PDFDocument(url: file) else { throw NoteEditError("PDF로 읽을 수 없는 파일이에요.") }
        guard !document.isLocked else { throw NoteEditError("암호가 걸린 PDF예요.") }
        guard document.pageCount >= 1 else { throw NoteEditError("쪽이 없는 PDF예요.") }
        guard document.pageCount <= Self.maxPages else { throw NoteEditError("\(Self.maxPages)쪽이 넘는 PDF예요.") }
        return try create(title: title, folder: folder, pdf: file, pages: document.pageCount)
    }
    private func create(title: String, folder: String, pdf: URL?, pages: Int, style: NoteStyle? = nil) throws -> LocalNote {
        try Self.checkTitle(title); try Self.checkFolder(folder)
        let id = UUID().uuidString.lowercased(), directory = root.appending(path: id)
        let stage = root.appending(path: ".incoming-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: stage, withIntermediateDirectories: true)
        defer { try? NoteFiles.remove(stage) }
        let bytes = Self.notebookBytes(id: id, title: title, kind: pdf == nil ? .note : .pdf, folder: folder, pages: pages)
        try NoteFiles.atomic(bytes, to: stage.appending(path: "notebook.json"))
        if let pdf {
            let size = try pdf.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
            guard size > 0, size <= 1 << 30 else { throw NoteEditError("PDF 파일이 너무 커요.") }
            try FileManager.default.copyItem(at: pdf, to: stage.appending(path: "source.pdf"))
        }
        try NoteFiles.atomic(Data("[]".utf8), to: stage.appending(path: "attach.json"))
        if let style {
            try NoteAttachments(directory: stage, rows: []).publish(style.attachments)
        }
        let now = Int64(Date().timeIntervalSince1970 * 1000), base = String(repeating: "0", count: 64)
        try NoteFiles.atomic(JSONSerialization.data(withJSONObject: ["sha256": base, "received": now, "new": true]), to: stage.appending(path: "meta.json"))
        try LocalEdits(base: base, since: now, generation: 1).write(in: stage)
        let created = try NoteFiles.lock.withLock {
            try FileManager.default.moveItem(at: stage, to: directory)
            return note(id: id)!
        }
        edited(id: id)
        return created
    }
    static func notebookBytes(id: String, title: String, kind: LocalNote.Kind, folder: String, pages: Int) -> Data {
        Data(TabletJSON.object([("version", "1"), ("id", TabletJSON.quote(id)), ("name", TabletJSON.quote(title)),
            ("kind", TabletJSON.quote(kind.rawValue)), ("folder", TabletJSON.quote(folder)), ("pages", String(pages))]).utf8)
    }
    private static func checkTitle(_ title: String) throws {
        guard !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, title.utf16.count <= 512,
              !title.unicodeScalars.contains(where: { $0.value < 0x20 || (0x7f...0x9f).contains($0.value) }) else { throw NoteEditError("노트 이름을 확인해 주세요.") }
    }
    private static func checkFolder(_ path: String) throws {
        guard path.utf16.count <= FolderPath.max, !path.unicodeScalars.contains(where: { $0.value < 0x20 || (0x7f...0x9f).contains($0.value) }),
              path.isEmpty || path.split(separator: "/", omittingEmptySubsequences: false).allSatisfy({ !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }) else {
            throw NoteEditError("폴더 이름을 확인해 주세요.")
        }
    }
    private func requireEditable(_ id: String) throws {
        guard let note = note(id: id) else { throw NoteEditError("노트를 찾지 못했어요.") }
        guard !note.driveOnly else { throw NoteEditError("이 맥으로 받은 뒤 편집해 주세요.") }
    }
    private func updateNotebook(id: String, title: String? = nil, folder: String? = nil) throws {
        try requireEditable(id)
        let note = note(id: id)!
        if let title { try Self.checkTitle(title) }
        let data = Self.notebookBytes(id: id, title: title ?? note.name, kind: note.kind, folder: folder ?? note.folder, pages: note.pages)
        if data == (try Data(contentsOf: note.directory.appending(path: "notebook.json"))) { return }
        var record = try LocalEdits.read(in: note.directory) ?? LocalEdits(base: note.sha, since: Int64(Date().timeIntervalSince1970 * 1000), generation: editGeneration(id: id))
        guard record.generation < Int64.max else { throw DeltaFormat.bad }
        record.generation += 1; try record.write(in: note.directory)
        try NoteFiles.atomic(data, to: note.directory.appending(path: "notebook.json")); edited(id: id)
    }
    func editGeneration(id: String) throws -> Int64 {
        try LocalEdits.read(in: root.appending(path: id))?.generation ?? (meta(id: id)?["editGeneration"] as? NSNumber)?.int64Value ?? 0
    }
    func acknowledge(id: String, generation: Int64, sha: String, manifest: DeltaFormat.Manifest? = nil, heads: [String]? = nil, size: Int64? = nil) throws {
        try NoteFiles.lock.withLock {
            guard var meta = meta(id: id), let note = note(id: id) else { return }
            let current = try LocalEdits.read(in: note.directory)
            if let current, current.generation < generation { throw DeltaFormat.bad }
            meta["sha256"] = sha; meta["editGeneration"] = max(generation, (meta["editGeneration"] as? NSNumber)?.int64Value ?? 0)
            meta["uploaded"] = Int64(Date().timeIntervalSince1970 * 1000); meta["new"] = nil
            if let size { meta["size"] = size }
            if let manifest {
                try NoteFiles.atomic(manifest.bytes, to: note.directory.appending(path: "delta-manifest.json"))
                meta["manifestSHA256"] = DeltaFormat.hash(manifest.bytes)
            }
            if let heads { meta["remoteHeads"] = heads }
            try NoteFiles.atomic(JSONSerialization.data(withJSONObject: meta, options: .sortedKeys), to: note.directory.appending(path: "meta.json"))
            if let current, current.generation > generation {
                try LocalEdits(base: sha, since: current.since, generation: current.generation).write(in: note.directory)
            } else { try NoteFiles.remove(note.directory.appending(path: LocalEdits.name)) }
        }
    }
}
