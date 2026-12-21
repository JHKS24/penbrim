import Foundation
import PDFKit

public struct LibrarySearch: Sendable, Equatable {
    public let words: [String]
    public let tags: [String]

    public init(_ query: String) {
        var words: [String] = [], tags: [String] = []
        for piece in query.split(whereSeparator: { $0.isWhitespace }) {
            if piece.hasPrefix("#") {
                let name = piece.drop { $0 == "#" }
                if !name.isEmpty { tags.append(NoteTags.key(String(name))) }
            } else {
                words.append(Self.fold(String(piece)))
            }
        }
        self.words = words
        self.tags = tags
    }

    public var isEmpty: Bool { words.isEmpty && tags.isEmpty }

    public var searchesText: Bool { !words.isEmpty }

    public static func fold(_ text: String) -> String {
        text.precomposedStringWithCanonicalMapping.folding(options: [.caseInsensitive, .diacriticInsensitive, .widthInsensitive], locale: nil)
    }

    public func tagsMatch(_ noteTags: [String]) -> Bool {
        guard !tags.isEmpty else { return true }
        let keys = noteTags.map(NoteTags.key)
        return tags.allSatisfy { wanted in keys.contains { $0.hasPrefix(wanted) } }
    }

    public func namesMatch(title: String, folder: String, kind: String, tags noteTags: [String]) -> Bool {
        guard tagsMatch(noteTags) else { return false }
        guard !words.isEmpty else { return true }
        let hay = Self.fold(([title, folder, kind] + noteTags).joined(separator: "\n"))
        return words.allSatisfy { hay.contains($0) }
    }

    func pageMatches(_ page: String) -> Bool { words.allSatisfy { page.contains($0) } }
}

public struct TextHit: Sendable, Equatable {
    public let id: String
    public let position: Int
}

public actor LibraryTextIndex {
    public static let shared = LibraryTextIndex()

    private struct Entry {
        let stamp: String
        let pages: [String]
        let size: Int
        var used: UInt64
    }

    private var entries: [String: Entry] = [:]
    private var clock: UInt64 = 0
    private var total = 0
    private let limit: Int
    public private(set) var reads = 0

    public init(limit: Int = 32_000_000) { self.limit = limit }

    public func search(_ search: LibrarySearch, in notes: [LocalNote], library: NoteLibrary,
                       progress: (@Sendable ([TextHit]) -> Void)? = nil) async -> [TextHit]? {
        guard search.searchesText else { return [] }
        var hits: [TextHit] = []
        var reported = ContinuousClock.now
        for note in notes where !note.driveOnly {
            if Task.isCancelled { return nil }
            guard let pages = pages(note, library: library) else { return nil }
            if let position = pages.firstIndex(where: search.pageMatches) { hits.append(TextHit(id: note.id, position: position)) }
            if let progress, ContinuousClock.now - reported > .milliseconds(150) {
                reported = .now
                progress(hits)
            }
        }
        return hits
    }

    public func keep(only ids: Set<String>) {
        for (id, entry) in entries where !ids.contains(id) {
            total -= entry.size
            entries[id] = nil
        }
    }

    private func pages(_ note: LocalNote, library: NoteLibrary) -> [String]? {
        let stamp = note.sha + ":" + String((try? library.editGeneration(id: note.id)) ?? -1)
        clock += 1
        if var entry = entries[note.id], entry.stamp == stamp {
            entry.used = clock
            entries[note.id] = entry
            return entry.pages
        }
        guard let fresh = library.note(id: note.id), !fresh.driveOnly else { return [] }
        guard let pages = NoteContent(note: fresh).searchText() else { return nil }
        reads += 1
        let size = pages.reduce(0) { $0 + $1.utf16.count }
        if let old = entries[note.id] { total -= old.size }
        entries[note.id] = Entry(stamp: stamp, pages: pages, size: size, used: clock)
        total += size
        while total > limit, let oldest = entries.filter({ $0.key != note.id }).min(by: { $0.value.used < $1.value.used }) {
            total -= oldest.value.size
            entries[oldest.key] = nil
        }
        return pages
    }
}

extension NoteContent {
    func searchText() -> [String]? {
        let document = note.kind == .pdf ? note.pdfURL.flatMap(PDFDocument.init(url:)) : nil
        let stuck = Dictionary(grouping: note.pageNotes(), by: \.slot)
        var pages: [String] = []
        for slot in order {
            if Task.isCancelled { return nil }
            var parts = textBoxes(slot: slot).map(\.text)
            parts += (stuck[slot] ?? []).map { $0.title.isEmpty ? $0.body : $0.title + "\n" + $0.body }
            if let document, let source = sourcePage(slot), let text = document.page(at: source)?.string { parts.append(text) }
            pages.append(LibrarySearch.fold(parts.joined(separator: "\n")))
        }
        return pages
    }
}
