import Foundation

public final class UnsavedInput: @unchecked Sendable {
    private static let lock = NSLock()
    nonisolated(unsafe) private static var owners: [String: Int] = [:]
    nonisolated(unsafe) private static var waiting: Set<String> = []
    private var held: String?

    public init() {}
    deinit { release() }

    public func hold(_ note: LocalNote) {
        let folder = Self.key(note.directory)
        Self.lock.withLock {
            guard held != folder else { return }
            drop()
            held = folder
            Self.owners[folder, default: 0] += 1
        }
    }

    public func release() { Self.lock.withLock { drop() } }

    private func drop() {
        guard let held else { return }
        let left = (Self.owners[held] ?? 1) - 1
        Self.owners[held] = left > 0 ? left : nil
        self.held = nil
    }

    static func holds(_ folder: URL) -> Bool { lock.withLock { owners[key(folder)] != nil } }

    static func postpones(_ folder: URL) -> Bool {
        lock.withLock {
            guard owners[key(folder)] != nil else { return false }
            waiting.insert(key(folder))
            return true
        }
    }

    static func takePostponed(in root: URL) -> Bool {
        lock.withLock {
            let mine = waiting.filter { $0.hasPrefix(key(root) + "/") }
            waiting.subtract(mine)
            return !mine.isEmpty
        }
    }

    private static func key(_ folder: URL) -> String { folder.standardizedFileURL.path }
}
