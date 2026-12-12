import Foundation
import CryptoKit

extension BackupReader {
    @discardableResult public func publishEdits(ids: Set<String>? = nil, reviewLibrary: Bool = true,
        onPublished: (@MainActor @Sendable (Set<String>) -> Void)? = nil) async throws -> Bool {
        guard let destination = source as? any RemoteDestination else { throw NoteEditError("이 연결에서는 노트를 올릴 수 없어요.") }
        return try await ReaderGate.run(scope: library.root.path, background: true) {
            let store = try await WriterStore(library: self.library, scope: destination.writerScope())
            let publisher = NotePublisher(reader: self, destination: destination, store: store)
            var failure: Error?
            do { try await publisher.run(ids: ids, reviewLibrary: reviewLibrary) } catch { failure = error }
            let changed = await publisher.changedIDs
            if !changed.isEmpty { await onPublished?(changed) }
            if let failure { throw failure }
            return !changed.isEmpty
        }
    }
}

actor NotePublisher {
    let reader: BackupReader
    let destination: any RemoteDestination
    let store: WriterStore
    let library: NoteLibrary
    var folder: BackupReader.Folder?
    var generation = 1
    var changedIDs = Set<String>()
    var marked: Set<String> = []
    init(reader: BackupReader, destination: any RemoteDestination, store: WriterStore) {
        self.reader = reader; self.destination = destination; self.store = store; library = reader.library
    }
    func run(ids: Set<String>?, reviewLibrary: Bool) async throws {
        try await resumeSwitch()
        try await refreshMode()
        try await negotiate()
        try await refreshMode()
        var migrationIssue: Error?
        do { try await ChatConversations.migrateHistories(in: library, ids: reviewLibrary ? nil : ids) } catch { migrationIssue = error }
        if folder!.delta != nil {
            try await delta(ids: ids, reviewLibrary: reviewLibrary)
            if reviewLibrary { try await collect() }
        } else {
            try await legacy(ids: ids)
        }
        if reviewLibrary { try store.trim(library: library) }
        if let migrationIssue { throw migrationIssue }
    }
    func refreshMode() async throws {
        let fresh = try await reader.open()
        if fresh.state == .locked { throw DriveOnlyError.locked }
        if fresh.state == .encryptionRemoved { throw DriveOnlyError.encryptionRemoved }
        if let old = folder {
            guard old.remote("mode") == fresh.remote("mode") else { throw DriveOnlyError.locked }
            if old.delta != nil && fresh.delta == nil { throw BackupFormatError.unsupportedCatalog }
        }
        folder = fresh
        guard fresh.delta != nil else { return }
        generation = 1; marked = []
        if let (bytes, _) = try await reader.read("penlens-gc-v2.json", in: fresh, limit: 65536) {
            let gc = try DeltaJSON.parse(bytes, limit: 65536)
            guard try gc["version"].integer == 2 else { throw DeltaFormat.bad }
            generation = Int(try gc["generation"].integer)
            guard (1...Int(Int32.max)).contains(generation) else { throw DeltaFormat.bad }
            for mark in try gc["marks"].items {
                let name = try mark["name"].text, sha = try mark["sha256"].text, size = try mark["size"].integer
                guard name == "penlens-gc-mark-v2-\(sha).json", (0...4 << 20).contains(size),
                      let (raw, _) = try await reader.read(name, in: fresh, limit: size), raw.count == size, DeltaFormat.hash(raw) == sha else { throw DeltaFormat.bad }
                let record = try DeltaJSON.parse(raw, limit: 4 << 20)
                guard try record["version"].integer == 2, try record["generation"].integer < generation else { throw DeltaFormat.bad }
                for entry in try record["objects"].items { marked.insert(try entry["name"].text) }
            }
        }
    }
    func safe(_ ref: DeltaFormat.Ref, manifest: Bool = false) -> DeltaFormat.Ref {
        marked.contains(folder!.remote(ref.name)) ? WriterStore.reference(hash: ref.sha256, size: ref.size, generation: generation, manifest: manifest) : ref
    }
    func put(_ logical: String, file: URL, properties: [String: String] = [:], exact: Bool = false) async throws {
        try await ReaderGate.checkpoint()
        let remote = folder!.remote(logical)
        let key = DeltaFormat.hash(Data(remote.utf8)), journal = store.outbox.appending(path: key + ".upload")
        let sealedFile = store.outbox.appending(path: key + ".sealed")
        var confirmed = false
        defer { if confirmed { try? NoteFiles.remove(journal); try? NoteFiles.remove(sealedFile) } }
        if let existing = try await destination.lookup(remote) {
            let size = Int64(try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0)
            guard existing.size == (folder!.sealed == nil ? size : SealedBackup.sealedSize(plain: size)) else { throw BackupFormatError.hashMismatch }
            if exact {
                let raw = try await destination.download(existing, limit: SealedBackup.sealedSize(plain: size))
                let plain = try folder!.sealed?.open(raw, remote: remote, limit: size) ?? raw
                guard plain == (try Data(contentsOf: file)) else { throw DeltaFormat.bad }
            }
            confirmed = true; return
        }
        var body = file
        if let seal = folder!.sealed {
            body = store.outbox.appending(path: key + ".sealed")
            if !FileManager.default.fileExists(atPath: body.path) {
                let temp = store.outbox.appending(path: ".seal-\(UUID().uuidString)")
                defer { try? NoteFiles.remove(temp) }
                try seal.seal(file: file, to: temp, remote: remote)
                try FileManager.default.moveItem(at: temp, to: body)
            }
        }
        try await destination.putImmutable(name: remote, file: body, properties: properties, journal: journal)
        if exact {
            guard let existing = try await destination.lookup(remote) else { throw RemoteError.notFound }
            let bytes = try Data(contentsOf: file)
            let raw = try await destination.download(existing, limit: SealedBackup.sealedSize(plain: Int64(bytes.count)))
            guard try folder!.sealed?.open(raw, remote: remote, limit: Int64(bytes.count)) ?? raw == bytes else { throw DeltaFormat.bad }
        }
        confirmed = true
    }
    func live(_ logical: String, limit: Int64) async throws -> (Data, RemoteFile)? {
        let current = folder!, name = current.remote(logical)
        let file = try await destination.lookup(name)
        let fresh = BackupReader.Folder(files: current.files.filter { $0.name != name } + (file.map { [$0] } ?? []),
                                        sealed: current.sealed, state: current.state, delta: current.delta,
                                        newest: current.newest, erased: current.erased)
        return try await reader.read(logical, in: fresh, limit: limit)
    }
    static func pause(after attempt: Int) async throws {
        guard attempt > 0 else { return }
        try await Task.sleep(for: .milliseconds(Int.random(in: 250...500) << min(attempt, 4)))
    }
    func control(_ logical: String, bytes: Data, replacing: RemoteFile?) async throws -> Bool {
        let name = folder!.remote(logical), data = try folder!.sealed?.sealTranscript(bytes, remote: name) ?? bytes
        return try await destination.putControl(name: name, data: data, replacing: replacing)
    }
    func fetch(_ manifest: DeltaFormat.Manifest) async throws -> DeltaMerge.Image {
        for entry in manifest.files where !FileManager.default.fileExists(atPath: store.file(entry.ref.sha256).path) {
            let source = try await reader.deltaFile(entry.ref, folder: folder!)
            _ = try store.intern(source)
        }
        return try store.image(manifest)
    }
    func result(_ value: DeltaMerge.Result) throws -> DeltaFormat.Manifest {
        var m = value.manifest
        for (path, bytes) in value.bytes {
            let ref = try store.intern(bytes, generation: generation)
            if let at = m.files.firstIndex(where: { $0.path == path }) { m.files[at].ref = ref }
            else { m.files.append(.init(path: path, ref: ref)) }
        }
        m.files.sort { $0.path < $1.path }; return m
    }
    func install(_ m: DeltaFormat.Manifest, heads: [String], uploaded: Date?) async throws {
        try library.installDelta(m, files: Dictionary(uniqueKeysWithValues: m.files.map { ($0.path, store.file($0.ref.sha256)) }), heads: heads, uploaded: uploaded)
        changedIDs.insert(m.id)
        try await reader.importInstalledConversation(m.id)
    }
    func installPublished(_ row: DeltaFormat.Row) async throws {
        guard let ref = row.manifest else { throw DeltaFormat.bad }
        try await install(DeltaFormat.manifest(Data(contentsOf: store.file(ref.sha256))), heads: [row.name], uploaded: Date())
    }
    func zipImage(_ bytes: Data, id: String, owner: String) throws -> DeltaMerge.Image {
        let zip = try StoredZip(bytes)
        var files: [DeltaFormat.FileRef] = []
        for entry in zip.entries {
            guard DeltaFormat.safePath(entry.name) else { throw DeltaFormat.bad }
            files.append(.init(path: WireKey(entry.name), ref: try store.intern(zip.read(entry), generation: generation)))
        }
        guard let ref = files.first(where: { $0.path.text == "notebook.json" })?.ref else { throw DeltaFormat.bad }
        let book = try NotebookInfo(Data(contentsOf: store.file(ref.sha256)), id: id), clock = [owner: Int64(1)]
        var m = DeltaFormat.Manifest(id: id, clock: clock, files: files.sorted { $0.path < $1.path }, slots: (0..<book.pages).map { .init(slot: $0, birth: DeltaFormat.birth(id, $0), v: clock) }, revisions: [:])
        let image = try store.image(m)
        m.revisions = try DeltaMerge.groups(image, initial: clock).filter { !$0.key.text.hasPrefix("slot/") }.mapValues { _ in clock }
        return try store.image(m)
    }
    func base(_ note: LocalNote) async throws -> DeltaMerge.Image? {
        if let m = library.deltaManifest(id: note.id) { return try await fetch(m) }
        if library.meta(id: note.id)?["new"] as? Bool == true { return nil }
        let sha = try LocalEdits.read(in: note.directory)?.base ?? note.sha
        if let (bytes, _) = try await reader.read(Catalog.snapshotName(sha), in: folder!, limit: NoteLibrary.maxSnapshot) {
            guard DeltaFormat.hash(bytes) == sha else { throw BackupFormatError.hashMismatch }
            return try zipImage(bytes, id: note.id, owner: folder!.delta?.owner ?? store.host)
        }
        return nil
    }

    func publishCopy(of branch: DeltaMerge.Image, sha: String, removed: Set<String>, observed: DeltaClock, rows: inout [DeltaFormat.Row]) async throws {
        let copyID = DeltaFormat.conflictID(sha)
        guard !rows.contains(where: { $0.id == copyID }) else { return }
        var copy = try result(DeltaMerge.withDeletions(branch, removed, clock: observed))
        copy.id = copyID
        var meta = try branch.meta.fields
        meta[WireKey("id")] = .string(copyID)
        meta[WireKey("name")] = .string(String(String(decoding: Array(try branch.meta["name"].text.utf16.prefix(488)), as: UTF16.self)) + " (클라우드 사본)")
        let ref = try store.intern(DeltaJSON.object(meta).bytes, generation: generation)
        guard let at = copy.files.firstIndex(where: { $0.path.text == "notebook.json" }) else { throw DeltaFormat.bad }
        copy.files[at].ref = ref
        let seq = try store.allocate(), h = try store.host
        copy.clock = observed; copy.clock[h] = seq; copy.revisions[WireKey("meta/name")] = copy.clock
        let row = try await publish(copy, id: copyID, clock: copy.clock, seq: seq)
        try await installPublished(row); rows.append(row)
    }

    struct Pending: Codable {
        let row: Data
        let manifest: Data?
        let generation: Int64?
    }
    func publish(_ input: DeltaFormat.Manifest?, id: String, clock: DeltaClock, seq: Int64, captured: Int64? = nil, recoveredInto: String? = nil) async throws -> DeltaFormat.Row {
        try await refreshMode()
        guard folder!.delta != nil else { throw BackupFormatError.unsupportedCatalog }
        var m = input
        if m != nil { m!.files = m!.files.map { .init(path: $0.path, ref: safe($0.ref)) } }
        let ref = try m.map { try store.intern($0.bytes, generation: generation, manifest: true) }
        let row = try DeltaFormat.Row(id: id, host: store.host, seq: seq, clock: clock, deleted: m == nil, manifest: ref, recoveredInto: recoveredInto)
        _ = try DeltaFormat.row(row.bytes)
        if let m { _ = try DeltaFormat.manifest(m.bytes) }
        let pending = Pending(row: row.bytes, manifest: m?.bytes, generation: captured)
        let path = store.outbox.appending(path: row.name + ".pending")
        try NoteFiles.atomic(JSONEncoder().encode(pending), to: path)
        return try await send(pending, path: path)
    }
    func send(_ pending: Pending, path: URL) async throws -> DeltaFormat.Row {
        let row = try DeltaFormat.row(pending.row)
        let manifest = try pending.manifest.map(DeltaFormat.manifest)
        try await refreshMode()
        guard folder!.delta != nil else { throw BackupFormatError.unsupportedCatalog }
        if let m = manifest, (m.files.contains { safe($0.ref) != $0.ref } || row.manifest.map { safe($0, manifest: true) != $0 } == true) {
            let seq = try store.allocate(), h = try store.host
            var next = m; next.clock[h] = seq
            let replacement = try await publish(next, id: row.id, clock: next.clock, seq: seq, captured: pending.generation)
            try NoteFiles.remove(path); return replacement
        }
        if let m = manifest {
            var seen = Set<String>()
            for f in m.files where seen.insert(f.ref.name).inserted {
                try await put(f.ref.name, file: store.file(f.ref.sha256), properties: ["plType":"chunk-v2", "plGen": f.ref.name.split(separator: "-")[3].dropFirst().description])
            }
            let ref = row.manifest!
            _ = try store.intern(m.bytes)
            try await put(ref.name, file: store.file(ref.sha256), properties: ["plType":"manifest-v2", "plGen": ref.name.split(separator: "-")[3].dropFirst().description])
        }
        try await refreshMode()
        if let m = manifest, m.files.contains(where: { safe($0.ref) != $0.ref }) || row.manifest.map({ safe($0, manifest: true) != $0 }) == true {
            return try await send(pending, path: path)
        }
        let body = try store.intern(pending.row)
        let group = DeltaFormat.hash(Data((row.id + "\0" + row.host).utf8))
        let marker = folder!.sealed.map { HMAC<SHA256>.authenticationCode(for: Data(("penlens row group v2:" + group).utf8), using: $0.nameKey).hex } ?? group
        let properties = ["plType":"row-v2", "plGroup": marker, "plSeq":String(row.seq)]
        try await put(row.name, file: store.file(body.sha256), properties: properties, exact: true)
        if let captured = pending.generation, let m = manifest {
            let sha = DeltaFormat.hash(m.bytes + Data(row.name.utf8))
            try library.acknowledge(id: row.id, generation: captured, sha: sha, manifest: m, heads: [row.name], size: m.files.reduce(0) { $0 + $1.ref.size })
            changedIDs.insert(row.id)
        }
        if row.deleted {
            try NoteFiles.lock.withLock {
                var state = try library.management(); state.deleted[row.id] = nil; state.clocks[row.id] = nil; try library.saveManagement(state)
            }
        }
        try NoteFiles.remove(path)
        return row
    }
    func editedNotes(_ ids: Set<String>?) -> [LocalNote] {
        (ids.map { $0.compactMap(library.note(id:)) } ?? library.allNotes()).filter { note in
            if note.edited { return true }
            guard let data = note.attachment(TutorLogStore.name) else { return false }
            let hash = DeltaFormat.hash(data)
            if folder?.delta != nil { return library.deltaManifest(id: note.id)?.byPath[WireKey("attach/" + TutorLogStore.name)]?.sha256 != hash }
            let stamp = store.root.appending(path: note.id + ".tutor")
            return (try? String(contentsOf: stamp, encoding: .utf8)) != hash
        }
    }

    func delta(ids: Set<String>?, reviewLibrary: Bool) async throws {
        let pending = try FileManager.default.contentsOfDirectory(at: store.outbox, includingPropertiesForKeys: nil).filter({ $0.pathExtension == "pending" }).map { path in
            (path, try JSONDecoder().decode(Pending.self, from: Data(contentsOf: path)))
        }
        for (path, item) in try pending.sorted(by: { try DeltaFormat.row($0.1.row).seq < DeltaFormat.row($1.1.row).seq }) {
            _ = try await send(item, path: path)
        }
        if !reviewLibrary, ids?.isEmpty == true, changedIDs.isEmpty { return }
        try await refreshMode()
        var rows = try await reader.deltaRows(folder!)
        let edited = editedNotes(ids)
        let requested = Set(edited.map(\.id))
        var legacy = !reviewLibrary && requested.isEmpty ? [:] :
            try await reader.deltaLegacy(folder!, format: folder!.delta!, rows: rows, force: requested)
        try store.detectClone(rows)
        let lastV1 = legacy.isEmpty ? [:] : try await reader.deltaLegacyLatest(folder!, format: folder!.delta!)
        for note in edited {
            try await ReaderGate.checkpoint()
            var newerV1: DeltaMerge.Image?
            if library.deltaManifest(id: note.id) == nil, library.meta(id: note.id)?["new"] as? Bool != true,
               let image = legacy[note.id], let sha = lastV1[note.id], sha != (try LocalEdits.read(in: note.directory)?.base ?? note.sha) {
                newerV1 = image
            }
            let before = try await base(note)
            let captured: WriterStore.Capture
            do { captured = try store.capture(note.id, library: library, previous: before?.manifest, generation: generation) }
            catch is WriterStore.CaptureChanged { continue }
            if before == nil && library.meta(id: note.id)?["new"] as? Bool != true { try store.separateUnbasedBranch(owner: folder!.delta!.owner) }
            let seq = try store.allocate(), h = try store.host
            var clock = before?.manifest.clock ?? [:]; clock[h] = seq
            let m = try DeltaMerge.version(before: before, current: captured.image, clock: clock, host: h, seq: seq)
            _ = try await publish(m, id: note.id, clock: clock, seq: seq, captured: captured.generation)
            if let newerV1 {
                for file in newerV1.manifest.files where !FileManager.default.fileExists(atPath: store.file(file.ref.sha256).path) {
                    guard try store.intern(await reader.deltaFile(file.ref, folder: folder!), generation: generation).sha256 == file.ref.sha256
                    else { throw BackupFormatError.hashMismatch }
                }
                let sha = newerV1.manifest.originalHash.isEmpty ? DeltaFormat.hash(newerV1.manifest.bytes) : newerV1.manifest.originalHash
                try await publishCopy(of: newerV1, sha: sha, removed: [], observed: newerV1.manifest.clock, rows: &rows)
            }
        }
        let state = try library.management()
        for id in state.deleted.keys.sorted() where ids == nil || ids!.contains(id) {
            let seq = try store.allocate(), h = try store.host
            var clock = state.clocks[id] ?? [:]; clock[h] = seq
            _ = try await publish(nil, id: id, clock: clock, seq: seq)
        }
        try await refreshMode(); rows = try await reader.deltaRows(folder!)
        var recovered: [DeltaFormat.Row] = []
        legacy = legacy.filter { id, _ in !rows.contains { $0.id == id } }
        var candidates = Set(rows.map(\.id)).union(legacy.keys)
        if !reviewLibrary, let ids { candidates.formIntersection(ids.union(changedIDs)) }
        for id in candidates.sorted() {
            try await ReaderGate.checkpoint()
            if library.note(id: id)?.edited == true { continue }
            let all = rows.filter { $0.id == id }, heads = all.filter { a in !all.contains { DeltaFormat.before(a.clock, $0.clock) } }
            if heads.count == 1, !heads[0].deleted, library.deltaHeads(id: id) == heads.map(\.name) { continue }
            var live = heads.filter { !$0.deleted }.sorted { ($0.host, $0.manifest!.sha256) < ($1.host, $1.manifest!.sha256) }
            var images: [DeltaMerge.Image] = []
            var clocks = Set<Data>()
            live = live.filter { clocks.insert(DeltaFormat.clockJSON($0.clock).bytes).inserted }
            for row in live {
                let m = try DeltaFormat.manifest(await reader.deltaData(row.manifest!, folder: folder!))
                guard m.clock == row.clock, m.id == id else { throw DeltaFormat.bad }
                images.append(try await fetch(m))
            }
            if let old = legacy[id], !heads.contains(where: { DeltaFormat.covers($0.clock, old.manifest.clock) }) { images.append(try await fetch(old.manifest)) }
            if images.isEmpty {
                if let recovery = heads.first(where: { $0.recoveredInto != nil }) { recovered.append(recovery) }
                else if !heads.isEmpty, library.note(id:id) != nil, try library.receiveDeletion(id:id) { changedIDs.insert(id) }
                continue
            }
            if images.count == 1 && heads.count == 1 {
                let keys = heads.map(\.name).sorted()
                if library.deltaHeads(id: id) != keys { try await install(images[0].manifest, heads: keys, uploaded: reader.deltaUploaded(heads, folder: folder!)) }
                continue
            }
            let observed = try DeltaFormat.join(heads.map(\.clock) + images.map { $0.manifest.clock })
            var combined: DeltaFormat.Manifest
            if let merged = try DeltaMerge.merge(images) { combined = try result(merged) }
            else {
                images.sort { a, b in
                    let ah = heads.first(where: { $0.clock == a.manifest.clock })?.host ?? folder!.delta!.owner
                    let bh = heads.first(where: { $0.clock == b.manifest.clock })?.host ?? folder!.delta!.owner
                    let ash = a.manifest.originalHash.isEmpty ? DeltaFormat.hash(a.manifest.bytes) : a.manifest.originalHash
                    let bsh = b.manifest.originalHash.isEmpty ? DeltaFormat.hash(b.manifest.bytes) : b.manifest.originalHash
                    return (ah, ash) < (bh, bsh)
                }
                let removed = Set(images.flatMap(\.deleted))
                combined = try result(DeltaMerge.withDeletions(images[0], removed, clock: observed))
                for branch in images.dropFirst() {
                    let sha = branch.manifest.originalHash.isEmpty ? DeltaFormat.hash(branch.manifest.bytes) : branch.manifest.originalHash
                    try await publishCopy(of: branch, sha: sha, removed: removed, observed: observed, rows: &rows)
                }
                combined.slots = try combined.slots.map { slot in
                    .init(slot: slot.slot, birth: slot.birth, v: try DeltaFormat.join(images.compactMap { $0.manifest.slots.first(where: { $0.slot == slot.slot })?.v }))
                }
                for key in Set(images.flatMap { $0.manifest.revisions.keys }) { combined.revisions[key] = try DeltaFormat.join(images.compactMap { $0.manifest.revisions[key] }) }
            }
            let seq = try store.allocate(), h = try store.host
            combined.clock = observed; combined.clock[h] = seq
            let row = try await publish(combined, id: id, clock: combined.clock, seq: seq)
            try await installPublished(row)
        }
        for row in recovered where try await reader.receiveCopyDeletion(row, rows: rows) { changedIDs.insert(row.id) }
        if reviewLibrary { try await recoverCopies() }
    }
}
