import CryptoKit
import Foundation

public struct NotePDFParts: Codable, Sendable, Equatable {
    struct Page: Codable, Sendable, Equatable {
        let slot: Int
        let source: Int?
        let file: String?
        let strokes: [UInt64]
        let pictures: [String]
        let texts: [String: String]
    }
    var pages: [Page]

    func only(_ slots: [Int]) -> NotePDFParts { NotePDFParts(pages: pages.filter { slots.contains($0.slot) }) }

    public func remain(in content: NoteContent) -> Bool {
        let shown = Set(content.order)
        return pages.allSatisfy { shown.contains($0.slot) && content.keeps($0) }
    }

    static func digest(_ data: Data) -> String { SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined() }

    static func mark(_ stroke: InkStroke) -> UInt64 {
        var hash: UInt64 = 0xcbf2_9ce4_8422_2325
        func add(_ value: UInt32) {
            hash ^= UInt64(value)
            hash = hash &* 0x0000_0100_0000_01b3
            hash ^= hash >> 29
        }
        stroke.tool.rawValue.utf8.forEach { add(UInt32($0)) }
        stroke.brush.rawValue.utf8.forEach { add(UInt32($0)) }
        add(stroke.color); add(stroke.width.bitPattern); add(UInt32(truncatingIfNeeded: stroke.gradient))
        for point in stroke.points { add(point.x.bitPattern); add(point.y.bitPattern); add(point.pressure.bitPattern) }
        return hash
    }
}

extension NoteContent {
    func pdfPart(slot: Int) -> NotePDFParts.Page {
        lock.withLock {
            NotePDFParts.Page(slot: slot, source: note.kind == .pdf ? pdfSources[slot] ?? slot : nil,
                              file: unreadInk(slot: slot).map(NotePDFParts.digest), strokes: strokes(slot: slot).map(NotePDFParts.mark),
                              pictures: (images[slot] ?? []).map(\.id),
                              texts: Dictionary((texts[slot] ?? []).map { ($0.id, $0.text) }, uniquingKeysWith: { _, last in last }))
        }
    }

    func same(_ page: NotePDFParts.Page) -> Bool {
        let now = pdfPart(slot: page.slot)
        return now.source == page.source && now.strokes == page.strokes && now.pictures == page.pictures && now.texts == page.texts
    }

    func keeps(_ page: NotePDFParts.Page) -> Bool {
        lock.withLock {
            guard page.source == (note.kind == .pdf ? pdfSources[page.slot] ?? page.slot : nil),
                  Set((images[page.slot] ?? []).map(\.id)).isSuperset(of: page.pictures) else { return false }
            let written = Dictionary((texts[page.slot] ?? []).map { ($0.id, $0.text) }, uniquingKeysWith: { _, last in last })
            guard page.texts.allSatisfy({ id, text in text.isEmpty || written[id]?.contains(text) == true }) else { return false }
            if let file = page.file, let now = unreadInk(slot: page.slot), NotePDFParts.digest(now) == file { return true }
            var left = Dictionary(strokes(slot: page.slot).map { (NotePDFParts.mark($0), 1) }, uniquingKeysWith: +)
            return page.strokes.allSatisfy { mark in
                guard let count = left[mark], count > 0 else { return false }
                left[mark] = count - 1
                return true
            }
        }
    }
}
