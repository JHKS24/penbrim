import Foundation
import PDFKit

extension NoteLibrary {
    public static let didEdit = Notification.Name("PenLensNoteDidEdit")
    public func edited(id: String, immediate: Bool = false) {
        NotificationCenter.default.post(name: Self.didEdit, object: nil, userInfo: ["root": root.path, "id": id, "immediate": immediate])
    }

    var managementURL: URL { root.appending(path: ".library.json") }
    struct Management: Codable {
        var folders: [String] = []
        var trash: Set<String> = []
        var trashTimes: [String: Int64]?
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
            if let problem = FolderPath.problemCode(name, in: parent) { throw NoteEditError(problem) }
            let path = FolderPath.child(parent, name.trimmingCharacters(in: .whitespacesAndNewlines))
            try Self.checkFolder(path)
            var state = try management(); state.folders = FolderPath.tree(state.folders + [path]); try saveManagement(state)
            return path
        }
    }
    public func renameFolder(_ path: String, to name: String) throws {
        try NoteFiles.lock.withLock {
            guard !path.isEmpty else { throw NoteEditError(.edt008) }
            let parent = FolderPath.parent(path)
            if let problem = FolderPath.problemCode(name, in: parent) { throw NoteEditError(problem) }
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
            guard !path.isEmpty else { throw NoteEditError(.edt008) }
            var state = try management()
            let moved = allNotes().filter { !state.trash.contains($0.id) && FolderPath.within($0.folder, path) }
            for note in moved { state.setTrash(note.id, true) }
            state.folders.removeAll { FolderPath.within($0, path) }; try saveManagement(state)
            for note in moved { edited(id: note.id, immediate: true) }
        }
    }
    public func deleteNote(id: String) throws {
        try NoteFiles.lock.withLock {
            guard note(id: id) != nil else { throw NoteEditError(.edt009) }
            var state = try management(); state.setTrash(id, true); try saveManagement(state)
            edited(id: id, immediate: true)
        }
    }
    public func trashedNotes() -> [LocalNote] { let ids = trashedIDs; return allNotes().filter { ids.contains($0.id) } }
    public func restoreNote(id: String) throws {
        try NoteFiles.lock.withLock {
            var state = try management(); state.setTrash(id, false); try saveManagement(state)
            edited(id: id, immediate: true)
        }
    }
    public func permanentlyDeleteNote(id: String) throws {
        try NoteFiles.lock.withLock {
            guard let note = note(id: id) else { throw NoteEditError(.edt009) }
            var state = try management()
            if meta(id: id)?["new"] as? Bool == true, try !everCaptured(id) {
                state.deleted[id] = nil; state.clocks[id] = nil
            } else {
                state.deleted[id] = (try LocalEdits.read(in: note.directory))?.base ?? note.sha
                state.clocks[id] = deltaManifest(id: id)?.clock ?? [:]
            }
            state.trash.remove(id); state.trashTimes?[id] = nil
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
    public func importPDF(_ file: URL, title: String, folder: String = "", cancel: ImportCancel? = nil) throws -> LocalNote {
        try cancel?.check()
        let pages = try Self.pdfPages(file)
        try cancel?.check()
        return try create(title: title, folder: folder, pdf: file, pages: pages, cancel: cancel)
    }

    static func pdfPages(_ file: URL) throws -> Int {
        guard let document = PDFDocument(url: file) else { throw NoteEditError(.edt010) }
        guard !document.isLocked else { throw NoteEditError(.edt011) }
        guard document.pageCount >= 1 else { throw NoteEditError(.edt012) }
        guard document.pageCount <= maxPages else { throw NoteEditError(.edt013, "\(maxPages)") }
        let size = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard size > 0, size <= 1 << 30 else { throw NoteEditError(.edt014) }
        return document.pageCount
    }

    public func cancellableImportPDF(_ file: URL, title: String, folder: String = "") async throws -> LocalNote {
        let cancel = ImportCancel(), library = self
        return try await withTaskCancellationHandler {
            try await Task.detached(priority: .userInitiated) {
                try library.importPDF(file, title: title, folder: folder, cancel: cancel)
            }.value
        } onCancel: { cancel.cancel() }
    }

    private func create(title: String, folder: String, pdf: URL?, pages: Int, style: NoteStyle? = nil, cancel: ImportCancel? = nil) throws -> LocalNote {
        try Self.checkTitle(title); try Self.checkFolder(folder)
        let id = UUID().uuidString.lowercased(), directory = root.appending(path: id)
        let stage = root.appending(path: ".incoming-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: stage, withIntermediateDirectories: true)
        defer { try? NoteFiles.remove(stage) }
        var pages = pages
        if let pdf {
            let size = try pdf.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
            guard size > 0, size <= 1 << 30 else { throw NoteEditError(.edt014) }
            let copied = stage.appending(path: "source.pdf")
            try ImportCancel.copy(pdf, to: copied, cancel: cancel)
            try cancel?.check()
            pages = try Self.pdfPages(copied)
            try cancel?.check()
        }
        let bytes = Self.notebookBytes(id: id, title: title, kind: pdf == nil ? .note : .pdf, folder: folder, pages: pages)
        try NoteFiles.atomic(bytes, to: stage.appending(path: "notebook.json"))
        try NoteFiles.atomic(Data("[]".utf8), to: stage.appending(path: "attach.json"))
        if let style {
            try NoteAttachments(directory: stage, rows: []).publish(style.attachments)
        }
        let now = Int64(Date().timeIntervalSince1970 * 1000), base = String(repeating: "0", count: 64)
        try NoteFiles.atomic(JSONSerialization.data(withJSONObject: ["sha256": base, "received": now, "new": true]), to: stage.appending(path: "meta.json"))
        try LocalEdits(base: base, since: now, generation: 1).write(in: stage)
        let publish = {
            try NoteFiles.lock.withLock {
                try FileManager.default.moveItem(at: stage, to: directory)
                return note(id: id)!
            }
        }
        let created = try cancel.map { try $0.publish(publish) } ?? publish()
        edited(id: id)
        return created
    }
    static func notebookBytes(id: String, title: String, kind: LocalNote.Kind, folder: String, pages: Int) -> Data {
        Data(TabletJSON.object([("version", "1"), ("id", TabletJSON.quote(id)), ("name", TabletJSON.quote(title)),
            ("kind", TabletJSON.quote(kind.rawValue)), ("folder", TabletJSON.quote(folder)), ("pages", String(pages))]).utf8)
    }
    private static func checkTitle(_ title: String) throws {
        guard !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, title.utf16.count <= 512,
              !title.unicodeScalars.contains(where: { $0.value < 0x20 || (0x7f...0x9f).contains($0.value) }) else { throw NoteEditError(.edt015) }
    }
    private static func checkFolder(_ path: String) throws {
        guard path.utf16.count <= FolderPath.max, !path.unicodeScalars.contains(where: { $0.value < 0x20 || (0x7f...0x9f).contains($0.value) }),
              path.isEmpty || path.split(separator: "/", omittingEmptySubsequences: false).allSatisfy({ !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }) else {
            throw NoteEditError(.edt016)
        }
    }
    private func requireEditable(_ id: String) throws {
        guard let note = note(id: id) else { throw NoteEditError(.edt009) }
        guard !note.driveOnly else { throw NoteEditError(.edt017) }
    }
    private func updateNotebook(id: String, title: String? = nil, folder: String? = nil) throws {
        try requireEditable(id)
        let note = note(id: id)!
        if let title { try Self.checkTitle(title) }
        let data = Self.notebookBytes(id: id, title: title ?? note.name, kind: note.kind, folder: folder ?? note.folder, pages: note.pages)
        if data == (try Data(contentsOf: note.directory.appending(path: "notebook.json"))) { return }
        var record = try LocalEdits.read(in: note.directory) ?? LocalEdits(base: note.sha, since: Int64(Date().timeIntervalSince1970 * 1000), generation: editGeneration(id: id))
        guard record.generation < Int64.max else { throw DeltaFormat.bad }
        let previous = record.generation
        record.generation += 1; try record.write(in: note.directory)
        try NoteFiles.atomic(data, to: note.directory.appending(path: "notebook.json"))
        NoteFiles.editorSafeChange(in: note.directory, from: previous, to: record.generation)
        edited(id: id)
    }
    public func editGeneration(id: String) throws -> Int64 {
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

private final class CopyStop {
    let stop: () -> Bool
    var failed: Int32 = 0
    init(_ stop: @escaping () -> Bool) { self.stop = stop }
}

public final class ImportCancel: @unchecked Sendable {
    private let lock = NSLock()
    private var cancelled = false
    private var published = false

    public init() {}

    @discardableResult public func cancel() -> Bool {
        lock.withLock {
            guard !published else { return false }
            cancelled = true
            return true
        }
    }

    public var isCancelled: Bool { lock.withLock { cancelled } }

    func check() throws { if isCancelled { throw CancellationError() } }

    static func copy(_ source: URL, to target: URL, cancel: ImportCancel?, clone: Bool = true, stop: (() -> Bool)? = nil) throws {
        let stop = stop ?? { cancel?.isCancelled ?? false }
        let box = Unmanaged.passRetained(CopyStop(stop))
        defer { box.release() }
        let state = copyfile_state_alloc()
        defer { copyfile_state_free(state) }
        let progress: copyfile_callback_t = { what, stage, _, _, _, context in
            guard let context else { return COPYFILE_QUIT }
            let box = Unmanaged<CopyStop>.fromOpaque(context).takeUnretainedValue()
            if stage == COPYFILE_ERR, what == COPYFILE_COPY_DATA {
                box.failed = errno == 0 ? EIO : errno
                return COPYFILE_QUIT
            }
            guard what == COPYFILE_COPY_DATA, stage == COPYFILE_PROGRESS else { return COPYFILE_CONTINUE }
            return box.stop() ? COPYFILE_QUIT : COPYFILE_CONTINUE
        }
        copyfile_state_set(state, UInt32(COPYFILE_STATE_STATUS_CB), unsafeBitCast(progress, to: UnsafeRawPointer.self))
        copyfile_state_set(state, UInt32(COPYFILE_STATE_STATUS_CTX), box.toOpaque())
        let flags = clone ? copyfile_flags_t(COPYFILE_CLONE | COPYFILE_ACL) : copyfile_flags_t(COPYFILE_ALL | COPYFILE_EXCL)
        guard copyfile(source.path, target.path, state, flags) == 0 else {
            let failed = box.takeUnretainedValue().failed
            let code = failed != 0 ? failed : errno
            if failed == 0 && (code == ECANCELED || stop()) { throw CancellationError() }
            throw POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO)
        }
    }

    func publish<T>(_ body: () throws -> T) throws -> T {
        try lock.withLock {
            guard !cancelled else { throw CancellationError() }
            let value = try body()
            published = true
            return value
        }
    }
}
