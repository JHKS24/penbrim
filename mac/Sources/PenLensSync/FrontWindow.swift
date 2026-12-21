import Foundation

public enum FrontWindow {
    public static func pick(front: UUID?, recent: [UUID], key: UUID?, alive: Set<UUID>) -> UUID? {
        if let front, alive.contains(front) { return front }
        if let key, alive.contains(key) { return key }
        return recent.last(where: alive.contains)
    }
}
