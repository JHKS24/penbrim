import Foundation

public struct LocalNote: Sendable, Identifiable, Equatable, Hashable {
    public enum Kind: String, Sendable { case note = "NOTE", pdf = "PDF" }

    public let id: String
    public let sha: String
    public let name: String
    public let kind: Kind
    public let folder: String
    public let pages: Int
    public let uploaded: Date?
    public let received: Date
    public let directory: URL
    public let driveOnly: Bool
    public let opened: Date?
    public let size: Int64?
    public let edited: Bool
    public let editedHere: Date?

    public var pdfURL: URL? { kind == .pdf ? directory.appending(path: "source.pdf") : nil }

    public var coverURL: URL? { driveOnly ? directory.appending(path: "cover.png") : nil }

    public var lastUsed: Date { max(opened ?? .distantPast, uploaded ?? received) }

    public func inkData(page: Int) -> Data? {
        try? Data(contentsOf: directory.appending(path: "ink/\(page).json"))
    }

    public func attachmentNames() -> [String] { manifest().map(\.name) }

    public func attachmentURL(_ name: String) -> URL? {
        manifest().first { $0.name.unicodeScalars.elementsEqual(name.unicodeScalars) }
            .map { directory.appending(path: "attach/\($0.file)") }
    }

    public func attachment(_ name: String) -> Data? { attachmentURL(name).flatMap { try? Data(contentsOf: $0) } }

    public func bookmarks() -> Set<Int> { PageBookmarks.decode(attachment(PageBookmarks.name)).filter { $0 < pages } }
    public func locks() -> Set<String> { ObjectLocks.decode(attachment(ObjectLocks.name)) }
    public func pageNotes() -> [PageNote] { PageNotes.decode(attachment(PageNotes.name)).filter { $0.slot < pages } }
    public func pageNotesReadable() -> Bool {
        attachmentURL(PageNotes.name) == nil || PageNotes.readable(attachment(PageNotes.name) ?? Data())
    }

    public func recordings() -> [URL] {
        let folder = directory.appending(path: "audio")
        let names = (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? []
        return names.filter { NoteLibrary.isRecording($0) }
            .sorted { $0.count != $1.count ? $0.count < $1.count : $0 < $1 }
            .map { folder.appending(path: $0) }
    }

    func manifest() -> [(name: String, file: String)] { Self.manifest(in: directory) }

    public func attachmentsOnlyPaper() -> Bool {
        let list = directory.appending(path: "attach.json")
        guard FileManager.default.fileExists(atPath: list.path) else { return true }
        guard let data = try? Data(contentsOf: list), let rows = try? JSONSerialization.jsonObject(with: data) as? [Any] else { return false }
        let names = manifest().map(\.name)
        return names.count == rows.count && NoteStyle.onlyPaper(names)
    }

    static func manifest(in directory: URL) -> [(name: String, file: String)] {
        guard let data = try? Data(contentsOf: directory.appending(path: "attach.json")),
              let rows = try? JSONSerialization.jsonObject(with: data) as? [[String: String]] else { return [] }
        return rows.compactMap { row in
            guard let name = row["name"], let file = row["file"], file.utf8.allSatisfy({ (48...57).contains($0) }) else { return nil }
            return (name, file)
        }
    }
}

public struct NoteLibrary: Sendable {
    public static let maxSnapshot: Int64 = 192 * 1024 * 1024
    static let maxItems = 8_000
    static let maxInk = 16 * 1024 * 1024
    static let maxPages = 5_000

    public let root: URL

    public init(root: URL) { self.root = root }

    public static func standard() throws -> NoteLibrary {
        let support = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                                  appropriateFor: nil, create: true)
        return NoteLibrary(root: support.appending(path: "Penbrim/Notes", directoryHint: .isDirectory))
    }

    public func notes() -> [LocalNote] {
        let trash = trashedIDs
        return allNotes().filter { !trash.contains($0.id) }
    }

    func allNotes() -> [LocalNote] {
        let names = (try? FileManager.default.contentsOfDirectory(atPath: root.path)) ?? []
        return names.filter { Catalog.isNoteId($0) }.compactMap { note(id: $0) }
    }

    public func note(id: String) -> LocalNote? {
        NoteFiles.lock.lock(); defer { NoteFiles.lock.unlock() }
        guard Catalog.isNoteId(id) else { return nil }
        let folder = root.appending(path: id, directoryHint: .isDirectory)
        guard let metaData = try? Data(contentsOf: folder.appending(path: "meta.json")),
              let meta = try? JSONSerialization.jsonObject(with: metaData) as? [String: Any],
              let sha = meta["sha256"] as? String, sha.isLowerHex(count: 64),
              let received = (meta["received"] as? NSNumber)?.doubleValue,
              let bookData = try? Data(contentsOf: folder.appending(path: "notebook.json")),
              let book = try? NotebookInfo(bookData, id: id)
        else { return nil }
        func time(_ key: String) -> Date? { (meta[key] as? NSNumber).map { Date(timeIntervalSince1970: $0.doubleValue / 1000) } }
        let edit = try? FileManager.default.attributesOfItem(atPath: folder.appending(path: LocalEdits.name).path)
        return LocalNote(id: id, sha: sha, name: book.name, kind: book.kind, folder: book.folder, pages: book.pages,
                         uploaded: time("uploaded"), received: Date(timeIntervalSince1970: received / 1000), directory: folder,
                         driveOnly: (meta["driveOnly"] as? Bool) == true, opened: time("opened"),
                         size: (meta["size"] as? NSNumber)?.int64Value, edited: edit != nil,
                         editedHere: edit?[.modificationDate] as? Date)
    }

    func meta(id: String) -> [String: Any]? {
        guard Catalog.isNoteId(id), let data = try? Data(contentsOf: root.appending(path: "\(id)/meta.json")) else { return nil }
        return try? JSONSerialization.jsonObject(with: data) as? [String: Any]
    }

    private static func millis(_ date: Date) -> Double { (date.timeIntervalSince1970 * 1000).rounded() }

    public func markOpened(id: String, at date: Date = Date()) {
        NoteFiles.lock.withLock {
            guard var meta = meta(id: id) else { return }
            meta["opened"] = Self.millis(date)
            guard let data = try? JSONSerialization.data(withJSONObject: meta, options: [.sortedKeys]) else { return }
            try? NoteFiles.atomic(data, to: root.appending(path: "\(id)/meta.json"))
        }
    }

    public func leave(id: String, cover: Data) throws {
        NoteFiles.lock.lock(); defer { NoteFiles.lock.unlock() }
        guard !LocalEdits.exists(in: root.appending(path: id)) else {
            throw NoteEditError(.edt007)
        }
        guard var meta = meta(id: id) else { throw BackupFormatError.damaged(.bak010) }
        let fm = FileManager.default
        let folder = root.appending(path: id, directoryHint: .isDirectory)
        let stage = root.appending(path: ".incoming-\(UUID().uuidString)", directoryHint: .isDirectory)
        try fm.createDirectory(at: stage, withIntermediateDirectories: false)
        var staged = true
        defer { if staged { try? fm.removeItem(at: stage) } }
        try fm.copyItem(at: folder.appending(path: "notebook.json"), to: stage.appending(path: "notebook.json"))
        if fm.fileExists(atPath: folder.appending(path: "delta-manifest.json").path) {
            try fm.copyItem(at: folder.appending(path: "delta-manifest.json"), to: stage.appending(path: "delta-manifest.json"))
        }
        try NoteFiles.atomic(Data("[]".utf8), to: stage.appending(path: "attach.json"))
        try preserveAbsentTutor(id: id, in: stage)
        try cover.write(to: stage.appending(path: "cover.png"))
        meta["driveOnly"] = true
        meta["left"] = Self.millis(Date())
        let tags = note(id: id)?.tags() ?? []
        meta["tags"] = tags.isEmpty ? nil : tags
        try JSONSerialization.data(withJSONObject: meta, options: [.sortedKeys]).write(to: stage.appending(path: "meta.json"))
        _ = try fm.replaceItemAt(folder, withItemAt: stage)
        staged = false
    }

    public func install(id: String, sha: String, zip data: Data, uploaded: Date?) throws {
        guard Catalog.isNoteId(id) else { throw BackupFormatError.damaged(.bak011) }
        if try protectEdits(id: id, remote: sha) { return }
        let zip = try StoredZip(data)
        guard zip.entries.count <= Self.maxItems else { throw BackupFormatError.damaged(.bak012) }

        guard let bookEntry = zip.entry("notebook.json"), bookEntry.size <= 64 * 1024 else {
            throw BackupFormatError.damaged(.bak010)
        }
        let book = try NotebookInfo(try zip.read(bookEntry), id: id)
        let pdf = zip.entry("source.pdf")
        guard (book.kind == .pdf) == (pdf != nil) else { throw BackupFormatError.damaged(.bak013) }

        let fm = FileManager.default
        try fm.createDirectory(at: root, withIntermediateDirectories: true)
        let stage = root.appending(path: ".incoming-\(UUID().uuidString)", directoryHint: .isDirectory)
        try fm.createDirectory(at: stage, withIntermediateDirectories: false)
        var staged = true
        defer { if staged { try? fm.removeItem(at: stage) } }

        var manifest: [[String: String]] = []
        for entry in zip.entries {
            let name = entry.name
            let target: String
            switch true {
            case name == "notebook.json":
                target = name
            case name == "source.pdf":
                target = name
            case Self.isInkPath(name):
                guard entry.size <= Self.maxInk, let page = Int(name.dropFirst(4).dropLast(5)), page < book.pages else {
                    throw BackupFormatError.damaged(.bak014)
                }
                target = name
            case name.hasPrefix("attach/") && Self.isAttachmentName(String(name.dropFirst(7))):
                target = "attach/\(manifest.count)"
                manifest.append(["name": String(name.dropFirst(7)), "file": String(manifest.count)])
            case name.hasPrefix("audio/") && Self.isRecording(String(name.dropFirst(6))):
                target = name
            default:
                throw BackupFormatError.damaged(.bak015, name)
            }
            let body = try zip.read(entry)
            if name == "source.pdf" {
                let head = body.prefix(1024)
                guard head.count >= 5, head.range(of: Data("%PDF-".utf8)) != nil else {
                    throw BackupFormatError.damaged(.bak016)
                }
            }
            if Self.isInkPath(name) {
                guard (try? JSONSerialization.jsonObject(with: body)) is [Any] else {
                    throw BackupFormatError.damaged(.bak017)
                }
            }
            let url = stage.appending(path: target)
            try fm.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
            try body.write(to: url)
        }
        manifest.sort { $0["name"]!.utf8.lexicographicallyPrecedes($1["name"]!.utf8) }
        try JSONSerialization.data(withJSONObject: manifest, options: [.sortedKeys]).write(to: stage.appending(path: "attach.json"))
        var meta: [String: Any] = ["sha256": sha, "received": Self.millis(Date()), "size": data.count]
        if let uploaded { meta["uploaded"] = Self.millis(uploaded) }

        let final = root.appending(path: id, directoryHint: .isDirectory)
        NoteFiles.lock.lock(); defer { NoteFiles.lock.unlock() }
        if try protectEdits(id: id, remote: sha) { return }
        let prior = self.meta(id: id)
        for key in ["opened", "editGeneration"] { if let value = prior?[key] { meta[key] = value } }
        try preserveAbsentTutor(id: id, in: stage)
        try NoteFiles.atomic(JSONSerialization.data(withJSONObject: meta, options: [.sortedKeys]), to: stage.appending(path: "meta.json"))
        if fm.fileExists(atPath: final.path) {
            _ = try fm.replaceItemAt(final, withItemAt: stage)
        } else {
            try fm.moveItem(at: stage, to: final)
        }
        staged = false
    }

    public func remove(id: String) {
        NoteFiles.lock.lock(); defer { NoteFiles.lock.unlock() }
        guard Catalog.isNoteId(id) else { return }
        let fm = FileManager.default
        let folder = root.appending(path: id, directoryHint: .isDirectory)
        guard !LocalEdits.exists(in: folder) else { return }
        do { try OpenAIConversationDeletions.library(root).enqueueAttachment(note(id: id)?.attachment(ConversationWire.name)) } catch { return }
        let gone = root.appending(path: ".removed-\(UUID().uuidString)", directoryHint: .isDirectory)
        if ErrorLog.attempt("library.note.remove", { try fm.moveItem(at: folder, to: gone) }) { ErrorLog.attempt("library.note.remove") { try fm.removeItem(at: gone) } }
    }

    func protectEdits(id: String, remote: String? = nil, deleted: Bool = false) throws -> Bool {
        NoteFiles.lock.lock(); defer { NoteFiles.lock.unlock() }
        let directory = root.appending(path: id)
        guard var record = try LocalEdits.read(in: directory) else {
            return (deleted || remote != note(id: id)?.sha) && UnsavedInput.postpones(directory)
        }
        if deleted {
            if record.remoteDeleted == true { return true }
            record.remoteDeleted = true
            record.remote = nil
        } else if let remote {
            guard remote.isLowerHex(count: 64) else { throw BackupFormatError.hashMismatch }
            let changed = remote == record.base ? nil : remote
            if record.remote == changed && record.remoteDeleted == nil { return true }
            record.remote = changed
            record.remoteDeleted = nil
        }
        try record.write(in: directory)
        return true
    }

    func receiveDeletion(id: String) throws -> Bool {
        NoteFiles.lock.lock(); defer { NoteFiles.lock.unlock() }
        if try protectEdits(id: id, deleted: true) { return false }
        remove(id: id)
        return true
    }

    public func sweep() {
        let fm = FileManager.default
        for name in (try? fm.contentsOfDirectory(atPath: root.path)) ?? [] where name.hasPrefix(".incoming-") || name.hasPrefix(".removed-") {
            ErrorLog.attempt("library.leftover.remove") { try fm.removeItem(at: root.appending(path: name)) }
        }
    }

    static func isInkPath(_ name: String) -> Bool {
        guard name.hasPrefix("ink/"), name.hasSuffix(".json") else { return false }
        let digits = name.dropFirst(4).dropLast(5)
        guard (1...4).contains(digits.count), digits.utf8.allSatisfy({ (48...57).contains($0) }) else { return false }
        return digits == "0" || digits.first != "0"
    }

    static func isRecording(_ name: String) -> Bool {
        guard name.hasSuffix(".m4a") else { return false }
        let digits = name.dropLast(4)
        return (10...19).contains(digits.utf8.count) && digits.utf8.allSatisfy { (48...57).contains($0) }
    }

    static func isAttachmentName(_ name: String) -> Bool {
        guard !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, name != ".", name != "..",
              name.utf8.count <= 240 else { return false }
        return !name.unicodeScalars.contains { s in
            s == "/" || s == "\\" || s.value < 0x20 || (0x7F...0x9F).contains(s.value)
        }
    }
}

struct NotebookInfo {
    let name: String
    let kind: LocalNote.Kind
    let folder: String
    let pages: Int

    init(_ data: Data, id: String) throws {
        guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (json["version"] as? NSNumber)?.intValue == 1, json["id"] as? String == id,
              let pages = (json["pages"] as? NSNumber)?.intValue, (1...NoteLibrary.maxPages).contains(pages),
              let kind = (json["kind"] as? String).flatMap(LocalNote.Kind.init(rawValue:)),
              let name = json["name"] as? String, let folder = json["folder"] as? String,
              !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, name.utf16.count <= 512,
              folder.isEmpty || !folder.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, folder.utf16.count <= 256,
              !(name + folder).unicodeScalars.contains(where: { $0.value < 0x20 || (0x7F...0x9F).contains($0.value) })
        else { throw BackupFormatError.damaged(.bak018) }
        self.name = name; self.kind = kind; self.folder = folder; self.pages = pages
    }
}

extension NoteLibrary {
    func deltaManifestHash(id: String) -> String? { meta(id: id)?["manifestSHA256"] as? String }
    func deltaHeads(id: String) -> [String]? { meta(id: id)?["remoteHeads"] as? [String] }
    func deltaManifest(id: String) -> DeltaFormat.Manifest? {
        guard let data = try? Data(contentsOf: root.appending(path: "\(id)/delta-manifest.json")) else { return nil }
        return try? DeltaFormat.manifest(data)
    }
    func hasNewerDelta(id: String, than heads: [DeltaFormat.Row]) -> Bool {
        guard !heads.isEmpty, let saved = deltaManifest(id: id) else { return false }
        return heads.allSatisfy { DeltaFormat.before($0.clock, saved.clock) }
    }
    func installDelta(_ manifest: DeltaFormat.Manifest, files: [WireKey: URL], heads: [String], uploaded: Date?) throws {
        guard let metadataFile = files[WireKey("notebook.json")] else { throw DeltaFormat.bad }
        let book = try NotebookInfo(Data(contentsOf: metadataFile), id: manifest.id)
        guard book.pages == manifest.slots.count, (book.kind == .pdf) == (files[WireKey("source.pdf")] != nil) else { throw DeltaFormat.bad }
        let sha = DeltaFormat.hash(manifest.bytes + Data(heads.joined(separator: "\n").utf8))
        let keptPages = try NoteFiles.lock.withLock { () throws -> Bool in
            let id = manifest.id, chat = DeltaMerge.conversationFile
            guard let note = note(id: id), !note.driveOnly, let old = deltaManifest(id: id), var meta = meta(id: id),
                  old.slots.map(\.birth) == manifest.slots.map(\.birth) else { return false }
            let before = old.byPath, after = manifest.byPath
            let affected = Set(before.keys).union(after.keys).filter { before[$0]?.sha256 != after[$0]?.sha256 }
            guard affected.allSatisfy({ $0 == chat || $0.text.hasPrefix("attach/" + DictationSession.prefix) }) else { return false }
            let changes = try LocalEdits.read(in: note.directory)
            let attachments = try NoteAttachments(note)
            let names = Dictionary(uniqueKeysWithValues: attachments.rows.map { (WireKey("attach/" + $0.name), $0.file) })
            var updates: [(String, Data?)] = []
            for path in affected {
                let current = try names[path].map { try DeltaFormat.hash(Data(contentsOf: note.directory.appending(path: "attach/\($0)"))) }
                let next = after[path]?.sha256
                if current == next { continue }
                if changes != nil && current != before[path]?.sha256 { return false }
                guard next == nil || files[path] != nil else { throw DeltaFormat.bad }
                let body = try files[path].map { try Data(contentsOf: $0, options: .mappedIfSafe) }
                updates.append((String(path.text.dropFirst("attach/".count)), body))
            }
            if !updates.isEmpty { try attachments.publish(updates) }
            try NoteFiles.atomic(manifest.bytes, to: note.directory.appending(path: "delta-manifest.json"))
            if let changes { try LocalEdits(base: sha, since: changes.since, generation: changes.generation).write(in: note.directory) }
            meta["sha256"] = sha; meta["remoteHeads"] = heads; meta["manifestSHA256"] = manifest.originalHash
            meta["size"] = manifest.files.reduce(Int64(0)) { $0 + $1.ref.size }
            if let uploaded { meta["uploaded"] = Self.millis(uploaded) }
            try NoteFiles.atomic(JSONSerialization.data(withJSONObject: meta, options: [.sortedKeys]), to: note.directory.appending(path: "meta.json"))
            return true
        }
        if keptPages { return }
        if try protectEdits(id: manifest.id, remote: sha) { return }
        let fm = FileManager.default
        try fm.createDirectory(at: root, withIntermediateDirectories: true)
        let stage = root.appending(path: ".incoming-\(UUID().uuidString)")
        try fm.createDirectory(at: stage, withIntermediateDirectories: false)
        var installed = false
        defer { if !installed { try? fm.removeItem(at: stage) } }
        var attachments: [[String: String]] = []
        for entry in manifest.files {
            try Task.checkCancellation()
            guard let source = files[entry.path] else { throw DeltaFormat.bad }
            let values = try source.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
            guard values.isRegularFile == true, values.isSymbolicLink != true, values.fileSize == Int(entry.ref.size) else { throw DeltaFormat.bad }
            var path = entry.path.text
            if path == "source.pdf" {
                let f = try FileHandle(forReadingFrom: source); defer { try? f.close() }
                guard let head = try f.read(upToCount: 1024), head.range(of: Data("%PDF-".utf8)) != nil else { throw DeltaFormat.bad }
            }
            if Self.isInkPath(path) {
                guard entry.ref.size <= Self.maxInk, (try JSONSerialization.jsonObject(with: Data(contentsOf: source))) is [Any] else { throw DeltaFormat.bad }
            }
            if path.hasPrefix("attach/") {
                attachments.append(["name": String(path.dropFirst(7)), "file": String(attachments.count)])
                path = "attach/\(attachments.count - 1)"
            }
            let to = stage.appending(path: path)
            try fm.createDirectory(at: to.deletingLastPathComponent(), withIntermediateDirectories: true)
            do { try fm.linkItem(at: source, to: to) } catch { try fm.copyItem(at: source, to: to) }
        }
        try JSONSerialization.data(withJSONObject: attachments, options: [.sortedKeys]).write(to: stage.appending(path: "attach.json"))
        try manifest.bytes.write(to: stage.appending(path: "delta-manifest.json"))
        var metadata: [String: Any] = ["sha256": sha, "received": Self.millis(Date()), "snapshot": 2,
            "remoteHeads": heads, "manifestSHA256": manifest.originalHash, "size": manifest.files.reduce(Int64(0)) { $0 + $1.ref.size }]
        if let uploaded { metadata["uploaded"] = Self.millis(uploaded) }
        let target = root.appending(path: manifest.id)
        try Task.checkCancellation()
        NoteFiles.lock.lock(); defer { NoteFiles.lock.unlock() }
        if try protectEdits(id: manifest.id, remote: sha) { return }
        let prior = meta(id: manifest.id)
        for key in ["opened", "editGeneration"] + (uploaded == nil ? ["uploaded"] : []) { if let value = prior?[key] { metadata[key] = value } }
        try preserveAbsentTutor(id: manifest.id, in: stage)
        try NoteFiles.atomic(JSONSerialization.data(withJSONObject: metadata, options: [.sortedKeys]), to: stage.appending(path: "meta.json"))
        if fm.fileExists(atPath: target.path) { _ = try fm.replaceItemAt(target, withItemAt: stage) }
        else { try fm.moveItem(at: stage, to: target) }
        installed = true
    }
}

extension NoteLibrary {
    func preserveAbsentTutor(id: String, in stage: URL) throws {
        guard let old = note(id: id) else { return }
        let staged = LocalNote(id: old.id, sha: old.sha, name: old.name, kind: old.kind, folder: old.folder, pages: old.pages,
            uploaded: old.uploaded, received: old.received, directory: stage, driveOnly: false, opened: old.opened,
            size: old.size, edited: false, editedHere: nil)
        let map = try NoteAttachments(staged)
        let changes = old.attachmentNames().filter { $0 == TutorLogStore.name && staged.attachmentURL($0) == nil }
        if !changes.isEmpty { try map.publish(changes.map { ($0, old.attachment($0)) }) }
    }
}
