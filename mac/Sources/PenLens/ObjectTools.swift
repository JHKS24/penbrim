import AppKit
import PenLensSync
import SwiftUI
import Translation
import UniformTypeIdentifiers
import Vision

struct TranslatePick: Equatable {
    var text: String
    var rect: CGRect
}

struct TranslatePopover: ViewModifier {
    @Binding var pick: TranslatePick?
    @State private var onMac: TranslatePick?

    func body(content: Content) -> some View {
        let shown = Binding(get: { pick != nil && onMac == nil }, set: { if !$0 { pick = nil } })
        content
            .popover(isPresented: shown, attachmentAnchor: .rect(.rect(pick?.rect ?? .zero)), arrowEdge: .bottom) {
                if let pick {
                    WebTranslateCard(text: pick.text, close: { self.pick = nil },
                                     onMac: Self.systemAvailable ? { onMac = pick; self.pick = nil } : nil)
                    .popoverPaper()
                }
            }
            .modifier(SystemTranslate(pick: Binding(get: { onMac }, set: { if $0 == nil { onMac = nil; pick = nil } })))
    }

    private static var systemAvailable: Bool {
        if #available(macOS 14.4, *) { return true }
        return false
    }

    static var available: Bool { true }
}

private struct SystemTranslate: ViewModifier {
    @Binding var pick: TranslatePick?

    func body(content: Content) -> some View {
        if #available(macOS 14.4, *) {
            content.translationPresentation(isPresented: Binding(get: { pick != nil }, set: { if !$0 { pick = nil } }),
                                            text: pick?.text ?? "",
                                            attachmentAnchor: .rect(.rect(pick?.rect ?? .zero)), arrowEdge: .bottom)
        } else {
            content
        }
    }
}

struct WebTranslateCard: View {
    let text: String
    let close: () -> Void
    let onMac: (() -> Void)?
    @AppStorage("translate-from") private var from = ""
    @AppStorage("translate-to") private var to = "Korean"
    @State private var result: Result<WordLookup.Lookup, Error>?

    static var languages: [(String, String)] { [
        ("Korean", uiText("한국어")), ("English", uiText("영어")), ("Japanese", uiText("일본어")),
        ("Simplified Chinese", uiText("중국어 간체")), ("Spanish", uiText("스페인어")), ("French", uiText("프랑스어")), ("German", uiText("독일어")),
    ] }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 6) {
                Picker(uiText("원래 언어"), selection: $from) {
                    Text(uiText("자동 감지")).tag("")
                    ForEach(Self.languages, id: \.0) { Text($0.1).tag($0.0) }
                }
                .labelsHidden().frame(width: 120)
                Icon(name: "ic_arrow_right", size: 14, tint: Pal.muted)
                Picker(uiText("번역할 언어"), selection: $to) {
                    ForEach(Self.languages, id: \.0) { Text($0.1).tag($0.0) }
                }
                .labelsHidden().frame(width: 120)
                Spacer(minLength: 4)
                Button(action: close) { Icon(name: "ic_x", size: 16, tint: Pal.muted).frame(width: 28, height: 28).contentShape(Rectangle()) }
                    .buttonStyle(.plain).help(uiText("range.close"))
            }
            Text(text).font(.pen(13)).foregroundStyle(Pal.muted).lineLimit(3).textSelection(.enabled)
            Group {
                switch result {
                case nil:
                    Text(uiText("번역하는 중이에요")).font(.pen(15)).foregroundStyle(Pal.quiet)
                case .failure(let error)?:
                    Text(uiError(error)).font(.pen(14)).foregroundStyle(Pal.danger)
                case .success(let found)?:
                    VStack(alignment: .leading, spacing: 8) {
                        Text(found.translation).font(.pen(19, true)).foregroundStyle(Pal.ink).textSelection(.enabled)
                        if !found.reading.isEmpty { Text(found.reading).font(.pen(13)).foregroundStyle(Pal.muted) }
                        ForEach(Array(found.senses.enumerated()), id: \.offset) { _, sense in
                            HStack(alignment: .firstTextBaseline, spacing: 8) {
                                if !sense.pos.isEmpty { Text(sense.pos).font(.pen(12, true)).foregroundStyle(Pal.accent) }
                                Text(sense.meaning).font(.pen(14)).foregroundStyle(Pal.ink).textSelection(.enabled)
                            }
                        }
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            HStack(spacing: 8) {
                Text(uiText("Google 번역")).font(.pen(12)).foregroundStyle(Pal.quiet)
                Spacer(minLength: 4)
                if case .success(let found)? = result {
                    Button(uiText("chat.copy")) {
                        NSPasteboard.general.clearContents()
                        NSPasteboard.general.setString(found.translation, forType: .string)
                    }
                }
                if let onMac { Button(uiText("이 Mac에서 번역"), action: onMac).help(uiText("인터넷 없이 이 Mac의 번역으로 봐요.")) }
            }
            .font(.pen(13))
        }
        .padding(14)
        .frame(width: 360)
        .task(id: "\(from)|\(to)") {
            result = nil
            do {
                let found = try await GoogleWebTranslate.lookup(text: text, source: from.isEmpty ? nil : from, target: to)
                if !Task.isCancelled { result = .success(found) }
            } catch {
                if !Task.isCancelled { result = .failure(error) }
            }
        }
    }
}

enum ObjectTools {
    static func webSearch(_ text: String) {
        let words = text.split(whereSeparator: \.isWhitespace).joined(separator: " ")
        guard !words.isEmpty else { return }
        var parts = URLComponents(string: "https://www.google.com/search")!
        parts.queryItems = [URLQueryItem(name: "q", value: String(words.prefix(300)))]
        if let url = parts.url { NSWorkspace.shared.open(url) }
    }

    static func share(_ items: [Any], from view: NSView, rect: CGRect) {
        let picker = NSSharingServicePicker(items: items)
        picker.show(relativeTo: rect.isEmpty ? CGRect(x: rect.midX, y: rect.midY, width: 1, height: 1) : rect, of: view, preferredEdge: .minY)
    }

    static func temporaryFile(_ data: Data, ext: String) -> URL? {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("Penbrim-share", isDirectory: true)
        ErrorLog.attempt("note.share") { try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true) }
        let url = folder.appendingPathComponent("Penbrim_\(stamp()).\(ext)")
        do { try data.write(to: url, options: .atomic); return url } catch { return nil }
    }

    static func save(_ data: Data, ext: String, in window: NSWindow?, done: @escaping (Bool) -> Void) {
        let panel = NSSavePanel()
        panel.nameFieldStringValue = "Penbrim_\(stamp()).\(ext)"
        panel.allowedContentTypes = [ext == "png" ? .png : .jpeg]
        panel.canCreateDirectories = true
        let finish: (NSApplication.ModalResponse) -> Void = { response in
            guard response == .OK, let url = panel.url else { return }
            done(ErrorLog.attempt("note.object.save") { try data.write(to: url, options: .atomic) })
        }
        if let window { panel.beginSheetModal(for: window, completionHandler: finish) } else { finish(panel.runModal()) }
    }

    private static func stamp() -> String {
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.dateFormat = "yyyyMMdd_HHmmss"
        return format.string(from: Date())
    }

    static func png(_ image: CGImage) -> Data? {
        NSBitmapImageRep(cgImage: image).representation(using: .png, properties: [:])
    }

    static func turned(_ image: CGImage) -> CGImage? {
        let w = image.width, h = image.height
        guard let c = CGContext(data: nil, width: h, height: w, bitsPerComponent: 8, bytesPerRow: 0,
                                space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        c.interpolationQuality = .high
        c.translateBy(x: 0, y: CGFloat(w))
        c.rotate(by: -.pi / 2)
        c.draw(image, in: CGRect(x: 0, y: 0, width: w, height: h))
        return c.makeImage()
    }

    static func readText(_ image: CGImage, done: @escaping @MainActor (Result<String, Error>) -> Void) {
        let request = VNRecognizeTextRequest { request, error in
            let lines = (request.results as? [VNRecognizedTextObservation])?.compactMap { $0.topCandidates(1).first?.string } ?? []
            let text = lines.joined(separator: "\n")
            Task { @MainActor in
                if let error { done(.failure(error)) } else { done(.success(text)) }
            }
        }
        request.recognitionLevel = .accurate
        request.recognitionLanguages = ["ko-KR", "en-US"]
        request.usesLanguageCorrection = true
        DispatchQueue.global(qos: .userInitiated).async {
            do { try VNImageRequestHandler(cgImage: image).perform([request]) }
            catch { Task { @MainActor in done(.failure(error)) } }
        }
    }

    @MainActor static func showRead(_ text: String, in window: NSWindow?, insert: ((String) -> Void)?) {
        let alert = NSAlert()
        alert.messageText = uiText("텍스트 추출")
        let field = NSTextView(frame: CGRect(x: 0, y: 0, width: 420, height: 220))
        field.string = text
        field.isEditable = false
        field.isSelectable = true
        field.font = .systemFont(ofSize: 13)
        field.textContainerInset = CGSize(width: 6, height: 6)
        let scroll = NSScrollView(frame: CGRect(x: 0, y: 0, width: 420, height: 220))
        scroll.hasVerticalScroller = true
        scroll.borderType = .bezelBorder
        scroll.documentView = field
        alert.accessoryView = scroll
        alert.addButton(withTitle: uiText("chat.copy"))
        if insert != nil { alert.addButton(withTitle: uiText("노트에 넣기")) }
        alert.addButton(withTitle: uiText("range.close"))
        let finish: (NSApplication.ModalResponse) -> Void = { response in
            switch response {
            case .alertFirstButtonReturn:
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setString(text, forType: .string)
            case .alertSecondButtonReturn: insert?(text)
            default: break
            }
        }
        if let window { alert.beginSheetModal(for: window, completionHandler: finish) } else { finish(alert.runModal()) }
    }

    @MainActor static func crop(_ image: CGImage, freeform: Bool, in window: NSWindow, done: @escaping (CGImage, CGRect) -> Void) {
        let panel = NSPanel(contentRect: CGRect(x: 0, y: 0, width: 720, height: 600), styleMask: [.titled], backing: .buffered, defer: false)
        let close = { [weak window, weak panel] in if let panel { window?.endSheet(panel) } }
        let view = PictureCropView(image: image, freeform: freeform, cancel: close) { kept, part in
            close()
            done(kept, part)
        }
        panel.contentViewController = NSHostingController(rootView: view)
        window.beginSheet(panel)
    }
}

private struct PictureCropView: View {
    let image: CGImage
    let freeform: Bool
    let cancel: () -> Void
    let done: (CGImage, CGRect) -> Void

    @State private var frame = CGRect(x: 0, y: 0, width: 1, height: 1)
    @State private var loop: [CGPoint] = []
    @State private var grab: (edges: Int, start: CGRect)?

    var body: some View {
        VStack(spacing: 10) {
            Text(uiText(freeform ? "자유형 자르기" : "자르기")).font(.pen(15, true)).foregroundStyle(Pal.ink)
            Text(uiText(freeform ? "남길 부분을 따라 그려요." : "모서리나 가장자리를 끌어 남길 부분을 정해요."))
                .font(.pen(12)).foregroundStyle(Pal.muted)
            GeometryReader { geo in
                let shown = fitted(in: geo.size)
                ZStack(alignment: .topLeading) {
                    Image(decorative: image, scale: 1).resizable().interpolation(.high)
                        .frame(width: shown.width, height: shown.height).offset(x: shown.minX, y: shown.minY)
                    shade(shown).fill(Color.black.opacity(0.55), style: FillStyle(eoFill: true))
                    if freeform {
                        if loop.count > 1 { loopPath(shown).stroke(Color.white, lineWidth: 2) }
                    } else {
                        let f = place(frame, in: shown)
                        Rectangle().path(in: f).stroke(Color.white, lineWidth: 2)
                        ForEach(Array(handles(f).enumerated()), id: \.offset) { _, p in
                            Circle().fill(Color.white).frame(width: 12, height: 12).position(p)
                        }
                    }
                }
                .contentShape(Rectangle())
                .gesture(DragGesture(minimumDistance: 0).onChanged { drag in moved(drag, shown) }.onEnded { _ in grab = nil })
            }
            .frame(minWidth: 560, minHeight: 440)
            .background(Color.black)
            HStack {
                Button(uiText("c.cancel")) { cancel() }.keyboardShortcut(.cancelAction)
                Spacer()
                Button(uiText("초기화")) { frame = CGRect(x: 0, y: 0, width: 1, height: 1); loop = [] }
                Button(uiText("자르기")) { finish() }.keyboardShortcut(.defaultAction)
            }
        }
        .padding(18)
        .frame(width: 720, height: 600)
    }

    private func fitted(in size: CGSize) -> CGRect {
        let room = CGSize(width: max(1, size.width - 32), height: max(1, size.height - 32))
        let k = min(room.width / CGFloat(image.width), room.height / CGFloat(image.height))
        let w = CGFloat(image.width) * k, h = CGFloat(image.height) * k
        return CGRect(x: (size.width - w) / 2, y: (size.height - h) / 2, width: w, height: h)
    }

    private func place(_ r: CGRect, in shown: CGRect) -> CGRect {
        CGRect(x: shown.minX + r.minX * shown.width, y: shown.minY + r.minY * shown.height,
               width: r.width * shown.width, height: r.height * shown.height)
    }

    private func handles(_ f: CGRect) -> [CGPoint] {
        [CGPoint(x: f.minX, y: f.minY), CGPoint(x: f.maxX, y: f.minY), CGPoint(x: f.minX, y: f.maxY), CGPoint(x: f.maxX, y: f.maxY),
         CGPoint(x: f.midX, y: f.minY), CGPoint(x: f.midX, y: f.maxY), CGPoint(x: f.minX, y: f.midY), CGPoint(x: f.maxX, y: f.midY)]
    }

    private func loopPath(_ shown: CGRect) -> Path {
        Path { p in
            for (i, q) in loop.enumerated() {
                let v = CGPoint(x: shown.minX + q.x * shown.width, y: shown.minY + q.y * shown.height)
                if i == 0 { p.move(to: v) } else { p.addLine(to: v) }
            }
            p.closeSubpath()
        }
    }

    private func shade(_ shown: CGRect) -> Path {
        var p = Path(shown)
        if freeform { if loop.count > 2 { p.addPath(loopPath(shown)) } else { return Path() } }
        else { p.addRect(place(frame, in: shown)) }
        return p
    }

    private func moved(_ drag: DragGesture.Value, _ shown: CGRect) {
        guard shown.width > 0, shown.height > 0 else { return }
        let at = CGPoint(x: min(max((drag.location.x - shown.minX) / shown.width, 0), 1),
                         y: min(max((drag.location.y - shown.minY) / shown.height, 0), 1))
        if freeform {
            if grab == nil { loop = [at]; grab = (0, .zero) } else { loop.append(at) }
            return
        }
        if grab == nil {
            let f = place(frame, in: shown), reach: CGFloat = 14, s = drag.startLocation
            let inY = s.y > f.minY - reach && s.y < f.maxY + reach, inX = s.x > f.minX - reach && s.x < f.maxX + reach
            var edges = 0
            if abs(s.x - f.minX) < reach && inY { edges |= 1 }
            if abs(s.y - f.minY) < reach && inX { edges |= 2 }
            if abs(s.x - f.maxX) < reach && inY && edges & 1 == 0 { edges |= 4 }
            if abs(s.y - f.maxY) < reach && inX && edges & 2 == 0 { edges |= 8 }
            if edges == 0 && f.contains(s) { edges = 16 }
            grab = (edges, frame)
        }
        guard let grab, grab.edges != 0 else { return }
        let dx = drag.translation.width / shown.width, dy = drag.translation.height / shown.height
        let least = max(0.05, 32 / min(shown.width, shown.height))
        var r = grab.start
        if grab.edges == 16 {
            r.origin.x = min(max(r.minX + dx, 0), 1 - r.width)
            r.origin.y = min(max(r.minY + dy, 0), 1 - r.height)
        } else {
            var l = r.minX, t = r.minY, rt = r.maxX, b = r.maxY
            if grab.edges & 1 != 0 { l = min(max(l + dx, 0), rt - least) }
            if grab.edges & 4 != 0 { rt = max(min(rt + dx, 1), l + least) }
            if grab.edges & 2 != 0 { t = min(max(t + dy, 0), b - least) }
            if grab.edges & 8 != 0 { b = max(min(b + dy, 1), t + least) }
            r = CGRect(x: l, y: t, width: rt - l, height: b - t)
        }
        frame = r
    }

    private func finish() {
        let w = CGFloat(image.width), h = CGFloat(image.height)
        if !freeform {
            let x0 = (frame.minX * w).rounded(), y0 = (frame.minY * h).rounded()
            let part = CGRect(x: x0, y: y0, width: max(1, (frame.maxX * w).rounded() - x0), height: max(1, (frame.maxY * h).rounded() - y0))
            guard part.size != CGSize(width: w, height: h) || part.origin != .zero, let kept = image.cropping(to: part) else { cancel(); return }
            done(kept, CGRect(x: part.minX / w, y: part.minY / h, width: part.width / w, height: part.height / h))
            return
        }
        guard loop.count > 2 else { cancel(); return }
        let l = loop.map(\.x).min()!, t = loop.map(\.y).min()!, r = loop.map(\.x).max()!, b = loop.map(\.y).max()!
        let x0 = (l * w).rounded(.down), y0 = (t * h).rounded(.down)
        let pw = max(1, Int((r * w).rounded(.up) - x0)), ph = max(1, Int((b * h).rounded(.up) - y0))
        guard pw >= 8, ph >= 8, let c = CGContext(data: nil, width: pw, height: ph, bitsPerComponent: 8, bytesPerRow: 0,
                                                 space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                                 bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { cancel(); return }
        c.beginPath()
        for (i, q) in loop.enumerated() {
            let v = CGPoint(x: q.x * w - x0, y: CGFloat(ph) - (q.y * h - y0))
            if i == 0 { c.move(to: v) } else { c.addLine(to: v) }
        }
        c.closePath()
        c.clip()
        c.interpolationQuality = .high
        c.draw(image, in: CGRect(x: -x0, y: CGFloat(ph) - (h - y0), width: w, height: h))
        guard let kept = c.makeImage() else { cancel(); return }
        done(kept, CGRect(x: x0 / w, y: y0 / h, width: CGFloat(pw) / w, height: CGFloat(ph) / h))
    }
}
