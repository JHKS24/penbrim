import Foundation

public struct FreshNote: Equatable, Sendable {
    public let name: String
    public let received: Date
    public let paper: [String: Data]

    public init(_ note: LocalNote) {
        name = note.name; received = note.received; paper = Self.paper(of: note)
    }

    static func paper(of note: LocalNote) -> [String: Data] {
        var found: [String: Data] = [:]
        for name in NoteStyle.attachmentNames { if let data = note.attachment(name) { found[name] = data } }
        return found
    }

    static func inkReadable(_ note: LocalNote) -> Bool {
        (0..<max(1, note.pages)).allSatisfy { page in
            let file = note.directory.appending(path: "ink/\(page).json")
            guard FileManager.default.fileExists(atPath: file.path) else { return true }
            guard let data = try? Data(contentsOf: file) else { return false }
            return (try? Ink.decode(data)) != nil
        }
    }

    public func untouched(_ note: LocalNote) -> Bool {
        guard note.kind == .note, !note.driveOnly, note.name == name, note.received == received, note.pages <= 1,
              Self.paper(of: note) == paper, note.attachmentsOnlyPaper(), note.recordingItems().isEmpty, Self.inkReadable(note) else { return false }
        return NoteContent(note: note).isBlank
    }
}

extension NoteLibrary {
    public func discardFresh(id: String, _ fresh: FreshNote) throws -> Bool {
        try NoteFiles.lock.withLock {
            guard let note = note(id: id), fresh.untouched(note) else { return false }
            try permanentlyDeleteNote(id: id)
            return true
        }
    }
}
