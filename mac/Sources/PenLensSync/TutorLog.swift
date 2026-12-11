import Foundation

public struct Region: Equatable, Sendable, Codable {
    public let left: Float, top: Float, right: Float, bottom: Float
    public init(_ left: Float, _ top: Float, _ right: Float, _ bottom: Float) {
        self.left = left; self.top = top; self.right = right; self.bottom = bottom
    }
    public init(from decoder: any Decoder) throws {
        var a = try decoder.unkeyedContainer()
        left = try a.decode(Float.self); top = try a.decode(Float.self)
        right = try a.decode(Float.self); bottom = try a.decode(Float.self)
    }
    public func encode(to encoder: any Encoder) throws {
        var a = encoder.unkeyedContainer()
        try a.encode(left); try a.encode(top); try a.encode(right); try a.encode(bottom)
    }
}

public struct TutorLogStep: Equatable, Sendable, Codable {
    public let region: Region?
    public let mark: String
    public init(region: Region?, mark: String) { self.region = region; self.mark = mark }
    public func encode(to encoder: any Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(region, forKey: .region); try c.encode(mark, forKey: .mark)
    }
}
public struct TutorSession: Equatable, Sendable, Codable {
    public let id: String, at: Int64, slot: Int, page: Int, kind: String
    public let question: String, by: String, raw: String, steps: [TutorLogStep]
    public var pinned: Bool
    private enum CodingKeys: String, CodingKey { case id, at, slot, page, kind, question, by, raw, steps, pinned }
    public init(id: String, at: Int64, slot: Int, page: Int, kind: String, question: String, by: String, raw: String, steps: [TutorLogStep], pinned: Bool = false) {
        self.id = id; self.at = at; self.slot = slot; self.page = page; self.kind = kind
        self.question = question; self.by = by; self.raw = raw; self.steps = steps; self.pinned = pinned
    }
    public init(from decoder: any Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id); at = try c.decode(Int64.self, forKey: .at)
        slot = try c.decode(Int.self, forKey: .slot); page = try c.decode(Int.self, forKey: .page)
        kind = try c.decode(String.self, forKey: .kind); question = try c.decode(String.self, forKey: .question)
        by = try c.decode(String.self, forKey: .by); raw = try c.decode(String.self, forKey: .raw)
        steps = try c.decode([TutorLogStep].self, forKey: .steps)
        pinned = try c.decodeIfPresent(Bool.self, forKey: .pinned) ?? false
    }
    public func encode(to encoder: any Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(id, forKey: .id); try c.encode(at, forKey: .at)
        try c.encode(slot, forKey: .slot); try c.encode(page, forKey: .page)
        try c.encode(kind, forKey: .kind); try c.encode(question, forKey: .question)
        try c.encode(by, forKey: .by); try c.encode(raw, forKey: .raw); try c.encode(steps, forKey: .steps)
        if pinned { try c.encode(true, forKey: .pinned) }
    }
}
public struct TutorMemoryEntry: Equatable, Sendable, Codable {
    public let id: String, at: Int64, tag: String, text: String
    public init(id: String, at: Int64, tag: String, text: String) { self.id = id; self.at = at; self.tag = tag; self.text = text }
}
public struct TutorLog: Equatable, Sendable, Codable {
    var version = 1
    public var keep: Bool?
    public var sessions: [TutorSession]
    public var memory: [TutorMemoryEntry]
    public init(keep: Bool? = nil, sessions: [TutorSession] = [], memory: [TutorMemoryEntry] = []) {
        self.keep = keep; self.sessions = sessions; self.memory = memory
    }
}

struct TutorAttachments {
    let library: NoteLibrary
    init(documents: URL) { library = NoteLibrary(root: documents) }
    func read(_ id: String, _ name: String) -> Data? { library.note(id: id)?.attachment(name) }
    func write(_ id: String, _ name: String, _ data: Data?) throws {
        try NoteFiles.lock.withLock {
            guard let note = library.note(id: id), !note.driveOnly else { throw NoteEditError("노트를 먼저 받아 주세요.") }
            var record = try LocalEdits.read(in: note.directory) ?? LocalEdits(base: note.sha,
                since: Int64(Date().timeIntervalSince1970 * 1000), generation: try library.editGeneration(id: id))
            let previous = record.generation
            record.generation += 1
            try record.write(in: note.directory)
            try NoteAttachments(note).publish([(name, data)])
            NoteFiles.attachmentChanged(in: note.directory, from: previous, to: record.generation)
            library.edited(id: id)
        }
    }
}

public struct TutorLogStore {
    public static let name = "penlens-tutor-v1.json"
    static let cap = 4 * 1024 * 1024
    let attachments: TutorAttachments
    public init(documents: URL) { attachments = TutorAttachments(documents: documents) }
    public static func isReservedFilename(_ name: String) -> Bool { name == Self.name }
    public func read(_ noteId: String) -> TutorLog {
        guard let data = attachments.read(noteId, Self.name), data.count <= Self.cap,
              var log = try? JSONDecoder().decode(TutorLog.self, from: data), log.version == 1 else { return TutorLog() }
        log.sessions = Self.cappedSessions(log.sessions)
        log.memory = Array(log.memory.sorted { $0.at < $1.at }.suffix(200))
        return log
    }
    public func choose(_ noteId: String, keep: Bool) throws {
        try update(noteId) { $0.keep = keep; if !keep { $0.sessions = [] } }
    }
    @discardableResult public func append(_ noteId: String, session: TutorSession) throws -> Bool {
        try NoteFiles.lock.withLock {
            var log = read(noteId)
            guard log.keep == true else { return false }
            if let index = log.sessions.firstIndex(where: { $0.id == session.id }) { log.sessions[index] = session }
            else { log.sessions.append(session) }
            try save(noteId, log); return true
        }
    }
    public func pin(_ noteId: String, id: String, pinned: Bool) throws {
        try NoteFiles.lock.withLock {
            var log = read(noteId)
            guard let index = log.sessions.firstIndex(where: { $0.id == id }) else { return }
            log.sessions[index].pinned = pinned
            try save(noteId, log)
        }
    }
    public func removeSession(_ noteId: String, id: String) throws { try update(noteId) { $0.sessions.removeAll { $0.id == id } } }
    @discardableResult public func remember(_ noteId: String, tag: String, text: String) throws -> TutorMemoryEntry {
        let entry = TutorMemoryEntry(id: UUID().uuidString, at: Int64(Date().timeIntervalSince1970 * 1000), tag: tag, text: text)
        try NoteFiles.lock.withLock {
            var log = read(noteId)
            guard log.memory.count < 200 else { throw NoteEditError("Tutor memory already has 200 entries.") }
            log.memory.append(entry); try save(noteId, log)
        }
        return entry
    }
    public func forget(_ noteId: String, memoryId: String) throws { try update(noteId) { $0.memory.removeAll { $0.id == memoryId } } }
    public func memoryEverywhere(_ allNoteIds: [String]) -> [TutorMemoryEntry] { allNoteIds.flatMap { read($0).memory } }
    public static func contextFor(_ log: TutorLog, slot: Int, budget: Int = 3000, excludingSessionIDs: Set<String> = []) -> String {
        var out = ""
        let ordered = log.sessions.filter { !excludingSessionIDs.contains($0.id) }.sorted { a, b in
            if (a.slot == slot) != (b.slot == slot) { return a.slot == slot }; return a.at > b.at
        }
        for s in ordered {
            let part = "Q: \(s.question)\nA: \(TutorScript.plain(s.raw))"
            let next = out.isEmpty ? part : out + "\n\n" + part
            if next.utf16.count > budget { break }; out = next
        }
        return out
    }
    private func update(_ id: String, _ change: (inout TutorLog) -> Void) throws {
        try NoteFiles.lock.withLock { var log = read(id); change(&log); try save(id, log) }
    }
    private func save(_ id: String, _ input: TutorLog) throws {
        var log = input
        log.sessions = Self.cappedSessions(log.sessions)
        log.memory.sort { $0.at < $1.at }
        var data = try JSONEncoder().encode(log)
        while data.count > Self.cap, !log.sessions.isEmpty {
            log.sessions.remove(at: log.sessions.indices.min { log.sessions[$0].at < log.sessions[$1].at }!)
            data = try JSONEncoder().encode(log)
        }
        guard data.count <= Self.cap else { throw NoteEditError("Tutor memory exceeds 4 MB.") }
        try attachments.write(id, Self.name, data)
    }
    private static func cappedSessions(_ input: [TutorSession]) -> [TutorSession] {
        var sessions = input
        while sessions.count > 300 { sessions.remove(at: sessions.indices.min { sessions[$0].at < sessions[$1].at }!) }
        return sessions
    }
}
