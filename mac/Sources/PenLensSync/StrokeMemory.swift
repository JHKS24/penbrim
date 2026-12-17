import Foundation

struct StrokeMemory<Value> {
    private struct Key: Hashable {
        let at: Int64, count: Int, color: UInt32, x: UInt32, y: UInt32
        init(_ stroke: InkStroke) {
            at = stroke.at; count = stroke.points.count; color = stroke.color
            x = stroke.points.first?.x.bitPattern ?? 0; y = stroke.points.first?.y.bitPattern ?? 0
        }
    }
    private var found: [Key: [(stroke: InkStroke, value: Value)]] = [:]

    init(_ strokes: [InkStroke], _ values: [Value]) {
        found.reserveCapacity(strokes.count)
        for (stroke, value) in zip(strokes, values) { found[Key(stroke), default: []].append((stroke, value)) }
    }

    subscript(_ stroke: InkStroke) -> Value? { found[Key(stroke)]?.first { $0.stroke == stroke }?.value }
}

struct InkRows {
    private var slot: Int?
    private var strokes: [InkStroke] = []
    private var rows: [Data] = []
    private(set) var made = 0

    mutating func encode(_ next: [InkStroke], slot: Int) -> Data {
        let known = StrokeMemory(self.slot == slot ? strokes : [], rows)
        var lines: [Data] = [], size = 2
        lines.reserveCapacity(next.count)
        for stroke in next {
            let row: Data
            if let kept = known[stroke] { row = kept } else { row = Ink.row(stroke, compact: false); made += 1 }
            lines.append(row)
            size += row.count + 1
            if size > Ink.plainLimit {
                self = InkRows()
                return Ink.encode(next)
            }
        }
        self.slot = slot; strokes = next; rows = lines
        var data = Data(capacity: size)
        data.append(0x5B)
        for (i, row) in lines.enumerated() {
            if i != 0 { data.append(0x2C) }
            data.append(row)
        }
        data.append(0x5D)
        return data
    }
}

@MainActor public final class InkDraft {
    private let editor: NoteEditor
    private let held = UnsavedInput()
    private var before: [Int: [InkStroke]] = [:]

    public init(editor: NoteEditor) { self.editor = editor }

    public func replace(_ strokes: [InkStroke], slot: Int) {
        held.hold(editor.content.note)
        if before[slot] == nil { before[slot] = editor.strokes(slot: slot) }
        editor.content.updateInk(strokes, slot: slot)
    }

    public func save() throws -> (before: [Int: [InkStroke]], after: [Int: [InkStroke]])? {
        guard !before.isEmpty else { return nil }
        let old = before
        before = [:]
        defer { held.release() }
        let after = Dictionary(uniqueKeysWithValues: old.keys.map { ($0, editor.strokes(slot: $0)) })
        var saved: [Int] = []
        do {
            for (slot, strokes) in after { try editor.setStrokes(strokes, slot: slot); saved.append(slot) }
        } catch {
            for (slot, strokes) in old { editor.content.updateInk(strokes, slot: slot) }
            for slot in saved { try? editor.setStrokes(old[slot] ?? [], slot: slot) }
            throw error
        }
        return (old, after)
    }
}
