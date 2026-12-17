import Foundation

extension NoteLibrary {
    @discardableResult
    public func changeTags(ids: [String], add: [String] = [], remove: [String] = []) -> [String: Error] {
        var failed: [String: Error] = [:]
        for id in ids {
            do { try changeTags(id: id, add: add, remove: remove) } catch { failed[id] = error }
        }
        return failed
    }

    @discardableResult
    public func removeTag(_ tag: String, ids: [String]) -> [String: Error] { changeTags(ids: ids, remove: [tag]) }

    public func renameTag(_ old: String, to new: String, ids: [String]) throws -> [String: Error] {
        guard let name = NoteTags.clean(new) else { throw NoteEditError(.edt018) }
        var failed: [String: Error] = [:]
        for id in ids {
            do {
                try changeAttachments(id: id) { note, attachments in
                    let removals = try NoteTags.changes(note, attachments, add: [], remove: [old])
                    guard !removals.isEmpty else { return [] }
                    guard NoteTags.key(name) == NoteTags.key(old) else {
                        return try NoteTags.changes(note, attachments, add: [name], remove: [old])
                    }
                    let file = NoteTags.fileName(name)
                    let others = removals.filter { $0.0 != file }
                    let present = removals.count != others.count
                    if !present, attachments.rows.contains(where: { $0.name == file }) { throw NoteEditError(.edt076) }
                    return present ? others : others + [(file, NoteTags.encode(name))]
                }
            } catch { failed[id] = error }
        }
        return failed
    }
}
