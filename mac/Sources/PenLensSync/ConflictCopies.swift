import Foundation

enum ConflictCopies {
    static let suffix = " (클라우드 사본)"
    static let notebook = WireKey("notebook.json")
    struct Branch {
        let note: LocalNote
        let manifest: DeltaFormat.Manifest
        let source: DeltaClock
        let originalContents: Bool
    }
    struct Family {
        let original: LocalNote
        let manifest: DeltaFormat.Manifest
        let copies: [Branch]
        let added: [DeltaFormat.FileRef]
    }

    static func encodings(_ bytes: Data) -> [Data] {
        [bytes, Data(String(decoding: bytes, as: UTF8.self).replacingOccurrences(of: "/", with: "\\/").utf8)]
    }

    static func families(library: NoteLibrary, cachedRows: URL) throws -> [Family] {
        let notes = library.allNotes(), trash = library.trashedIDs
        let copies = notes.filter { $0.name.hasSuffix(suffix) && !trash.contains($0.id) }
        guard !copies.isEmpty else { return [] }
        let ids = Set(copies.map(\.id))
        var origins: [String: DeltaFormat.Row] = [:]
        for file in try FileManager.default.contentsOfDirectory(at: cachedRows, includingPropertiesForKeys: nil)
        where file.lastPathComponent.hasPrefix("row-") {
            guard let row = try? DeltaFormat.row(Data(contentsOf: file)), let ref = row.manifest else { continue }
            let id = DeltaFormat.conflictID(ref.sha256)
            if ids.contains(id) { origins[id] = row }
        }
        let originals = notes.filter { !$0.name.hasSuffix(suffix) }
        let manifests = Dictionary(uniqueKeysWithValues: originals.compactMap { note in library.deltaManifest(id: note.id).map { (note.id, $0) } })
        var groups: [String: [Branch]] = [:]
        for copy in copies {
            guard let stored = library.deltaManifest(id: copy.id) else { continue }
            var m = stored
            m.files.removeAll { $0.path == DeltaMerge.conversationFile }
            m.revisions = m.revisions.filter { $0.key != DeltaMerge.conversationRevision && !$0.key.text.hasPrefix(DeltaMerge.entityPrefix) }
            guard let layout = m.revisions[WireKey("layout")],
                  let index = m.files.firstIndex(where: { $0.path == notebook }) else { continue }
            let origin = origins[copy.id]
            let candidates = originals.filter { note in
                if let origin { return origin.id == note.id }
                return String(decoding: note.name.utf16.prefix(488), as: UTF16.self) + suffix == copy.name && note.kind == copy.kind
            }
            for original in candidates {
                guard let parent = manifests[original.id], let parentMeta = parent.byPath[notebook] else { continue }
                var branch = m
                branch.id = original.id
                branch.revisions[WireKey("meta/name")] = layout
                let source = try DeltaFormat.join(Array(branch.revisions.values) + branch.slots.map(\.v))
                var metaRefs = [parentMeta]
                var metadata = try DeltaJSON.parse(Data(contentsOf: copy.directory.appending(path: "notebook.json")), limit: 65536).fields
                metadata[WireKey("id")] = .string(original.id)
                metadata[WireKey("name")] = .string(String(copy.name.dropLast(suffix.count)))
                for bytes in encodings(DeltaJSON.object(metadata).bytes) {
                    let sha = DeltaFormat.hash(bytes)
                    for old in [m.files[index].ref, parentMeta, m.files.first(where: { $0.path != notebook })?.ref].compactMap({ $0 }) {
                        let ref = DeltaFormat.Ref(name: old.name.replacingOccurrences(of: old.sha256, with: sha), sha256: sha, size: Int64(bytes.count))
                        if !metaRefs.contains(ref) { metaRefs.append(ref) }
                    }
                }
                var proved: DeltaClock?
                for ref in metaRefs where proved == nil {
                    branch.files[index].ref = ref
                    for clock in [source, layout, m.clock] {
                        branch.clock = clock
                        if encodings(branch.bytes).contains(where: { DeltaFormat.conflictID(DeltaFormat.hash($0)) == copy.id }) {
                            proved = clock; break
                        }
                    }
                }
                if let clock = proved ?? origin?.clock {
                    groups[original.id, default: []].append(Branch(note: copy, manifest: stored, source: clock, originalContents: proved != nil))
                    break
                }
            }
        }
        var result: [Family] = []
        for original in originals {
            guard let group = groups[original.id], let parent = manifests[original.id],
                  !original.edited, !original.driveOnly,
                  group.allSatisfy({ !$0.note.edited && !$0.note.driveOnly && $0.note.folder == original.folder && $0.note.kind == original.kind }) else { continue }
            let rootFiles = parent.byPath
            guard group.allSatisfy({ b in b.originalContents || b.manifest.files.allSatisfy { $0.path == notebook || $0.path == DeltaMerge.conversationFile || rootFiles[$0.path]?.sha256 == $0.ref.sha256 } }) else { continue }
            let tips = group.filter { a in !group.contains { DeltaFormat.before(a.source, $0.source) } }
            var added: [WireKey: DeltaFormat.FileRef] = [:]
            var resolved = true
            for tip in tips {
                for file in tip.manifest.files where file.path != notebook && file.path != DeltaMerge.conversationFile {
                    if rootFiles[file.path]?.sha256 == file.ref.sha256 || added[file.path]?.ref.sha256 == file.ref.sha256 { continue }
                    let path = file.path.text
                    guard rootFiles[file.path] == nil, added[file.path] == nil, NoteLibrary.isInkPath(path),
                          let slot = Int(path.dropFirst(4).dropLast(5)), parent.slots.indices.contains(slot),
                          tip.manifest.slots.indices.contains(slot), tip.source.count == 1,
                          (original.kind == .pdf ? rootFiles[WireKey("source.pdf")]?.sha256 == tip.manifest.byPath[WireKey("source.pdf")]?.sha256
                                                 : parent.slots[slot].birth == tip.manifest.slots[slot].birth),
                          DeltaFormat.covers(tip.manifest.clock, parent.slots[slot].v),
                          parent.slots[slot].v.allSatisfy({ (tip.source[$0.key] ?? 1) >= $0.value }) else {
                        resolved = false; break
                    }
                    added[file.path] = file
                }
                if !resolved { break }
            }
            if resolved {
                result.append(Family(original: original, manifest: parent, copies: group, added: added.values.sorted { $0.path < $1.path }))
            }
        }
        return result
    }
}

extension NoteLibrary {
    func archiveForRecovery(_ note: LocalNote, parent: String) throws {
        try NoteFiles.lock.withLock {
            guard let current = self.note(id: note.id), current.sha == note.sha, !current.edited else { throw NoteEditError("편집 중인 사본은 다음 동기화에서 다시 확인해요.") }
            let fm = FileManager.default
            let dir = root.deletingLastPathComponent().appending(path: "ConflictRecovery/\(parent)/\(note.id)")
            let target = dir.appending(path: note.sha, directoryHint: .isDirectory)
            if fm.fileExists(atPath: target.path) { return }
            try fm.createDirectory(at: dir, withIntermediateDirectories: true)
            let staging = dir.appending(path: ".incoming-\(UUID().uuidString)")
            defer { try? fm.removeItem(at: staging) }
            try fm.copyItem(at: note.directory, to: staging)
            try fm.moveItem(at: staging, to: target)
        }
    }
}

extension BackupReader {
    func receiveCopyDeletion(_ row: DeltaFormat.Row, rows: [DeltaFormat.Row]) async throws -> Bool {
        guard let parent = row.recoveredInto, let original = library.note(id: parent), !original.driveOnly else { return false }
        let versions = rows.filter { $0.id == parent }
        let heads = versions.filter { a in !versions.contains { DeltaFormat.before(a.clock, $0.clock) } }
        guard !heads.isEmpty, heads.contains(where: { !$0.deleted }),
              library.deltaHeads(id: parent) == heads.map(\.name).sorted() else { return false }
        if let copy = library.note(id: row.id) {
            if copy.edited { return try library.receiveDeletion(id: row.id) }
            try library.archiveForRecovery(copy, parent: parent)
        }
        guard try await ChatConversations.mergeNoteCopies(original: parent, copies: [row.id], libraryRoot: library.root),
              library.note(id: row.id) != nil else { return false }
        return try library.receiveDeletion(id: row.id)
    }
}

extension NotePublisher {
    func recoverCopies() async throws {
        guard let activeFolder = folder, activeFolder.delta != nil else { return }
        let families = try ConflictCopies.families(library: library, cachedRows: await reader.deltaCache(activeFolder))
        guard !families.isEmpty else { return }
        try await refreshMode()
        let rows = Dictionary(grouping: try await reader.deltaRows(folder!), by: \.id)
        func heads(_ id: String) -> [DeltaFormat.Row] {
            let all = rows[id] ?? []
            return all.filter { a in !all.contains { DeltaFormat.before(a.clock, $0.clock) } }
        }
        for family in families {
            try await ReaderGate.checkpoint()
            let root = family.original, originalHeads = heads(root.id)
            if skipping.contains(root.id) || family.copies.contains(where: { skipping.contains($0.note.id) }) { continue }
            do {
                guard originalHeads.count == 1, !originalHeads[0].deleted,
                      library.deltaHeads(id: root.id) == originalHeads.map(\.name),
                      library.note(id: root.id)?.sha == root.sha, library.note(id: root.id)?.edited == false else { continue }
                let copies = family.copies.sorted {
                    ($0.source.values.reduce(0, +), $0.note.id) < ($1.source.values.reduce(0, +), $1.note.id)
                }
                guard copies.allSatisfy({ b in
                    let live = heads(b.note.id)
                    if live.isEmpty { return library.deltaHeads(id: b.note.id)?.first?.hasPrefix("conflict:") == true }
                    return live.count == 1 && !live[0].deleted && library.deltaHeads(id: b.note.id) == live.map(\.name)
                }) else { continue }

                try library.archiveForRecovery(root, parent: root.id)
                for b in copies { try library.archiveForRecovery(b.note, parent: root.id) }
                if !family.added.isEmpty {
                    var merged = family.manifest
                    _ = try await fetch(merged)
                    var clock = try DeltaFormat.join([merged.clock] + copies.map(\.source))
                    let seq = try store.allocate()
                    clock[try store.host] = seq
                    for file in family.added {
                        guard let copy = copies.first(where: { $0.manifest.byPath[file.path]?.sha256 == file.ref.sha256 }),
                              let slot = Int(file.path.text.dropFirst(4).dropLast(5)) else { throw DeltaFormat.bad }
                        let ref = try store.intern(copy.note.directory.appending(path: file.path.text), generation: generation)
                        guard ref.sha256 == file.ref.sha256 else { throw BackupFormatError.hashMismatch }
                        merged.files.append(.init(path: file.path, ref: ref))
                        let prior = merged.slots[slot]
                        merged.slots[slot] = .init(slot: slot, birth: prior.birth, v: clock)
                    }
                    merged.clock = clock
                    let row = try await publish(merged, id: root.id, clock: clock, seq: seq)
                    try await installPublished(row)
                    guard library.deltaHeads(id: root.id) == [row.name] else { continue }
                }
                guard try await ChatConversations.mergeNoteCopies(original: root.id, copies: copies.map(\.note.id), libraryRoot: library.root) else { continue }
                if library.note(id: root.id)?.edited == true { changedIDs.insert(root.id); continue }
                for b in copies {
                    try await ReaderGate.checkpoint()
                    guard let local = library.note(id: b.note.id), !local.edited, local.sha == b.note.sha else { continue }
                    let seq = try store.allocate()
                    var clock = try DeltaFormat.join([b.manifest.clock] + heads(b.note.id).map(\.clock))
                    clock[try store.host] = seq
                    _ = try await publish(nil, id: b.note.id, clock: clock, seq: seq, recoveredInto: root.id)
                    if try library.receiveDeletion(id: b.note.id) { changedIDs.insert(b.note.id) }
                }
            } catch { try failed(root.id, error) }
        }
    }
}
