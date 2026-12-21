import Foundation

public enum PageLayers {
    public enum Kind: String, Equatable, Sendable { case note, ink, text, math, body, picture }

    public struct Item: Equatable, Sendable {
        public let kind: Kind
        public let name: String
        public let number: Int
        public let id: String?
    }

    public static func list(notes: [PageNote], strokes: Int, texts: [TypedBlock], images: [PageImageRow]) -> [Item] {
        var items = notes.reversed().map { Item(kind: .note, name: $0.label, number: 0, id: $0.id) }
        if strokes > 0 { items.append(Item(kind: .ink, name: "", number: strokes, id: nil)) }
        for block in texts.sorted(by: TypedBlock.drawOrder).reversed() {
            if block.isBody { items.append(Item(kind: .body, name: "", number: 0, id: block.id)); continue }
            if mathOnly(block.text) { items.append(Item(kind: .math, name: "", number: 0, id: block.id)); continue }
            items.append(Item(kind: .text, name: firstLine(block.text), number: 0, id: block.id))
        }
        let pictures = images.sorted { $0.createdAt != $1.createdAt ? $0.createdAt < $1.createdAt : $0.id < $1.id }
        for (index, row) in pictures.enumerated().reversed() {
            items.append(Item(kind: .picture, name: "", number: index + 1, id: row.id))
        }
        return items
    }

    static func mathOnly(_ text: String) -> Bool {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.isEmpty else { return false }
        let math = MathText.parse(t).math
        return math.count == 1 && math[0].start == 0 && math[0].end == t.utf16.count
    }

    static func firstLine(_ text: String) -> String {
        let line = text.split(whereSeparator: \.isNewline).map { $0.trimmingCharacters(in: .whitespaces) }.first { !$0.isEmpty } ?? ""
        return String(line.prefix(60))
    }
}

public enum RecordingTicks {
    public static func ticks(_ marks: [(at: Int64, slot: Int)], replay: InkReplay, merge: Double = 0.02) -> [Double] {
        let length = Double(replay.end - replay.start)
        guard length > 0 else { return [] }
        var ticks: [Double] = []
        var last: Int?
        for mark in marks.sorted(by: { $0.at < $1.at }) where replay.during(mark.at) {
            defer { last = mark.slot }
            guard let before = last, before != mark.slot else { continue }
            let at = Double(mark.at - replay.start) / length
            if let previous = ticks.last, at - previous < merge { continue }
            ticks.append(at)
        }
        return ticks
    }

    public static func firstWritten(on slot: Int, _ marks: [(at: Int64, slot: Int)], replay: InkReplay) -> Int64? {
        marks.filter { $0.slot == slot && replay.during($0.at) }.map(\.at).min().map { $0 - replay.start }
    }
}
