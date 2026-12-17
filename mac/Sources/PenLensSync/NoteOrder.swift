import Foundation

public enum NoteOrder {
    public static func newer(_ a: LocalNote, _ b: LocalNote) -> Bool { (a.uploaded ?? a.received) > (b.uploaded ?? b.received) }

    public static func place(_ note: LocalNote, in notes: inout [LocalNote]) {
        if let index = notes.firstIndex(where: { $0.id == note.id }) {
            if notes[index] == note { return }
            let after = index == 0 || !newer(note, notes[index - 1])
            let before = index == notes.count - 1 || !newer(notes[index + 1], note)
            if after && before { notes[index] = note; return }
            var rest = notes
            rest.remove(at: index)
            rest.insert(note, at: rest.firstIndex { newer(note, $0) } ?? rest.count)
            notes = rest
        } else {
            notes.insert(note, at: notes.firstIndex { newer(note, $0) } ?? notes.count)
        }
    }
}

@MainActor
public final class FreshRead {
    private var turn = 0

    public init() {}

    public func changed() { turn += 1 }

    public func read<Value: Sendable>(_ work: @escaping @Sendable () -> Value, apply: (Value) -> Void) async -> Bool {
        for _ in 0..<3 {
            let mine = turn
            let value = await Task.detached(priority: .userInitiated) { work() }.value
            guard mine == turn else { continue }
            turn += 1
            apply(value)
            return true
        }
        return false
    }
}
