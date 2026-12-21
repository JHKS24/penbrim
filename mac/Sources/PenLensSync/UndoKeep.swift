import Foundation

public enum UndoStep: Sendable { case done, absent, failed }

@MainActor
public enum UndoKeep {
    public static func register<Target: AnyObject>(_ manager: UndoManager, target: Target, name: String,
                                                   later: @escaping (@escaping @MainActor () -> Void) -> Void,
                                                   changed: @escaping @MainActor () -> Void, run: @escaping @MainActor () -> UndoStep) {
        manager.registerUndo(withTarget: target) { target in
            MainActor.assumeIsolated {
                if run() == .failed { keep(manager, target: target, name: name, later: later, changed: changed, run: run) }
                changed()
            }
        }
        manager.setActionName(name)
        changed()
    }

    private static func keep<Target: AnyObject>(_ manager: UndoManager, target: Target, name: String,
                                                later: @escaping (@escaping @MainActor () -> Void) -> Void,
                                                changed: @escaping @MainActor () -> Void, run: @escaping @MainActor () -> UndoStep) {
        let undoing = manager.isUndoing
        manager.registerUndo(withTarget: target) { target in
            MainActor.assumeIsolated { register(manager, target: target, name: name, later: later, changed: changed, run: run) }
        }
        later {
            if undoing { if manager.canRedo { manager.redo() } } else if manager.canUndo { manager.undo() }
            changed()
        }
    }
}
