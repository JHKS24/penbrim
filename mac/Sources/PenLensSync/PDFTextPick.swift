import CoreGraphics
import Foundation
import PDFKit

public struct PDFTextPick: Sendable, Equatable {
    public let slot: Int
    public let text: String
    public let boxes: [CGRect]
}

extension NoteContent {
    public enum PDFTextUnit: Sendable { case character, word, line }

    public func hasPDFText(slot: Int, at point: CGPoint) -> Bool {
        lock.withLock {
            guard let (page, toPage, _) = textPage(slot) else { return false }
            let p = point.applying(toPage)
            let index = page.characterIndex(at: p)
            return index >= 0 && page.characterBounds(at: index).insetBy(dx: -3, dy: -2).contains(p)
        }
    }

    public func pickPDFText(slot: Int, from start: CGPoint, to stop: CGPoint, unit: PDFTextUnit = .character) -> PDFTextPick? {
        lock.withLock {
            guard let (page, toPage, toFraction) = textPage(slot) else { return nil }
            let a = start.applying(toPage), b = stop.applying(toPage)
            let selection: PDFSelection?
            switch unit {
            case .character:
                selection = page.selection(from: a, to: b)
            case .word, .line:
                func around(_ p: CGPoint) -> NSRange? {
                    let piece = unit == .word ? page.selectionForWord(at: p) : page.selectionForLine(at: p)
                    guard let piece, piece.numberOfTextRanges(on: page) > 0 else { return nil }
                    return piece.range(at: 0, on: page)
                }
                guard let first = around(a), let last = around(b) else { return nil }
                let lower = min(first.location, last.location), upper = max(NSMaxRange(first), NSMaxRange(last))
                selection = page.selection(for: NSRange(location: lower, length: upper - lower))
            }
            return Self.pick(selection, on: page, slot: slot, toFraction)
        }
    }

    public func pickPDFPage(slot: Int) -> PDFTextPick? {
        lock.withLock {
            guard let (page, _, toFraction) = textPage(slot), page.numberOfCharacters > 0 else { return nil }
            return Self.pick(page.selection(for: NSRange(location: 0, length: page.numberOfCharacters)), on: page, slot: slot, toFraction)
        }
    }

    public func pdfTextLines(slot: Int) -> [(String, CGRect)] {
        lock.withLock {
            guard let (page, _, toFraction) = textPage(slot), page.numberOfCharacters > 0,
                  let all = page.selection(for: NSRange(location: 0, length: page.numberOfCharacters)) else { return [] }
            var lines: [(String, CGRect)] = []
            var last: CGRect?
            for piece in all.selectionsByLine() {
                guard let words = piece.string?.trimmingCharacters(in: .whitespacesAndNewlines), !words.isEmpty else { continue }
                let box = piece.bounds(for: page)
                if let before = last, !lines.isEmpty {
                    let size = min(before.height, box.height)
                    let overlap = min(before.maxY, box.maxY) - max(before.minY, box.minY)
                    if size > 0, overlap >= 0.5 * size, box.minX >= before.maxX - 0.5 * size {
                        let gap = box.minX - before.maxX > 0.15 * size ? " " : ""
                        let joined = before.union(box)
                        lines[lines.count - 1] = (lines[lines.count - 1].0 + gap + words, toFraction(joined))
                        last = joined
                        continue
                    }
                }
                lines.append((words, toFraction(box)))
                last = box
            }
            return lines.filter { $0.1.width > 0 && $0.1.height > 0 }
        }
    }

    public func findPDFText(slot: Int, _ needle: String) -> [CGRect] {
        lock.withLock {
            guard let (page, _, toFraction) = textPage(slot) else { return [] }
            return Self.matches(needle, on: page, options: [.caseInsensitive, .diacriticInsensitive, .widthInsensitive])
                .compactMap { $0.selectionsByLine().first.map { toFraction($0.bounds(for: page)) } }
                .filter { $0.width > 0 && $0.height > 0 }
        }
    }

    private func textPage(_ slot: Int) -> (PDFPage, CGAffineTransform, (CGRect) -> CGRect)? {
        guard let source = sourcePage(slot), let document = textDocument(), let page = document.page(at: source), let cg = page.pageRef else { return nil }
        let size = Self.visibleSize(cg)
        let upright = Self.boxTransform(cg)
        let toPage = CGAffineTransform(a: size.width, b: 0, c: 0, d: -size.height, tx: 0, ty: size.height)
            .concatenating(upright.inverted())
        let toFraction = { (r: CGRect) -> CGRect in
            let u = r.applying(upright)
            return CGRect(x: u.minX / size.width, y: (size.height - u.maxY) / size.height,
                          width: u.width / size.width, height: u.height / size.height)
        }
        return (page, toPage, toFraction)
    }

    private static func pick(_ selection: PDFSelection?, on page: PDFPage, slot: Int, _ toFraction: (CGRect) -> CGRect) -> PDFTextPick? {
        guard let selection else { return nil }
        let text = readingText(selection, on: page)
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        let boxes = selection.selectionsByLine().map { toFraction($0.bounds(for: page)) }.filter { $0.width > 0 && $0.height > 0 }
        return PDFTextPick(slot: slot, text: text, boxes: boxes)
    }

    static func readingText(_ selection: PDFSelection, on page: PDFPage) -> String {
        var text = ""
        var last: CGRect?
        for piece in selection.selectionsByLine() {
            guard let words = piece.string, !words.isEmpty else { continue }
            let box = piece.bounds(for: page)
            if let before = last {
                let size = min(before.height, box.height)
                let overlap = min(before.maxY, box.maxY) - max(before.minY, box.minY)
                if size > 0, overlap >= 0.5 * size, box.minX >= before.maxX - 0.5 * size {
                    if box.minX - before.maxX > 0.15 * size, !text.hasSuffix(" "), !words.hasPrefix(" ") { text += " " }
                } else if !text.hasSuffix("\n") {
                    text += "\n"
                }
            }
            text += words
            last = box
        }
        return text.isEmpty ? selection.string ?? "" : text
    }
}
