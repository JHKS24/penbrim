import AppKit
import Foundation
import ImageIO

@MainActor public final class NoteEditor {
    public private(set) var content: NoteContent
    private let library: NoteLibrary
    private var generation: Int64
    private var written = InkRows()

    public init(note: LocalNote, library: NoteLibrary) throws {
        NoteFiles.lock.lock(); defer { NoteFiles.lock.unlock() }
        guard let live = library.note(id: note.id), live.directory.standardizedFileURL == note.directory.standardizedFileURL else {
            throw NoteEditError(.edt023)
        }
        guard !live.driveOnly else { throw NoteEditError(.edt017) }
        self.library = library
        generation = try library.editGeneration(id: live.id)
        content = NoteContent(note: live)
    }

    public func setTemplate(_ template: PaperTemplate) throws {
        try setPaper("penlens-note-paper-v1.txt", data: Data("v1:\(template.rawValue)\n".utf8))
    }
    public func setPaperSize(_ size: PaperSize) throws {
        try setPaper("penlens-note-size-v1.txt", data: Data("v1:\(size.rawValue)\n".utf8))
    }
    public func setPageColor(_ color: UInt32?) throws {
        try setPaper("penlens-note-color-v1.txt", data: NoteStyle.colorData(color))
    }
    public func setLayout(_ layout: NoteLayout) throws {
        try setPaper("penlens-note-layout-v1.txt", data: Data("v1:\(layout.rawValue)\n".utf8), notesOnly: false)
    }
    private func setPaper(_ name: String, data: Data?, notesOnly: Bool = true) throws {
        try change { note in
            guard !notesOnly || note.kind == .note else { throw NoteEditError(.edt024) }
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish([(name, data)])
            content = NoteContent(note: library.note(id: note.id) ?? note)
        }
    }

    public var hasLocalEdits: Bool { LocalEdits.exists(in: content.note.directory) }

    public func strokes(slot: Int) -> [InkStroke] { content.strokes(slot: slot) }

    public func setStrokes(_ strokes: [InkStroke], slot: Int) throws {
        try change { note in
            try validSlot(slot, note)
            guard strokes.count <= 100_000 else { throw NoteEditError(.edt025) }
            var points = 0
            for stroke in strokes {
                points += stroke.points.count
                guard points <= 750_000 else { throw NoteEditError(.edt026) }
                guard stroke.width.isFinite, abs(stroke.width) <= 100_000,
                      stroke.points.allSatisfy({ $0.x.isFinite && $0.y.isFinite && $0.pressure.isFinite &&
                          abs($0.x) <= 100_000 && abs($0.y) <= 100_000 && abs($0.pressure) <= 10_000 }) else {
                    throw NoteEditError(.edt027)
                }
            }
            let normalized = strokes.map { stroke in
                stroke.tool == .highlighter ? InkStroke(tool: stroke.tool, color: stroke.color, width: stroke.width,
                                                       points: stroke.points, brush: .ballpoint, at: stroke.at, gradient: stroke.gradient) : stroke
            }
            let data = written.encode(normalized, slot: slot)
            guard data.count <= NoteLibrary.maxInk else { throw NoteEditError(.edt028) }
            try markEdited(note)
            let url = note.directory.appending(path: "ink/\(slot).json")
            if strokes.isEmpty { try NoteFiles.remove(url) } else { try NoteFiles.atomic(data, to: url) }
            content.updateInk(normalized, slot: slot)
        }
    }

    public func rename(_ title: String) throws {
        try change { live in
            try library.renameNote(id: live.id, title: title)
            generation = try library.editGeneration(id: live.id)
        }
    }

    public func setBookmarks(_ slots: Set<Int>) throws {
        try change { note in
            guard slots.allSatisfy({ (0..<note.pages).contains($0) }) else { throw NoteEditError(.edt029) }
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish([(PageBookmarks.name, PageBookmarks.encode(slots))])
        }
    }

    public func setLocks(_ ids: Set<String>) throws {
        let data = try ObjectLocks.encode(ids)
        try change { note in
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish([(ObjectLocks.name, ids.isEmpty ? nil : data)])
        }
    }

    public func setPageNotes(_ notes: [PageNote]) throws {
        try change { note in
            guard notes.allSatisfy({ (0..<note.pages).contains($0.slot) }) else { throw NoteEditError(.edt029) }
            guard note.pageNotesReadable() else { throw NoteEditError(.edt030) }
            let data = PageNotes.encode(notes)
            guard data.count <= PageNotes.cap else { throw NoteEditError(.edt031) }
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish([(PageNotes.name, data)])
        }
    }

    public func changeTags(add: [String] = [], remove: [String] = []) throws {
        try change { note in
            let attachments = try NoteAttachments(note)
            let changes = try NoteTags.changes(note, attachments, add: add, remove: remove)
            guard !changes.isEmpty else { return }
            try markEdited(note)
            try attachments.publish(changes)
        }
    }

    public func saveCard(_ card: ReviewCard, previous: ReviewCard? = nil) throws {
        try change { note in
            let attachments = try NoteAttachments(note)
            let changes = try ReviewCardFiles.change(note, attachments, card: card, previous: previous)
            try markEdited(note)
            try attachments.publish(changes)
        }
    }

    public func removeCard(_ card: ReviewCard) throws {
        try change { note in
            let attachments = try NoteAttachments(note)
            let changes = try ReviewCardFiles.change(note, attachments, card: nil, previous: card)
            try markEdited(note)
            try attachments.publish(changes)
        }
    }

    public func texts(slot: Int) -> [TypedBlock] { content.lock.withLock { content.texts[slot] ?? [] } }

    public func putText(_ block: TypedBlock) throws {
        try change { note in
            try validSlot(block.slot, note)
            guard !content.unreadableText.contains(block.slot) else { throw NoteEditError(.edt032) }
            let attachments = try NoteAttachments(note)
            let rows = attachments.rows.compactMap { TypedBlock.parseName($0.name) }
            let existing = texts(slot: block.slot).first { $0.id == block.id }
            let counts = Dictionary(grouping: rows, by: { $0.0 }).mapValues(\.count)
            guard rows.count + (existing == nil ? 1 : 0) <= 1_500,
                  (counts[block.slot] ?? 0) + (existing == nil ? 1 : 0) <= 64,
                  counts.values.allSatisfy({ $0 <= 64 }) else { throw NoteEditError(.edt033) }
            let normalizedText = block.text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
            let bounds = Self.floatBounds(block.bounds)
            let created = existing?.createdAt ?? block.createdAt
            guard TypedBlock.isUUID4(block.id), (1...253_402_300_799_999).contains(created),
                  Self.validTextBounds(block.bounds), Self.validTextBounds(bounds), TypedBlock.validText(normalizedText),
                  block.rich.runs.count <= TypedBlock.maxTextPoints, block.rich.paragraphs.count <= TypedBlock.maxTextPoints + 1,
                  block.rich.valid(normalizedText) else { throw NoteEditError(.edt034) }
            let rich = Self.normalized(block.rich)
            let saved = TypedBlock(id: block.id, slot: block.slot, bounds: bounds, text: normalizedText,
                                   createdAt: created, rich: rich, isBody: block.isBody)
            let data = Self.textData(saved)
            guard data.count <= TypedBlock.maxRowBytes else { throw NoteEditError(.edt035) }
            try markEdited(note)
            try attachments.publish([(Self.textName(saved.id, saved.slot), data)])
            content.updateTexts(texts(slot: saved.slot).filter { $0.id != saved.id } + [saved], slot: saved.slot)
        }
    }

    public func removeText(id: String, slot: Int) throws {
        try change { note in
            try validSlot(slot, note)
            guard !content.unreadableText.contains(slot), texts(slot: slot).contains(where: { $0.id == id }) else {
                throw NoteEditError(.edt036)
            }
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish([(Self.textName(id, slot), nil)])
            content.updateTexts(texts(slot: slot).filter { $0.id != id }, slot: slot)
        }
    }

    public func attachVisual(_ data: Data, name: String) throws -> String {
        try change { note in
            let stamp = Int64(Date().timeIntervalSince1970 * 1000)
            let attachments = try NoteAttachments(note)
            let prefix = String(stamp) + "-"
            var stored = prefix + name
            if attachments.rows.contains(where: { $0.name == stored }) { stored = prefix + UUID().uuidString + "-" + name }
            guard NoteLibrary.isAttachmentName(stored) else { throw NoteEditError(.edt037) }
            try markEdited(note)
            try attachments.publish([(stored, data)])
            return stored
        }
    }

    public func images(slot: Int) -> [PageImageRow] { content.lock.withLock { content.images[slot] ?? [] } }

    public func addImage(_ data: Data, slot: Int, bounds: CGRect, keepEncoding: Bool = false) throws -> PageImageRow {
        try change { note in
            try validSlot(slot, note)
            guard images(slot: slot).count < 40 else { throw NoteEditError(.edt038) }
            let clamped = try Self.clampImage(bounds)
            let (bytes, ext) = try Self.picture(data, keepEncoding: keepEncoding)
            let id = UUID().uuidString.lowercased()
            let row = PageImageRow(id: id, slot: slot, bounds: clamped, createdAt: Int64((Date().timeIntervalSince1970 * 1000).rounded()),
                                   file: "penlens-page-image-v1-\(slot)-\(id).\(ext)")
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish([(row.file, bytes), (Self.imageName(id, slot), Self.imageData(row))])
            content.updateImages(images(slot: slot) + [row], slot: slot)
            return row
        }
    }

    public func reorderImages(_ ids: Set<String>, slot: Int, front: Bool) throws {
        try change { note in
            try validSlot(slot, note)
            let rows = images(slot: slot)
            let chosen = rows.filter { ids.contains($0.id) }
            let others = rows.filter { !ids.contains($0.id) }
            guard !chosen.isEmpty, !others.isEmpty else { return }
            let count = Int64(chosen.count)
            let start: Int64
            if front {
                let last = max(0, others.map(\.createdAt).max()!)
                guard last <= Int64.max - count else { throw NoteEditError(.edt039) }
                start = last + 1
            } else {
                let first = others.map(\.createdAt).min()!
                start = first > count ? first - count : 1
            }
            let moved = chosen.enumerated().map { index, old in
                PageImageRow(id: old.id, slot: slot, bounds: old.bounds, createdAt: start + Int64(index), file: old.file)
            }
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish(moved.map { (Self.imageName($0.id, slot), Self.imageData($0)) })
            content.updateImages(others + moved, slot: slot)
        }
    }

    @discardableResult
    public func replaceImage(id: String, slot: Int, data: Data, bounds: CGRect, keepEncoding: Bool = true) throws -> PageImageRow {
        try change { note in
            try validSlot(slot, note)
            guard let old = images(slot: slot).first(where: { $0.id == id }),
                  let file = note.attachmentURL(old.file), FileManager.default.fileExists(atPath: file.path) else {
                throw NoteEditError(.edt040)
            }
            let clamped = try Self.clampImage(bounds)
            let (bytes, ext) = try Self.picture(data, keepEncoding: keepEncoding)
            let newID = UUID().uuidString.lowercased()
            let row = PageImageRow(id: newID, slot: slot, bounds: clamped, createdAt: old.createdAt,
                                   file: "penlens-page-image-v1-\(slot)-\(newID).\(ext)")
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish([(row.file, bytes), (Self.imageName(newID, slot), Self.imageData(row)),
                                     (Self.imageName(id, slot), nil), (old.file, nil)])
            content.updateImages(images(slot: slot).map { $0.id == id ? row : $0 }, slot: slot)
            return row
        }
    }

    public func setImageBounds(id: String, slot: Int, bounds: CGRect) throws {
        try change { note in
            try validSlot(slot, note)
            guard let old = images(slot: slot).first(where: { $0.id == id }),
                  let file = note.attachmentURL(old.file), FileManager.default.fileExists(atPath: file.path) else {
                throw NoteEditError(.edt040)
            }
            let row = PageImageRow(id: id, slot: slot, bounds: try Self.clampImage(bounds), createdAt: old.createdAt, file: old.file)
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish([(Self.imageName(id, slot), Self.imageData(row))])
            content.updateImages(images(slot: slot).map { $0.id == id ? row : $0 }, slot: slot)
        }
    }

    @discardableResult
    public func moveImage(id: String, from: Int, to: Int, bounds: CGRect) throws -> PageImageRow {
        if from == to {
            try setImageBounds(id: id, slot: from, bounds: bounds)
            if let row = images(slot: from).first(where: { $0.id == id }) { return row }
            throw NoteEditError(.edt040)
        }
        return try change { note in
            try validSlot(from, note); try validSlot(to, note)
            guard let old = images(slot: from).first(where: { $0.id == id }),
                  let url = note.attachmentURL(old.file), let bytes = try? Data(contentsOf: url) else {
                throw NoteEditError(.edt040)
            }
            guard images(slot: to).count < 40 else { throw NoteEditError(.edt041) }
            let ext = (old.file as NSString).pathExtension
            let row = PageImageRow(id: id, slot: to, bounds: try Self.clampImage(bounds), createdAt: old.createdAt,
                                   file: "penlens-page-image-v1-\(to)-\(id).\(ext)")
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish([(row.file, bytes), (Self.imageName(id, to), Self.imageData(row)),
                                     (Self.imageName(id, from), nil), (old.file, nil)])
            content.updateImages(images(slot: from).filter { $0.id != id }, slot: from)
            content.updateImages(images(slot: to).filter { $0.id != id } + [row], slot: to)
            return row
        }
    }

    @discardableResult
    public func moveText(id: String, from: Int, to: Int, bounds: CGRect) throws -> TypedBlock {
        try change { note in
            try validSlot(from, note); try validSlot(to, note)
            guard !content.unreadableText.contains(from), !content.unreadableText.contains(to),
                  let old = texts(slot: from).first(where: { $0.id == id }) else { throw NoteEditError(.edt036) }
            if from != to { guard texts(slot: to).count < 64 else { throw NoteEditError(.edt042) } }
            let placed = Self.floatBounds(bounds)
            guard Self.validTextBounds(bounds), Self.validTextBounds(placed) else { throw NoteEditError(.edt043) }
            let moved = TypedBlock(id: id, slot: to, bounds: placed, text: old.text, createdAt: old.createdAt, rich: old.rich, isBody: old.isBody)
            let data = Self.textData(moved)
            guard data.count <= TypedBlock.maxRowBytes else { throw NoteEditError(.edt035) }
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish(from == to ? [(Self.textName(id, to), data)]
                                    : [(Self.textName(id, to), data), (Self.textName(id, from), nil)])
            content.updateTexts(texts(slot: from).filter { $0.id != id }, slot: from)
            content.updateTexts(texts(slot: to).filter { $0.id != id } + [moved], slot: to)
            return moved
        }
    }

    public func removeImage(id: String, slot: Int) throws {
        try change { note in
            try validSlot(slot, note)
            guard let row = images(slot: slot).first(where: { $0.id == id }) else { throw NoteEditError(.edt040) }
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish([(Self.imageName(id, slot), nil), (row.file, nil)])
            content.updateImages(images(slot: slot).filter { $0.id != id }, slot: slot)
        }
    }

    public func addPage(after position: Int, duplicating source: Int? = nil) throws -> Int {
        try change { note in
            let (full, hidden) = try pageLayout(note)
            let visible = full.filter { !hidden.contains($0) }
            guard (-1..<visible.count).contains(position), note.pages < NoteLibrary.maxPages else {
                throw NoteEditError(.edt044)
            }
            if let source { try validSlot(source, note) }
            let attachments = try NoteAttachments(note)
            guard note.inkData(page: note.pages) == nil,
                  !attachments.rows.contains(where: { TypedBlock.parseName($0.name).map { $0.0 >= note.pages } ?? false }),
                  images(slot: note.pages).isEmpty else { throw NoteEditError(.edt045) }
            var shown = visible
            shown.insert(note.pages, at: position + 1)
            let next = shown + full.filter { hidden.contains($0) }
            let book = TabletJSON.object([("version", "1"), ("id", TabletJSON.quote(note.id)), ("name", TabletJSON.quote(note.name)),
                                          ("kind", TabletJSON.quote(note.kind.rawValue)), ("folder", TabletJSON.quote(note.folder)),
                                          ("pages", String(note.pages + 1))])
            let slot = note.pages
            var changes: [(String, Data?)] = [(PageOrder.orderName, Self.orderData(next, before: full))]
            var sources = content.pdfSources
            if note.kind == .pdf {
                sources[slot] = source.map { sources[$0] ?? $0 } ?? -1
                changes.append((PDFPageSources.name, try JSONEncoder().encode(PDFPageSources(sources: sources))))
            }
            var copiedTexts: [TypedBlock] = [], copiedImages: [PageImageRow] = []
            if let source {
                guard !content.unreadableText.contains(source) else { throw NoteEditError(.edt046) }
                let blocks = texts(slot: source)
                let existing = attachments.rows.reduce(0) { $0 + (TypedBlock.parseName($1.name) == nil ? 0 : 1) }
                guard existing + blocks.count <= 1_500 else { throw NoteEditError(.edt047) }
                for block in blocks {
                    let copy = TypedBlock(id: UUID().uuidString.lowercased(), slot: slot, bounds: block.bounds,
                        text: block.text, createdAt: block.createdAt, rich: block.rich, isBody: block.isBody)
                    changes.append((Self.textName(copy.id, slot), Self.textData(copy)))
                    copiedTexts.append(copy)
                }
                for image in images(slot: source) {
                    guard let data = note.attachment(image.file) else { throw NoteEditError(.edt048) }
                    let id = UUID().uuidString.lowercased(), ext = (image.file as NSString).pathExtension
                    let copy = PageImageRow(id: id, slot: slot, bounds: image.bounds, createdAt: image.createdAt,
                                            file: "penlens-page-image-v1-\(slot)-\(id).\(ext)")
                    changes += [(copy.file, data), (Self.imageName(id, slot), Self.imageData(copy))]
                    copiedImages.append(copy)
                }
            }
            try markEdited(note)
            if let source {
                let fm = FileManager.default
                let stage = library.root.appending(path: ".incoming-\(UUID().uuidString)")
                defer { try? fm.removeItem(at: stage) }
                try fm.linkItem(at: note.directory, to: stage)
                try NoteAttachments(note, in: stage).publish(changes)
                let ink = note.directory.appending(path: "ink/\(source).json")
                if fm.fileExists(atPath: ink.path) {
                    try fm.linkItem(at: ink, to: stage.appending(path: "ink/\(slot).json"))
                }
                try NoteFiles.atomic(Data(book.utf8), to: stage.appending(path: "notebook.json"))
                _ = try fm.replaceItemAt(note.directory, withItemAt: stage)
            } else {
                try attachments.publish(changes)
                try NoteFiles.atomic(Data(book.utf8), to: note.directory.appending(path: "notebook.json"))
            }
            content.lock.withLock { content.pdfSources = sources }
            content.updateOrder(shown)
            content.updateTexts(copiedTexts, slot: slot)
            content.updateImages(copiedImages, slot: slot)
            return note.pages
        }
    }

    public func hidePage(slot: Int) throws {
        try change { note in
            guard note.kind == .note else { throw NoteEditError(.edt049) }
            let (full, hidden) = try pageLayout(note)
            let visible = full.filter { !hidden.contains($0) }
            guard visible.contains(slot) else { throw NoteEditError(.edt050) }
            guard visible.count > 1 else { throw NoteEditError(.edt051) }
            let deleted = hidden.union([slot])
            let shown = visible.filter { $0 != slot }
            let next = shown + full.filter { deleted.contains($0) }
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish([(PageOrder.orderName, Self.orderData(next)),
                                     (PageOrder.hiddenName, Self.orderData(deleted.sorted()))])
            content.updateOrder(shown)
        }
    }

    public func movePage(from: Int, to: Int) throws {
        var order = content.order
        guard order.indices.contains(from), order.indices.contains(to) else { throw NoteEditError(.edt052) }
        let slot = order.remove(at: from)
        order.insert(slot, at: to)
        try reorderPages(order)
    }

    public func reorderPages(_ slots: [Int]) throws {
        try change { note in
            let (full, hidden) = try pageLayout(note)
            let visible = full.filter { !hidden.contains($0) }
            let active = Set(visible)
            let surviving = slots.filter(active.contains)
            let moving = Set(surviving)
            guard moving.count == surviving.count else { throw NoteEditError(.edt052) }
            var sequence = surviving.makeIterator()
            let next = visible.map { moving.contains($0) ? sequence.next()! : $0 }
            guard next != visible else { return }
            let attachments = try NoteAttachments(note)
            try markEdited(note)
            try attachments.publish([(PageOrder.orderName, Self.orderData(next + full.filter(hidden.contains)))])
            content.updateOrder(next)
        }
    }

    private func change<T>(_ action: (LocalNote) throws -> T) throws -> T {
        NoteFiles.lock.lock(); defer { NoteFiles.lock.unlock() }
        let before = content.note
        let latest = try library.editGeneration(id: before.id)
        guard let live = library.note(id: before.id), !live.driveOnly, live.received == before.received, live.pages == before.pages,
              latest == generation || NoteFiles.changedSafely(in: live.directory, from: generation, to: latest) else {
            throw NoteEditError(.edt053)
        }
        generation = latest
        let oldGeneration = generation
        defer {
            if let fresh = library.note(id: live.id) { content.updateNote(fresh) }
            if generation != oldGeneration { library.edited(id: live.id) }
        }
        do { return try action(live) }
        catch let error as NoteEditError { throw error }
        catch let error as ReviewCardChanged { throw error }
        catch { throw NoteEditError(.edt054) }
    }

    private func markEdited(_ note: LocalNote) throws {
        var record = try LocalEdits.read(in: note.directory)
            ?? LocalEdits(base: note.sha, since: Int64((Date().timeIntervalSince1970 * 1000).rounded()), generation: try library.editGeneration(id: note.id))
        guard record.generation < Int64.max else { throw NoteEditError(.edt001) }
        record.generation += 1
        try record.write(in: note.directory)
        generation = record.generation
    }

    private func validSlot(_ slot: Int, _ note: LocalNote) throws {
        guard (0..<note.pages).contains(slot) else { throw NoteEditError(.edt029) }
    }

    private func pageLayout(_ note: LocalNote) throws -> ([Int], Set<Int>) {
        guard !content.orderDamaged else { throw NoteEditError(.edt055) }
        let full: [Int]
        if note.attachmentNames().contains(PageOrder.orderName) {
            guard let data = note.attachment(PageOrder.orderName), data.count <= PageOrder.cap,
                  let parsed = PageOrder.full(data, pages: note.pages) else { throw NoteEditError(.edt055) }
            full = parsed
        } else { full = Array(0..<note.pages) }
        let hidden = note.attachment(PageOrder.hiddenName).flatMap { $0.count <= PageOrder.cap ? PageOrder.hidden($0, pages: note.pages) : nil } ?? []
        return (full, hidden)
    }

    private static func textName(_ id: String, _ slot: Int) -> String { "\(TypedBlock.prefix)\(slot)-\(id).json" }
    private static func imageName(_ id: String, _ slot: Int) -> String { "penlens-page-image-v1-\(slot)-\(id).json" }

    private static func validTextBounds(_ bounds: CGRect) -> Bool {
        [bounds.origin.x, bounds.origin.y, bounds.origin.x + bounds.size.width, bounds.origin.y + bounds.size.height]
            .allSatisfy { $0.isFinite && (0...1).contains($0) } && bounds.size.width > 0 && bounds.size.height > 0
    }

    private static func floatBounds(_ bounds: CGRect) -> CGRect {
        let l = CGFloat(Float(bounds.origin.x)), t = CGFloat(Float(bounds.origin.y))
        return CGRect(x: l, y: t, width: CGFloat(Float(bounds.origin.x + bounds.size.width)) - l,
                      height: CGFloat(Float(bounds.origin.y + bounds.size.height)) - t)
    }

    private static func normalized(_ rich: RichText) -> RichText {
        var runs: [StyleRun] = []
        for run in rich.runs where run.style != .plain {
            if let last = runs.last, last.end == run.start, last.style == run.style {
                runs[runs.count - 1] = StyleRun(start: last.start, end: run.end, style: run.style)
            } else { runs.append(run) }
        }
        var paragraphs = rich.paragraphs
        while paragraphs.last == .plain { paragraphs.removeLast() }
        return RichText(runs: runs, paragraphs: paragraphs)
    }

    static func textData(_ block: TypedBlock) -> Data {
        let plain = block.rich.isPlain && !block.isBody
        var fields: [(String, String)] = [("kind", TabletJSON.quote("penlens-page-text")), ("version", plain ? "1" : "2"),
            ("id", TabletJSON.quote(block.id)), ("page", String(block.slot)), ("createdAt", String(block.createdAt)),
            ("bounds", TabletJSON.bounds(block.bounds)), ("text", TabletJSON.quote(block.text))]
        if !plain {
            let runs = block.rich.runs.map { run in
                let st = run.style
                let flags = (st.bold ? 1 : 0) | (st.italic ? 2 : 0) | (st.underline ? 4 : 0) | (st.strike ? 8 : 0)
                return TabletJSON.array([String(run.start), String(run.end), String(flags), st.color.map(String.init) ?? "null",
                                         st.background.map(String.init) ?? "null", TabletJSON.number(st.size)])
            }
            let paras = block.rich.paragraphs.map { TabletJSON.integers([$0.align.rawValue, $0.list.rawValue, $0.checked ? 1 : 0, $0.indent]) }
            fields += [("rich", TabletJSON.object([("runs", TabletJSON.array(runs)), ("paras", TabletJSON.array(paras))])),
                       ("role", TabletJSON.quote(block.isBody ? "body" : "box"))]
        }
        return Data(TabletJSON.object(fields).utf8)
    }

    static func orderData(_ slots: [Int], before: [Int]? = nil) -> Data {
        var fields = [("version", "1"), ("slots", TabletJSON.integers(slots))]
        if let before { fields.append(("before", TabletJSON.integers(before))) }
        return Data(TabletJSON.object(fields).utf8)
    }

    private static func imageData(_ row: PageImageRow) -> Data {
        Data(TabletJSON.object([("kind", TabletJSON.quote("penlens-page-image")), ("version", "1"),
            ("id", TabletJSON.quote(row.id)), ("page", String(row.slot)), ("createdAt", String(row.createdAt)),
            ("ext", TabletJSON.quote(row.file.hasSuffix(".png") ? "png" : "jpg")), ("bounds", TabletJSON.bounds(row.bounds))]).utf8)
    }

    private static func clampImage(_ bounds: CGRect) throws -> CGRect {
        let l = Float(bounds.origin.x), t = Float(bounds.origin.y)
        let r = Float(bounds.origin.x + bounds.size.width), b = Float(bounds.origin.y + bounds.size.height)
        guard [l, t, r, b].allSatisfy(\.isFinite) else { throw NoteEditError(.edt056) }
        let w = min(max(r - l, 0.02), 4), h = min(max(b - t, 0.02), 4)
        let left = min(max(l, -w + 0.02), 0.98), top = min(max(t, -h + 0.02), 0.98)
        return CGRect(x: CGFloat(left), y: CGFloat(top), width: CGFloat(left + w) - CGFloat(left),
                      height: CGFloat(top + h) - CGFloat(top))
    }

    static let maxPictureEdge = 2400

    private static func shrunk(_ image: CGImage) -> CGImage? {
        let edge = max(image.width, image.height)
        guard edge > maxPictureEdge else { return image }
        let scale = Double(maxPictureEdge) / Double(edge)
        let width = max(1, Int((Double(image.width) * scale).rounded())), height = max(1, Int((Double(image.height) * scale).rounded()))
        guard let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
                                      space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        context.interpolationQuality = .high
        context.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        return context.makeImage()
    }

    private static func picture(_ data: Data, keepEncoding: Bool) throws -> (Data, String) {
        guard let image = NSImage(data: data) else { throw NoteEditError(.edt057) }
        let source = CGImageSourceCreateWithData(data as CFData, nil)
        if keepEncoding, let source, let type = CGImageSourceGetType(source) as String?,
           type == "public.png" || type == "public.jpeg" { return (data, type == "public.png" ? "png" : "jpg") }
        var decoded: CGImage?
        if let source {
            let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any]
            let edge = max((props?[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue ?? 0,
                           (props?[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue ?? 0)
            decoded = CGImageSourceCreateThumbnailAtIndex(source, 0, [kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true, kCGImageSourceThumbnailMaxPixelSize: max(1, min(edge, maxPictureEdge))] as CFDictionary)
        }
        if decoded == nil { decoded = image.cgImage(forProposedRect: nil, context: nil, hints: nil).flatMap(shrunk) }
        guard let decoded else { throw NoteEditError(.edt057) }
        let alpha = ![CGImageAlphaInfo.none, .noneSkipFirst, .noneSkipLast].contains(decoded.alphaInfo)
        if alpha, !seeThrough(decoded), let opaque = withoutAlpha(decoded) {
            let rep = NSBitmapImageRep(cgImage: opaque)
            guard let jpg = rep.representation(using: .jpeg, properties: [.compressionFactor: 0.9]),
                  let png = rep.representation(using: .png, properties: [:]) else { throw NoteEditError(.edt058) }
            return png.count <= jpg.count ? (png, "png") : (jpg, "jpg")
        }
        let rep = NSBitmapImageRep(cgImage: decoded)
        guard let output = rep.representation(using: alpha ? .png : .jpeg, properties: [.compressionFactor: 0.9]) else {
            throw NoteEditError(.edt058)
        }
        return (output, alpha ? "png" : "jpg")
    }

    static func seeThrough(_ image: CGImage) -> Bool {
        let width = image.width, height = image.height
        guard let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: width * 4,
                                      space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue),
              let data = context.data else { return true }
        context.clear(CGRect(x: 0, y: 0, width: width, height: height))
        context.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        let bytes = data.bindMemory(to: UInt8.self, capacity: width * height * 4)
        for index in stride(from: 3, to: width * height * 4, by: 4) where bytes[index] != 255 { return true }
        return false
    }

    private static func withoutAlpha(_ image: CGImage) -> CGImage? {
        guard let context = CGContext(data: nil, width: image.width, height: image.height, bitsPerComponent: 8, bytesPerRow: 0,
                                      space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                      bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        return context.makeImage()
    }
}
