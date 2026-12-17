import Foundation

public struct DialogSettle: Sendable {
    private var settling: UUID?

    public init() {}

    public mutating func pressing(_ id: UUID?, cancel: Bool) { settling = cancel ? nil : id }

    public mutating func pressed(_ id: UUID?) { if settling == id { settling = nil } }

    public mutating func leaving(_ id: UUID) -> Bool {
        guard settling == id else { return true }
        settling = nil
        return false
    }
}
