import Foundation

struct WriterStore: Sendable {
    let root: URL
    let installation: URL
    var blobs: URL { root.appending(path: "blobs") }
    var outbox: URL { root.appending(path: "outbox") }
    init(library: NoteLibrary, scope: String) throws {
        let support = library.root.deletingLastPathComponent()
        installation = support.appending(path: "installation.json")
        root = support.appending(path: "SyncWriter/" + DeltaFormat.hash(Data((library.root.path + "\n" + scope).utf8)))
        for folder in [blobs, outbox] { try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true) }
        try NoteFiles.lock.withLock {
            if !FileManager.default.fileExists(atPath: installation.path) {
                try NoteFiles.atomic(DeltaJSON.obj([("host", .string(UUID().uuidString.lowercased()))]).bytes, to: installation)
            }
        }
    }
    var host: String { get throws {
        let value = try DeltaJSON.parse(Data(contentsOf: installation), limit: 65536)["host"].text
        guard Catalog.isDevice(value) else { throw DeltaFormat.bad }; return value
    } }
    func allocate() throws -> Int64 {
        try NoteFiles.lock.withLock {
            let file = root.appending(path: "sequence")
            let prior = (try? String(contentsOf: file, encoding: .utf8)).flatMap(Int64.init) ?? 1
            guard prior < DeltaFormat.maxCounter else { throw DeltaFormat.bad }
            try NoteFiles.atomic(Data(String(prior + 1).utf8), to: file); return prior + 1
        }
    }
    func detectClone(_ rows: [DeltaFormat.Row]) throws {
        let h = try host
        let seq = (try? String(contentsOf: root.appending(path: "sequence"), encoding: .utf8)).flatMap(Int64.init) ?? 1
        if rows.contains(where: { $0.host == h && $0.seq > seq }) {
            try NoteFiles.atomic(DeltaJSON.obj([("host", .string(UUID().uuidString.lowercased()))]).bytes, to: installation)
        }
    }
    func separateUnbasedBranch(owner: String) throws {
        if try host == owner {
            try NoteFiles.atomic(DeltaJSON.obj([("host", .string(UUID().uuidString.lowercased()))]).bytes, to: installation)
        }
    }
    static func reference(hash: String, size: Int64, generation: Int, manifest: Bool = false) -> DeltaFormat.Ref {
        .init(name: "penlens-\(manifest ? "manifest" : "chunk")-v2-g\(generation)-\(hash).\(manifest ? "json" : "bin")", sha256: hash, size: size)
    }
    func file(_ hash: String) -> URL { blobs.appending(path: hash) }
    func intern(_ data: Data, generation: Int = 1, manifest: Bool = false) throws -> DeltaFormat.Ref {
        let hash = DeltaFormat.hash(data), to = file(hash)
        if !FileManager.default.fileExists(atPath: to.path) { try NoteFiles.atomic(data, to: to) }
        return Self.reference(hash: hash, size: Int64(data.count), generation: generation, manifest: manifest)
    }
    func intern(_ url: URL, generation: Int = 1) throws -> DeltaFormat.Ref {
        let values = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
        guard values.isRegularFile == true, values.isSymbolicLink != true, let size = values.fileSize, size <= 1 << 30 else { throw DeltaFormat.bad }
        let hash = try DeltaFormat.hash(url), to = file(hash)
        if !FileManager.default.fileExists(atPath: to.path) {
            let temp = blobs.appending(path: ".capture-\(UUID().uuidString)")
            defer { try? NoteFiles.remove(temp) }
            try FileManager.default.copyItem(at: url, to: temp)
            guard try DeltaFormat.hash(temp) == hash else { throw DeltaFormat.bad }
            try FileManager.default.moveItem(at: temp, to: to)
        }
        return Self.reference(hash: hash, size: Int64(size), generation: generation)
    }
    func image(_ manifest: DeltaFormat.Manifest) throws -> DeltaMerge.Image {
        let small = Set([WireKey("notebook.json"), DeltaMerge.order, DeltaMerge.hidden, DeltaMerge.pdfPages, DeltaMerge.names, DeltaMerge.deleted, DeltaMerge.conversationFile, DeltaMerge.tutorFile])
        return try DeltaMerge.Image(manifest, Dictionary(uniqueKeysWithValues: manifest.files.filter { small.contains($0.path) }.map { ($0.path, try Data(contentsOf: file($0.ref.sha256))) }))
    }
    struct Capture: Sendable { let image: DeltaMerge.Image; let generation: Int64 }
    private struct PathStamp: Codable { let path: String; let stamp: String; let hash: String; let size: Int64 }
    struct CaptureChanged: Error {}
    func capture(_ id: String, library: NoteLibrary, previous: DeltaFormat.Manifest?, generation: Int,
                 afterSnapshot: () throws -> Void = {}) throws -> Capture {
        let stage = root.appending(path: ".capture-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: stage, withIntermediateDirectories: true)
        defer { try? NoteFiles.remove(stage) }
        let stampsURL = root.appending(path: id + ".paths.json")
        let saved = (try? Data(contentsOf: stampsURL)).flatMap { try? JSONDecoder().decode([PathStamp].self, from: $0) } ?? []
        let prior = Dictionary(saved.map { (WireKey($0.path), $0) }, uniquingKeysWith: { first, _ in first })
        let (note, edits, inputs) = try NoteFiles.lock.withLock {
            guard let note = library.note(id: id), !note.driveOnly else { throw NoteEditError(.edt017) }
            let edits = try library.editGeneration(id: id)
            var inputs: [(path: String, url: URL, stamp: String)] = []
            func add(_ path: String, _ url: URL) throws {
                guard DeltaFormat.safePath(path), inputs.count < 8000 else { throw DeltaFormat.bad }
                let attr = try FileManager.default.attributesOfItem(atPath: url.path)
                guard attr[.type] as? FileAttributeType == .typeRegular else { throw DeltaFormat.bad }
                let stamp = "\(attr[.systemFileNumber] ?? "")/\(attr[.size] ?? "")/\((attr[.modificationDate] as? Date)?.timeIntervalSince1970 ?? 0)/\((attr[.creationDate] as? Date)?.timeIntervalSince1970 ?? 0)"
                let pinned = stage.appending(path: String(inputs.count))
                try FileManager.default.linkItem(at: url, to: pinned)
                inputs.append((path, pinned, stamp))
            }
            try add("notebook.json", note.directory.appending(path: "notebook.json"))
            if let pdf = note.pdfURL { try add("source.pdf", pdf) }
            for slot in 0..<note.pages {
                let path = "ink/\(slot).json", url = note.directory.appending(path: path)
                if FileManager.default.fileExists(atPath: url.path) { try add(path, url) }
            }
            for row in try NoteAttachments(note).rows { try add("attach/" + row.name, note.directory.appending(path: "attach/" + row.file)) }
            for url in note.recordings() { try add("audio/" + url.lastPathComponent, url) }
            return (note, edits, inputs)
        }
        try afterSnapshot()
        var stamps: [PathStamp] = [], files: [DeltaFormat.FileRef] = []
        for input in inputs {
            try Task.checkCancellation()
            var ref: DeltaFormat.Ref
            if let old = prior[WireKey(input.path)], old.stamp == input.stamp, FileManager.default.fileExists(atPath: file(old.hash).path) {
                ref = Self.reference(hash: old.hash, size: old.size, generation: generation)
            } else { ref = try intern(input.url, generation: generation) }
            stamps.append(PathStamp(path: input.path, stamp: input.stamp, hash: ref.sha256, size: ref.size))
            if let old = previous?.byPath[WireKey(input.path)], old.sha256 == ref.sha256, old.size == ref.size { ref = old }
            files.append(.init(path: WireKey(input.path), ref: ref))
        }
        guard files.reduce(Int64(0), { $0 + $1.ref.size }) <= 2 << 30 else { throw DeltaFormat.bad }
        let birthsFile = root.appending(path: id + ".births.json")
        var births = ((try? Data(contentsOf: birthsFile)).flatMap { try? JSONDecoder().decode([String].self, from: $0) }) ?? []
        while births.count < note.pages { births.append(DeltaFormat.hash(Data((UUID().uuidString + UUID().uuidString).utf8))) }
        let h = try host, clock = previous?.clock ?? [h: 1]
        let slots = (0..<note.pages).map { slot in
            previous?.slots.first(where: { $0.slot == slot }) ?? .init(slot: slot, birth: births[slot], v: clock)
        }
        var m = DeltaFormat.Manifest(id: id, clock: clock, files: files.sorted { $0.path < $1.path }, slots: slots, revisions: previous?.revisions ?? [:])
        for key in ["meta/name","meta/folder","layout","paper"] where m.revisions[WireKey(key)] == nil { m.revisions[WireKey(key)] = clock }
        let captured = try Capture(image: image(m), generation: edits)
        let stampData = try JSONEncoder().encode(stamps)
        try NoteFiles.lock.withLock {
            guard let current = library.note(id: id), !current.driveOnly, current.received == note.received,
                  current.sha == note.sha, try library.editGeneration(id: id) >= edits else { throw CaptureChanged() }
            try NoteFiles.atomic(stampData, to: stampsURL)
        }
        try NoteFiles.atomic(JSONEncoder().encode(births), to: birthsFile)
        return captured
    }
    func snapshot(_ image: DeltaMerge.Image) throws -> Data {
        let m = image.manifest
        let book = try NotebookInfo(image.small[WireKey("notebook.json")]!, id: m.id)
        var entries: [(String, Data)] = [("notebook.json", NoteLibrary.notebookBytes(id: m.id, title: book.name, kind: book.kind, folder: book.folder, pages: book.pages))]
        if let ref = image.files[WireKey("source.pdf")] { entries.append(("source.pdf", try Data(contentsOf: file(ref.sha256)))) }
        for slot in 0..<book.pages {
            if let ref = image.files[WireKey("ink/\(slot).json")] {
                let strokes = try Ink.decode(Data(contentsOf: file(ref.sha256)))
                if !strokes.isEmpty { entries.append(("ink/\(slot).json", Ink.encode(strokes))) }
            }
        }
        for prefix in ["attach/", "audio/"] {
            for f in m.files.filter({ $0.path.text.hasPrefix(prefix) }).sorted(by: { $0.path.text.utf16.lexicographicallyPrecedes($1.path.text.utf16) }) {
                entries.append((f.path.text, try Data(contentsOf: file(f.ref.sha256))))
            }
        }
        return try SnapshotZip.encode(entries)
    }
    func trim(library: NoteLibrary) throws {
        for path in try FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)
            where path.lastPathComponent.hasPrefix(".capture-") { try NoteFiles.remove(path) }
        var keep = Set<String>()
        for note in library.allNotes() where !note.driveOnly {
            keep.insert(note.sha)
            if let m = library.deltaManifest(id: note.id) { keep.formUnion(m.files.map { $0.ref.sha256 }); keep.insert(DeltaFormat.hash(m.bytes)) }
            if let data = try? Data(contentsOf: root.appending(path: note.id + ".paths.json")) {
                keep.formUnion(try JSONDecoder().decode([PathStamp].self, from: data).map(\.hash))
            }
        }
        for path in try FileManager.default.contentsOfDirectory(at: outbox, includingPropertiesForKeys: nil) {
            if path.pathExtension == "pending" {
                let p = try JSONDecoder().decode(NotePublisher.Pending.self, from: Data(contentsOf: path))
                keep.insert(DeltaFormat.hash(p.row))
                if let data = p.manifest { keep.insert(DeltaFormat.hash(data)); keep.formUnion(try DeltaFormat.manifest(data).files.map { $0.ref.sha256 }) }
            } else if path.pathExtension == "legacy" {
                keep.insert(try JSONDecoder().decode(NotePublisher.LegacyPending.self, from: Data(contentsOf: path)).sha)
            }
        }
        if let data = try? Data(contentsOf: root.appending(path: "switch.json")) {
            let pending = try JSONDecoder().decode(NotePublisher.SwitchPending.self, from: data), f = try DeltaFormat.format(pending.format)
            keep.formUnion([f.legacyCatalog, f.legacyDeletions].compactMap { $0?.sha256 })
        }
        for path in try FileManager.default.contentsOfDirectory(at: blobs, includingPropertiesForKeys: nil)
            where path.lastPathComponent.hasPrefix(".capture-") || path.lastPathComponent.isLowerHex(count: 64) && !keep.contains(path.lastPathComponent) {
            ErrorLog.attempt("sync.capture.remove") { try NoteFiles.remove(path) }
        }
    }
}

enum SnapshotZip {
    static func encode(_ entries: [(String, Data)]) throws -> Data {
        guard entries.count <= 8000 else { throw DeltaFormat.bad }
        var out = Data(), central = Data()
        func short(_ n: Int, _ data: inout Data) { data.append(UInt8(truncatingIfNeeded: n)); data.append(UInt8(truncatingIfNeeded: n >> 8)) }
        func int(_ n: Int, _ data: inout Data) { short(n, &data); short(n >> 16, &data) }
        let extra = Data([0x55,0x54,5,0,1,0,0,0,0])
        for (path, bytes) in entries {
            guard DeltaFormat.safePath(path), out.count + bytes.count < NoteLibrary.maxSnapshot else { throw RemoteError.tooLarge }
            let name = Data(path.utf8), offset = out.count, crc = Int(CRC32.of(bytes))
            int(0x04034b50,&out); short(10,&out); short(0x800,&out); short(0,&out); short(0,&out); short(0x21,&out)
            int(crc,&out); int(bytes.count,&out); int(bytes.count,&out); short(name.count,&out); short(extra.count,&out)
            out.append(name); out.append(extra); out.append(bytes)
            int(0x02014b50,&central); short(10,&central); short(10,&central); short(0x800,&central); short(0,&central); short(0,&central); short(0x21,&central)
            int(crc,&central); int(bytes.count,&central); int(bytes.count,&central); short(name.count,&central); short(extra.count,&central)
            short(0,&central); short(0,&central); short(0,&central); int(0,&central); int(offset,&central); central.append(name); central.append(extra)
        }
        let start = out.count; out.append(central)
        int(0x06054b50,&out); short(0,&out); short(0,&out); short(entries.count,&out); short(entries.count,&out); int(central.count,&out); int(start,&out); short(0,&out)
        guard out.count <= NoteLibrary.maxSnapshot else { throw RemoteError.tooLarge }; return out
    }
}
