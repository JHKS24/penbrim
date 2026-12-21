import Foundation
import CryptoKit

extension BackupReader {
    @discardableResult public func publishEdits(ids: Set<String>? = nil, reviewLibrary: Bool = true,
        skipping: Set<String> = [], additional: (@MainActor @Sendable (Set<String>, Date) -> Set<String>)? = nil,
        onFailures: (@MainActor @Sendable ([String: String]) -> Void)? = nil,
        onPublished: (@MainActor @Sendable (Set<String>) -> Void)? = nil) async throws -> Bool {
        guard let destination = source as? any RemoteDestination else { throw NoteEditError(.edt059) }
        return try await ReaderGate.run(scope: library.root.path, background: true) {
            let store = try await WriterStore(library: self.library, scope: destination.writerScope())
            let publisher = NotePublisher(reader: self, destination: destination, store: store, skipping: skipping)
            var failure: Error?
            do {
                try await ReaderGate.$publishing.withValue(true) {
                    try await publisher.run(ids: ids, reviewLibrary: reviewLibrary, additional: additional)
                }
            } catch { failure = error }
            let changed = await publisher.changedIDs
            if !changed.isEmpty { await onPublished?(changed) }
            let failures = await publisher.failures
            if !failures.isEmpty { await onFailures?(failures.mapValues(describe)) }
            if let failure { throw failure }
            if onFailures == nil, let first = failures.values.first { throw first }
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
    private var checkingFolder = false
    var generation = 1
    var changedIDs = Set<String>()
    var marked: Set<String> = []
    var markObjects: [String: [DeltaJSON]] = [:]
    var failures: [String: Error] = [:]
    var skipping: Set<String>
    init(reader: BackupReader, destination: any RemoteDestination, store: WriterStore, skipping: Set<String> = []) {
        self.skipping = skipping
        self.reader = reader; self.destination = destination; self.store = store; library = reader.library
    }
    func failed(_ id: String, _ error: Error) throws {
        if checkingFolder || error is CancellationError || error is ReaderGate.Yield || error is SyncContention ||
            (error as? RemoteError)?.stopsPass == true || (error as? DriveOnlyError) == .locked ||
            (error as? DriveOnlyError) == .encryptionRemoved || (error as? BackupFormatError) == .unsupportedCatalog {
            throw error
        }
        failures[id] = error
        skipping.insert(id)
    }
    func run(ids: Set<String>?, reviewLibrary: Bool, additional: (@MainActor @Sendable (Set<String>, Date) -> Set<String>)? = nil) async throws {
        try await resumeSwitch()
        try await refreshMode()
        try await negotiate()
        if folder?.delta == nil { try await refreshMode() }
        try await publishTrash()
        let migrate = reviewLibrary || ids == nil ? Set(library.allNotes().map(\.id)) : ids!
        for id in migrate.subtracting(skipping) {
            do { try await ChatConversations.migrateHistories(in: library, ids: [id]) }
            catch { try failed(id, error) }
        }
        if folder!.delta != nil {
            try await delta(ids: ids, reviewLibrary: reviewLibrary, additional: additional)
            if reviewLibrary && failures.isEmpty { try await collect() }
        } else {
            try await legacy(ids: ids)
            if let ids, let additional {
                let more = Set((await additional(changedIDs, Date())).subtracting(ids).subtracting(skipping).prefix(32))
                if !more.isEmpty { try await legacy(ids: more) }
            }
        }
        if reviewLibrary && failures.isEmpty { try store.trim(library: library) }
    }
    func refreshMode() async throws {
        checkingFolder = true
        try await loadMode()
        checkingFolder = false
    }
    private func loadMode() async throws {
        let fresh = try await reader.open()
        if fresh.state == .locked { throw DriveOnlyError.locked }
        if fresh.state == .encryptionRemoved { throw DriveOnlyError.encryptionRemoved }
        if let old = folder {
            guard old.remote("mode") == fresh.remote("mode") else { throw DriveOnlyError.locked }
            if old.delta != nil && fresh.delta == nil { throw BackupFormatError.unsupportedCatalog }
        }
        let gcName = "penlens-gc-v2.json"
        let previous = folder?.file(gcName)
        folder = fresh
        guard fresh.delta != nil else { return }
        if let previous, previous.version != nil, previous == fresh.file(gcName) { return }
        generation = 1; marked = []; markObjects = [:]
        if let (bytes, _) = try await reader.read(gcName, in: fresh, limit: 65536) {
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
                let objects = try record["objects"].items
                guard objects.count <= 10000 else { throw DeltaFormat.bad }
                markObjects[name] = objects
                for entry in objects { marked.insert(try entry["name"].text) }
            }
        }
    }
    func safe(_ ref: DeltaFormat.Ref, manifest: Bool = false) -> DeltaFormat.Ref {
        marked.contains(folder!.remote(ref.name)) ? WriterStore.reference(hash: ref.sha256, size: ref.size, generation: generation, manifest: manifest) : ref
    }
    func put(_ logical: String, file: URL, properties: [String: String] = [:], exact: Bool = false,
             recovering: Bool = false, recovered: RemoteFile? = nil) async throws {
        try await ReaderGate.checkpoint()
        let folder = folder!, remote = folder.remote(logical)
        let key = DeltaFormat.hash(Data(remote.utf8)), journal = store.outbox.appending(path: key + ".upload")
        let sealedFile = store.outbox.appending(path: key + ".sealed")
        let row = properties["plType"] == "row-v2"
        let retry = recovering || FileManager.default.fileExists(atPath: journal.path)
        let size = Int64(try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0)
        let wireSize = folder.sealed == nil ? size : SealedBackup.sealedSize(plain: size)
        var item = recovered ?? folder.file(logical)
        if !recovering && (retry || (exact && !row && item == nil)) { item = try await destination.lookup(remote) ?? item }
        var created = false
        if item == nil {
            var body = file
            if let seal = folder.sealed {
                body = sealedFile
                if !FileManager.default.fileExists(atPath: body.path) {
                    let temp = store.outbox.appending(path: ".seal-\(UUID().uuidString)")
                    defer { try? NoteFiles.remove(temp) }
                    try seal.seal(file: file, to: temp, remote: remote)
                    try FileManager.default.moveItem(at: temp, to: body)
                }
            }
            item = try await destination.putImmutable(name: remote, file: body, properties: properties, journal: journal)
            created = item != nil
            if item == nil { item = try await destination.lookup(remote) }
        }
        guard let item else { throw RemoteError.notFound }
        guard item.size == wireSize else { throw BackupFormatError.hashMismatch }
        if exact && !(row && created && !retry) {
            let raw = try await destination.download(item, limit: wireSize)
            let plain = try folder.sealed?.open(raw, remote: remote, limit: size) ?? raw
            guard plain == (try Data(contentsOf: file)) else { throw DeltaFormat.bad }
        }
        if row {
            let cache = try await reader.deltaCache(folder)
            try Data(contentsOf: file).write(to: cache.appending(path: BackupReader.rowCacheName(item)), options: .atomic)
        }
        try NoteFiles.remove(journal)
        try NoteFiles.remove(sealedFile)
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
            guard try store.intern(source, generation: generation).sha256 == entry.ref.sha256 else { throw BackupFormatError.hashMismatch }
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
    struct Publication {
        let row: DeltaFormat.Row
        let manifest: DeltaFormat.Manifest?
        let captured: Int64?
        let path: URL
        var recovering = false
        var recovered: RemoteFile?
    }
    func prepare(_ input: DeltaFormat.Manifest?, id: String, clock: DeltaClock, seq: Int64,
                 captured: Int64? = nil, recoveredInto: String? = nil) throws -> Publication {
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
        return Publication(row: row, manifest: m, captured: captured, path: path)
    }
    func publish(_ input: DeltaFormat.Manifest?, id: String, clock: DeltaClock, seq: Int64, captured: Int64? = nil, recoveredInto: String? = nil) async throws -> DeltaFormat.Row {
        let job = try prepare(input, id: id, clock: clock, seq: seq, captured: captured, recoveredInto: recoveredInto)
        guard let row = try await send([job]).first else { throw failures[id] ?? DeltaFormat.bad }
        return row
    }

    private struct Upload {
        let name: String
        let file: URL
        let size: Int64
        let properties: [String: String]
        var ids: Set<String>
        var recovering = false
        var recovered: RemoteFile?
    }
    private func transfer(_ files: [Upload], rows: Bool = false) async throws {
        var index = 0
        while index < files.count {
            if !rows { try await ReaderGate.checkpoint() }
            var wave: [Upload] = []
            while index < files.count && wave.count < 4 {
                let file = files[index]
                if file.size > 4 << 20 && !wave.isEmpty { break }
                index += 1
                if file.ids.isSubset(of: skipping) { continue }
                wave.append(file)
                if file.size > 4 << 20 { break }
            }
            let parallel = rows || wave.count > 1
            try await withThrowingTaskGroup(of: Void.self) { group in
                for file in wave {
                    group.addTask {
                        try await ReaderGate.$parallelTransfer.withValue(parallel) {
                            do {
                                try await self.put(file.name, file: file.file, properties: file.properties,
                                                   exact: rows, recovering: file.recovering, recovered: file.recovered)
                            } catch {
                                for id in file.ids { try await self.failed(id, error) }
                            }
                        }
                    }
                }
                while try await group.next() != nil {}
            }
        }
    }

    @discardableResult private func send(_ jobs: [Publication]) async throws -> [DeltaFormat.Row] {
        func needsNewReferences(_ job: Publication) -> Bool {
            guard let m = job.manifest, let ref = job.row.manifest else { return false }
            return safe(ref, manifest: true) != ref || m.files.contains { safe($0.ref) != $0.ref }
        }
        var chunks: [String: Upload] = [:], manifests: [Upload] = []
        var stale: [Publication] = []
        for job in jobs {
            if job.recovered != nil { continue }
            if needsNewReferences(job) { stale.append(job); continue }
            guard let m = job.manifest, let ref = job.row.manifest else { continue }
            do {
                for f in m.files {
                    let r = f.ref
                    if let existing = folder!.file(r.name) {
                        guard existing.size == (folder!.sealed == nil ? r.size : SealedBackup.sealedSize(plain: r.size)) else { throw BackupFormatError.hashMismatch }
                        continue
                    }
                    chunks[r.name, default: Upload(name: r.name, file: store.file(r.sha256), size: r.size,
                        properties: ["plType":"chunk-v2", "plGen":String(r.name.split(separator: "-")[3].dropFirst())], ids: [])].ids.insert(job.row.id)
                }
                if job.recovering { _ = try store.intern(m.bytes) }
                manifests.append(Upload(name: ref.name, file: store.file(ref.sha256), size: ref.size,
                    properties: ["plType":"manifest-v2", "plGen":String(ref.name.split(separator: "-")[3].dropFirst())], ids: [job.row.id]))
            } catch { try failed(job.row.id, error) }
        }
        try await transfer(Array(chunks.values))
        try await transfer(manifests)
        try await ReaderGate.checkpoint()
        try await refreshMode()
        var rows: [Upload] = [], ready: [Publication] = []
        for job in jobs where !skipping.contains(job.row.id) && !stale.contains(where: { $0.row.id == job.row.id }) {
            let row = job.row
            if job.recovered == nil && needsNewReferences(job) {
                stale.append(job); continue
            }
            do {
                let body = try store.intern(row.bytes)
                let group = DeltaFormat.hash(Data((row.id + "\0" + row.host).utf8))
                let marker = folder!.sealed.map { HMAC<SHA256>.authenticationCode(for: Data(("penlens row group v2:" + group).utf8), using: $0.nameKey).hex } ?? group
                rows.append(Upload(name: row.name, file: store.file(body.sha256), size: body.size,
                    properties: ["plType":"row-v2", "plGroup":marker, "plSeq":String(row.seq)], ids: [row.id],
                    recovering: job.recovering, recovered: job.recovered))
                ready.append(job)
            } catch { try failed(row.id, error) }
        }
        try await transfer(rows, rows: true)
        var sent: [DeltaFormat.Row] = []
        for job in ready where !skipping.contains(job.row.id) {
            let row = job.row
            do {
                if let captured = job.captured, let m = job.manifest {
                    let sha = DeltaFormat.hash(m.bytes + Data(row.name.utf8))
                    try library.acknowledge(id: row.id, generation: captured, sha: sha, manifest: m, heads: [row.name], size: m.files.reduce(0) { $0 + $1.ref.size })
                    changedIDs.insert(row.id)
                }
                if row.deleted {
                    try NoteFiles.lock.withLock {
                        var state = try library.management(); state.deleted[row.id] = nil; state.clocks[row.id] = nil; try library.saveManagement(state)
                    }
                }
                try NoteFiles.remove(job.path)
                sent.append(row)
            } catch { try failed(row.id, error) }
        }
        for job in stale {
            do {
                let seq = try store.allocate()
                var next = job.manifest!; next.clock[try store.host] = seq
                let replacement = try prepare(next, id: job.row.id, clock: next.clock, seq: seq, captured: job.captured)
                try NoteFiles.remove(job.path)
                sent += try await send([replacement])
            } catch { try failed(job.row.id, error) }
        }
        return sent
    }
    func editedNotes(_ ids: Set<String>?) -> [LocalNote] {
        (ids.map { $0.compactMap(library.note(id:)) } ?? library.allNotes()).filter { note in
            if skipping.contains(note.id) { return false }
            if note.edited { return true }
            guard let data = note.attachment(TutorLogStore.name) else { return false }
            let hash = DeltaFormat.hash(data)
            if folder?.delta != nil { return library.deltaManifest(id: note.id)?.byPath[WireKey("attach/" + TutorLogStore.name)]?.sha256 != hash }
            let stamp = store.root.appending(path: note.id + ".tutor")
            return (try? String(contentsOf: stamp, encoding: .utf8)) != hash
        }
    }

    func delta(ids: Set<String>?, reviewLibrary: Bool, additional: (@MainActor @Sendable (Set<String>, Date) -> Set<String>)?) async throws {
        let paths = try FileManager.default.contentsOfDirectory(at: store.outbox, includingPropertiesForKeys: nil)
        let pending = try paths.filter { $0.pathExtension == "pending" }.map { path in
            let item = try JSONDecoder().decode(Pending.self, from: Data(contentsOf: path))
            return (try DeltaFormat.row(item.row), item, path)
        }
        for (row, item, path) in pending.sorted(by: { $0.0.seq < $1.0.seq }) where !skipping.contains(row.id) {
            do {
                let existing = try await destination.lookup(folder!.remote(row.name)) ?? folder!.file(row.name)
                let job = try Publication(row: row, manifest: item.manifest.map(DeltaFormat.manifest),
                                          captured: item.generation, path: path, recovering: true, recovered: existing)
                try await send([job])
            } catch { try failed(row.id, error) }
        }
        if !pending.isEmpty { try await refreshMode() }
        var selected = ids
        var extras = 32
        if let additional, let ids {
            let more = Set((await additional([], Date())).subtracting(ids).subtracting(skipping).prefix(extras))
            selected?.formUnion(more)
            extras -= more.count
        }
        if !reviewLibrary, selected?.isEmpty == true, changedIDs.isEmpty { return }
        var rows = try await reader.deltaRows(folder!)
        try store.detectClone(rows)
        let lastV1 = try await reader.deltaLegacyLatest(folder!, format: folder!.delta!)
        func loadLegacy(for notes: [LocalNote], rows: [DeltaFormat.Row]) async throws -> [String: DeltaMerge.Image] {
            let requested = Set(notes.map(\.id))
            if requested.isEmpty && !reviewLibrary { return [:] }
            var result: [String: DeltaMerge.Image] = [:]
            for (id, hash) in lastV1 where !skipping.contains(id) && (requested.isEmpty || requested.contains(id)) {
                do {
                    result[id] = try await reader.deltaLegacy(folder!, format: folder!.delta!, rows: rows,
                                                              force: requested, latest: [id: hash])[id]
                } catch { try failed(id, error) }
            }
            return result
        }
        var queue = editedNotes(selected)
        var legacy = try await loadLegacy(for: queue, rows: rows)
        var scheduled = selected ?? []
        repeat {
            let started = Date()
            var jobs: [Publication] = []
            var newerV1: [String: DeltaMerge.Image] = [:]
            let wave = Array(queue.prefix(4))
            queue.removeFirst(wave.count)
            for note in wave where !skipping.contains(note.id) {
                try await ReaderGate.checkpoint()
                do {
                    if library.deltaManifest(id: note.id) == nil, library.meta(id: note.id)?["new"] as? Bool != true,
                       let image = legacy[note.id], let sha = lastV1[note.id],
                       sha != (try LocalEdits.read(in: note.directory)?.base ?? note.sha) {
                        newerV1[note.id] = image
                    }
                    let before = try await base(note)
                    let captured = try store.capture(note.id, library: library, previous: before?.manifest, generation: generation)
                    if before == nil && library.meta(id: note.id)?["new"] as? Bool != true { try store.separateUnbasedBranch(owner: folder!.delta!.owner) }
                    let seq = try store.allocate(), h = try store.host
                    var clock = before?.manifest.clock ?? [:]; clock[h] = seq
                    let m = try DeltaMerge.version(before: before, current: captured.image, clock: clock, host: h, seq: seq)
                    jobs.append(try prepare(m, id: note.id, clock: clock, seq: seq, captured: captured.generation))
                } catch is WriterStore.CaptureChanged { continue }
                catch { try failed(note.id, error) }
            }
            let sent = jobs.isEmpty ? [] : try await send(jobs)
            for row in sent {
                legacy[row.id] = nil
                guard let image = newerV1[row.id] else { continue }
                do {
                    let branch = try await fetch(image.manifest)
                    let hash = image.manifest.originalHash.isEmpty ? DeltaFormat.hash(image.manifest.bytes) : image.manifest.originalHash
                    try await publishCopy(of: branch, sha: hash, removed: [], observed: image.manifest.clock, rows: &rows)
                } catch { try failed(row.id, error) }
            }
            if let additional, selected != nil {
                let finished = Set(sent.map(\.id))
                scheduled.subtract(finished)
                let more = Set((await additional(finished, started)).subtracting(scheduled).subtracting(skipping).prefix(extras))
                extras -= more.count
                scheduled.formUnion(more)
                selected?.formUnion(more)
                if !more.isEmpty {
                    let added = editedNotes(more)
                    if !added.isEmpty { legacy.merge(try await loadLegacy(for: added, rows: rows)) { _, new in new } }
                    queue.insert(contentsOf: added, at: 0)
                }
            }
        } while !queue.isEmpty
        let state = try library.management()
        for id in state.deleted.keys.sorted() where !skipping.contains(id) && (selected == nil || selected!.contains(id)) {
            do {
                let seq = try store.allocate(), h = try store.host
                var clock = state.clocks[id] ?? [:]; clock[h] = seq
                _ = try await publish(nil, id: id, clock: clock, seq: seq)
                legacy[id] = nil
            } catch { try failed(id, error) }
        }
        try await refreshMode(); rows = try await reader.deltaRows(folder!)
        for row in rows { legacy[row.id] = nil }
        var recovered: [DeltaFormat.Row] = []
        var candidates = Set(rows.map(\.id)).union(legacy.keys)
        if !reviewLibrary, let selected { candidates.formIntersection(selected.union(changedIDs)) }
        for id in candidates.subtracting(skipping).sorted() {
            do {
                try await ReaderGate.checkpoint()
                if library.note(id: id)?.edited == true { continue }
                let all = rows.filter { $0.id == id }, heads = all.filter { a in !all.contains { DeltaFormat.before(a.clock, $0.clock) } }
                if heads.count == 1, !heads[0].deleted, library.deltaHeads(id: id) == heads.map(\.name) { continue }
                if library.hasNewerDelta(id: id, than: heads) { continue }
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
            } catch { try failed(id, error) }
        }
        for row in recovered {
            do { if try await reader.receiveCopyDeletion(row, rows: rows) { changedIDs.insert(row.id) } }
            catch { try failed(row.id, error) }
        }
        if reviewLibrary && failures.isEmpty { try await recoverCopies() }
    }
}
