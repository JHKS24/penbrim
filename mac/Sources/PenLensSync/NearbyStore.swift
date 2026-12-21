import Foundation

public actor NearbyStore: RemoteRemoval, KeyStore {
    nonisolated public let root: URL

    public init(root: URL) throws {
        self.root = root
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        let format = root.appending(path: DeltaFormat.formatName)
        if !FileManager.default.fileExists(atPath: format.path) {
            let data = DeltaJSON.obj([("version", .number("2")), ("minReader", .number("2")),
                                      ("owner", .string(UUID().uuidString.lowercased())), ("catalog", .string("immutable-rows")), ("legacy", .null)]).bytes
            try data.write(to: format, options: .atomic)
        }
    }

    public nonisolated func driveKey() -> DriveKey? { nil }
    public nonisolated func save(_ key: DriveKey) throws { throw DriveOnlyError.locked }
    public nonisolated func forgetKey() {}
    public func writerScope() async throws -> String { DeltaFormat.hash(Data(root.path.utf8)) }

    private static func valid(_ name: String) -> Bool {
        name.hasPrefix("penlens-") && name.utf8.count <= 151 && name.utf8.allSatisfy {
            (97...122).contains($0) || (48...57).contains($0) || $0 == 45 || $0 == 46
        } && !AIShareFormat.names.contains(name)
    }

    private func info(_ name: String) throws -> RemoteFile? {
        guard Self.valid(name) else { throw RemoteError.notFound }
        let url = root.appending(path: name)
        guard FileManager.default.fileExists(atPath: url.path) else { return nil }
        let values = try FileManager.default.attributesOfItem(atPath: url.path)
        guard values[.type] as? FileAttributeType == .typeRegular,
              let date = values[.modificationDate] as? Date, let size = values[.size] as? NSNumber else { throw RemoteError.notFound }
        let stamp = "\(values[.systemFileNumber] ?? "")-\(date.timeIntervalSince1970)-\(size)"
        return RemoteFile(id: name, name: name, created: date.formatted(.iso8601), size: size.int64Value, version: stamp)
    }

    public func list() async throws -> [RemoteFile] {
        try FileManager.default.contentsOfDirectory(atPath: root.path).filter(Self.valid).sorted().compactMap(info)
    }

    public func lookup(_ name: String) async throws -> RemoteFile? { try info(name) }

    public func download(_ file: RemoteFile, to: URL, limit: Int64) async throws {
        guard let found = try info(file.name) else { throw RemoteError.notFound }
        guard (found.size ?? 0) <= limit else { throw RemoteError.tooLarge }
        try FileManager.default.copyItem(at: root.appending(path: file.name), to: to)
    }

    public func download(_ file: RemoteFile, limit: Int64) async throws -> Data {
        guard let found = try info(file.name) else { throw RemoteError.notFound }
        guard (found.size ?? 0) <= limit else { throw RemoteError.tooLarge }
        return try Data(contentsOf: root.appending(path: file.name), options: .mappedIfSafe)
    }

    public func putImmutable(name: String, file: URL, properties: [String: String], journal: URL) async throws -> RemoteFile? {
        if let current = try info(name) { return current }
        let tmp = root.appending(path: UUID().uuidString)
        try FileManager.default.copyItem(at: file, to: tmp)
        defer { if FileManager.default.fileExists(atPath: tmp.path) { try? FileManager.default.removeItem(at: tmp) } }
        try FileManager.default.moveItem(at: tmp, to: root.appending(path: name))
        return try info(name)
    }

    public func putControl(name: String, data: Data, replacing: RemoteFile?) async throws -> Bool {
        guard try info(name)?.version == replacing?.version else { return false }
        try data.write(to: root.appending(path: name), options: .atomic)
        return true
    }

    func fromTablet(_ name: String, temporary: URL, expected: String?) throws -> Bool {
        guard name != DeltaFormat.formatName, try info(name)?.version == expected else { return false }
        let file = root.appending(path: name)
        if expected == nil { try FileManager.default.moveItem(at: temporary, to: file) }
        else { _ = try FileManager.default.replaceItemAt(file, withItemAt: temporary) }
        return true
    }

    func removeObject(_ file: RemoteFile) async throws -> Bool {
        guard file.name != DeltaFormat.formatName, let found = try info(file.name), found.version == file.version else { return false }
        try FileManager.default.removeItem(at: root.appending(path: file.name))
        return true
    }

    public func backUp(to parent: URL) async throws {
        let fm = FileManager.default
        guard fm.fileExists(atPath: parent.path) else { throw RemoteError.notFound }
        let target = parent.appending(path: "Penbrim Backup", directoryHint: .isDirectory)
        try fm.createDirectory(at: target, withIntermediateDirectories: true)
        for entry in try await list() {
            let source = root.appending(path: entry.name), file = target.appending(path: entry.name)
            if let info = try? fm.attributesOfItem(atPath: file.path),
               let size = info[.size] as? NSNumber, size.int64Value == entry.size,
               let modified = info[.modificationDate] as? Date,
               let current = try source.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate,
               abs(current.timeIntervalSince(modified)) < 0.001 { continue }
            let tmp = target.appending(path: UUID().uuidString)
            try fm.copyItem(at: source, to: tmp)
            if fm.fileExists(atPath: file.path) { _ = try fm.replaceItemAt(file, withItemAt: tmp) }
            else { try fm.moveItem(at: tmp, to: file) }
        }
    }

    public func restore(from directory: URL, into library: NoteLibrary) async throws -> Int {
        let folder = FolderSource(root: directory)
        let work = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: work) }
        let staged = NoteLibrary(root: work.appending(path: "Notes"))
        let reader = BackupReader(source: folder, library: staged, keys: self)
        let report = try await reader.refresh()
        guard report.state == .plain, report.failed.isEmpty else { throw DeltaFormat.bad }
        let incoming = staged.allNotes()
        guard !incoming.isEmpty else { throw BackupFormatError.damaged(.bak010) }
        let trash = staged.trashedIDs
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let fm = FileManager.default
        try fm.createDirectory(at: library.root, withIntermediateDirectories: true)
        var added = 0
        for note in incoming {
            let target = library.root.appending(path: note.id)
            let meta = try JSONSerialization.data(withJSONObject: ["sha256": note.sha, "received": now, "new": true])
            try NoteFiles.atomic(meta, to: note.directory.appending(path: "meta.json"))
            try NoteFiles.remove(note.directory.appending(path: "delta-manifest.json"))
            try LocalEdits(base: note.sha, since: now, generation: 1).write(in: note.directory)
            try NoteFiles.lock.withLock {
                guard !fm.fileExists(atPath: target.path), try library.management().deleted[note.id] == nil else { return }
                try fm.moveItem(at: note.directory, to: target)
                if trash.contains(note.id) { try library.deleteNote(id: note.id) }
                else { library.edited(id: note.id, immediate: true) }
                added += 1
            }
        }
        return added
    }
}
