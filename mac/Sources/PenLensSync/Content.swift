import CoreGraphics
import CoreText
import Foundation
import ImageIO
import PDFKit

public enum PaperTemplate: String, CaseIterable, Sendable {
    case PLAIN, RULED, RULED_NARROW, RULED_WIDE, GRID, GRID_NARROW, GRID_WIDE, DOT, DOT_NARROW, DOT_WIDE, OXFORD,
         CORNELL, MUSIC, CHECKLIST, WEEKLY, MONTHLY
}

public enum NoteLayout: String, Sendable { case CONTINUOUS, SINGLE }

public enum PaperSize: String, Sendable {
    case LANDSCAPE, PORTRAIT
    public var aspect: CGFloat { self == .LANDSCAPE ? CGFloat(Float(850) / Float(568)) : CGFloat(Float(1) / Float(1.41421)) }
    var exportSize: CGSize { self == .LANDSCAPE ? CGSize(width: 850, height: 568) : CGSize(width: 595, height: 842) }
}

public struct PageImageRow: Sendable, Equatable {
    public let id: String
    public let slot: Int
    public let bounds: CGRect
    public let createdAt: Int64
    public let file: String
}

public final class NoteContent: @unchecked Sendable {
    private var storedNote: LocalNote
    public var note: LocalNote { lock.withLock { storedNote } }
    private var storedOrder: [Int]
    public var order: [Int] { lock.withLock { storedOrder } }
    public let orderDamaged: Bool
    public let template: PaperTemplate
    public let layout: NoteLayout?
    public let size: PaperSize
    public let background: UInt32
    let pdf: CGPDFDocument?
    var pdfSources: [Int: Int]
    private(set) var texts: [Int: [TypedBlock]]
    public let unreadableText: Set<Int>
    private(set) var images: [Int: [PageImageRow]]

    let lock = NSRecursiveLock()
    private var inkCache: [Int: ([InkStroke], [StrokeShape]?)] = [:]
    private let imageCache: NSCache<NSString, CGImage> = {
        let cache = NSCache<NSString, CGImage>()
        cache.totalCostLimit = 256 * 1024 * 1024
        return cache
    }()
    private let pdfImageCache: NSCache<NSString, CGImage> = {
        let cache = NSCache<NSString, CGImage>()
        cache.totalCostLimit = 64 * 1024 * 1024
        cache.countLimit = 128
        return cache
    }()
    private var layoutCache: [String: TextLayout] = [:]
    private var searchable: PDFDocument?
    private var pdfPageSizes: [Int: CGSize] = [:]
    private var exportImages: [String: Data]?
    private var exportInk: [Int: Data]?

    func exportSnapshot() throws -> NoteContent {
        try NoteFiles.lock.withLock { try lock.withLock { try NoteContent(copying: self) } }
    }

    private init(copying source: NoteContent) throws {
        storedNote = source.storedNote; storedOrder = source.storedOrder
        orderDamaged = source.orderDamaged; template = source.template; layout = source.layout
        size = source.size; background = source.background; pdf = source.pdf
        pdfSources = source.pdfSources; texts = source.texts
        unreadableText = source.unreadableText; images = source.images
        hidden = source.hidden; hiddenPictures = source.hiddenPictures
        inkCache = source.inkCache
        var ink: [Int: Data] = [:], pictures: [String: Data] = [:]
        let directory = storedNote.directory
        for slot in storedOrder where inkCache[slot] == nil {
            try Task.checkCancellation()
            let url = directory.appending(path: "ink/\(slot).json")
            if FileManager.default.fileExists(atPath: url.path) {
                ink[slot] = try Data(contentsOf: url, options: .alwaysMapped)
            }
        }
        let names = Set(images.values.joined().map(\.file))
        for row in storedNote.manifest() where names.contains(row.name) {
            try Task.checkCancellation()
            pictures[row.name] = try Data(contentsOf: directory.appending(path: "attach/" + row.file), options: .alwaysMapped)
        }
        exportInk = ink; exportImages = pictures
    }

    func textDocument() -> PDFDocument? {
        lock.withLock {
            if searchable == nil, storedNote.kind == .pdf, let url = storedNote.pdfURL { searchable = PDFDocument(url: url) }
            return searchable
        }
    }

    public init(note: LocalNote) {
        self.storedNote = note
        let manifest = note.manifest()
        let names = manifest.map(\.name)
        let urls = Dictionary(manifest.map { (Data($0.name.utf8), note.directory.appending(path: "attach/\($0.file)")) },
                              uniquingKeysWith: { first, _ in first })
        func data(_ name: String, limit: Int) -> Data? {
            guard let url = urls[Data(name.utf8)],
                  let size = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.intValue,
                  (1...limit).contains(size) else { return nil }
            return try? Data(contentsOf: url)
        }
        let isNote = note.kind == .note

        var damaged = false
        var full = Array(0..<note.pages)
        if names.contains(PageOrder.orderName) {
            if let raw = data(PageOrder.orderName, limit: PageOrder.cap), let order = PageOrder.full(raw, pages: note.pages) {
                full = order
            } else {
                damaged = true
            }
        }
        if !damaged, let raw = data(PageOrder.hiddenName, limit: PageOrder.cap) {
            let hidden = PageOrder.hidden(raw, pages: note.pages)
            full = full.filter { !hidden.contains($0) }
        }
        pdfSources = [:]
        if !isNote && names.contains(PDFPageSources.name) {
            if let raw = data(PDFPageSources.name, limit: PageOrder.cap),
               let map = try? PDFPageSources.decode(raw) {
                pdfSources = map.sources
            } else { damaged = true }
        }
        storedOrder = full
        orderDamaged = damaged

        func line(_ name: String, _ count: Int) -> String? {
            guard let url = urls[Data(name.utf8)], let handle = try? FileHandle(forReadingFrom: url) else { return nil }
            defer { try? handle.close() }
            return (try? handle.read(upToCount: count)).map { String(decoding: $0, as: UTF8.self) }
        }
        template = isNote ? line("penlens-note-paper-v1.txt", 25).flatMap { raw in
            PaperTemplate.allCases.first { raw == "v1:\($0.rawValue)\n" }
        } ?? .PLAIN : .PLAIN
        size = isNote ? line("penlens-note-size-v1.txt", 25).flatMap { raw in
            raw == "v1:PORTRAIT\n" ? .PORTRAIT : raw == "v1:LANDSCAPE\n" ? .LANDSCAPE : nil
        } ?? .LANDSCAPE : .LANDSCAPE
        layout = line("penlens-note-layout-v1.txt", 25).flatMap { raw in
            NoteLayout(rawValue: String(raw.dropFirst(3).dropLast())).flatMap { raw == "v1:\($0.rawValue)\n" ? $0 : nil }
        }
        var colour: UInt32 = 0xFFFF_FFFF
        if isNote, let raw = line("penlens-note-color-v1.txt", 16), raw.count == 11, raw.hasPrefix("v1:#"), raw.hasSuffix("\n") {
            let hex = raw.dropFirst(4).dropLast()
            if hex.utf8.allSatisfy({ (48...57).contains($0) || (65...70).contains($0) }), let rgb = UInt32(hex, radix: 16) {
                colour = 0xFF00_0000 | rgb
            }
        }
        background = colour

        pdf = note.pdfURL.flatMap { CGPDFDocument($0 as CFURL) }

        var texts: [Int: [TypedBlock]] = [:]
        var unreadable = Set<Int>()
        var rowsPerSlot: [Int: Int] = [:]
        for name in names {
            guard let (slot, id) = TypedBlock.parseName(name) else { continue }
            rowsPerSlot[slot, default: 0] += 1
            if unreadable.contains(slot) { continue }
            if let raw = data(name, limit: TypedBlock.maxRowBytes), let block = TypedBlock(json: raw, slot: slot, id: id) {
                texts[slot, default: []].append(block)
            } else {
                unreadable.insert(slot)
            }
        }
        for (slot, count) in rowsPerSlot where count > 64 { unreadable.insert(slot) }
        for slot in unreadable { texts[slot] = nil }
        self.texts = texts.mapValues { $0.sorted(by: TypedBlock.drawOrder) }
        unreadableText = unreadable

        var images: [Int: [PageImageRow]] = [:]
        let present = Set(names)
        for name in names {
            guard let row = Self.imageRow(name, data: { data(name, limit: 4096) }), present.contains(row.file) else { continue }
            images[row.slot, default: []].append(row)
        }
        self.images = images.mapValues { $0.sorted { $0.createdAt < $1.createdAt } }
    }

    public var pageCount: Int { order.count }

    func sourcePage(_ slot: Int) -> Int? {
        lock.withLock {
            let index = pdfSources[slot] ?? slot
            guard let pdf, (0..<pdf.numberOfPages).contains(index) else { return nil }
            return index
        }
    }

    private func pdfSize(slot: Int) -> CGSize? {
        lock.withLock {
            guard storedNote.kind == .pdf else { return nil }
            if let cached = pdfPageSizes[pdfSources[slot] ?? slot] { return cached }
            guard let index = sourcePage(slot), let page = pdf?.page(at: index + 1) else {
                return CGSize(width: 595, height: 842)
            }
            let visible = Self.visibleSize(page)
            pdfPageSizes[index] = visible
            return visible
        }
    }

    public func aspect(slot: Int) -> CGFloat {
        guard let visible = pdfSize(slot: slot) else { return size.aspect }
        return CGFloat(max(1, Int(visible.width))) / CGFloat(max(1, Int(visible.height)))
    }

    public func exportSize(slot: Int) -> CGSize {
        pdfSize(slot: slot) ?? size.exportSize
    }

    public func textBoxes(slot: Int) -> [TypedBlock] { lock.withLock { texts[slot] ?? [] } }

    private var hidden: Set<String> = []
    public var hiddenTexts: Set<String> {
        get { lock.lock(); defer { lock.unlock() }; return hidden }
        set { lock.lock(); hidden = newValue; lock.unlock() }
    }

    private var carriedInk: (slot: Int, strokes: Set<Int>)?
    public var hiddenInk: (slot: Int, strokes: Set<Int>)? {
        get { lock.lock(); defer { lock.unlock() }; return carriedInk }
        set { lock.lock(); carriedInk = newValue; lock.unlock() }
    }

    private var hiddenPictures: Set<String> = []
    public var hiddenImages: Set<String> {
        get { lock.lock(); defer { lock.unlock() }; return hiddenPictures }
        set { lock.lock(); hiddenPictures = newValue; lock.unlock() }
    }

    public func drawObjects(pictures: [(file: String, bounds: CGRect)], texts blocks: [TypedBlock], in context: CGContext, rect: CGRect) {
        guard rect.width > 0, rect.height > 0 else { return }
        context.saveGState()
        defer { context.restoreGState() }
        context.interpolationQuality = .high
        for picture in pictures {
            guard let image = image(picture.file) else { continue }
            let target = CGRect(x: rect.minX + picture.bounds.minX * rect.width, y: rect.minY + picture.bounds.minY * rect.height,
                                width: picture.bounds.width * rect.width, height: picture.bounds.height * rect.height)
            context.saveGState()
            context.translateBy(x: target.minX, y: target.maxY)
            context.scaleBy(x: 1, y: -1)
            context.draw(image, in: CGRect(origin: .zero, size: target.size))
            context.restoreGState()
        }
        if !blocks.isEmpty { TextPainter.draw(blocks, in: context, rect: rect, layouts: { self.layout($0, width: $1) }) }
    }

    public func draw(slot: Int, in context: CGContext, rect: CGRect, visible: CGRect? = nil, dark: Bool = false,
                     replay: InkReplay? = nil) {
        InkReplay.drawing(replay) {
            NoteColors.drawing(dark: dark) { drawPage(slot: slot, in: context, rect: rect, visible: visible) }
        }
    }

    public func turns(slot: Int, from old: InkReplay?, to new: InkReplay?) -> Bool {
        func turned(_ at: Int64) -> Bool { InkReplay.ahead(old, at) != InkReplay.ahead(new, at) }
        lock.lock(); defer { lock.unlock() }
        return strokes(slot: slot).contains { turned($0.at) } || (texts[slot] ?? []).contains { turned($0.createdAt) }
    }

    public func recorded(during replay: InkReplay) -> [(at: Int64, slot: Int, y: CGFloat)] {
        lock.lock(); defer { lock.unlock() }
        var marks: [(at: Int64, slot: Int, y: CGFloat)] = []
        for slot in storedOrder {
            for stroke in strokes(slot: slot) where replay.during(stroke.at) {
                marks.append((stroke.at, slot, CGFloat(stroke.points.first?.y ?? 0)))
            }
        }
        return marks.sorted { $0.at < $1.at }
    }

    public func replayHit(slot: Int, point: CGPoint, reach: CGFloat, replay: InkReplay) -> Int64? {
        lock.lock(); defer { lock.unlock() }
        let strokes = strokes(slot: slot)
        return InkReplay.hit(strokes, replay: replay, point: point, aspect: aspect(slot: slot), reach: reach).map { strokes[$0].at }
    }

    private func drawPage(slot: Int, in context: CGContext, rect: CGRect, visible: CGRect?) {
        lock.lock(); defer { lock.unlock() }
        guard rect.width > 0, rect.height > 0 else { return }
        context.saveGState()
        defer { context.restoreGState() }
        let page = sourcePage(slot).flatMap { pdf?.page(at: $0 + 1) }
        context.setFillColor(Self.color(note.kind == .pdf ? 0xFFFF_FFFF : background))
        context.fill(rect)
        if let page {
            drawPDF(page, in: context, rect: rect, visible: visible, dark: NoteColors.active)
        } else if note.kind == .note {
            PaperPainter.draw(template, in: context, rect: rect)
        }
        if let rows = images[slot], !rows.isEmpty {
            context.saveGState()
            context.clip(to: rect)
            context.interpolationQuality = .high
            for row in rows where !hiddenPictures.contains(row.id) {
                guard let image = image(row.file) else { continue }
                let target = CGRect(x: rect.minX + row.bounds.minX * rect.width, y: rect.minY + row.bounds.minY * rect.height,
                                    width: row.bounds.width * rect.width, height: row.bounds.height * rect.height)
                context.saveGState()
                context.translateBy(x: target.minX, y: target.maxY)
                context.scaleBy(x: 1, y: -1)
                context.draw(image, in: CGRect(origin: .zero, size: target.size))
                context.restoreGState()
            }
            context.restoreGState()
        }
        if note.kind == .pdf && page == nil && pdfSources[slot] != -1 {
            TextPainter.centered("이 쪽을 표시하지 못했어요.", in: context, center: CGPoint(x: rect.midX, y: rect.midY),
                                 size: rect.width / 32, color: Self.color(0xFF44_4444))
        }
        if let blocks = texts[slot]?.filter({ !hidden.contains($0.id) }), !blocks.isEmpty {
            let replay = InkReplay.active
            let later = blocks.filter { InkReplay.ahead(replay, $0.createdAt) }
            TextPainter.draw(later.isEmpty ? blocks : blocks.filter { !InkReplay.ahead(replay, $0.createdAt) },
                             in: context, rect: rect, layouts: { self.layout($0, width: $1) })
            if !later.isEmpty {
                context.saveGState()
                context.setAlpha(InkReplay.faint)
                context.beginTransparencyLayer(auxiliaryInfo: nil)
                TextPainter.draw(later, in: context, rect: rect, layouts: { self.layout($0, width: $1) })
                context.endTransparencyLayer()
                context.restoreGState()
            }
        }
        let (strokes, shapes) = ink(slot: slot)
        if let carried = carriedInk, carried.slot == slot, !carried.strokes.isEmpty {
            let kept = strokes.indices.filter { !carried.strokes.contains($0) }
            StrokeRenderer.draw(kept.map { strokes[$0] }, shapes: kept.map { shapes[$0] }, in: context, rect: rect, visible: visible)
        } else {
            StrokeRenderer.draw(strokes, shapes: shapes, in: context, rect: rect, visible: visible)
        }
    }

    public func image(slot: Int, width: Int, scale: CGFloat = 1, dark: Bool = false) -> CGImage? {
        let aspect = aspect(slot: slot)
        let w = max(1, Int(CGFloat(width) * scale)), h = max(1, Int((CGFloat(width) / aspect * scale).rounded()))
        guard let context = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                                      space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        context.translateBy(x: 0, y: CGFloat(h))
        context.scaleBy(x: 1, y: -1)
        draw(slot: slot, in: context, rect: CGRect(x: 0, y: 0, width: w, height: h), dark: dark)
        return context.makeImage()
    }

    public var isBlank: Bool {
        lock.withLock {
            (0..<max(1, storedNote.pages)).allSatisfy { slot in
                strokes(slot: slot).isEmpty && (texts[slot] ?? []).isEmpty && (images[slot] ?? []).isEmpty
            } && unreadableText.isEmpty
        }
    }

    func strokes(slot: Int) -> [InkStroke] {
        lock.lock(); defer { lock.unlock() }
        if let cached = inkCache[slot] { return cached.0 }
        if let exportInk { return exportInk[slot].flatMap { try? Ink.decode($0) } ?? [] }
        let strokes = note.inkData(page: slot).flatMap { try? Ink.decode($0) } ?? []
        inkCache[slot] = (strokes, nil)
        return strokes
    }

    func unreadInk(slot: Int) -> Data? {
        lock.withLock {
            guard inkCache[slot] == nil else { return nil }
            return exportInk.map { $0[slot] ?? Data() } ?? storedNote.inkData(page: slot) ?? Data()
        }
    }

    func ink(slot: Int) -> ([InkStroke], [StrokeShape]) {
        lock.lock(); defer { lock.unlock() }
        if let cached = inkCache[slot], let shapes = cached.1 { return (cached.0, shapes) }
        let strokes = strokes(slot: slot)
        let aspect = aspect(slot: slot)
        let built = (strokes, strokes.map { StrokeRenderer.build($0, aspect: aspect) })
        if exportInk == nil { inkCache[slot] = built }
        return built
    }

    public func inkArea(slot: Int, at indices: [Int], in rect: CGRect) -> CGRect {
        let shapes = ink(slot: slot).1, scale = rect.width / StrokeRenderer.unit
        let area = indices.filter(shapes.indices.contains).reduce(CGRect.null) { $0.union(shapes[$1].bounds) }
        guard !area.isNull else { return .null }
        return area.applying(CGAffineTransform(scaleX: scale, y: scale)).offsetBy(dx: rect.minX, dy: rect.minY).insetBy(dx: -2, dy: -2).integral
    }

    public func image(_ file: String) -> CGImage? {
        lock.lock(); defer { lock.unlock() }
        if let cached = imageCache.object(forKey: file as NSString) { return cached }
        let source: CGImageSource?
        if let exportImages {
            source = exportImages[file].flatMap { CGImageSourceCreateWithData($0 as CFData, nil) }
        } else {
            source = note.attachmentURL(file).flatMap { CGImageSourceCreateWithURL($0 as CFURL, nil) }
        }
        guard let source, let image = CGImageSourceCreateImageAtIndex(source, 0, nil) else { return nil }
        imageCache.setObject(image, forKey: file as NSString, cost: image.bytesPerRow * image.height)
        return image
    }

    func updateNote(_ note: LocalNote) { lock.withLock { storedNote = note } }

    func updateOrder(_ order: [Int]) { lock.withLock { storedOrder = order } }

    func updateInk(_ strokes: [InkStroke], slot: Int) {
        lock.withLock {
            guard let old = inkCache[slot], let shapes = old.1 else { inkCache[slot] = (strokes, nil); return }
            let known = StrokeMemory(old.0, shapes), aspect = aspect(slot: slot)
            inkCache[slot] = (strokes, strokes.map { known[$0] ?? StrokeRenderer.build($0, aspect: aspect) })
        }
    }

    func updateTexts(_ blocks: [TypedBlock], slot: Int) {
        lock.withLock {
            layoutCache = layoutCache.filter { !$0.key.hasPrefix("\(slot)/") }
            texts[slot] = blocks.sorted(by: TypedBlock.drawOrder)
        }
    }

    func updateImages(_ rows: [PageImageRow], slot: Int) {
        lock.withLock {
            for old in images[slot] ?? [] where !rows.contains(where: { $0.file == old.file }) { imageCache.removeObject(forKey: old.file as NSString) }
            images[slot] = rows.sorted { $0.createdAt < $1.createdAt }
        }
    }

    func layout(_ block: TypedBlock, width: Int) -> TextLayout {
        let key = "\(block.slot)/\(block.id)/\(width)/f\(TextFace.generation)" + (NoteColors.active ? "/dark" : "")
        lock.lock(); defer { lock.unlock() }
        if let cached = layoutCache[key] { return cached }
        let made = TextLayout(block.text, rich: block.rich, width: CGFloat(width))
        layoutCache[key] = made
        return made
    }

    func drawPDF(_ page: CGPDFPage, in context: CGContext, rect: CGRect, visible: CGRect? = nil, dark: Bool = false) {
        guard dark else { drawPDFVector(page, in: context, rect: rect); return }
        lock.lock(); defer { lock.unlock() }
        let clip = rect.intersection(context.boundingBoxOfClipPath).intersection(visible ?? rect)
        guard !clip.isNull, !clip.isEmpty else { return }
        let transform = context.ctm
        let sx = hypot(transform.a, transform.b), sy = hypot(transform.c, transform.d)
        guard sx.isFinite, sy.isFinite, sx > 0, sy > 0, rect.width > 0, rect.height > 0 else { return }
        let pixelWidth = ceil(rect.width * sx), pixelHeight = ceil(rect.height * sy)
        guard pixelWidth.isFinite, pixelHeight.isFinite, pixelWidth < 1_000_000_000, pixelHeight < 1_000_000_000 else { return }
        let scaleX = pixelWidth / rect.width, scaleY = pixelHeight / rect.height
        let pixels = CGRect(x: (clip.minX - rect.minX) * scaleX, y: (clip.minY - rect.minY) * scaleY,
                            width: clip.width * scaleX, height: clip.height * scaleY)
        let tileSize = 512
        let firstX = max(0, Int(floor(pixels.minX / CGFloat(tileSize))))
        let firstY = max(0, Int(floor(pixels.minY / CGFloat(tileSize))))
        let lastX = Int(ceil(pixels.maxX / CGFloat(tileSize)))
        let lastY = Int(ceil(pixels.maxY / CGFloat(tileSize)))
        context.saveGState()
        defer { context.restoreGState() }
        context.clip(to: clip)
        context.interpolationQuality = .none
        for y in firstY..<max(firstY, lastY) {
            for x in firstX..<max(firstX, lastX) {
                let left = x * tileSize, top = y * tileSize
                let w = min(tileSize, Int(pixelWidth) - left), h = min(tileSize, Int(pixelHeight) - top)
                guard w > 0, h > 0 else { continue }
                let key = "\(page.pageNumber)/\(Int(pixelWidth))/\(Int(pixelHeight))/\(x)/\(y)/dark" as NSString
                let image: CGImage
                if let cached = pdfImageCache.object(forKey: key) { image = cached }
                else {
                    guard let bitmap = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
                                                 space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                                 bitmapInfo: CGBitmapInfo.byteOrder32Big.rawValue | CGImageAlphaInfo.premultipliedLast.rawValue),
                          let data = bitmap.data else { continue }
                    bitmap.setFillColor(CGColor(gray: 1, alpha: 1))
                    bitmap.fill(CGRect(x: 0, y: 0, width: w, height: h))
                    bitmap.translateBy(x: 0, y: CGFloat(h))
                    bitmap.scaleBy(x: 1, y: -1)
                    drawPDFVector(page, in: bitmap,
                                  rect: CGRect(x: -CGFloat(left), y: -CGFloat(top), width: pixelWidth, height: pixelHeight))
                    NoteColors.darkPixels(data.assumingMemoryBound(to: UInt8.self), width: w, height: h, bytesPerRow: bitmap.bytesPerRow)
                    guard let made = bitmap.makeImage() else { continue }
                    pdfImageCache.setObject(made, forKey: key, cost: made.bytesPerRow * made.height)
                    image = made
                }
                let target = CGRect(x: rect.minX + CGFloat(left) / scaleX, y: rect.minY + CGFloat(top) / scaleY,
                                    width: CGFloat(w) / scaleX, height: CGFloat(h) / scaleY)
                context.saveGState()
                context.translateBy(x: target.minX, y: target.maxY)
                context.scaleBy(x: 1, y: -1)
                context.draw(image, in: CGRect(origin: .zero, size: target.size))
                context.restoreGState()
            }
        }
    }

    private func drawPDFVector(_ page: CGPDFPage, in context: CGContext, rect: CGRect) {
        let visible = Self.visibleSize(page)
        context.saveGState()
        context.clip(to: rect)
        context.translateBy(x: rect.minX, y: rect.maxY)
        context.scaleBy(x: rect.width / visible.width, y: -rect.height / visible.height)
        context.concatenate(Self.boxTransform(page))
        context.clip(to: page.getBoxRect(.cropBox))
        context.interpolationQuality = .high
        context.drawPDFPage(page)
        context.restoreGState()
    }

    static func visibleSize(_ page: CGPDFPage) -> CGSize {
        let box = page.getBoxRect(.cropBox).standardized
        return page.rotationAngle % 180 == 0 ? box.size : CGSize(width: box.height, height: box.width)
    }

    static func boxTransform(_ page: CGPDFPage) -> CGAffineTransform {
        let box = page.getBoxRect(.cropBox).standardized
        let visible = visibleSize(page)
        var t = CGAffineTransform.identity
        switch ((page.rotationAngle % 360) + 360) % 360 {
        case 90: t = CGAffineTransform(a: 0, b: -1, c: 1, d: 0, tx: 0, ty: visible.height)
        case 180: t = CGAffineTransform(a: -1, b: 0, c: 0, d: -1, tx: visible.width, ty: visible.height)
        case 270: t = CGAffineTransform(a: 0, b: 1, c: -1, d: 0, tx: visible.width, ty: 0)
        default: break
        }
        return CGAffineTransform(translationX: -box.minX, y: -box.minY).concatenating(t)
    }

    static func color(_ argb: UInt32) -> CGColor {
        let argb = NoteColors.active ? NoteColors.dark(argb) : argb
        return CGColor(srgbRed: CGFloat((argb >> 16) & 0xFF) / 255, green: CGFloat((argb >> 8) & 0xFF) / 255,
                blue: CGFloat(argb & 0xFF) / 255, alpha: CGFloat(argb >> 24) / 255)
    }

    static func imageRow(_ name: String, data: () -> Data?) -> PageImageRow? {
        let prefix = "penlens-page-image-v1-"
        guard name.hasPrefix(prefix), name.hasSuffix(".json") else { return nil }
        let middle = name.dropFirst(prefix.count).dropLast(5)
        guard let dash = middle.firstIndex(of: "-") else { return nil }
        let slotText = middle[..<dash], idText = middle[middle.index(after: dash)...]
        guard (1...4).contains(slotText.count), slotText.utf8.allSatisfy({ (48...57).contains($0) }),
              slotText == "0" || slotText.first != "0", idText.utf8.count == 36,
              idText.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) || $0 == 45 }),
              let raw = data(), let json = try? JSONSerialization.jsonObject(with: raw) as? [String: Any],
              json["kind"] as? String == "penlens-page-image", (json["version"] as? NSNumber)?.intValue == 1,
              let id = json["id"] as? String, let page = (json["page"] as? NSNumber)?.intValue,
              let box = json["bounds"] as? [NSNumber], box.count >= 4 else { return nil }
        let ext = json["ext"] == nil ? "jpg" : json["ext"] as? String
        guard ext == "jpg" || ext == "png", name == "\(prefix)\(page)-\(id).json", let ext else { return nil }
        let l = CGFloat(box[0].floatValue), t = CGFloat(box[1].floatValue), r = CGFloat(box[2].floatValue), b = CGFloat(box[3].floatValue)
        return PageImageRow(id: id, slot: page, bounds: CGRect(x: l, y: t, width: r - l, height: b - t),
                            createdAt: (json["createdAt"] as? NSNumber)?.int64Value ?? 0, file: "\(prefix)\(page)-\(id).\(ext)")
    }
}

public enum PageBookmarks {
    public static let name = "penlens-page-bookmarks-v1.json"

    public static func decode(_ raw: Data?) -> Set<Int> {
        guard let raw, raw.count <= 64 * 1024, let json = try? JSONSerialization.jsonObject(with: raw) as? [String: Any],
              (json["version"] as? NSNumber)?.intValue == 1, let rows = json["slots"] as? [Any] else { return [] }
        return Set(rows.compactMap { ($0 as? NSNumber)?.intValue }.filter { (0..<5000).contains($0) })
    }

    public static func encode(_ slots: Set<Int>) -> Data {
        Data(("{\"slots\":[" + slots.sorted().map(String.init).joined(separator: ",") + "],\"version\":1}").utf8)
    }
}

public enum ObjectLocks {
    public static let name = "penlens-object-locks-v1.json"

    public static func isReservedFilename(_ name: String) -> Bool { name == self.name }

    public static func decode(_ raw: Data?) -> Set<String> {
        guard let raw, raw.count <= 256 * 1024,
              let json = try? JSONSerialization.jsonObject(with: raw) as? [String: Any],
              let version = json["version"] as? NSNumber, CFGetTypeID(version) != CFBooleanGetTypeID(), version == 1,
              let ids = json["ids"] as? [String], ids.count <= 4_000,
              ids.allSatisfy(validID), ids == Set(ids).sorted() else { return [] }
        return Set(ids)
    }

    public static func encode(_ ids: Set<String>) throws -> Data {
        guard ids.count <= 4_000, ids.allSatisfy(validID) else { throw NoteEditError(.edt003) }
        let data = try JSONSerialization.data(withJSONObject: ["version": 1, "ids": ids.sorted()], options: .sortedKeys)
        guard data.count <= 256 * 1024 else { throw NoteEditError(.edt004) }
        return data
    }

    private static func validID(_ id: String) -> Bool {
        id.utf8.count == 36 && id.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) || $0 == 45 }
    }
}

public struct PageNote: Sendable, Equatable, Identifiable {
    public let id: String
    public var slot: Int
    public var y: Double
    public var title: String
    public var body: String
    public var color: String
    public var updatedAt: Int64

    public init(id: String, slot: Int, y: Double, title: String, body: String, color: String, updatedAt: Int64) {
        self.id = id; self.slot = slot; self.y = y; self.title = title; self.body = body; self.color = color; self.updatedAt = updatedAt
    }

    public var label: String {
        let t = title.trimmingCharacters(in: .whitespacesAndNewlines)
        if !t.isEmpty { return t }
        let first = body.trimmingCharacters(in: .whitespacesAndNewlines).split(separator: "\n", omittingEmptySubsequences: true).first.map(String.init) ?? ""
        return first.isEmpty ? "메모" : first
    }
}

public enum PageNotes {
    public static let name = "penlens-page-notes-v1.json"
    static let cap = 4 * 1024 * 1024
    public static let colors = ["#FFF1A8", "#FFD6DE", "#D3E5FF", "#D5F2DB", "#E7DCFF"]

    public static func decode(_ raw: Data?) -> [PageNote] {
        guard let raw, raw.count <= cap, let json = try? JSONSerialization.jsonObject(with: raw) as? [String: Any],
              (json["version"] as? NSNumber)?.intValue == 1, let rows = json["notes"] as? [[String: Any]] else { return [] }
        var seen = Set<String>()
        let notes: [PageNote] = rows.compactMap { n in
            guard let id = n["id"] as? String, id.range(of: "^[A-Za-z0-9_-]{1,64}$", options: .regularExpression) != nil,
                  let slot = (n["slot"] as? NSNumber)?.intValue, (0..<5000).contains(slot), seen.insert(id).inserted else { return nil }
            let color = (n["color"] as? String).flatMap { $0.range(of: "^#[0-9A-Fa-f]{6}$", options: .regularExpression) != nil ? $0 : nil }
            return PageNote(id: id, slot: slot, y: min(1, max(0, (n["y"] as? NSNumber)?.doubleValue ?? 0.1)),
                            title: n["title"] as? String ?? "", body: n["body"] as? String ?? "",
                            color: color ?? colors[0], updatedAt: (n["updatedAt"] as? NSNumber)?.int64Value ?? 0)
        }
        return notes.sorted { ($0.slot, $0.y) < ($1.slot, $1.y) }
    }

    public static func readable(_ raw: Data) -> Bool {
        guard raw.count <= cap, let json = try? JSONSerialization.jsonObject(with: raw) as? [String: Any],
              (json["version"] as? NSNumber)?.intValue == 1, let rows = json["notes"] as? [[String: Any]] else { return false }
        return decode(raw).count == rows.count
    }

    public static func encode(_ notes: [PageNote]) -> Data {
        let rows: [[String: Any]] = notes.sorted { ($0.slot, $0.y) < ($1.slot, $1.y) }.map {
            ["id": $0.id, "slot": $0.slot, "y": $0.y, "title": $0.title, "body": $0.body, "color": $0.color, "updatedAt": $0.updatedAt]
        }
        return (try? JSONSerialization.data(withJSONObject: ["version": 1, "notes": rows], options: [.sortedKeys])) ?? Data()
    }
}

struct PDFPageSources: Codable {
    static let name = "penlens-pdf-pages-v1.json"
    var version = 1
    let sources: [Int: Int]
    static func decode(_ raw: Data) throws -> Self {
        let map = try JSONDecoder().decode(Self.self, from: raw)
        guard map.version == 1, map.sources.allSatisfy({ (1..<PageOrder.maxPages).contains($0.key) && (-1..<$0.key).contains($0.value) })
        else { throw NoteEditError(.edt005) }
        return map
    }
}

enum PageOrder {
    static let orderName = "penlens-page-order-v1.json"
    static let hiddenName = "penlens-page-hidden-v1.json"
    static let cap = 96 * 1024
    static let maxPages = 5_000

    static func full(_ raw: Data, pages: Int) -> [Int]? {
        guard let json = try? JSONSerialization.jsonObject(with: raw) as? [String: Any],
              Set(json.keys) == ["version", "slots"] || Set(json.keys) == ["version", "slots", "before"],
              isInteger(json["version"], 1), let current = list(json["slots"]) else { return nil }
        var prior: [Int]?
        if json["before"] != nil {
            guard let before = list(json["before"]), before.count + 1 == current.count else { return nil }
            prior = before
        }
        if pages <= 0 { return nil }
        if pages == current.count { return current }
        if let prior, pages == prior.count { return prior }
        if pages > current.count && pages <= maxPages { return current + Array(current.count..<pages) }
        return nil
    }

    static func hidden(_ raw: Data, pages: Int) -> Set<Int> {
        guard let json = try? JSONSerialization.jsonObject(with: raw) as? [String: Any], let rows = json["slots"] as? [Any] else { return [] }
        var out = Set<Int>()
        for row in rows {
            guard let n = row as? NSNumber else { return [] }
            let v = n.intValue
            if (0..<pages).contains(v) { out.insert(v) }
        }
        return out
    }

    static func list(_ any: Any?) -> [Int]? {
        guard let rows = any as? [Any], (1...maxPages).contains(rows.count) else { return nil }
        var seen = [Bool](repeating: false, count: rows.count)
        var out: [Int] = []
        out.reserveCapacity(rows.count)
        for row in rows {
            guard let n = row as? NSNumber, isWhole(n), (0..<rows.count).contains(n.intValue), !seen[n.intValue] else { return nil }
            seen[n.intValue] = true
            out.append(n.intValue)
        }
        return out
    }

    static func isInteger(_ any: Any?, _ value: Int) -> Bool {
        guard let n = any as? NSNumber, isWhole(n) else { return false }
        return n.intValue == value
    }

    static func isWhole(_ n: NSNumber) -> Bool {
        let type = String(cString: n.objCType)
        return ["c", "s", "i", "l", "q", "C", "S", "I", "L", "Q"].contains(type) && n.int64Value == Int64(Int32(truncatingIfNeeded: n.int64Value))
    }
}

extension PaperTemplate {
    public func preview(size: CGSize, scale: CGFloat = 2) -> CGImage? {
        let w = max(1, Int(size.width * scale)), h = max(1, Int(size.height * scale))
        guard let context = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                                      space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        context.translateBy(x: 0, y: CGFloat(h))
        context.scaleBy(x: 1, y: -1)
        let rect = CGRect(x: 0, y: 0, width: w, height: h)
        context.setFillColor(CGColor(gray: 1, alpha: 1))
        context.fill(rect)
        PaperPainter.draw(self, in: context, rect: rect)
        return context.makeImage()
    }
}

enum PaperPainter {
    static let line: UInt32 = 0xFFC9_D3E3
    static let gridLine: UInt32 = 0xFFDC_E3EE
    static let dotColor: UInt32 = 0xFFB8_C2D2
    static let rule: UInt32 = 0xFFA9_B6CA
    static let margin: UInt32 = 0xFFE7_A3A3
    static let label: UInt32 = 0xFF8C_97AA

    static func draw(_ template: PaperTemplate, in c: CGContext, rect b: CGRect) {
        guard template != .PLAIN else { return }
        let mm = b.width / 210
        guard mm.isFinite, mm > 0 else { return }
        c.saveGState()
        defer { c.restoreGState() }
        c.setLineCap(.butt)
        var width = max(mm * 0.22, 0.6)
        var stroke = line
        func seg(_ x0: CGFloat, _ y0: CGFloat, _ x1: CGFloat, _ y1: CGFloat) {
            c.setStrokeColor(NoteContent.color(stroke)); c.setLineWidth(width)
            c.strokeLineSegments(between: [CGPoint(x: x0, y: y0), CGPoint(x: x1, y: y1)])
        }
        func ruled(_ gapMm: CGFloat, left: CGFloat = 8, right: CGFloat = 8, top: CGFloat = 22) {
            var y = b.minY + top * mm
            while y < b.maxY - 10 * mm { seg(b.minX + left * mm, y, b.maxX - right * mm, y); y += gapMm * mm }
        }
        switch template {
        case .RULED: ruled(8)
        case .RULED_NARROW: ruled(6)
        case .RULED_WIDE: ruled(11)
        case .GRID, .GRID_NARROW, .GRID_WIDE:
            let gap = mm * (template == .GRID_NARROW ? 4 : template == .GRID_WIDE ? 9 : 6)
            stroke = gridLine
            var x = b.minX + gap
            while x < b.maxX - 1 { seg(x, b.minY, x, b.maxY); x += gap }
            var y = b.minY + gap
            while y < b.maxY - 1 { seg(b.minX, y, b.maxX, y); y += gap }
        case .DOT, .DOT_NARROW, .DOT_WIDE:
            let gap = mm * (template == .DOT_NARROW ? 4 : template == .DOT_WIDE ? 9 : 6)
            let r = max(mm * 0.3, 0.9)
            c.setFillColor(NoteContent.color(dotColor))
            var y = b.minY + gap
            while y < b.maxY - 1 {
                var x = b.minX + gap
                while x < b.maxX - 1 { c.fillEllipse(in: CGRect(x: x - r, y: y - r, width: 2 * r, height: 2 * r)); x += gap }
                y += gap
            }
        case .OXFORD:
            ruled(7, left: 30, right: 8, top: 26)
            stroke = margin
            width = max(mm * 0.3, 0.8)
            seg(b.minX + 28 * mm, b.minY, b.minX + 28 * mm, b.maxY)
            stroke = rule
            seg(b.minX, b.minY + 19 * mm, b.maxX, b.minY + 19 * mm)
        case .CORNELL:
            let summary = b.maxY - 50 * mm, cue = b.minX + 62 * mm
            var y = b.minY + 30 * mm
            while y < summary - 2 * mm { seg(cue, y, b.maxX - 8 * mm, y); y += 8 * mm }
            stroke = rule
            width = max(mm * 0.4, 1)
            seg(b.minX + 8 * mm, b.minY + 22 * mm, b.maxX - 8 * mm, b.minY + 22 * mm)
            seg(cue, b.minY + 22 * mm, cue, summary)
            seg(b.minX + 8 * mm, summary, b.maxX - 8 * mm, summary)
        case .MUSIC:
            let step = 2 * mm
            var top = b.minY + 25 * mm
            while top + 4 * step < b.maxY - 15 * mm {
                for i in 0...4 { seg(b.minX + 12 * mm, top + CGFloat(i) * step, b.maxX - 12 * mm, top + CGFloat(i) * step) }
                top += 4 * step + 12 * mm
            }
        case .CHECKLIST:
            let box = 4.4 * mm
            var y = b.minY + 24 * mm
            while y < b.maxY - 12 * mm {
                stroke = line
                seg(b.minX + 22 * mm, y, b.maxX - 10 * mm, y)
                let square = CGRect(x: b.minX + 12 * mm, y: y - box - 1.4 * mm, width: box, height: box)
                c.setStrokeColor(NoteContent.color(rule)); c.setLineWidth(width)
                c.addPath(CGPath(roundedRect: square, cornerWidth: 0.8 * mm, cornerHeight: 0.8 * mm, transform: nil))
                c.strokePath()
                y += 11 * mm
            }
        case .WEEKLY, .MONTHLY:
            let area = CGRect(x: b.minX + 10 * mm, y: b.minY + 24 * mm, width: b.width - 20 * mm, height: b.height - 34 * mm)
            stroke = rule
            width = max(mm * 0.3, 0.8)
            seg(area.minX, b.minY + 18 * mm, area.maxX, b.minY + 18 * mm)
            let font = max(3.6 * mm, 6)
            let days = ["월", "화", "수", "목", "금", "토", "일"]
            func cell(_ r: CGRect) {
                c.setStrokeColor(NoteContent.color(line)); c.setLineWidth(width); c.stroke(r)
            }
            if template == .WEEKLY {
                let cw = area.width / 2, ch = area.height / 4
                for i in 0..<8 {
                    let box = CGRect(x: area.minX + CGFloat(i % 2) * cw, y: area.minY + CGFloat(i / 2) * ch, width: cw, height: ch)
                    cell(box)
                    TextPainter.label(i < 7 ? days[i] : "메모", in: c, at: CGPoint(x: box.minX + 3 * mm, y: box.minY + 6 * mm),
                                      size: font, color: NoteContent.color(label))
                    stroke = line
                    var y = box.minY + 15 * mm
                    while y < box.maxY - 3 * mm { seg(box.minX + 3 * mm, y, box.maxX - 3 * mm, y); y += 8 * mm }
                }
            } else {
                let cw = area.width / 7, head = 8 * mm, ch = (area.height - head) / 6
                for col in 0..<7 {
                    TextPainter.label(days[col], in: c, at: CGPoint(x: area.minX + CGFloat(col) * cw + 3 * mm, y: area.minY + 5.6 * mm),
                                      size: font, color: NoteContent.color(label))
                }
                for r in 0..<6 {
                    for col in 0..<7 {
                        cell(CGRect(x: area.minX + CGFloat(col) * cw, y: area.minY + head + CGFloat(r) * ch, width: cw, height: ch))
                    }
                }
            }
        case .PLAIN: break
        }
    }
}
