import Foundation

struct OpenAIArchiveQueue {
    struct Entry: Codable {
        let id: String
        let space: String
        let thread: String
        let conversation: String
        let question: String
        let context: String
        let answer: String
    }
    let directory: URL
    func enqueue(_ entry: Entry) throws {
        try NoteFiles.atomic(JSONEncoder().encode(entry), to: directory.appending(path: entry.id + ".json"))
    }
    func pending() throws -> [Entry] {
        guard FileManager.default.fileExists(atPath: directory.path) else { return [] }
        return try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "json" }.sorted { $0.lastPathComponent < $1.lastPathComponent }
            .map { try JSONDecoder().decode(Entry.self, from: Data(contentsOf: $0)) }
    }
    func complete(_ entry: Entry) throws { try NoteFiles.remove(directory.appending(path: entry.id + ".json")) }
}
