import Foundation

@MainActor
public final class WindowStates<State: AnyObject> {
    private var live: [UUID: [String: State]] = [:]
    private var kept: [String: [State]] = [:]
    private var closed: Set<UUID> = []

    public init() {}

    public func state(_ key: String, in window: UUID, make: () -> State) -> State {
        if closed.contains(window) {
            if let last = kept[key]?.last { return last }
            let made = make()
            kept[key] = [made]
            return made
        }
        if let made = live[window]?[key] { return made }
        let state = kept[key]?.popLast() ?? make()
        live[window, default: [:]][key] = state
        return state
    }

    public func open(_ window: UUID) { closed.remove(window) }

    public func close(_ window: UUID, unsent: (State) -> Bool) {
        closed.insert(window)
        for (key, state) in live.removeValue(forKey: window) ?? [:] {
            if unsent(state) { kept[key, default: []].append(state) } else { kept[key, default: []].insert(state, at: 0) }
        }
    }

    public func existing(_ key: String, in window: UUID) -> State? { live[window]?[key] }

    @discardableResult
    public func remove(_ key: String) -> [UUID: State] {
        let shown = live.compactMapValues { $0[key] }
        for window in shown.keys { live[window]?[key] = nil }
        kept[key] = nil
        return shown
    }
}

public enum NoteWindows {
    public static func showing(_ note: String, from window: UUID, open: [UUID: String]) -> UUID {
        if open[window] == note { return window }
        return open.filter { $0.value == note }.keys.min { $0.uuidString < $1.uuidString } ?? window
    }
}
