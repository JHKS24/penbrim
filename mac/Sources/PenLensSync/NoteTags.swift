import CryptoKit
import Foundation

public enum NoteTags {
    public static let prefix = "penlens-ai-file-tag-v1-h"
    public static let limit = 20
    public static let maxLength = 24
    static let maxFile = 4 * 1024

    public static func clean(_ raw: String) -> String? {
        let name = raw.precomposedStringWithCanonicalMapping
            .trimmingCharacters(in: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "#")))
        guard (1...maxLength).contains(name.count),
              !name.unicodeScalars.contains(where: { CharacterSet.whitespacesAndNewlines.contains($0) || CharacterSet.controlCharacters.contains($0) })
        else { return nil }
        return name
    }

    public static func key(_ name: String) -> String {
        name.precomposedStringWithCanonicalMapping.lowercased().precomposedStringWithCanonicalMapping
    }

    public static func fileName(_ name: String) -> String {
        prefix + String(SHA256.hash(data: Data(name.precomposedStringWithCanonicalMapping.utf8)).hex.prefix(24)) + ".json"
    }

    public static func distinct(_ tags: [String]) -> [String] {
        var chosen: [String: String] = [:]
        for tag in tags {
            let k = key(tag)
            if let kept = chosen[k], !tag.utf8.lexicographicallyPrecedes(kept.utf8) { continue }
            chosen[k] = tag
        }
        return sorted(Array(chosen.values))
    }

    public static func isTagFile(_ name: String) -> Bool {
        guard name.hasPrefix(prefix), name.hasSuffix(".json") else { return false }
        let hash = name.dropFirst(prefix.count).dropLast(5)
        return hash.count == 24 && hash.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    public static func encode(_ name: String) -> Data {
        Data(TabletJSON.object([("tag", TabletJSON.quote(name)), ("version", "1")]).utf8)
    }

    public static func decode(name: String, data: Data?) -> String? {
        guard isTagFile(name), let data, data.count <= maxFile,
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any], object.count == 2,
              jsonNumber(object["version"])?.intValue == 1, jsonNumber(object["version"])?.doubleValue == 1,
              let tag = object["tag"] as? String, clean(tag) == tag, fileName(tag) == name else { return nil }
        return tag
    }

    public static func sorted(_ names: [String]) -> [String] {
        names.sorted { a, b in
            let order = a.compare(b, options: [.caseInsensitive, .numeric, .widthInsensitive])
            return order == .orderedSame ? a.utf8.lexicographicallyPrecedes(b.utf8) : order == .orderedAscending
        }
    }

    public static func colorIndex(_ name: String, count: Int = 5) -> Int {
        var hash: UInt32 = 2_166_136_261
        for byte in key(name).utf8 {
            hash ^= UInt32(byte)
            hash = hash &* 16_777_619
        }
        return Int(hash % UInt32(max(count, 1)))
    }

    public static func colorTable(_ names: [String], count: Int = 5) -> [String: Int] {
        let count = max(count, 1)
        var table: [String: Int] = [:], used = Set<Int>()
        for name in names {
            let k = key(name)
            guard table[k] == nil else { continue }
            if used.count == count { used.removeAll() }
            let own = colorIndex(name, count: count)
            let index = (0..<count).map { (own + $0) % count }.first { !used.contains($0) } ?? own
            used.insert(index)
            table[k] = index
        }
        return table
    }

    static func changes(_ note: LocalNote, _ attachments: NoteAttachments, add: [String], remove: [String]) throws -> [(String, Data?)] {
        let names = Set(attachments.rows.map(\.name))
        var current: [String: [String]] = [:]
        for name in names.sorted() where isTagFile(name) {
            if let tag = decode(name: name, data: note.attachment(name)) { current[key(tag), default: []].append(name) }
        }
        var dropped = Set<String>(), adding: [String: String] = [:]
        for raw in remove {
            guard let tag = clean(raw), current[key(tag)] != nil else { continue }
            dropped.insert(key(tag))
        }
        for raw in add {
            guard let tag = clean(raw) else { throw NoteEditError(.edt018) }
            let k = key(tag)
            if current[k] != nil { dropped.remove(k); continue }
            guard adding[k] == nil, !names.contains(fileName(tag)) else { continue }
            adding[k] = tag
        }
        guard current.count - dropped.count + adding.count <= limit || adding.isEmpty else {
            throw NoteEditError(.edt060)
        }
        let removals = dropped.sorted().flatMap { current[$0] ?? [] }.map { ($0, Data?.none) }
        let additions = adding.keys.sorted().map { k in (fileName(adding[k]!), Optional(encode(adding[k]!))) }
        return removals + additions
    }
}

func jsonNumber(_ value: Any?) -> NSNumber? {
    guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else { return nil }
    return number
}

public struct TagDraft: Equatable, Sendable {
    public enum Added: Equatable, Sendable { case done, invalid, full }

    public let before: [String]
    public let carried: [String: Int]
    public let noteCount: Int
    public private(set) var added: [String] = []
    public private(set) var removed: Set<String> = []

    public init(tags: [[String]]) {
        var spellings: [String] = [], carried: [String: Int] = [:]
        for list in tags {
            for tag in list {
                let key = NoteTags.key(tag)
                if carried[key] == nil { spellings.append(tag) }
                carried[key, default: 0] += 1
            }
        }
        before = NoteTags.distinct(spellings)
        self.carried = carried
        noteCount = tags.count
    }

    public var shown: [String] { NoteTags.distinct(before.filter { !removed.contains(NoteTags.key($0)) } + added) }

    public func partial(_ tag: String) -> Bool {
        let key = NoteTags.key(tag)
        return noteCount > 1 && (carried[key] ?? 0) < noteCount && !added.contains { NoteTags.key($0) == key }
    }

    public mutating func add(_ raw: String) -> Added {
        guard let name = NoteTags.clean(raw) else { return .invalid }
        let key = NoteTags.key(name)
        let wasRemoved = removed.remove(key) != nil
        if let held = shown.first(where: { NoteTags.key($0) == key }) {
            if partial(held) { added.append(held) }
            return .done
        }
        if wasRemoved { return .done }
        if noteCount == 1, shown.count >= NoteTags.limit { return .full }
        added.append(name)
        return .done
    }

    public mutating func remove(_ tag: String) {
        let key = NoteTags.key(tag)
        added.removeAll { NoteTags.key($0) == key }
        if before.contains(where: { NoteTags.key($0) == key }) { removed.insert(key) }
    }

    public var removals: [String] { before.filter { removed.contains(NoteTags.key($0)) } }
}

public struct ReviewCard: Sendable, Equatable, Hashable, Identifiable {
    public let name: String
    public var front: String
    public var back: String
    public var slot: Int?
    public let createdAt: Int64
    public var id: String { name }

    public init(name: String, front: String, back: String, slot: Int?, createdAt: Int64) {
        self.name = name; self.front = front; self.back = back; self.slot = slot; self.createdAt = createdAt
    }

    public static func make(front: String, back: String, slot: Int?, at date: Date = Date()) -> ReviewCard {
        ReviewCard(name: ReviewCardFiles.newName(), front: front, back: back, slot: slot,
                   createdAt: Int64((date.timeIntervalSince1970 * 1000).rounded()))
    }
}

public enum ReviewCardFiles {
    public static let prefix = "penlens-ai-file-card-v1-h"
    public static let limit = 200
    public static let maxFront = 500
    public static let maxBack = 4_000
    static let maxFile = 64 * 1024

    public static func newName() -> String {
        prefix + UUID().uuidString.lowercased().replacingOccurrences(of: "-", with: "") + ".json"
    }

    public static func isCardFile(_ name: String) -> Bool {
        guard name.hasPrefix(prefix), name.hasSuffix(".json") else { return false }
        let hash = name.dropFirst(prefix.count).dropLast(5)
        return hash.count == 32 && hash.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    public static func encode(_ card: ReviewCard) -> Data {
        Data(TabletJSON.object([("back", TabletJSON.quote(card.back)), ("createdAt", String(card.createdAt)),
                                ("front", TabletJSON.quote(card.front)), ("slot", card.slot.map(String.init) ?? "null"),
                                ("version", "1")]).utf8)
    }

    public static func decode(name: String, data: Data?) -> ReviewCard? {
        guard isCardFile(name), let data, data.count <= maxFile,
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any], object.count == 5,
              jsonNumber(object["version"])?.doubleValue == 1,
              let front = object["front"] as? String, let back = object["back"] as? String,
              let created = jsonNumber(object["createdAt"]), created.doubleValue == Double(created.int64Value), created.int64Value > 0
        else { return nil }
        let slot: Int?
        switch object["slot"] {
        case is NSNull: slot = nil
        case let number as NSNumber where jsonNumber(number) != nil && number.doubleValue == Double(number.intValue) && number.intValue >= 0: slot = number.intValue
        default: return nil
        }
        let card = ReviewCard(name: name, front: front, back: back, slot: slot, createdAt: created.int64Value)
        return problem(card) == nil ? card : nil
    }

    public static func problem(_ card: ReviewCard) -> String? { problemCode(card)?.korean }

    public static func problemCode(_ card: ReviewCard) -> ErrorCode? {
        if card.front.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return .edt072 }
        if card.front.count > maxFront { return .edt073 }
        if card.back.count > maxBack { return .edt074 }
        return nil
    }

    public static func sorted(_ cards: [ReviewCard]) -> [ReviewCard] {
        cards.sorted { $0.createdAt != $1.createdAt ? $0.createdAt < $1.createdAt : $0.name.utf8.lexicographicallyPrecedes($1.name.utf8) }
    }

    static func change(_ note: LocalNote, _ attachments: NoteAttachments, card: ReviewCard?, previous: ReviewCard?) throws -> [(String, Data?)] {
        if let card, let problem = problemCode(card) { throw NoteEditError(problem) }
        guard let name = card?.name ?? previous?.name, isCardFile(name), card == nil || previous == nil || card!.name == previous!.name else {
            throw NoteEditError(.edt061)
        }
        let exists = attachments.rows.contains { $0.name.utf8.elementsEqual(name.utf8) }
        if let previous {
            guard exists, decode(name: name, data: note.attachment(name)) == previous else { throw ReviewCardChanged() }
        } else {
            guard !exists else { throw ReviewCardChanged() }
            let count = attachments.rows.filter { isCardFile($0.name) && decode(name: $0.name, data: note.attachment($0.name)) != nil }.count
            guard count < limit else { throw NoteEditError(.edt062) }
        }
        return [(name, card.map(encode))]
    }
}

public struct ReviewCardChanged: Error, LocalizedError, CustomStringConvertible, Sendable, CodedError {
    public var errorCode: ErrorCode { .edt075 }
    public var description: String { errorText() }
    public var errorDescription: String? { description }
}

extension LocalNote {
    public func tags() -> [String] {
        if driveOnly {
            guard let data = try? Data(contentsOf: directory.appending(path: "meta.json")),
                  let meta = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let list = meta["tags"] as? [String] else { return [] }
            return NoteTags.distinct(list.filter { NoteTags.clean($0) == $0 })
        }
        return NoteTags.distinct(manifest().compactMap { row -> String? in
            guard NoteTags.isTagFile(row.name) else { return nil }
            return NoteTags.decode(name: row.name, data: try? Data(contentsOf: directory.appending(path: "attach/\(row.file)")))
        })
    }

    public func reviewCards() -> [ReviewCard] {
        ReviewCardFiles.sorted(manifest().compactMap { row in
            guard ReviewCardFiles.isCardFile(row.name) else { return nil }
            return ReviewCardFiles.decode(name: row.name, data: try? Data(contentsOf: directory.appending(path: "attach/\(row.file)")))
        })
    }

    public func hasTagOrCardFiles() -> Bool {
        attachmentNames().contains { $0.hasPrefix(NoteTags.prefix) || $0.hasPrefix(ReviewCardFiles.prefix) }
    }
}

extension NoteLibrary {
    public func changeTags(id: String, add: [String] = [], remove: [String] = []) throws {
        try changeAttachments(id: id) { note, attachments in try NoteTags.changes(note, attachments, add: add, remove: remove) }
    }

    public func saveCard(id: String, _ card: ReviewCard, previous: ReviewCard? = nil) throws {
        try changeAttachments(id: id) { note, attachments in try ReviewCardFiles.change(note, attachments, card: card, previous: previous) }
    }

    public func removeCard(id: String, _ card: ReviewCard) throws {
        try changeAttachments(id: id) { note, attachments in try ReviewCardFiles.change(note, attachments, card: nil, previous: card) }
    }

    func changeAttachments(id: String, _ make: (LocalNote, NoteAttachments) throws -> [(String, Data?)]) throws {
        try NoteFiles.lock.withLock {
            guard let note = note(id: id), !note.driveOnly else { throw NoteEditError(.edt063) }
            let attachments = try NoteAttachments(note)
            let changes = try make(note, attachments)
            guard !changes.isEmpty else { return }
            var record = try LocalEdits.read(in: note.directory)
                ?? LocalEdits(base: note.sha, since: Int64((Date().timeIntervalSince1970 * 1000).rounded()), generation: try editGeneration(id: id))
            guard record.generation < Int64.max else { throw NoteEditError(.edt001) }
            let previous = record.generation
            record.generation += 1
            try record.write(in: note.directory)
            try attachments.publish(changes)
            NoteFiles.editorSafeChange(in: note.directory, from: previous, to: record.generation)
            edited(id: id, immediate: changes.contains { $0.0.hasPrefix(DictationSession.prefix) })
        }
    }
}
