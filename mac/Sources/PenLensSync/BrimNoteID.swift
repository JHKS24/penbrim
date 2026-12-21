import CryptoKit
import Foundation

public enum BrimNoteID {
    public static let prefix = "brim-"

    public static func make(_ turnID: String) -> String {
        prefix + String(SHA256.hash(data: Data(turnID.utf8)).hex.prefix(32))
    }

    public static func turn(for noteID: String, in ids: [String]) -> String? {
        guard noteID.hasPrefix(prefix), noteID.utf8.count == prefix.utf8.count + 32 else { return nil }
        return ids.first { make($0) == noteID }
    }

    public static func search<T>(note: String, panel: String, perNote: Bool, loaded: () -> [String], look: (String) -> T?) -> T? {
        var seen = Set<String>()
        for space in [note, panel] where seen.insert(space).inserted { if let found = look(space) { return found } }
        guard !perNote else { return nil }
        for space in loaded() where seen.insert(space).inserted { if let found = look(space) { return found } }
        return nil
    }

    public enum Place: Equatable, Sendable {
        case open(Int)
        case move(Int)
        case add(Int)
    }

    public static func place(existing: Int?, shown: [Int], asked: Int?, current: Int?) -> Place? {
        if let existing, shown.contains(existing) { return .open(existing) }
        guard let target = asked.flatMap({ shown.contains($0) ? $0 : nil }) ?? current.flatMap({ shown.contains($0) ? $0 : nil }) else { return nil }
        return existing == nil ? .add(target) : .move(target)
    }
}
