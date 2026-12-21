import AppKit
import SwiftUI

@MainActor protocol EscapeConsumer: AnyObject {
    func consumeEscape() -> Bool
}

@MainActor
final class BackRouter {
    private struct Held { weak var router: BackRouter? }
    private static var routers: [Held] = []
    private static var monitor: Any?
    weak var window: NSWindow?
    weak var overlays: Overlays?
    private var steps: [(id: String, run: () -> Bool)] = []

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
            if overlays.settings != nil { overlays.settings = nil; return true }
        }
        for step in steps.reversed() where step.run() { return true }
        return false
    }

    private var closing: NSObjectProtocol?

    func install() {
        if let closing { NotificationCenter.default.removeObserver(closing) }
        closing = window.map { window in
            NotificationCenter.default.addObserver(forName: NSWindow.willCloseNotification, object: window, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.overlays?.dialog = nil }
            }
        }
        Self.routers.removeAll { $0.router == nil || $0.router === self }
        Self.routers.append(Held(router: self))
        guard Self.monitor == nil else { return }
        Self.monitor = NSEvent.addLocalMonitorForEvents(matching: [.keyDown, .otherMouseUp]) { event in
            nonisolated(unsafe) let event = event
            let used = MainActor.assumeIsolated {
                BackRouter.routers.first { $0.router?.window != nil && $0.router?.window === event.window }?.router?.handle(event) ?? false
            }
            return used ? nil : event
        }
    }

    private func handle(_ event: NSEvent) -> Bool {
        guard let window, event.window === window, window.attachedSheet == nil else { return false }
        if event.type == .otherMouseUp { return event.buttonNumber == 3 && back() }
        guard event.modifierFlags.intersection([.command, .option, .control, .shift]).isEmpty else { return false }
        let responder = window.firstResponder
        if event.keyCode == 36 || event.keyCode == 76 {
            guard let overlays, overlays.menu == nil, let dialog = overlays.dialog, !(responder is NSText) else { return false }
            if let button = dialog.returnButton { overlays.press(button) }
            return true
        }
        guard event.keyCode == 53 else { return false }
        if let text = responder as? NSTextView, text.hasMarkedText() { return false }
        if overlays?.dialog != nil || overlays?.menu != nil { return back() }
        if overlays?.settings != nil { return back() }
        if let consumer = responder as? EscapeConsumer, consumer.consumeEscape() { return true }
        if let text = responder as? NSTextView, !text.isFieldEditor { return false }
        return back()
    }
}

extension EnvironmentValues {
    @Entry var backRouter: BackRouter? = nil
    @Entry var panelWindow = UUID(uuid: UUID_NULL)
}

extension View {
    func escCloses(_ id: String, _ close: @escaping () -> Void) -> some View {
        modifier(EscCloses(id: id, close: close))
    }
}

private struct EscCloses: ViewModifier {
    let id: String
    let close: () -> Void
    @Environment(\.backRouter) private var router

    func body(content: Content) -> some View {
        content
            .onAppear { router?.set("popover-\(id)") { close(); return true } }
            .onDisappear { router?.remove("popover-\(id)") }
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
