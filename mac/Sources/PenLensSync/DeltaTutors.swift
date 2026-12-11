import Foundation

extension DeltaMerge {
    static let tutorFile = WireKey("attach/penlens-tutor-v1.json")
    static let tutorRevision = WireKey("file/" + tutorFile.text)
    static let tutorPrefix = "file/attach/penlens-tutor-v1-"
    static let tutorKeep = WireKey(tutorPrefix + "keep")
    struct TutorEntity: Sendable {
        let kind: String, id: String, value: DeltaJSON
        var key: WireKey { WireKey(tutorPrefix + kind + "-" + DeltaFormat.hash(Data(id.utf8))) }
    }
    static func isTutorKey(_ key: WireKey) -> Bool { key == tutorRevision || key.text.hasPrefix(tutorPrefix) }
    static func tutorEntities(_ data: Data?) throws -> [WireKey: TutorEntity] {
        guard let data else { return [:] }
        let json = try DeltaJSON.parse(data, limit: Int64(data.count))
        guard try json["version"].integer == 1 else { throw DeltaFormat.bad }
        var rows: [WireKey: TutorEntity] = [:]
        for (kind, table) in [("session", "sessions"), ("memory", "memory")] {
            for value in try json[table].items {
                let entity = TutorEntity(kind: kind, id: try value["id"].text, value: value)
                rows[entity.key] = entity
            }
        }
        return rows
    }
    static func mergeTutor(_ images: [Image], _ groups: [[WireKey: Group]]) throws -> (Data?, [WireKey: DeltaClock]) {
        guard images.contains(where: { $0.files[tutorFile] != nil }) else { return (nil, [:]) }
        var versions: [WireKey: DeltaClock] = [:], rows: [WireKey: TutorEntity] = [:]
        var keep: DeltaJSON = .null
        let keys = Set(groups.flatMap { $0.keys }).filter(isTutorKey).sorted()
        for key in keys {
            let candidates = groups.compactMap { $0[key] }
            let frontier = candidates.filter { a in !candidates.contains { DeltaFormat.before(a.version, $0.version) } }
            versions[key] = try DeltaFormat.join(frontier.map(\.version))
            if key == tutorRevision { continue }
            if key == tutorKeep {
                let choices = candidates.contains { $0.value == Data("false".utf8) } ? candidates.filter { $0.value == Data("false".utf8) } : frontier
                keep = try DeltaJSON.parse(choices.map(\.value).sorted { $0.lexicographicallyPrecedes($1) }[0], limit: 16)
                continue
            }
            if frontier.contains(where: { $0.value == Data("deleted".utf8) }) { continue }
            let entries = frontier.compactMap { images[$0.image].tutor[key] }
                .sorted { $0.value.bytes.lexicographicallyPrecedes($1.value.bytes) }
            guard var winner = entries.first else { continue }
            if winner.kind == "session" {
                func regions(_ e: TutorEntity) throws -> Int {
                    try e.value["steps"].items.filter { try $0["region"].bytes != Data("null".utf8) }.count
                }
                for e in entries.dropFirst() where try regions(e) > regions(winner) { winner = e }
                var fields = try winner.value.fields
                if entries.contains(where: { (try? $0.value.fields[WireKey("pinned")]?.bytes) == Data("true".utf8) }) { fields[WireKey("pinned")] = .bool(true) }
                winner = TutorEntity(kind: winner.kind, id: winner.id, value: .object(fields))
            }
            rows[key] = winner
        }
        if keep.bytes == Data("false".utf8) {
            for (key, e) in rows where e.kind == "session" {
                rows[key] = nil
                versions[key] = try DeltaFormat.join([versions[key] ?? [:], versions[tutorKeep] ?? [:]])
            }
        }
        var body: [WireKey: DeltaJSON] = [WireKey("version"): .number("1")]
        if keep.bytes != Data("null".utf8) { body[WireKey("keep")] = keep }
        for (kind, table) in [("session", "sessions"), ("memory", "memory")] {
            body[WireKey(table)] = .array(rows.sorted { $0.key < $1.key }.map(\.value).filter { $0.kind == kind }.map(\.value))
        }
        return (DeltaJSON.object(body).bytes, versions)
    }
}
