import Foundation

enum DeltaMerge {
    static let pdfPages = WireKey("attach/" + PDFPageSources.name)
    static let order = WireKey("attach/penlens-page-order-v1.json"), hidden = WireKey("attach/penlens-page-hidden-v1.json")
    static let names = WireKey("attach/penlens-recordings-v1.json"), deleted = WireKey("attach/penlens-recording-deletions-v1.json")
    static let paper = Set(["penlens-note-size-v1.txt","penlens-note-paper-v1.txt","penlens-note-color-v1.txt"].map { WireKey("attach/" + $0) })
    struct Image: Sendable {
        let manifest: DeltaFormat.Manifest
        let small: [WireKey: Data]
        let meta: DeltaJSON
        let order: [Int]
        let hidden: Set<Int>
        let recordings: RecordingNames.Index
        let deleted: Set<String>
        let chat: [WireKey: ChatEntity]
        let tutor: [WireKey: TutorEntity]
        let pdfSources: [Int: Int]
        var files: [WireKey: DeltaFormat.Ref] { manifest.byPath }
        init(_ m: DeltaFormat.Manifest, _ small: [WireKey: Data]) throws {
            manifest = m; self.small = small
            pdfSources = try small[DeltaMerge.pdfPages].map { try PDFPageSources.decode($0).sources } ?? [:]
            chat = try DeltaMerge.chatEntities(small[DeltaMerge.conversationFile])
            tutor = try DeltaMerge.tutorEntities(small[DeltaMerge.tutorFile])
            guard let metadata = small[WireKey("notebook.json")] else { throw DeltaFormat.bad }
            meta = try DeltaJSON.parse(metadata, limit: 65536)
            let book = try NotebookInfo(metadata, id: m.id)
            guard book.pages == m.slots.count, (book.kind == .pdf) == (m.byPath[WireKey("source.pdf")] != nil) else { throw DeltaFormat.bad }
            if let bytes = small[DeltaMerge.order] {
                let o = try DeltaJSON.parse(bytes, limit: 98304)
                guard try o["version"].integer == 1 else { throw DeltaFormat.bad }
                order = try o["slots"].items.map { Int(try $0.integer) }
                guard order.sorted() == Array(m.slots.indices) else { throw DeltaFormat.bad }
            } else { order = Array(m.slots.indices) }
            if let bytes = small[DeltaMerge.hidden] {
                let o = try DeltaJSON.parse(bytes, limit: 98304)
                guard try o["version"].integer == 1 else { throw DeltaFormat.bad }
                hidden = Set(try o["slots"].items.map { Int(try $0.integer) })
                guard hidden.allSatisfy({ m.slots.indices.contains($0) }) else { throw DeltaFormat.bad }
            } else { hidden = [] }
            if let bytes = small[DeltaMerge.names] { recordings = try RecordingNames.parse(bytes) }
            else {
                let audio = m.files.filter { $0.path.text.hasPrefix("audio/") }.sorted { $0.path < $1.path }
                recordings = RecordingNames.Index(next: audio.count + 1, recordings: audio.enumerated().map { i, f in
                    let name = String(f.path.text.dropFirst(6)), stem = String(name.dropLast(4))
                    let links = m.files.compactMap { f -> RecordingTranscript? in
                        let p = String(f.path.text.dropFirst(7))
                        guard f.path.text.hasPrefix("attach/"), p.hasSuffix("-\(stem)-전사.txt"), let at = Int64(p.split(separator: "-").first ?? "") else { return nil }
                        return RecordingTranscript(attachment: p, engine: "openai", at: at)
                    }
                    return RecordingNames.Row(file: name, number: i + 1, title: nil, transcripts: links)
                })
            }
            if let bytes = small[DeltaMerge.deleted] {
                let o = try DeltaJSON.parse(bytes, limit: Int64(RecordingNames.maxBytes))
                guard try o["version"].integer == 1 else { throw DeltaFormat.bad }
                let values = try o["recordings"].items.map { try $0.text }
                guard values.count <= 30000, values.allSatisfy(NoteLibrary.isRecording) else { throw DeltaFormat.bad }
                deleted = Set(values)
            } else { deleted = [] }
        }
    }
    struct Group: Sendable { var version: DeltaClock; let value: Data; let paths: Set<WireKey>; let image: Int }
    struct Result: Sendable { var manifest: DeltaFormat.Manifest; var bytes: [WireKey: Data] }
    static func version(before: Image?, current: Image, clock: DeltaClock, host: String, seq: Int64) throws -> DeltaFormat.Manifest {
        let old = try before.map { try groups($0) } ?? [:], now = try groups(current, initial: [host: seq])
        let pdfChanged = try before.map { prior in
            guard try prior.meta["kind"].text == "PDF" || current.meta["kind"].text == "PDF" else { return false }
            let old = prior.manifest.slots, slots = current.manifest.slots, pdf = WireKey("source.pdf")
            if prior.files[pdf]?.sha256 != current.files[pdf]?.sha256 { return true }
            if old.count == slots.count { return false }
            let appended = slots.count > old.count && old.indices.allSatisfy {
                old[$0].birth == slots[$0].birth && prior.pdfSources[$0] == current.pdfSources[$0]
            } && (old.count..<slots.count).allSatisfy { current.pdfSources[$0] != nil }
            return !appended
        } ?? false
        var versions: [WireKey: DeltaClock] = [:]
        for key in Set(old.keys).union(now.keys) {
            if let prior = old[key], prior.value == now[key]?.value,
               !(pdfChanged && (key.text == "layout" || key.text.hasPrefix("slot/"))),
               !(key.text == "layout" && before?.hidden != current.hidden) { versions[key] = prior.version }
            else { var v = old[key]?.version ?? [:]; v[host] = seq; versions[key] = v }
        }
        var result = current.manifest; result.clock = clock
        result.slots = result.slots.map { .init(slot: $0.slot, birth: $0.birth, v: versions[WireKey("slot/\($0.slot)")] ?? [host:seq]) }
        result.revisions = versions.filter { !$0.key.text.hasPrefix("slot/") }
        return result
    }
    static func fingerprint(_ files: [WireKey: DeltaFormat.Ref], _ paths: Set<WireKey>) -> Data {
        Data(paths.sorted().map { p in files[p].map { "\(p.text)\0\($0.sha256)\0\($0.size)" } ?? p.text + "\0-" }.joined(separator: "\n").utf8)
    }
    static func groups(_ image: Image, index: Int = 0, initial: DeltaClock? = nil) throws -> [WireKey: Group] {
        let m = image.manifest, files = image.files
        var used: Set<WireKey> = [WireKey("notebook.json"), order, hidden, names, deleted], result: [WireKey: Group] = [:]
        func put(_ key: String, _ value: Data, _ paths: Set<WireKey>, _ version: DeltaClock? = nil) throws {
            guard let v = version ?? m.revisions[WireKey(key)] ?? initial else { throw DeltaFormat.bad }
            used.formUnion(paths); result[WireKey(key)] = Group(version: v, value: value, paths: paths, image: index)
        }
        try put("meta/name", image.meta["name"].bytes, [])
        try put("meta/folder", image.meta["folder"].bytes, [])
        let pdf = WireKey("source.pdf")
        try put("layout", DeltaJSON.obj([("kind", image.meta["kind"]), ("pages", .number(String(m.slots.count))),
            ("births", .array(m.slots.map { .string($0.birth) })), ("order", .array(image.order.map { .number(String($0)) }))]).bytes + fingerprint(files, [pdf]), files[pdf] == nil ? [] : [pdf])
        let page = try NSRegularExpression(pattern: #"^attach/penlens-page-(text|image)-v1-([0-9]+)-.*$"#)
        for slot in m.slots {
            let paths = Set(files.keys.filter { path in
                if path.text == "ink/\(slot.slot).json" { return true }
                let ns = path.text as NSString
                return page.firstMatch(in: path.text, range: NSRange(location: 0, length: ns.length)).flatMap { Int(ns.substring(with: $0.range(at: 2))) } == slot.slot
            })
            try put("slot/\(slot.slot)", Data("\(slot.birth):\(image.hidden.contains(slot.slot))\n".utf8) + fingerprint(files, paths), paths, slot.v)
        }
        try put("paper", fingerprint(files, paper), paper.intersection(files.keys))
        for (key, item) in image.chat {
            try put(key.text, item.value.bytes, [], m.revisions[key] ?? m.revisions[conversationRevision] ?? initial)
        }
        if let data = image.small[tutorFile] {
            let json = try DeltaJSON.parse(data, limit: Int64(data.count))
            let keep = try json.fields[WireKey("keep")] ?? .null
            try put(tutorKeep.text, keep.bytes, [], m.revisions[tutorKeep] ?? m.revisions[tutorRevision] ?? initial)
            for (key, item) in image.tutor {
                try put(key.text, item.value.bytes, [], m.revisions[key] ?? m.revisions[tutorRevision] ?? initial)
            }
        }
        let recordings = Set(image.recordings.recordings.map(\.file)).union(image.deleted)
            .union(files.keys.filter { $0.text.hasPrefix("audio/") }.map { String($0.text.dropFirst(6)) })
            .union(m.revisions.keys.filter { $0.text.hasPrefix("recording/") }.map { String($0.text.dropFirst(10)) })
        for name in recordings {
            let row = image.recordings.recordings.first { $0.file == name }
            let paths = Set(([WireKey("audio/" + name)] + (row?.transcripts ?? []).map { WireKey("attach/" + $0.attachment) }).filter { files[$0] != nil })
            used.formUnion(paths)
            if image.deleted.contains(name) || files[WireKey("audio/" + name)] == nil { try put("recording/" + name, Data("deleted".utf8), []) }
            else {
                let value = DeltaJSON.obj([("title", row?.title.map(DeltaJSON.string) ?? .null), ("transcripts", .array((row?.transcripts ?? []).sorted { WireKey($0.attachment) < WireKey($1.attachment) }.map(linkJSON)))])
                try put("recording/" + name, value.bytes + Data([10]) + fingerprint(files, paths), paths)
            }
        }
        for path in Set(files.keys).subtracting(used) { try put("file/" + path.text, fingerprint(files, [path]), [path]) }
        for key in Set(m.revisions.keys).subtracting(result.keys) {
            if isTutorKey(key), files[tutorFile] == nil { continue }
            var revision = m.revisions[key]
            if key.text.hasPrefix(entityPrefix), files[conversationFile] == nil, let container = m.revisions[conversationRevision] {
                revision = try DeltaFormat.join([revision!, container])
            }
            try put(key.text, Data("deleted".utf8), [], revision)
        }
        return result
    }
    static func linkJSON(_ t: RecordingTranscript) -> DeltaJSON { .obj([("file", .string(t.attachment)), ("engine", .string(t.engine)), ("at", .number(String(t.at)))]) }
    private static func recordingBytes(_ index: RecordingNames.Index) -> Data {
        DeltaJSON.obj([("version", .number("1")), ("next", .number(String(index.next))), ("recordings", .array(index.recordings.map { row in
            .obj([("file", .string(row.file)), ("number", .number(String(row.number))), ("title", row.title.map(DeltaJSON.string) ?? .null), ("transcripts", .array(row.transcripts.map(linkJSON)))])
        }))]).bytes
    }
    static func withDeletions(_ image: Image, _ deleted: Set<String>, clock: DeltaClock) throws -> Result {
        let union = image.deleted.union(deleted)
        guard !union.isEmpty else { return Result(manifest: image.manifest, bytes: [:]) }
        var manifest = image.manifest
        let links = Set(image.recordings.recordings.filter { union.contains($0.file) }.flatMap(\.transcripts).map { WireKey("attach/" + $0.attachment) })
        manifest.files.removeAll { f in
            (f.path.text.hasPrefix("audio/") && union.contains(String(f.path.text.dropFirst(6)))) || links.contains(f.path) ||
                (f.path.text.hasPrefix("attach/") && union.contains { f.path.text.hasSuffix("-" + $0.dropLast(4) + "-전사.txt") })
        }
        let tombs = DeltaJSON.obj([("version", .number("1")), ("recordings", .array(union.sorted().map(DeltaJSON.string)))]).bytes
        var bytes: [WireKey: Data] = [Self.deleted: tombs]
        if image.files[names] != nil {
            bytes[names] = recordingBytes(RecordingNames.Index(next: image.recordings.next, recordings: image.recordings.recordings.filter { !union.contains($0.file) }))
        }
        for (path, data) in bytes {
            let sha = DeltaFormat.hash(data)
            manifest.files.removeAll { $0.path == path }
            manifest.files.append(DeltaFormat.FileRef(path: path, ref: DeltaFormat.Ref(name: "penlens-chunk-v2-g1-\(sha).bin", sha256: sha, size: Int64(data.count))))
        }
        manifest.files.sort { $0.path < $1.path }; manifest.clock = try DeltaFormat.join([manifest.clock, clock])
        for name in union { manifest.revisions[WireKey("recording/" + name)] = clock }
        return Result(manifest: manifest, bytes: bytes)
    }
    static func earlier(_ a: String, _ b: String) -> Bool {
        func digits(_ name: String) -> Substring { let d = name.dropLast(4).drop { $0 == "0" }; return d }
        let x = digits(a), y = digits(b)
        return x.count != y.count ? x.count < y.count : (x != y ? x < y : a < b)
    }

    static func merge(_ images: [Image]) throws -> Result? {
        guard !images.isEmpty, Set(images.map { $0.manifest.id }).count == 1 else { throw DeltaFormat.bad }
        let all = try images.enumerated().map { try groups($0.element, index: $0.offset) }
        var selected: [WireKey: Group] = [:]
        var alternateTurns: [(ChatEntity, DeltaClock)] = []
        for key in Set(all.flatMap { $0.keys }).sorted() {
            if isTutorKey(key) { continue }
            let candidates = all.compactMap { $0[key] }
            if key == conversationRevision {
                selected[key] = Group(version: try DeltaFormat.join(candidates.map(\.version)), value: Data(), paths: [], image: 0)
                continue
            }
            for a in candidates { for b in candidates where a.version == b.version && a.value != b.value { throw DeltaFormat.bad } }
            let frontier = candidates.filter { a in !candidates.contains { DeltaFormat.before(a.version, $0.version) } }
            if key.text.hasPrefix(entityPrefix), Set(frontier.map(\.value)).count > 1 {
                let clock = try DeltaFormat.join(frontier.map(\.version))
                let ordered = frontier.sorted { $0.value.lexicographicallyPrecedes($1.value) }
                var winner = ordered.first(where: { images[$0.image].chat[key] == nil }) ?? ordered[0]
                winner.version = clock; selected[key] = winner
                if let item = images[winner.image].chat[key], item.kind != "thread" {
                    for g in ordered where g.value != winner.value {
                        let id = "conflict-" + DeltaFormat.hash(Data(item.id.text.utf8) + Data([0]) + g.value)
                        if let other = images[g.image].chat[key] {
                            alternateTurns.append((ChatEntity(kind: other.kind, id: WireKey(id), value: other.value), clock))
                        }
                    }
                }
                continue
            }
            guard Set(frontier.map(\.value)).count == 1 else { return nil }
            var chosen = frontier[0]; chosen.version = try DeltaFormat.join(frontier.map(\.version)); selected[key] = chosen
        }
        func group(_ name: String) throws -> Group { guard let g = selected[WireKey(name)] else { throw DeltaFormat.bad }; return g }
        let layout = images[try group("layout").image]
        var slots: [DeltaFormat.Slot] = []
        for slot in layout.manifest.slots {
            let g = try group("slot/\(slot.slot)"), source = images[g.image]
            guard source.manifest.slots.indices.contains(slot.slot), source.manifest.slots[slot.slot].birth == slot.birth else { return nil }
            slots.append(DeltaFormat.Slot(slot: slot.slot, birth: slot.birth, v: g.version))
        }
        var files: [WireKey: DeltaFormat.Ref] = [:], bytes: [WireKey: Data] = [:]
        for g in selected.values { for path in g.paths { files[path] = images[g.image].files[path] } }
        func aggregate(_ path: WireKey, _ body: Data, semantic: Bool = false) throws {
            let canonical = semantic ? try? DeltaJSON.parse(body, limit: Int64(body.count)).bytes : nil
            for image in images {
                guard let prior = image.small[path], let ref = image.files[path] else { continue }
                if prior == body || canonical.map({ (try? DeltaJSON.parse(prior, limit: Int64(prior.count)).bytes) == $0 }) == true {
                    files[path] = ref; return
                }
            }
            let hash = DeltaFormat.hash(body)
            files[path] = DeltaFormat.Ref(name: "penlens-chunk-v2-g1-\(hash).bin", sha256: hash, size: Int64(body.count)); bytes[path] = body
        }
        let name = try images[group("meta/name").image].meta["name"], folder = try images[group("meta/folder").image].meta["folder"]
        try aggregate(WireKey("notebook.json"), DeltaJSON.obj([("version", .number("1")), ("id", .string(layout.manifest.id)), ("name", name),
            ("folder", folder), ("kind", layout.meta["kind"]), ("pages", .number(String(slots.count)))]).bytes, semantic: true)
        if images.contains(where: { $0.files[conversationFile] != nil }) {
            var chat: [WireKey: ChatEntity] = [:]
            for (key,g) in selected where key.text.hasPrefix(entityPrefix) { chat[key] = images[g.image].chat[key] }
            for (item, clock) in alternateTurns where selected[item.key] == nil {
                chat[item.key] = item; selected[item.key] = Group(version: clock, value: item.value.bytes, paths: [], image: 0)
            }
            var discarded: [ChatEntity] = []
            for (key,item) in chat where item.kind == "turn" {
                let thread = chatKey("thread", WireKey(try item.value["thread"].text))
                if chat[thread] == nil, let removed = selected[thread] {
                    discarded.append(item)
                    chat[key] = nil
                    selected[key]!.version = try DeltaFormat.join([selected[key]!.version, removed.version])
                }
            }
            if !discarded.isEmpty {
                var shared = Set<String>(), opaque = false
                for row in chat.values where row.kind == "turn" {
                    let files = ChatTurnFile.readWire(try? row.value["att"].text) { _ in opaque = true }
                    shared.formUnion((files ?? []).map(\.file))
                }
                for row in discarded where !opaque {
                    let version = selected[row.key]!.version
                    for file in ChatTurnFile.readWire(try? row.value["att"].text) ?? [] {
                        let path = WireKey("attach/" + file.file), key = WireKey("file/" + path.text)
                        guard !shared.contains(file.file), let suffix = file.file.lastIndex(of: "-"),
                              file.file[..<suffix] == ChatTurnFile.prefix + row.id.text,
                              let prior = selected[key], DeltaFormat.before(prior.version, version),
                              all.allSatisfy({ $0[key]?.paths.contains(path) != true || $0[row.key]?.value == row.value.bytes }) else { continue }
                        files[path] = nil
                        selected[key]?.version = version
                    }
                }
            }
            try aggregate(conversationFile, chatBytes(chat), semantic: true)
        }
        let (tutorData, tutorVersions) = try mergeTutor(images, all)
        if let tutorData { try aggregate(tutorFile, tutorData, semantic: true) }
        if images.contains(where: { $0.files[order] != nil }) || layout.order != Array(slots.indices) {
            try aggregate(order, DeltaJSON.obj([("version", .number("1")), ("slots", .array(layout.order.map { .number(String($0)) }))]).bytes)
        }
        let hiddenSlots = try slots.filter { images[try group("slot/\($0.slot)").image].hidden.contains($0.slot) }.map(\.slot)
        if images.contains(where: { $0.files[hidden] != nil }) || !hiddenSlots.isEmpty {
            try aggregate(hidden, DeltaJSON.obj([("version", .number("1")), ("slots", .array(hiddenSlots.map { .number(String($0)) }))]).bytes)
        }
        let recordings = selected.filter { $0.key.text.hasPrefix("recording/") }
        let removed = recordings.filter { $0.value.value == Data("deleted".utf8) }.map { String($0.key.text.dropFirst(10)) }.sorted()
        let rows = images.flatMap { $0.recordings.recordings }
        func number(_ name: String) -> Int { rows.filter { $0.file == name }.map(\.number).min() ?? 1 }
        let live = try recordings.filter { $0.value.value != Data("deleted".utf8) }.map { key, g -> RecordingNames.Row in
            guard let row = images[g.image].recordings.recordings.first(where: { $0.file == String(key.text.dropFirst(10)) }) else { throw DeltaFormat.bad }; return row
        }.sorted { a,b in number(a.file) != number(b.file) ? number(a.file) < number(b.file) : earlier(a.file, b.file) }
        var next = max(images.map { $0.recordings.next }.max() ?? 1, (rows.map(\.number).max() ?? 0) + 1), used = Set<Int>()
        let repaired = try live.map { row -> RecordingNames.Row in
            var n = number(row.file)
            if !used.insert(n).inserted { n = next; next += 1; used.insert(n) }
            guard next <= Int32.max else { throw DeltaFormat.bad }
            return RecordingNames.Row(file: row.file, number: n, title: row.title, transcripts: row.transcripts)
        }.sorted { earlier($0.file, $1.file) }
        if images.contains(where: { $0.files[names] != nil }) || !repaired.isEmpty {
            let data = DeltaJSON.obj([("version", .number("1")), ("next", .number(String(next))), ("recordings", .array(repaired.map { row in
                .obj([("file", .string(row.file)), ("number", .number(String(row.number))), ("title", row.title.map(DeltaJSON.string) ?? .null), ("transcripts", .array(row.transcripts.map(linkJSON)))])
            }))]).bytes
            try aggregate(names, data, semantic: true)
        }
        if images.contains(where: { $0.files[deleted] != nil }) || !removed.isEmpty {
            try aggregate(deleted, DeltaJSON.obj([("version", .number("1")), ("recordings", .array(removed.map(DeltaJSON.string)))]).bytes)
        }
        let result = DeltaFormat.Manifest(id: layout.manifest.id, clock: try DeltaFormat.join(images.map { $0.manifest.clock }),
            files: files.map { DeltaFormat.FileRef(path: $0.key, ref: $0.value) }.sorted { $0.path < $1.path }, slots: slots,
            revisions: selected.filter { !$0.key.text.hasPrefix("slot/") }.mapValues(\.version).merging(tutorVersions) { _, b in b })
        return Result(manifest: result, bytes: bytes)
    }
}
