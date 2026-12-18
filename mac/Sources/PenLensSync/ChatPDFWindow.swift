import Foundation
import PDFKit
import CryptoKit

public struct ChatPDFSelection: Codable, Sendable, Equatable {
    public enum Kind: String, Codable, Sendable { case whole, part, none }
    public let kind: Kind
    public let firstPage: Int
    public let lastPage: Int
    public let totalPages: Int
    public let reason: String?
    public var changed: String? = nil
    public var contextLine: String? {
        kind == .part ? "노트 PDF는 크기나 쪽 수 제한 때문에 전체 \(totalPages)쪽 중 \(firstPage)쪽부터 \(lastPage)쪽까지 담고 있습니다." : nil
    }

    static func pageChange(_ positions: [Int], total: Int) -> String {
        func span(_ first: Int, _ last: Int) -> String { first == last ? "\(first)" : "\(first)-\(last)" }
        func runs(_ values: [Int]) -> [(Int, Int)] {
            values.reduce(into: [(Int, Int)]()) { runs, value in
                if let last = runs.last, last.1 + 1 == value { runs[runs.count - 1] = (last.0, value) } else { runs.append((value, value)) }
            }
        }
        var pdfPage = 1
        let mapped = runs(positions).map { first, last -> String in
            let pdfFirst = pdfPage
            pdfPage += last - first + 1
            return first == last ? "PDF page \(pdfFirst) is note page \(first + 1)"
                : "PDF pages \(span(pdfFirst, pdfPage - 1)) are note pages \(span(first + 1, last + 1))"
        }.joined(separator: ", ")
        let shown = Set(positions)
        let missing = (0..<total).filter { !shown.contains($0) }
        let absent: String? = switch missing.count {
        case 0: nil
        case 1: "Note page \(missing[0] + 1) is not in the PDF."
        default: "Note pages \(runs(missing).map { span($0.0 + 1, $0.1 + 1) }.joined(separator: ", ")) are not in the PDF."
        }
        return ["The note has changed since the PDF above was made. It now has \(total) \(total == 1 ? "page" : "pages").",
                mapped + ".", absent, "When you mention a page, use the note's page numbers."].compactMap { $0 }.joined(separator: " ")
    }
}

extension ChatPDF {
    struct Preparation {
        let pdf: ChatPDF?
        let selection: ChatPDFSelection
        let notice: String?
    }
    private struct Kept: Codable {
        let selection: ChatPDFSelection
        let slots: [Int]?
        let parts: NotePDFParts?
    }
    static func indices(total: Int, center: Int, count: Int) -> [Int] {
        guard total > 0 else { return [] }
        let center = min(total - 1, max(0, center)), count = min(total, max(1, count))
        var picked = [center], distance = 1
        while picked.count < count {
            if center + distance < total { picked.append(center + distance) }
            if picked.count < count && center - distance >= 0 { picked.append(center - distance) }
            distance += 1
        }
        return picked.sorted()
    }
    static func pages(_ provider: ChatProvider, window: Int? = nil) -> Int {
        provider == .claude && (window ?? 0) < 1_000_000 ? 100 : pageLimit
    }
    public static func reusableURL(provider: ChatProvider, page: Int = 0, order: [Int]? = nil, window: Int? = nil,
                                   cacheKey: String?, continuing: Bool, folder: URL = ChatKeptPDF.folder,
                                   byteLimit: Int? = nil, pageLimit: Int? = nil, pictured: Bool = true, content: NoteContent) -> URL? {
        guard continuing, let cacheKey else { return nil }
        let url = folder.appending(path: "chat-\(cacheKey).pdf")
        guard let value = kept(url), let parts = value.parts, parts.remain(in: content) else { return nil }
        if !pictured {
            let slot: Int? = if let order { order.indices.contains(page) ? order[page] : nil } else { page }
            guard let slot, let shown = parts.pages.first(where: { $0.slot == slot }), content.same(shown) else { return nil }
        }
        return cachedSelection(url, value, page: page, order: order, byteLimit: byteLimit ?? limit(provider),
                               pageLimit: pageLimit ?? pages(provider, window: window)) == nil ? nil : url
    }
    private static func kept(_ url: URL) -> Kept? {
        try? JSONDecoder().decode(Kept.self, from: Data(contentsOf: url.appendingPathExtension("range.json")))
    }
    private static func cachedSelection(_ url: URL, _ value: Kept?, page: Int, order: [Int]?, byteLimit: Int, pageLimit: Int) -> ChatPDFSelection? {
        guard let value,
              value.selection.kind != .none, value.selection.firstPage > 0,
              value.selection.lastPage >= value.selection.firstPage,
              value.selection.lastPage - value.selection.firstPage + 1 <= pageLimit,
              let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize,
              size > 0, size <= byteLimit else { return nil }
        var selection = value.selection
        guard let slots = value.slots, let order else {
            return selection.kind == .whole || (selection.firstPage...selection.lastPage).contains(page + 1) ? selection : nil
        }
        let positions = slots.compactMap { order.firstIndex(of: $0) }
        guard !positions.isEmpty, positions.count == slots.count, zip(positions, positions.dropFirst()).allSatisfy({ $0 < $1 }),
              selection.kind == .whole || order.indices.contains(page) && slots.contains(order[page]) else { return nil }
        if positions[0] + 1 != selection.firstPage || positions[positions.count - 1] + 1 != selection.lastPage || order.count != selection.totalPages {
            selection.changed = ChatPDFSelection.pageChange(positions, total: order.count)
        }
        return selection
    }
    static func prepare(_ url: URL, provider: ChatProvider, page: Int = 0, order: [Int]? = nil, byteLimit: Int? = nil, pageLimit: Int? = nil,
                        window: Int? = nil, cacheKey: String? = nil, parts: NotePDFParts? = nil,
                        folder: URL = ChatKeptPDF.folder,
                        render: ((PDFDocument, [Int]) throws -> Data)? = nil) throws -> Preparation {
        guard url.isFileURL else { throw ChatProblem(.cht064) }
        let limit = byteLimit ?? limit(provider), pageLimit = pageLimit ?? pages(provider, window: window)
        precondition(limit > 0 && pageLimit > 0)
        let files = FileManager.default
        let kept = cacheKey.map { folder.appending(path: "chat-\($0).pdf") }
        let metadata = kept.map { $0.appendingPathExtension("range.json") }
        func pdf(_ data: Data, _ selection: ChatPDFSelection) -> ChatPDF {
            ChatPDF(data: data, digest: SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined(), selection: selection)
        }
        if let kept, let metadata, url.standardizedFileURL == kept.standardizedFileURL,
           let selection = cachedSelection(kept, Self.kept(kept), page: page, order: order, byteLimit: limit, pageLimit: pageLimit),
           let data = try? Data(contentsOf: kept) {
            ErrorLog.attempt("chat.pdf.window") { try files.setAttributes([.modificationDate: Date()], ofItemAtPath: kept.path) }
            ErrorLog.attempt("chat.pdf.window") { try files.setAttributes([.modificationDate: Date()], ofItemAtPath: metadata.path) }
            return Preparation(pdf: pdf(data, selection), selection: selection, notice: nil)
        }
        guard let document = PDFDocument(url: url), document.pageCount > 0 else {
            let selection = ChatPDFSelection(kind: .none, firstPage: 0, lastPage: 0, totalPages: 0, reason: "unreadable")
            return Preparation(pdf: nil, selection: selection, notice: "노트 PDF를 읽지 못해 PDF 없이 보냈어요.")
        }
        let total = document.pageCount, center = min(total - 1, max(0, page))
        let full = try Data(contentsOf: url, options: .mappedIfSafe)
        func finish(_ data: Data, _ chosen: [Int], _ kind: ChatPDFSelection.Kind) throws -> Preparation {
            let selection = ChatPDFSelection(kind: kind, firstPage: chosen.first! + 1, lastPage: chosen.last! + 1, totalPages: total, reason: nil)
            if let kept, let metadata {
                try files.createDirectory(at: folder, withIntermediateDirectories: true)
                for old in (try? files.contentsOfDirectory(at: folder, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [] {
                    if let date = try? old.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate,
                       Date().timeIntervalSince(date) > 7 * 86400 { ErrorLog.attempt("chat.pdf.window") { try files.removeItem(at: old) } }
                }
                try data.write(to: kept, options: .atomic)
                let slots = order.map { Array($0.dropFirst(selection.firstPage - 1).prefix(chosen.count)) }
                try JSONEncoder().encode(Kept(selection: selection, slots: slots, parts: slots.map { parts?.only($0) } ?? parts)).write(to: metadata, options: .atomic)
            }
            return Preparation(pdf: pdf(data, selection), selection: selection, notice: nil)
        }
        if full.count <= limit && total <= pageLimit { return try finish(full, Array(0..<total), .whole) }
        let target = limit * 9 / 10
        let average = max(1, (full.count + total - 1) / total)
        var count = min(total, pageLimit, max(1, target / average))
        for attempt in 0...3 {
            try Task.checkCancellation()
            let chosen = indices(total: total, center: center, count: count)
            let data: Data
            if let render { data = try render(document, chosen) }
            else {
                let part = PDFDocument()
                for index in chosen {
                    try Task.checkCancellation()
                    guard let page = document.page(at: index), let copy = page.copy() as? PDFPage else { throw ChatProblem(.cht065) }
                    part.insert(copy, at: part.pageCount)
                }
                guard let bytes = part.dataRepresentation() else { throw ChatProblem(.cht065) }
                data = bytes
            }
            if !data.isEmpty && data.count <= target { return try finish(data, chosen, .part) }
            if count == 1 { break }
            count = attempt == 2 ? 1 : max(1, min(count - 1, count * target / max(1, data.count)))
        }
        let selection = ChatPDFSelection(kind: .none, firstPage: center + 1, lastPage: center + 1, totalPages: total, reason: "singlePageTooLarge")
        return Preparation(pdf: nil, selection: selection, notice: "질문한 쪽의 PDF가 너무 커서 PDF 없이 보냈어요.")
    }
}
