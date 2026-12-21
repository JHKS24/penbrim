import Foundation

extension NotePublisher {
    struct LegacyPending: Codable {
        let id: String
        let sha: String
        let base: String
        let generation: Int64
        var replacesContent: Bool? = nil
    }
    func legacy(ids: Set<String>?, afterSnapshot: @Sendable (String) throws -> Void = { _ in }) async throws {
        for path in try FileManager.default.contentsOfDirectory(at: store.outbox, includingPropertiesForKeys: nil).filter({ $0.pathExtension == "legacy" }).sorted(by: { $0.path < $1.path }) {
            let item = try JSONDecoder().decode(LegacyPending.self, from: Data(contentsOf: path))
            if skipping.contains(item.id) { continue }
            do { try await sendLegacy(item, path: path) }
            catch { try failed(item.id, error) }
        }
        var refused: [String] = []
        for note in editedNotes(ids) {
            let generation = (try? LocalEdits.read(in: note.directory))?.generation ?? 0
            if await reader.isOversized(note.id, generation: generation) { continue }
            let pending: LegacyPending, path: URL
            do {
                let capture = try store.capture(note.id, library: library, previous: nil, generation: 1) { try afterSnapshot(note.id) }
                let snapshot = try store.snapshot(store.image(capture.image.manifest)), ref = try store.intern(snapshot)
                pending = LegacyPending(id: note.id, sha: ref.sha256, base: try LocalEdits.read(in: note.directory)?.base ?? note.sha, generation: capture.generation)
                path = store.outbox.appending(path: "\(note.id)-\(capture.generation).legacy")
            } catch is WriterStore.CaptureChanged {
                continue
            } catch RemoteError.tooLarge {
                await reader.markOversized(note.id, generation: generation)
                refused.append(note.name)
                continue
            } catch { try failed(note.id, error); continue }
            do {
                try NoteFiles.atomic(JSONEncoder().encode(pending), to: path)
                try await sendLegacy(pending, path: path)
            } catch { try failed(note.id, error) }
        }
        try await legacyDeletes()
        if !refused.isEmpty { throw LegacyOversized(names: refused) }
    }
    func sendLegacy(_ original: LegacyPending, path: URL) async throws {
        var pending = original
        var published = false
        var obsolete = Set<String>()
        for attempt in 0..<6 {
            try await Self.pause(after: attempt)
            try await refreshMode()
            guard folder!.delta == nil else {
                try NoteFiles.remove(path); return
            }
            let current = try await live(Catalog.name, limit: Catalog.maxBytes)
            let entries = try current.map { try Catalog.parse($0.0) } ?? []
            let own = try store.host
            obsolete.formUnion(entries.filter { $0.host == own && $0.id == pending.id && $0.sha != pending.sha }.map(\.sha))
            let remote = Catalog.latest(entries)[pending.id]
            var push: [CatalogEntry] = []
            if let remote, remote != pending.base, remote != pending.sha {
                let copyID = DeltaFormat.conflictID(remote)
                var found = try await reader.read(Catalog.snapshotName(remote), in: folder!, limit: NoteLibrary.maxSnapshot)
                if found == nil { found = try await live(Catalog.snapshotName(remote), limit: NoteLibrary.maxSnapshot) }
                guard let (bytes, _) = found, DeltaFormat.hash(bytes) == remote else { throw BackupFormatError.hashMismatch }
                let image = try zipImage(bytes, id: pending.id, owner: store.host)
                let local = try zipImage(Data(contentsOf: store.file(pending.sha)), id: pending.id, owner: store.host)
                let removed = image.deleted.union(local.deleted)
                let prunedLocal = try result(DeltaMerge.withDeletions(local, removed, clock: local.manifest.clock))
                let localZip = try store.snapshot(store.image(prunedLocal)), localRef = try store.intern(localZip)
                if localRef.sha256 != pending.sha {
                    pending = LegacyPending(id: pending.id, sha: localRef.sha256, base: pending.base, generation: pending.generation, replacesContent: true)
                    try NoteFiles.atomic(JSONEncoder().encode(pending), to: path)
                }
                if !entries.contains(where: { $0.id == copyID }) {
                    var copy = try result(DeltaMerge.withDeletions(image, removed, clock: image.manifest.clock)); copy.id = copyID
                    var meta = try image.meta.fields; meta[WireKey("id")] = .string(copyID)
                    meta[WireKey("name")] = .string(String(decoding: Array(try image.meta["name"].text.utf16.prefix(488)), as: UTF16.self) + " (클라우드 사본)")
                    copy.files[copy.files.firstIndex(where: { $0.path.text == "notebook.json" })!].ref = try store.intern(DeltaJSON.object(meta).bytes)
                    let zip = try store.snapshot(store.image(copy)), ref = try store.intern(zip)
                    try await put(Catalog.snapshotName(ref.sha256), file: store.file(ref.sha256), exact: true)
                    push.append(try CatalogEntry(id: copyID, host: store.host, sha: ref.sha256))
                    try library.install(id: copyID, sha: ref.sha256, zip: zip, uploaded: Date())
                    changedIDs.insert(copyID)
                    try await reader.importInstalledConversation(copyID)
                }
            }
            try await put(Catalog.snapshotName(pending.sha), file: store.file(pending.sha), exact: true)
            push.append(try CatalogEntry(id: pending.id, host: store.host, sha: pending.sha))
            let host = try store.host, ids = Set(push.map(\.id))
            let next = entries.filter { !($0.host == host && ids.contains($0.id)) } + push
            let bytes = try Self.catalogBytes(next)
            try await refreshMode()
            guard folder!.delta == nil else { throw BackupFormatError.unsupportedCatalog }
            if try await control(Catalog.name, bytes: bytes, replacing: current?.1) {
                guard let file = try await destination.lookup(folder!.remote(Catalog.name)) else { throw RemoteError.notFound }
                let raw = try await destination.download(file, limit: SealedBackup.sealedSize(plain: Catalog.maxBytes))
                let plain = try folder!.sealed?.open(raw, remote: file.name, limit: Catalog.maxBytes) ?? raw
                let check = try Catalog.parse(plain)
                if push.allSatisfy({ p in check.contains { $0.id == p.id && $0.host == p.host && $0.sha == p.sha } }) { published = true; break }
            }
        }
        guard published else { throw SyncContention() }
        let size = Int64(try store.file(pending.sha).resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0)
        try library.acknowledge(id: pending.id, generation: pending.generation, sha: pending.sha, size: size)
        changedIDs.insert(pending.id)
        if let data = library.note(id: pending.id)?.attachment(TutorLogStore.name) {
            try NoteFiles.atomic(Data(DeltaFormat.hash(data).utf8), to: store.root.appending(path: pending.id + ".tutor"))
        }
        if pending.replacesContent == true {
            try library.install(id: pending.id, sha: pending.sha, zip: Data(contentsOf: store.file(pending.sha)), uploaded: Date())
            try await reader.importInstalledConversation(pending.id)
        }
        try NoteFiles.remove(path)
        try await pruneLegacy(obsolete)
    }
    private func pruneLegacy(_ hashes: Set<String>) async throws {
        guard !hashes.isEmpty, let removal = destination as? any RemoteRemoval else { return }
        try await refreshMode(); guard folder!.delta == nil else { return }
        guard let (bytes, _) = try await reader.read(Catalog.name, in: folder!, limit: Catalog.maxBytes) else { return }
        let referenced = Set(try Catalog.parse(bytes).map(\.sha))
        for hash in hashes.subtracting(referenced) {
            try await ReaderGate.checkpoint()
            if let file = folder!.file(Catalog.snapshotName(hash)) { _ = try? await removal.removeObject(file) }
        }
    }
    static func catalogBytes(_ entries: [CatalogEntry]) throws -> Data {
        guard entries.count <= Catalog.maxEntries else { throw BackupFormatError.tooManyEntries }
        let bytes = DeltaJSON.obj([("version", .number("1")), ("entries", .array(entries.map {
            .obj([("id", .string($0.id)), ("host", .string($0.host)), ("sha256", .string($0.sha))])
        }))]).bytes
        guard bytes.count <= Catalog.maxBytes else { throw BackupFormatError.tooManyEntries }; return bytes
    }
    func legacyDeletes() async throws {
        let tombs = try library.management().deleted.filter { !skipping.contains($0.key) }
        guard !tombs.isEmpty else { return }
        for attempt in 0..<6 {
            try await Self.pause(after: attempt)
            try await refreshMode(); guard folder!.delta == nil else { return }
            let current = try await live(Deletions.name, limit: Catalog.maxBytes)
            var rows: [DeltaJSON] = []
            if let current {
                _ = try Deletions.parse(current.0)
                rows = try DeltaJSON.parse(current.0, limit: Catalog.maxBytes)["deleted"].items.filter { try tombs[$0["id"].text] == nil }
            }
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            rows += tombs.sorted { $0.key < $1.key }.map { .obj([("id", .string($0.key)), ("sha256", .string($0.value)), ("at", .number(String(now)))]) }
            guard rows.count <= Deletions.maxRows else { throw BackupFormatError.tooManyEntries }
            let body = DeltaJSON.obj([("version", .number("1")), ("deleted", .array(rows))]).bytes
            if !(try await control(Deletions.name, bytes: body, replacing: current?.1)) { continue }
            try await refreshMode()
            let catalog = try await live(Catalog.name, limit: Catalog.maxBytes)
            let entries = try catalog.map { try Catalog.parse($0.0) } ?? []
            let own = try store.host
            var anchor: [String: Int] = [:]
            for (i, entry) in entries.enumerated() {
                if let sha = tombs[entry.id], entry.host == own || entry.sha == sha { anchor[entry.id] = i }
            }
            let kept = entries.enumerated().filter { i, entry in anchor[entry.id].map { i > $0 } ?? true }.map(\.element)
            if try await control(Catalog.name, bytes: Self.catalogBytes(kept), replacing: catalog?.1) {
                try NoteFiles.lock.withLock {
                    var state = try library.management()
                    for (id, sha) in tombs where state.deleted[id] == sha { state.deleted[id] = nil; state.clocks[id] = nil }
                    try library.saveManagement(state)
                }
                return
            }
        }
        throw SyncContention()
    }
}

public struct LegacyOversized: Error, Equatable, CustomStringConvertible, CodedError {
    public let names: [String]
    public var errorCode: ErrorCode { names.count > 3 ? .bak024 : .bak023 }
    public var errorArguments: [String] {
        let list = names.prefix(3).map { "'\($0)'" }.joined(separator: ", ")
        return names.count > 3 ? [list, String(names.count - 3)] : [list]
    }
    public var description: String { errorText() }
}

public struct SyncContention: Error, Equatable, CustomStringConvertible, CodedError {
    public var errorCode: ErrorCode { .bak025 }
    public var description: String { errorText() }
}
