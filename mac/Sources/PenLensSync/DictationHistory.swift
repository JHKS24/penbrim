import Foundation

public struct VocabularyTerm: Codable, Equatable, Sendable {
    public var heard: String
    public var word: String
    public var sentence: String
    public var meaning: String
    public var alternate: String
    public var source: String
    public var action: String
    public var at: Int64

    public init(word: String, alternate: String = "", meaning: String = "") {
        self.heard = word
        self.word = word
        self.sentence = ""
        self.meaning = meaning
        self.alternate = alternate
        self.source = ""
        self.action = "save"
        self.at = Int64(Date().timeIntervalSince1970 * 1000)
    }

    public var title: String { alternate.isEmpty ? word : "\(word) (\(alternate))" }
    public var corrected: Bool { heard.lowercased() != word.lowercased() }
    public var link: URL? {
        guard source.wholeMatch(of: /Q[0-9]+/) != nil else { return nil }
        return URL(string: "https://www.wikidata.org/wiki/\(source)")
    }
}

public struct DictationEdit: Codable, Equatable, Sendable {
    public let at: Int64
    public let text: String
}

public struct DictationSession: Codable, Equatable, Identifiable, Sendable {
    public let id: String
    public let at: Int64
    public let origin: String
    public let original: String
    public fileprivate(set) var history: [VocabularyTerm]
    public fileprivate(set) var edits: [DictationEdit] = []
    private enum CodingKeys: CodingKey { case id, at, origin, original, history }

    public var latest: [VocabularyTerm] {
        var keys: [String] = [], entries: [String: VocabularyTerm] = [:]
        for term in history where term.action != "search" {
            let key = term.heard.lowercased()
            if term.action == "lookup", let current = entries[key], current.action == "save" || current.action == "hold" { continue }
            if entries[key] == nil { keys.append(key) }
            entries[key] = term
        }
        return keys.compactMap { entries[$0] }
    }

    public var revised: String {
        let text = edits.last?.text ?? original
        let saved = latest.filter { $0.action == "save" && $0.corrected && !$0.heard.isEmpty && $0.at > (edits.last?.at ?? 0) }
        guard !saved.isEmpty else { return text }
        let words = Dictionary(uniqueKeysWithValues: saved.map { ($0.heard.lowercased(), $0.word) })
        let keys = words.keys.sorted { $0.utf16.count > $1.utf16.count }.map(NSRegularExpression.escapedPattern).joined(separator: "|")
        let pattern = #"(?<![\p{L}\d])(?:\#(keys))(?=(?:이란|이라는|에서|으로|은|는|가|이|을|를|에|와|과|의|도|란)?(?:[^\p{L}\d]|$))"#
        guard let regex = try? NSRegularExpression(pattern: pattern, options: .caseInsensitive) else { return text }
        let result = NSMutableString(string: text)
        for match in regex.matches(in: text, range: NSRange(location: 0, length: result.length)).reversed() {
            if let replacement = words[result.substring(with: match.range).lowercased()] {
                result.replaceCharacters(in: match.range, with: replacement)
            }
        }
        return result as String
    }

    public static func export(_ sessions: [DictationSession]) throws -> Data {
        let rows: [[String: Any]] = sessions.map { session in
            let history: [[String: Any]] = session.history.map { term in
                ["at": term.at, "action": term.action, "heard": term.heard, "word": term.word, "sentence": term.sentence,
                 "meaning": term.meaning, "alternate": term.alternate, "source": term.source, "link": term.link?.absoluteString ?? ""]
            }
            let edits: [[String: Any]] = session.edits.map { ["at": $0.at, "text": $0.text] }
            return ["id": session.id, "at": session.at, "origin": session.origin, "original": session.original,
                    "revised": session.revised, "history": history, "edits": edits]
        }
        return try JSONSerialization.data(withJSONObject: ["sessions": rows], options: [.prettyPrinted, .sortedKeys])
    }

    static let prefix = "penlens-speech-v1-"
    fileprivate static let writer = UUID().uuidString.lowercased()
    fileprivate var filename: String { Self.prefix + id + ".json" }
}

private struct DictationChanges: Codable {
    var history: [VocabularyTerm] = []
    var edits: [DictationEdit] = []
}

public enum DictationDecision: Sendable {
    case term(VocabularyTerm)
    case revise(String)
    case remove
}

extension NoteLibrary {
    public func dictations(id: String) throws -> (sessions: [DictationSession], damaged: Bool) {
        try NoteFiles.lock.withLock {
            guard let note = note(id: id), !note.driveOnly else { throw NoteEditError(.edt063) }
            let files = try NoteAttachments(note)
            let prefix = DictationSession.prefix
            let rows = files.rows.filter { $0.name.hasPrefix(prefix) && $0.name.hasSuffix(".json") }
            let groups = Dictionary(grouping: rows) { String($0.name.dropFirst(prefix.count).prefix(while: { $0 != "." })) }
            let decoder = JSONDecoder()
            var sessions: [DictationSession] = []
            var damaged = false
            for (key, group) in groups {
                guard UUID(uuidString: key) != nil, let base = group.first(where: { $0.name == prefix + key + ".json" }) else { continue }
                let directory = files.directory.appending(path: "attach")
                guard var session = try? decoder.decode(DictationSession.self, from: Data(contentsOf: directory.appending(path: base.file))),
                      session.id == key else { damaged = true; continue }
                let initial = session.history.count
                for row in group.sorted(by: { $0.name < $1.name }) where row.name != base.name {
                    guard let changes = try? decoder.decode(DictationChanges.self, from: Data(contentsOf: directory.appending(path: row.file))) else {
                        damaged = true
                        continue
                    }
                    session.history += changes.history
                    session.edits += changes.edits
                }
                session.history[initial...].sort { $0.at < $1.at }
                session.edits.sort { $0.at < $1.at }
                sessions.append(session)
            }
            sessions.sort { $0.at == $1.at ? $0.id < $1.id : $0.at > $1.at }
            return (sessions, damaged)
        }
    }

    public func addVocabulary(id: String, term: VocabularyTerm, origin: String) throws -> String {
        let session = DictationSession(id: UUID().uuidString.lowercased(), at: term.at, origin: origin, original: "", history: [term])
        try changeAttachments(id: id) { _, _ in [(session.filename, try JSONEncoder().encode(session))] }
        return session.id
    }

    public func review(id: String, session: DictationSession, _ decision: DictationDecision) throws {
        try changeAttachments(id: id) { note, files in
            let prefix = DictationSession.prefix + session.id + "."
            guard files.rows.contains(where: { $0.name == session.filename }) else { throw NoteEditError(.trn009) }
            if case .remove = decision {
                return files.rows.filter { $0.name.hasPrefix(prefix) && $0.name.hasSuffix(".json") }.map { ($0.name, nil) }
            }
            let name = prefix + DictationSession.writer + ".json"
            var changes = DictationChanges()
            if let url = note.attachmentURL(name) {
                changes = try JSONDecoder().decode(DictationChanges.self, from: Data(contentsOf: url))
            }
            let latest = max(session.at, session.history.map(\.at).max() ?? 0, session.edits.last?.at ?? 0,
                             changes.history.last?.at ?? 0, changes.edits.last?.at ?? 0)
            let at = max(Int64(Date().timeIntervalSince1970 * 1000), latest &+ 1)
            switch decision {
            case .term(var entry):
                entry.at = at
                changes.history.append(entry)
            case .revise(let text):
                let value = text.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !value.isEmpty, value != session.revised else { return [] }
                changes.edits.append(DictationEdit(at: at, text: value))
            case .remove: return []
            }
            return [(name, try JSONEncoder().encode(changes))]
        }
    }
}
