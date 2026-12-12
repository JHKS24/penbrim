import CoreGraphics
import Foundation
import PDFKit

public struct SearchHit: Sendable, Equatable {
    public let position: Int
    public let boxes: [CGRect]
    public let excerpt: String
}

extension NoteContent {
    public func search(_ query: String) -> [SearchHit] {
        lock.lock(); defer { lock.unlock() }
        let needle = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !needle.isEmpty else { return [] }
        let options: NSString.CompareOptions = [.caseInsensitive, .diacriticInsensitive, .widthInsensitive]
        var hits: [SearchHit] = []
        let document = pdfForSearch()
        for (position, slot) in order.enumerated() {
            let aspect = aspect(slot: slot)
            for block in texts[slot] ?? [] {
                let text = block.text as NSString
                var range = NSRange(location: 0, length: text.length)
                while true {
                    let found = text.range(of: needle, options: options, range: range)
                    if found.location == NSNotFound { break }
                    let boxes = TextPainter.boxes(block, found.location, found.location + found.length, aspect: aspect) { self.layout($0, width: $1) }
                    hits.append(SearchHit(position: position, boxes: boxes, excerpt: Self.excerpt(text, found)))
                    range = NSRange(location: found.location + max(1, found.length), length: text.length - found.location - max(1, found.length))
                    if range.length <= 0 { break }
                }
            }
            if let document, let source = sourcePage(slot), let page = document.page(at: source), let cg = page.pageRef {
                let size = Self.visibleSize(cg)
                let transform = Self.boxTransform(cg)
                for selection in Self.matches(needle, on: page, options: options) {
                    let boxes = selection.selectionsByLine().map { line -> CGRect in
                        let r = line.bounds(for: page).applying(transform)
                        return CGRect(x: r.minX / size.width, y: (size.height - r.maxY) / size.height,
                                      width: r.width / size.width, height: r.height / size.height)
                    }
                    hits.append(SearchHit(position: position, boxes: boxes, excerpt: selection.string ?? needle))
                }
            }
        }
        return hits
    }

    func pdfForSearch() -> PDFDocument? {
        textDocument()
    }

    static func matches(_ needle: String, on page: PDFPage, options: NSString.CompareOptions) -> [PDFSelection] {
        guard let text = page.string as NSString?, text.length > 0 else { return [] }
        var out: [PDFSelection] = []
        var range = NSRange(location: 0, length: text.length)
        while range.length > 0 {
            let found = text.range(of: needle, options: options, range: range)
            if found.location == NSNotFound { break }
            if let selection = page.selection(for: found) { out.append(selection) }
            let next = found.location + max(1, found.length)
            range = NSRange(location: next, length: text.length - next)
        }
        return out
    }

    static func excerpt(_ text: NSString, _ found: NSRange) -> String {
        let start = max(0, found.location - 20), end = min(text.length, found.location + found.length + 30)
        let piece = text.substring(with: NSRange(location: start, length: end - start)).replacingOccurrences(of: "\n", with: " ")
        return (start > 0 ? "\u{2026}" : "") + piece + (end < text.length ? "\u{2026}" : "")
    }

    public func exportPDF(to url: URL) throws {
        try exportPDF(to: url, beforeRender: { _ in })
    }

    func exportPDF(to url: URL, beforeRender: (Int) throws -> Void) throws {
        try Task.checkCancellation()
        let snapshot = try exportSnapshot()
        var first = CGRect(origin: .zero, size: snapshot.exportSize(slot: snapshot.order.first ?? 0))
        guard let context = CGContext(url as CFURL, mediaBox: &first, [kCGPDFContextTitle as String: snapshot.note.name] as CFDictionary) else {
            throw BackupFormatError.damagedNote("PDF 파일을 만들지 못했어요.")
        }
        var complete = false
        defer {
            context.closePDF()
            if !complete { try? FileManager.default.removeItem(at: url) }
        }
        for slot in snapshot.order {
            try Task.checkCancellation()
            try beforeRender(slot)
            try Task.checkCancellation()
            var box = CGRect(origin: .zero, size: snapshot.exportSize(slot: slot))
            let info = [kCGPDFContextMediaBox as String: Data(bytes: &box, count: MemoryLayout<CGRect>.size)] as CFDictionary
            context.beginPDFPage(info)
            context.translateBy(x: 0, y: box.height)
            context.scaleBy(x: 1, y: -1)
            snapshot.draw(slot: slot, in: context, rect: box)
            context.endPDFPage()
        }
        try Task.checkCancellation()
        complete = true
    }
}
