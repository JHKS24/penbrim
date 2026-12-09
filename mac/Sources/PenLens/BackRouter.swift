import AppKit
import SwiftUI

@MainActor protocol EscapeConsumer: AnyObject {
    func consumeEscape() -> Bool
}

@MainActor
final class BackRouter {
    static let shared = BackRouter()
    weak var window: NSWindow?
    weak var overlays: Overlays?
    private var steps: [(id: String, run: () -> Bool)] = []
    private var monitor: Any?

    func set(_ id: String, _ run: @escaping () -> Bool) {
        steps.removeAll { $0.id == id }
        steps.append((id, run))
    }

    func remove(_ id: String) { steps.removeAll { $0.id == id } }

    @discardableResult
    func back() -> Bool {
        if let overlays {
            if let dialog = overlays.dialog {
                if dialog.dismissable { overlays.dialog = nil }
                return true
            }
            if overlays.menu != nil { overlays.menu = nil; return true }
        }
        for step in steps.reversed() where step.run() { return true }
        return false
    }

    func install() {
        guard monitor == nil else { return }
        monitor = NSEvent.addLocalMonitorForEvents(matching: [.keyDown, .otherMouseUp]) { event in
            nonisolated(unsafe) let event = event
            let used = MainActor.assumeIsolated { BackRouter.shared.handle(event) }
            return used ? nil : event
        }
    }

    private func handle(_ event: NSEvent) -> Bool {
        guard let window, event.window === window, window.attachedSheet == nil else { return false }
        if event.type == .otherMouseUp { return event.buttonNumber == 3 && back() }
        guard event.keyCode == 53, event.modifierFlags.intersection([.command, .option, .control, .shift]).isEmpty else { return false }
        let responder = window.firstResponder
        if let text = responder as? NSTextView, text.hasMarkedText() { return false }
        if overlays?.dialog != nil || overlays?.menu != nil { return back() }
        if let consumer = responder as? EscapeConsumer, consumer.consumeEscape() { return true }
        if let text = responder as? NSTextView, !text.isFieldEditor { return false }
        return back()
    }
}

extension View {
    func escCloses(_ id: String, _ close: @escaping () -> Void) -> some View {
        onAppear { BackRouter.shared.set("popover-\(id)") { close(); return true } }
            .onDisappear { BackRouter.shared.remove("popover-\(id)") }
    }
}

struct WindowReader: NSViewRepresentable {
    let found: (NSWindow) -> Void

    func makeNSView(context: Context) -> Probe { Probe(found: found) }
    func updateNSView(_ view: Probe, context: Context) {}

    final class Probe: NSView {
        let found: (NSWindow) -> Void
        init(found: @escaping (NSWindow) -> Void) {
            self.found = found
            super.init(frame: .zero)
        }

        required init?(coder: NSCoder) { fatalError() }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            if let window { found(window) }
        }
    }
}
