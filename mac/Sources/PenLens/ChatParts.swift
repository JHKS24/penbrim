import AppKit
import PenLensSync
import SwiftUI

struct ComposeField: NSViewRepresentable {
    @Binding var text: String
    var placeholder = uiText("chat.ask_ph")
    private let accessibilityTitle = uiText("app.ask_the_ai")
    var enabled = true
    var focusTick = 0
    @Binding var height: CGFloat
    let submit: () -> Void

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeNSView(context: Context) -> NSScrollView {
        let scroll = NSScrollView()
        scroll.drawsBackground = false
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        scroll.scrollerStyle = .overlay
        scroll.borderType = .noBorder
        let view = QuestionTextView()
        view.delegate = context.coordinator
        view.isRichText = false
        view.allowsUndo = true
        view.importsGraphics = false
        view.drawsBackground = false
        view.font = .systemFont(ofSize: 14)
        view.textColor = NSColor.pen(0xFF20_2431, 0xFFE3_E6EC)
        view.insertionPointColor = NSColor.pen(0xFF36_4D9B, 0xFF93_A8F2)
        view.textContainerInset = NSSize(width: 8, height: 9)
        view.textContainer?.lineFragmentPadding = 4
        view.isVerticallyResizable = true
        view.isHorizontallyResizable = false
        view.autoresizingMask = [.width]
        view.textContainer?.widthTracksTextView = true
        view.isAutomaticQuoteSubstitutionEnabled = false
        view.isAutomaticDashSubstitutionEnabled = false
        view.isAutomaticTextReplacementEnabled = false
        view.string = text
        scroll.documentView = view
        context.coordinator.view = view
        DispatchQueue.main.async { context.coordinator.measure() }
        return scroll
    }

    func updateNSView(_ scroll: NSScrollView, context: Context) {
        let coordinator = context.coordinator
        let before = coordinator.parent
        coordinator.parent = self
        guard let view = coordinator.view else { return }
        if view.placeholder != placeholder {
            view.placeholder = placeholder
            view.needsDisplay = true
        }
        view.setAccessibilityLabel(accessibilityTitle)
        if view.string != text, !view.hasMarkedText() {
            view.string = text
            view.setSelectedRange(NSRange(location: (text as NSString).length, length: 0))
            coordinator.measure()
        }
        view.isEditable = enabled
        view.alphaValue = enabled ? 1 : 0.5
        if focusTick != before.focusTick { DispatchQueue.main.async { view.window?.makeFirstResponder(view) } }
    }

    @MainActor
    final class Coordinator: NSObject, NSTextViewDelegate {
        var parent: ComposeField
        weak var view: QuestionTextView?

        init(_ parent: ComposeField) { self.parent = parent }

        func textDidChange(_ notification: Notification) {
            guard let view else { return }
            if parent.text != view.string { parent.text = view.string }
            measure()
        }

        func textView(_ textView: NSTextView, doCommandBy selector: Selector) -> Bool {
            switch selector {
            case #selector(NSResponder.insertNewline(_:)):
                if NSApp.currentEvent?.modifierFlags.contains(.shift) == true {
                    textView.insertNewlineIgnoringFieldEditor(nil)
                } else {
                    parent.submit()
                }
                return true
            case #selector(NSResponder.insertLineBreak(_:)):
                textView.insertNewlineIgnoringFieldEditor(nil)
                return true
            default:
                return false
            }
        }

        func measure() {
            guard let view, let manager = view.layoutManager, let container = view.textContainer else { return }
            manager.ensureLayout(for: container)
            let lines = manager.usedRect(for: container).height
            let line = (view.font?.boundingRectForFont.height ?? 18).rounded(.up)
            let wanted = min(max(lines, line), line * 4) + view.textContainerInset.height * 2
            if abs(wanted - parent.height) > 0.5 { parent.height = wanted }
        }
    }
}

final class QuestionTextView: NSTextView {
    var placeholder = ""

    override func cancelOperation(_ sender: Any?) { window?.makeFirstResponder(nil) }

    override func draw(_ dirtyRect: NSRect) {
        super.draw(dirtyRect)
        guard string.isEmpty, !hasMarkedText() else { return }
        let origin = NSPoint(x: textContainerInset.width + (textContainer?.lineFragmentPadding ?? 0), y: textContainerInset.height)
        (placeholder as NSString).draw(at: origin, withAttributes: [
            .font: font ?? .systemFont(ofSize: 14),
            .foregroundColor: NSColor.pen(0xFF62_6B79, 0xFF8E_97A6),
        ])
    }

    override func didChangeText() {
        super.didChangeText()
        needsDisplay = true
    }

    override func becomeFirstResponder() -> Bool {
        needsDisplay = true
        return super.becomeFirstResponder()
    }
}

@MainActor @Observable
final class PageCapture {
    @ObservationIgnored weak var scroll: NSScrollView?
    @ObservationIgnored var selection: (() -> CGImage?)?
    @ObservationIgnored var selectedPage: () -> Int? = { nil }
    @ObservationIgnored private var watching: [NSObjectProtocol] = []
    private(set) var shown: [Int] = []

    func attach(_ scroll: NSScrollView) {
        guard self.scroll !== scroll else { return }
        self.scroll = scroll
        for token in watching { NotificationCenter.default.removeObserver(token) }
        scroll.contentView.postsBoundsChangedNotifications = true
        let seen: @Sendable (Notification) -> Void = { [weak self] _ in MainActor.assumeIsolated { self?.look() } }
        watching = [
            NotificationCenter.default.addObserver(forName: NSView.boundsDidChangeNotification, object: scroll.contentView, queue: .main, using: seen),
            NotificationCenter.default.addObserver(forName: NSView.frameDidChangeNotification, object: scroll.contentView, queue: .main, using: seen),
        ]
        look()
    }

    private func look() {
        let now = positions()
        if now != shown { shown = now }
    }

    var editor: NoteEditor? { (scroll?.documentView as? EditablePageStack)?.editor }

    func visiblePositions() -> [Int] {
        let now = positions()
        return now == shown ? shown : now
    }

    private func positions() -> [Int] {
        guard let scroll, let stack = scroll.documentView as? PageStack else { return [] }
        let visible = scroll.contentView.documentVisibleRect
        return stack.frames.indices.filter { stack.frames[$0].intersects(visible) }
    }

    func snapshot(longest: CGFloat = 2048) -> CGImage? {
        guard let scroll, let stack = scroll.documentView as? PageStack else { return nil }
        let visible = scroll.contentView.documentVisibleRect
        let shown = stack.frames.indices.filter { stack.frames[$0].intersects(visible) }
        guard !shown.isEmpty else { return nil }
        let across = shown.map { stack.frames[$0] }.reduce(CGRect.null) { $0.union($1) }
        let area = CGRect(x: across.minX, y: visible.minY, width: across.width, height: visible.height).intersection(stack.bounds)
        guard area.width >= 24, area.height >= 24 else { return nil }
        let backing = scroll.window?.backingScaleFactor ?? 2
        let scale = min(backing, longest / max(area.width, area.height))
        let w = max(1, Int((area.width * scale).rounded())), h = max(1, Int((area.height * scale).rounded()))
        guard let context = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                                      space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        context.setFillColor(CGColor(srgbRed: 0xED / 255, green: 0xEF / 255, blue: 0xF3 / 255, alpha: 1))
        context.fill(CGRect(x: 0, y: 0, width: w, height: h))
        context.translateBy(x: 0, y: CGFloat(h))
        context.scaleBy(x: scale, y: -scale)
        context.translateBy(x: -area.minX, y: -area.minY)
        for position in shown {
            let frame = stack.frames[position]
            context.setFillColor(.white)
            context.fill(frame)
            stack.content.draw(slot: stack.content.order[position], in: context, rect: frame, visible: area)
        }
        return context.makeImage()
    }

    func page(_ position: Int, longest: CGFloat = 2048) -> CGImage? {
        guard let scroll, let stack = scroll.documentView as? PageStack, stack.frames.indices.contains(position),
              stack.content.order.indices.contains(position) else { return nil }
        let frame = stack.frames[position]
        guard frame.width >= 24, frame.height >= 24 else { return nil }
        let scale = min(scroll.window?.backingScaleFactor ?? 2, longest / max(frame.width, frame.height))
        let w = max(1, Int((frame.width * scale).rounded())), h = max(1, Int((frame.height * scale).rounded()))
        guard let context = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                                      space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        context.setFillColor(.white)
        context.fill(CGRect(x: 0, y: 0, width: w, height: h))
        context.translateBy(x: 0, y: CGFloat(h))
        context.scaleBy(x: scale, y: -scale)
        context.translateBy(x: -frame.minX, y: -frame.minY)
        stack.content.draw(slot: stack.content.order[position], in: context, rect: frame, visible: frame)
        return context.makeImage()
    }
}
