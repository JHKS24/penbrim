import Foundation
import CryptoKit

extension BackupReader {
    @MainActor static func importInstalledConversation(_ id: String, library: NoteLibrary) throws {
        guard let note = library.note(id: id), !note.driveOnly, let data = note.attachment(ConversationWire.name) else { return }
        try ChatConversations.forLibrary(library.root).importNoteHistory(id: id, data: data)
    }
    nonisolated func importInstalledConversation(_ id: String) async throws {
        try await Self.importInstalledConversation(id, library: library)
    }

    func deltaCache(_ folder: Folder) throws -> URL {
        let mode = folder.sealed?.remoteName(DeltaFormat.formatName) ?? "plain"
        let root = library.root.deletingLastPathComponent().appending(path: ".delta-\(DeltaFormat.hash(Data(library.root.path.utf8)))/\(mode)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        return root
    }
    func deltaFile(_ ref: DeltaFormat.Ref, folder: Folder) async throws -> URL {
        let cache = try deltaCache(folder), target = cache.appending(path: ref.sha256)
        let fm = FileManager.default
        if (try? target.resourceValues(forKeys: [.fileSizeKey]).fileSize) == Int(ref.size) { return target }
        let candidate = folder.file(ref.name)
        let resolved = try await candidate == nil ? source.lookup(folder.remote(ref.name)) : candidate
        guard let file = resolved else { throw RemoteError.notFound }
        let raw = cache.appending(path: ".raw-\(UUID().uuidString)"), plain = cache.appending(path: ".plain-\(UUID().uuidString)")
        defer { try? fm.removeItem(at: raw); try? fm.removeItem(at: plain) }
        try await ReaderGate.checkpoint()
        try await source.download(file, to: raw, limit: folder.sealed == nil ? ref.size : SealedBackup.sealedSize(plain: ref.size))
        if let seal = folder.sealed { try seal.open(file: raw, to: plain, remote: file.name, limit: ref.size) }
        else { try fm.moveItem(at: raw, to: plain) }
        guard (try plain.resourceValues(forKeys: [.fileSizeKey]).fileSize) == Int(ref.size), try DeltaFormat.hash(plain) == ref.sha256 else { throw BackupFormatError.hashMismatch }
        try Task.checkCancellation()
        try fm.moveItem(at: plain, to: target)
        return target
    }
    func deltaData(_ ref: DeltaFormat.Ref, folder: Folder) async throws -> Data {
        guard ref.size <= DeltaFormat.maxManifest else { throw RemoteError.tooLarge }
        return try Data(contentsOf: await deltaFile(ref, folder: folder))
    }
    nonisolated static func rowCacheName(_ file: RemoteFile) -> String {
        "row-" + DeltaFormat.hash(Data("\(file.id)\n\(file.version ?? file.created)\n\(file.size ?? 0)".utf8))
    }
    func deltaRows(_ folder: Folder) async throws -> [DeltaFormat.Row] {
        let cache = try deltaCache(folder)
        let candidates = folder.files.filter { $0.name.hasPrefix("penlens-e1-") == (folder.sealed != nil) }.filter { f in
            f.name.hasPrefix("penlens-row-v2-") || f.properties["plType"] == "row-v2" ||
                (f.name.hasPrefix("penlens-e1-") && f.properties.isEmpty && (f.size ?? Int64.max) <= SealedBackup.sealedSize(plain: 4096))
        }
        let selected = Dictionary(grouping: candidates, by: { $0.properties["plGroup"] ?? $0.name }).values.flatMap { group in
            let maxSeq = group.compactMap { $0.properties["plSeq"].flatMap(Int64.init) }.max()
            return group.filter { maxSeq == nil || $0.properties["plSeq"] == nil || $0.properties["plSeq"].flatMap(Int64.init) == maxSeq }
        }
        var logical: [String: (DeltaFormat.Row, Data)] = [:]
        for file in selected {
            try await ReaderGate.checkpoint()
            let url = cache.appending(path: Self.rowCacheName(file))
            let data: Data
            if let prior = try? Data(contentsOf: url) { data = prior }
            else {
                let raw = try await source.download(file, limit: folder.sealed == nil ? 4096 : SealedBackup.sealedSize(plain: 4096))
                data = try folder.sealed?.open(raw, remote: file.name, limit: 4096) ?? raw
                try data.write(to: url, options: .atomic)
            }
            let fields = try? DeltaJSON.parse(data, limit: 4096).fields
            guard fields?[WireKey("host")] != nil, fields?[WireKey("seq")] != nil, fields?[WireKey("clock")] != nil else {
                if file.name.hasPrefix("penlens-row-v2-") || file.properties["plType"] == "row-v2" { throw DeltaFormat.bad }; continue
            }
            let row = try DeltaFormat.row(data)
            guard folder.remote(row.name) == file.name, file.properties["plSeq"] == nil || file.properties["plSeq"] == String(row.seq) else { throw DeltaFormat.bad }
            let group = DeltaFormat.hash(Data((row.id + "\0" + row.host).utf8))
            let marker = folder.sealed.map { HMAC<SHA256>.authenticationCode(for: Data(("penlens row group v2:" + group).utf8), using: $0.nameKey).map { String(format: "%02x", $0) }.joined() } ?? group
            guard file.properties["plGroup"] == nil || file.properties["plGroup"] == marker else { throw DeltaFormat.bad }
            if let prior = logical[row.name], prior.1 != data { throw DeltaFormat.bad }
            logical[row.name] = (row, data)
        }
        var latest: [String: DeltaFormat.Row] = [:]
        for (row, _) in logical.values { let key = row.id + ":" + row.host; if row.seq > (latest[key]?.seq ?? 0) { latest[key] = row } }
        let rows = Array(latest.values)
        for group in Dictionary(grouping: rows, by: \.id).values {
            for a in group { for b in group where a.clock == b.clock {
                guard a.deleted == b.deleted, a.manifest?.sha256 == b.manifest?.sha256 else { throw DeltaFormat.bad }
            } }
        }
        return rows
    }
    func deltaImage(_ manifest: DeltaFormat.Manifest, folder: Folder) async throws -> DeltaMerge.Image {
        var small: [WireKey: Data] = [:]
        for file in manifest.files where [WireKey("notebook.json"), DeltaMerge.order, DeltaMerge.hidden, DeltaMerge.pdfPages, DeltaMerge.names, DeltaMerge.deleted, DeltaMerge.conversationFile, DeltaMerge.tutorFile].contains(file.path) {
            if file.path == DeltaMerge.conversationFile || file.path == DeltaMerge.tutorFile { small[file.path] = try await Data(contentsOf: deltaFile(file.ref, folder: folder), options: .mappedIfSafe) }
            else { small[file.path] = try await deltaData(file.ref, folder: folder) }
        }
        return try DeltaMerge.Image(manifest, small)
    }
    nonisolated func deltaUploaded(_ rows: [DeltaFormat.Row], folder: Folder) -> Date? {
        rows.compactMap { folder.file($0.name)?.createdTime }.max()
    }
    func deltaLegacyUploads(_ folder: Folder, format: DeltaFormat.Format) async throws -> [String: Date] {
        guard let old = format.legacyCatalog else { return [:] }
        let latest = Catalog.latest(try Catalog.parse(await deltaData(old, folder: folder)))
        return latest.compactMapValues { folder.file(Catalog.snapshotName($0))?.createdTime }
    }
    func deltaLegacyLatest(_ folder: Folder, format: DeltaFormat.Format) async throws -> [String: String] {
        guard let old = format.legacyCatalog else { return [:] }
        let catalog = try Catalog.parse(await deltaData(old, folder: folder))
        let erased: [String: String]
        if let ref = format.legacyDeletions { erased = try Deletions.parse(await deltaData(ref, folder: folder)) }
        else { erased = [:] }
        return Deletions.visible(Catalog.latest(catalog), erased: erased)
    }
    func deltaLegacy(_ folder: Folder, format: DeltaFormat.Format, rows: [DeltaFormat.Row], force: Set<String>,
                     latest: [String: String]? = nil) async throws -> [String: DeltaMerge.Image] {
        guard format.legacyCatalog != nil else { return [:] }
        let latest = if let latest { latest } else { try await deltaLegacyLatest(folder, format: format) }
        var result: [String: DeltaMerge.Image] = [:]
        for (id, hash) in latest where !rows.contains(where: { $0.id == id }) {
            if !force.isEmpty && !force.contains(id) { continue }
            if library.note(id: id)?.driveOnly == true && !force.contains(id) { continue }
            try await ReaderGate.checkpoint()
            let cache = try deltaCache(folder), saved = cache.appending(path: "legacy-\(hash).json")
            let manifest: DeltaFormat.Manifest
            let prior = (try? Data(contentsOf: saved)).flatMap { try? DeltaFormat.manifest($0) }
            if let prior, prior.files.allSatisfy({ (try? cache.appending(path: $0.ref.sha256).resourceValues(forKeys: [.fileSizeKey]).fileSize) == Int($0.ref.size) }) { manifest = prior }
            else {
                guard let (data, _) = try await read(Catalog.snapshotName(hash), in: folder, limit: NoteLibrary.maxSnapshot) else { throw RemoteError.notFound }
                guard DeltaFormat.hash(data) == hash else { throw BackupFormatError.hashMismatch }
                let zip = try StoredZip(data); var files: [DeltaFormat.FileRef] = []
                for entry in zip.entries {
                    guard DeltaFormat.safePath(entry.name) else { throw DeltaFormat.bad }
                    let bytes = try zip.read(entry), sha = DeltaFormat.hash(bytes)
                    try bytes.write(to: cache.appending(path: sha), options: .atomic)
                    files.append(DeltaFormat.FileRef(path: WireKey(entry.name), ref: DeltaFormat.Ref(name: "penlens-chunk-v2-g1-\(sha).bin", sha256: sha, size: Int64(bytes.count))))
                }
                guard let meta = files.first(where: { $0.path.text == "notebook.json" }) else { throw DeltaFormat.bad }
                let book = try NotebookInfo(Data(contentsOf: cache.appending(path: meta.ref.sha256)), id: id)
                let clock = [format.owner: Int64(1)]
                var m = DeltaFormat.Manifest(id: id, clock: clock, files: files.sorted { $0.path < $1.path }, slots: (0..<book.pages).map { DeltaFormat.Slot(slot: $0, birth: DeltaFormat.birth(id, $0), v: clock) }, revisions: [:])
                let image = try await deltaImage(m, folder: folder)
                m.revisions = try DeltaMerge.groups(image, initial: clock).filter { !$0.key.text.hasPrefix("slot/") }.mapValues { _ in clock }
                try m.bytes.write(to: saved, options: .atomic); manifest = m
            }
            result[id] = try await deltaImage(manifest, folder: folder)
        }
        return result
    }
    func deltaPass(_ folder: Folder, progress: Progress?, force: Set<String> = []) async throws -> SyncReport {
        guard let format = folder.delta else { throw DeltaFormat.bad }
        let rows = try await deltaRows(folder)
        let legacy = try await deltaLegacy(folder, format: format, rows: rows, force: force)
        let grouped = Dictionary(grouping: rows, by: \.id)
        let ids = Set(grouped.keys).union(legacy.keys).sorted()
        var downloads: [(id: String, live: [DeltaFormat.Row], keys: [String])] = []
        var recovered: [DeltaFormat.Row] = []
        let legacyUploads = legacy.isEmpty ? [:] : try await deltaLegacyUploads(folder, format: format)
        var report = SyncReport(); report.state = folder.state
        let began = Date()
        for id in ids {
            if !force.isEmpty && !force.contains(id) { continue }
            try await ReaderGate.checkpoint()
            if Date().timeIntervalSince(began) > 3600 { throw ReaderGate.Yield() }
            let all = grouped[id] ?? []
            let heads = all.filter { a in !all.contains { DeltaFormat.before(a.clock, $0.clock) } }
            let live = heads.filter { !$0.deleted }.sorted { a,b in a.host != b.host ? a.host < b.host : a.manifest!.sha256 < b.manifest!.sha256 }
            let keys = heads.map(\.name).sorted() + (legacy[id].map { ["legacy:" + DeltaFormat.hash($0.manifest.bytes)] } ?? [])
            let local = library.note(id: id)
            if let local {
                let current = library.deltaHeads(id: id) == keys && (!local.driveOnly || !force.contains(id))
                if current || library.hasNewerDelta(id: id, than: heads) {
                    report.unchanged += 1; continue
                }
            }
            if live.isEmpty && legacy[id] == nil {
                if let recovery = heads.first(where: { $0.recoveredInto != nil }) { recovered.append(recovery) }
                else if !heads.isEmpty, local != nil, try library.receiveDeletion(id: id) { report.removed += 1 }
                continue
            }
            downloads.append((id, live, keys))
        }
        if !downloads.isEmpty { progress?(0, downloads.count) }
        for (index, entry) in downloads.enumerated() {
            try await ReaderGate.checkpoint()
            if Date().timeIntervalSince(began) > 3600 { throw ReaderGate.Yield() }
            let (id, live, keys) = entry
            let uploaded = [deltaUploaded(live, folder: folder), legacy[id] == nil ? nil : legacyUploads[id]].compactMap { $0 }.max()
            do {
                var images: [DeltaMerge.Image] = []
                for row in live {
                    let manifest = try DeltaFormat.manifest(await deltaData(row.manifest!, folder: folder))
                    guard manifest.id == row.id, manifest.clock == row.clock else { throw DeltaFormat.bad }
                    images.append(try await deltaImage(manifest, folder: folder))
                }
                if let initial = legacy[id] { images.append(initial) }
                let existed = library.note(id: id) != nil
                if images.count == 1 {
                    try await deltaInstall(DeltaMerge.Result(manifest: images[0].manifest, bytes: [:]), heads: keys, uploaded: uploaded, folder: folder)
                } else if let merged = try DeltaMerge.merge(images) {
                    try await deltaInstall(merged, heads: keys, uploaded: uploaded, folder: folder)
                } else {
                    let union = Set(images.flatMap { $0.deleted })
                    let observed = try DeltaFormat.join(images.map { $0.manifest.clock })
                    let first = try DeltaMerge.withDeletions(images[0], union, clock: observed)
                    for branch in images.dropFirst() {
                        let sha = branch.manifest.originalHash.isEmpty ? DeltaFormat.hash(branch.manifest.bytes) : branch.manifest.originalHash
                        let copy = DeltaFormat.conflictID(sha)
                        if grouped[copy] != nil { continue }
                        var pruned = try DeltaMerge.withDeletions(branch, union, clock: observed)
                        var m = pruned.manifest; m.id = copy
                        var meta = try branch.meta.fields
                        meta[WireKey("id")] = .string(copy)
                        meta[WireKey("name")] = .string(String(decoding: Array(try branch.meta["name"].text.utf16.prefix(488)), as: UTF16.self) + " (클라우드 사본)")
                        let bytes = DeltaJSON.object(meta).bytes, hash = DeltaFormat.hash(bytes)
                        m.files = m.files.map { f in f.path.text == "notebook.json" ? DeltaFormat.FileRef(path: f.path, ref: DeltaFormat.Ref(name: "penlens-chunk-v2-g1-\(hash).bin", sha256: hash, size: Int64(bytes.count))) : f }
                        pruned.bytes[WireKey("notebook.json")] = bytes; pruned.manifest = m
                        try await deltaInstall(pruned, heads: ["conflict:" + sha], uploaded: uploaded, folder: folder)
                    }
                    try await deltaInstall(first, heads: keys, uploaded: uploaded, folder: folder)
                }
                if existed { report.updated += 1 } else { report.added += 1 }
            } catch is ReaderGate.Yield { throw ReaderGate.Yield() }
            catch is CancellationError { throw CancellationError() }
            catch { if let remote = error as? RemoteError, remote.stopsPass { throw error }; report.failed[id] = describe(error) }
            progress?(index + 1, downloads.count)
        }
        for row in recovered where try await receiveCopyDeletion(row, rows: rows) { report.removed += 1 }
        if report.failed.isEmpty { try deltaTrim(folder) }
        return report
    }
    func deltaLeave(_ folder: Folder, policy: LeavePolicy) async throws -> Int {
        let rows = try await deltaRows(folder)
        var count = 0
        for note in Self.idle(library.notes(), policy: policy) {
            try await ReaderGate.checkpoint()
            let all = rows.filter { $0.id == note.id }
            let heads = all.filter { a in !all.contains { DeltaFormat.before(a.clock, $0.clock) } }
            guard heads.count == 1, let row = heads.first, !row.deleted, let ref = row.manifest,
                  library.deltaHeads(id: note.id) == [row.name], let manifest = library.deltaManifest(id: note.id) else { continue }
            let complete = (manifest.files.map(\.ref) + [ref]).allSatisfy { r in
                folder.file(r.name)?.size == (folder.sealed == nil ? r.size : SealedBackup.sealedSize(plain: r.size))
            }
            guard complete, let cover = Self.cover(note), let current = library.note(id: note.id), current.sha == note.sha,
                  !Self.idle([current], policy: policy).isEmpty else { continue }
            try library.leave(id: note.id, cover: cover); count += 1
        }
        if count > 0 { try deltaTrim(folder); try await trimWriterAfterOffload() }
        return count
    }
    private func deltaTrim(_ folder: Folder) throws {
        try trimControls(folder, cache: deltaCache(folder))
        var keep = Set([folder.delta?.legacyCatalog?.sha256, folder.delta?.legacyDeletions?.sha256].compactMap { $0 })
        for note in library.notes() where !note.driveOnly {
            if let m = library.deltaManifest(id: note.id) { keep.formUnion(m.files.map { $0.ref.sha256 }) }
            if let hash = library.deltaManifestHash(id: note.id) { keep.insert(hash) }
        }
        let listed = Set(folder.files.lazy.filter { $0.properties["plType"] == "row-v2" ||
            $0.name.hasPrefix("penlens-row-v2-") || ($0.name.hasPrefix("penlens-e1-") && $0.properties.isEmpty)
        }.map(Self.rowCacheName))
        for file in try FileManager.default.contentsOfDirectory(at: deltaCache(folder), includingPropertiesForKeys: nil) {
            let name = file.lastPathComponent
            if name.isLowerHex(count: 64) && !keep.contains(name) || name.hasPrefix("row-") && !listed.contains(name) {
                ErrorLog.attempt("sync.cache.remove") { try FileManager.default.removeItem(at: file) }
            }
        }
    }
    private func deltaInstall(_ result: DeltaMerge.Result, heads: [String], uploaded: Date?, folder: Folder) async throws {
        var files: [WireKey: URL] = [:]
        let cache = try deltaCache(folder)
        for f in result.manifest.files {
            try await ReaderGate.checkpoint()
            if let body = result.bytes[f.path] {
                let url = cache.appending(path: f.ref.sha256); try body.write(to: url, options: .atomic); files[f.path] = url
            } else { files[f.path] = try await deltaFile(f.ref, folder: folder) }
        }
        try Task.checkCancellation()
        try library.installDelta(result.manifest, files: files, heads: heads, uploaded: uploaded)
        try await importInstalledConversation(result.manifest.id)
    }
}
