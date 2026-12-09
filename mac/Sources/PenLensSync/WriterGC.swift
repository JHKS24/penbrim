import Foundation

extension NotePublisher {
    func collect() async throws {
        guard let removal = destination as? any RemoteRemoval, folder?.delta != nil else { return }
        let now = Int64(Date().timeIntervalSince1970 * 1000), lastFile = store.root.appending(path: "gc-last")
        let last = (try? String(contentsOf: lastFile, encoding: .utf8)).flatMap(Int64.init) ?? 0
        let idle = store.root.appending(path: "gc-not-collector")
        if let at = (try? String(contentsOf: idle, encoding: .utf8)).flatMap(Int64.init), (0..<86_400_000).contains(now - at) { return }
        try await refreshMode()
        guard let format = folder!.delta else { return }
        let current = try await live("penlens-gc-v2.json", limit: 65536)
        var marks = try current.map { try DeltaJSON.parse($0.0, limit: 65536)["marks"].items } ?? []
        let expired = try marks.contains { try $0["notBefore"].integer <= now }
        if now - last < 86_400_000 && !expired { return }
        guard try await collects(formatOwner: format.owner, now: now) else { try NoteFiles.atomic(Data(String(now).utf8), to: idle); return }
        try? NoteFiles.remove(idle)
        let inventory = folder!.files, rows = try await reader.deltaRows(folder!)
        var roots = Set(rows.map { folder!.remote($0.name) })
        for row in rows where !row.deleted && !rows.contains(where: { $0.id == row.id && $0.deleted && DeltaFormat.covers($0.clock,row.clock) }) {
            let ref = row.manifest!, m = try DeltaFormat.manifest(await reader.deltaData(ref, folder: folder!))
            guard m.id == row.id, m.clock == row.clock else { throw DeltaFormat.bad }
            roots.insert(folder!.remote(ref.name)); roots.formUnion(m.files.map { folder!.remote($0.ref.name) })
        }
        if let catalog = format.legacyCatalog {
            let entries = try Catalog.parse(await reader.deltaData(catalog, folder: folder!))
            let legacy = try await reader.deltaLegacy(folder!, format: format, rows: rows, force: Set(entries.map(\.id)))
            roots.formUnion(legacy.values.flatMap { $0.manifest.files.map { folder!.remote($0.ref.name) } })
            roots.insert(folder!.remote(catalog.name))
        }
        if let deletions = format.legacyDeletions { roots.insert(folder!.remote(deletions.name)) }
        var markObjects: [String:[DeltaJSON]] = [:]
        for mark in marks {
            let name = try mark["name"].text, sha = try mark["sha256"].text, size = try mark["size"].integer
            guard let (data, _) = try await reader.read(name, in: folder!, limit: size), data.count == size, DeltaFormat.hash(data) == sha else { throw DeltaFormat.bad }
            let record = try DeltaJSON.parse(data, limit: 4 << 20)
            let objects = try record["objects"].items
            guard objects.count <= 10000 else { throw DeltaFormat.bad }; markObjects[name] = objects
        }
        let fresh = try await destination.list()
        func rowVersions(_ files: [RemoteFile]) -> [String:String] {
            Dictionary(uniqueKeysWithValues: files.filter { $0.name.hasPrefix("penlens-row-v2-") || $0.properties["plType"] == "row-v2" }.map { ($0.id,$0.version ?? $0.created) })
        }
        guard rowVersions(inventory) == rowVersions(fresh) else { return }
        let named = Set(try marks.map { folder!.remote(try $0["name"].text) })
        let weekAgo = Date().addingTimeInterval(-7 * 86_400)
        for file in fresh where (file.properties["plType"] == "gc-mark-v2" || file.name.hasPrefix("penlens-gc-mark-v2-")) &&
                !named.contains(file.name) && (file.createdTime.map { $0 < weekAgo } ?? false) {
            try await ReaderGate.checkpoint()
            do { _ = try await removal.removeObject(file) }
            catch is ReaderGate.Yield { throw ReaderGate.Yield() }
            catch is CancellationError { throw CancellationError() }
            catch {}
        }
        var completed = Set<String>()
        for mark in marks where try mark["notBefore"].integer <= now {
            let name = try mark["name"].text
            let objects = try (markObjects[name] ?? []).filter { !roots.contains(try $0["name"].text) }
            var done = true
            for chunks in [false,true] {
                if chunks && !done { break }
                for object in objects where (try object["type"].text == "chunk-v2") == chunks {
                    try await ReaderGate.checkpoint()
                    let id = try object["id"].text, remote = try object["name"].text, tag = try object["tag"].text, type = try object["type"].text
                    guard let file = fresh.first(where: { $0.id == id }) else { continue }
                    guard ["row-v2","manifest-v2","chunk-v2"].contains(type),
                          file.properties["plType"] == type || file.name.hasPrefix("penlens-" + type + "-") else { throw DeltaFormat.bad }
                    guard file.name == remote, let version = file.version, tag == "\"\(id).\(version)\"" else { done = false; continue }
                    do { if try await !removal.removeObject(file) { done = false } }
                    catch is ReaderGate.Yield { throw ReaderGate.Yield() }
                    catch is CancellationError { throw CancellationError() }
                    catch { done = false }
                }
            }
            if done { completed.insert(name) }
        }
        if !completed.isEmpty {
            marks = try marks.filter { !completed.contains(try $0["name"].text) }
            let bytes = gcBytes(generation: generation, marks: marks)
            guard try await control("penlens-gc-v2.json", bytes: bytes, replacing: current?.1) else { return }
            try await refreshMode()
        }
        if now - last < 86_400_000 { return }
        var markedNames = Set<String>()
        for objects in markObjects.values { for object in objects { markedNames.insert(try object["name"].text) } }
        var candidates: [DeltaJSON] = []
        for file in fresh where !roots.contains(file.name) && !markedNames.contains(file.name) && file.name.hasPrefix("penlens-e1-") == (folder!.sealed != nil) {
            let row = file.name.hasPrefix("penlens-row-v2-") || file.properties["plType"] == "row-v2"
            let manifest = file.name.hasPrefix("penlens-manifest-v2-") || file.properties["plType"] == "manifest-v2"
            let chunk = file.name.hasPrefix("penlens-chunk-v2-") || file.properties["plType"] == "chunk-v2"
            guard row || manifest || chunk, let version = file.version, let size = file.size else { continue }
            try await ReaderGate.checkpoint()
            let type: String
            if row {
                let raw = try await destination.download(file, limit: SealedBackup.sealedSize(plain: 4096))
                let bytes = try folder!.sealed?.open(raw, remote: file.name, limit: 4096) ?? raw
                guard try folder!.remote(DeltaFormat.row(bytes).name) == file.name else { throw DeltaFormat.bad }
                type = "row-v2"
            } else {
                let raw = store.root.appending(path: ".gc-raw"), plain = store.root.appending(path: ".gc-plain")
                defer { try? NoteFiles.remove(raw); try? NoteFiles.remove(plain) }
                try NoteFiles.remove(raw); try NoteFiles.remove(plain)
                try await destination.download(file, to: raw, limit: folder!.sealed == nil ? 1 << 30 : SealedBackup.sealedSize(plain: 1 << 30))
                if let seal = folder!.sealed { try seal.open(file: raw, to: plain, remote: file.name, limit: 1 << 30) }
                else { try FileManager.default.moveItem(at: raw, to: plain) }
                if manifest { _ = try DeltaFormat.manifest(Data(contentsOf: plain)) }
                let gen = file.properties["plGen"].flatMap(Int.init) ?? Int(file.name.split(separator:"-").dropFirst(3).first?.dropFirst() ?? "")
                guard let gen, gen > 0 else { throw DeltaFormat.bad }
                let ref = WriterStore.reference(hash: try DeltaFormat.hash(plain), size: Int64(try plain.resourceValues(forKeys:[.fileSizeKey]).fileSize ?? 0), generation: gen, manifest: manifest)
                guard folder!.remote(ref.name) == file.name else { throw DeltaFormat.bad }
                type = manifest ? "manifest-v2" : "chunk-v2"
            }
            candidates.append(.obj([("name",.string(file.name)),("id",.string(file.id)),("tag",.string("\"\(file.id).\(version)\"")),("size",.number(String(size))),("type",.string(type))]))
        }
        if !candidates.isEmpty {
            guard generation < Int(Int32.max) else { throw DeltaFormat.bad }
            for offset in stride(from:0,to:candidates.count,by:5000) {
                let data = DeltaJSON.obj([("version",.number("2")),("generation",.number(String(generation))),("createdAt",.number(String(now))),
                    ("objects",.array(Array(candidates[offset..<min(offset+5000,candidates.count)])))]).bytes
                guard data.count <= 4 << 20 else { throw DeltaFormat.bad }
                let ref = try store.intern(data), name = "penlens-gc-mark-v2-\(ref.sha256).json"
                try await put(name, file:store.file(ref.sha256), properties:["plType":"gc-mark-v2"], exact:true)
                marks.append(.obj([("name",.string(name)),("sha256",.string(ref.sha256)),("size",.number(String(data.count))),("notBefore",.number(String(now+48*3_600_000)))]))
            }
            let current = try await live("penlens-gc-v2.json", limit: 65536)
            guard try await control("penlens-gc-v2.json", bytes:gcBytes(generation:generation+1,marks:marks), replacing:current?.1) else { return }
        }
        try NoteFiles.atomic(Data(String(now).utf8), to:lastFile)
    }
    private func gcBytes(generation: Int, marks: [DeltaJSON]) -> Data {
        DeltaJSON.obj([("version",.number("2")),("generation",.number(String(generation))),("marks",.array(marks))]).bytes
    }
}
