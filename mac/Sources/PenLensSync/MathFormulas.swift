import Foundation

public final class MathFormulas: @unchecked Sendable {
    public struct Saved: Codable, Equatable, Sendable {
        public let id, name, tex: String
        public let createdAt: Int64
    }

    private struct State: Codable {
        var saved: [Saved] = []
        var recent: [String] = []
    }

    private let file: URL
    private let lock = NSLock()
    private var state = State()

    public init(file: URL) {
        self.file = file
        let fm = FileManager.default
        guard fm.fileExists(atPath: file.path) else { return }
        do {
            let input = try JSONDecoder().decode(State.self, from: Data(contentsOf: file))
            var seen = Set<Data>()
            for item in input.saved.sorted(by: { $0.createdAt > $1.createdAt }) {
                let tex = item.tex.capped(4000)
                guard seen.insert(Data(tex.utf8)).inserted else { continue }
                state.saved.append(Saved(id: item.id, name: item.name.cleanName, tex: tex, createdAt: item.createdAt))
                if state.saved.count == 500 { break }
            }
            seen.removeAll()
            for raw in input.recent {
                let tex = raw.capped(4000)
                if seen.insert(Data(tex.utf8)).inserted { state.recent.append(tex) }
                if state.recent.count == 24 { break }
            }
        } catch is DecodingError {
            var broken = file.appendingPathExtension("broken")
            if fm.fileExists(atPath: broken.path) {
                broken = file.appendingPathExtension(UUID().uuidString).appendingPathExtension("broken")
            }
            do { try fm.moveItem(at: file, to: broken) }
            catch { NSLog("Could not preserve damaged formulas file: %@", error.localizedDescription) }
        } catch {
            NSLog("Could not read formulas: %@", error.localizedDescription)
        }
    }

    public func saved() -> [Saved] { lock.withLock { state.saved } }
    public func recent() -> [String] { lock.withLock { state.recent } }

    @discardableResult
    public func save(name: String, tex: String, now: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) -> Saved {
        lock.withLock {
            let value = tex.capped(4000)
            let index = state.saved.firstIndex { $0.tex.utf8.elementsEqual(value.utf8) }
            let old = index.map { state.saved[$0] }
            let entry = Saved(id: old?.id ?? UUID().uuidString.lowercased(), name: name.cleanName,
                              tex: value, createdAt: old?.createdAt ?? now)
            if let index {
                state.saved[index] = entry
            } else {
                let position = state.saved.firstIndex { $0.createdAt <= now } ?? state.saved.count
                state.saved.insert(entry, at: position)
                if state.saved.count > 500 { state.saved.removeLast() }
            }
            write()
            return entry
        }
    }

    public func rename(id: String, name: String) {
        lock.withLock {
            guard let index = state.saved.firstIndex(where: { $0.id == id }) else { return }
            let old = state.saved[index]
            state.saved[index] = Saved(id: id, name: name.cleanName, tex: old.tex, createdAt: old.createdAt)
            write()
        }
    }

    public func remove(id: String) {
        lock.withLock {
            state.saved.removeAll { $0.id == id }
            write()
        }
    }

    public func used(tex: String) {
        lock.withLock {
            let value = tex.capped(4000)
            state.recent.removeAll { $0.utf8.elementsEqual(value.utf8) }
            state.recent.insert(value, at: 0)
            if state.recent.count > 24 { state.recent.removeLast() }
            write()
        }
    }

    private func write() {
        do {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try JSONEncoder().encode(state).write(to: file, options: .atomic)
        } catch {
            NSLog("Formulas updated in memory only: %@", error.localizedDescription)
        }
    }
}

private extension String {
    var cleanName: String {
        trimmingCharacters(in: .whitespacesAndNewlines).capped(80).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    func capped(_ limit: Int) -> String {
        let units = utf16.prefix(limit)
        if let last = units.last, UTF16.isLeadSurrogate(last) {
            return String(decoding: units.dropLast(), as: UTF16.self)
        }
        return String(decoding: units, as: UTF16.self)
    }
}
