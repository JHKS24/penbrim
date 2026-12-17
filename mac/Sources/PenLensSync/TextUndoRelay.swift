import AppKit

@MainActor public final class TextUndoRelay: NSObject {
    public static let shared = TextUndoRelay()
    private var started = false
    private weak var undoing: UndoManager?
    private var edited: [NSTextStorage] = []
    private var told: [NSTextView] = []

    override init() { super.init() }

    public func start() {
        guard !started else { return }
        started = true
        let center = NotificationCenter.default
        for name in [NSNotification.Name.NSUndoManagerWillUndoChange, .NSUndoManagerWillRedoChange] {
            center.addObserver(self, selector: #selector(begins), name: name, object: nil)
        }
        for name in [NSNotification.Name.NSUndoManagerDidUndoChange, .NSUndoManagerDidRedoChange] {
            center.addObserver(self, selector: #selector(ended), name: name, object: nil)
        }
        center.addObserver(self, selector: #selector(changed), name: NSTextStorage.didProcessEditingNotification, object: nil)
        center.addObserver(self, selector: #selector(announced), name: NSText.didChangeNotification, object: nil)
    }

    @objc nonisolated private func begins(_ note: Notification) {
        guard Thread.isMainThread else { return }
        nonisolated(unsafe) let manager = note.object as? UndoManager
        MainActor.assumeIsolated {
            undoing = manager
            edited = []
            told = []
        }
    }

    @objc nonisolated private func changed(_ note: Notification) {
        guard Thread.isMainThread else { return }
        nonisolated(unsafe) let storage = note.object as? NSTextStorage
        MainActor.assumeIsolated {
            guard undoing != nil, let storage, !edited.contains(where: { $0 === storage }) else { return }
            edited.append(storage)
        }
    }

    @objc nonisolated private func announced(_ note: Notification) {
        guard Thread.isMainThread else { return }
        nonisolated(unsafe) let view = note.object as? NSTextView
        MainActor.assumeIsolated {
            guard undoing != nil, let view else { return }
            told.append(view)
        }
    }

    @objc nonisolated private func ended(_ note: Notification) {
        guard Thread.isMainThread else { return }
        nonisolated(unsafe) let manager = note.object as? UndoManager
        MainActor.assumeIsolated {
            guard let manager, manager === undoing else { return }
            let late = edited.flatMap { Self.views(of: $0) }.filter { view in !told.contains { $0 === view } }
            undoing = nil
            edited = []
            told = []
            late.forEach { $0.didChangeText() }
        }
    }

    private static func views(of storage: NSTextStorage) -> [NSTextView] {
        let classic = storage.layoutManagers.flatMap(\.textContainers).compactMap(\.textView)
        let modern = (storage.textStorageObserver as? NSTextContentStorage)?.textLayoutManagers.compactMap { $0.textContainer?.textView } ?? []
        return classic + modern.filter { view in !classic.contains { $0 === view } }
    }
}
