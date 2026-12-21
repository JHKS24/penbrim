import Foundation

struct TrashMark: Codable, Equatable, Sendable {
    let at: Int64
    let trashed: Bool
    func newer(than old: Self?) -> Bool {
        guard let old else { return true }
        return at > old.at || (at == old.at && !trashed && old.trashed)
    }
}

struct TrashCatalog: Codable, Sendable {
    static let name = "penlens-trash-v1.json"
    var version = 1
    var marks: [String: TrashMark] = [:]
}

extension NoteLibrary.Management {
    func trashMark(_ id: String) -> TrashMark? {
        let hidden = trash.contains(id)
        guard hidden || trashTimes?[id] != nil else { return nil }
        return TrashMark(at: trashTimes?[id] ?? 1, trashed: hidden)
    }

    mutating func setTrash(_ id: String, _ hidden: Bool, at: Int64? = nil) {
        if hidden { trash.insert(id) } else { trash.remove(id) }
        let time = at ?? max((trashTimes?[id] ?? 0) + 1, Int64(Date().timeIntervalSince1970 * 1000))
        if trashTimes == nil { trashTimes = [:] }
        trashTimes?[id] = time
    }
}

extension BackupReader {
    func readTrash(_ folder: Folder) async throws -> TrashCatalog {
        guard let (data, _) = try await read(TrashCatalog.name, in: folder, limit: 4 << 20) else { return TrashCatalog() }
        guard let catalog = try? JSONDecoder().decode(TrashCatalog.self, from: data),
              catalog.version == 1, catalog.marks.allSatisfy({ Catalog.isNoteId($0.key) && (1...DeltaFormat.maxCounter).contains($0.value.at) }) else {
            throw DeltaFormat.bad
        }
        return catalog
    }

    func applyTrash(_ folder: Folder) async throws {
        let remote = try await readTrash(folder)
        guard !remote.marks.isEmpty else { return }
        try NoteFiles.lock.withLock {
            var state = try library.management()
            var changed = false
            for (id, mark) in remote.marks where mark.newer(than: state.trashMark(id)) && library.note(id: id) != nil {
                state.setTrash(id, mark.trashed, at: mark.at)
                changed = true
            }
            if changed { try library.saveManagement(state) }
        }
    }
}

extension NotePublisher {
    func publishTrash() async throws {
        guard let folder else { return }
        let state = try library.management()
        let ids = state.trash.union(state.trashTimes?.keys.map { $0 } ?? [])
        guard !ids.isEmpty else { return }
        var remote = try await reader.readTrash(folder)
        var changed = Set<String>()
        for id in ids {
            guard let mark = state.trashMark(id), mark.newer(than: remote.marks[id]), library.note(id: id) != nil else { continue }
            remote.marks[id] = mark
            changed.insert(id)
        }
        guard !changed.isEmpty else { return }
        guard try await control(TrashCatalog.name, bytes: JSONEncoder().encode(remote), replacing: folder.file(TrashCatalog.name)) else {
            throw SyncContention()
        }
        changedIDs.formUnion(changed)
    }
}
