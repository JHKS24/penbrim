import Foundation

public enum FolderPath {
    public static let max = 256

    public static func name(_ path: String) -> String {
        guard let slash = path.lastIndex(of: "/") else { return path }
        return String(path[path.index(after: slash)...])
    }

    public static func parent(_ path: String) -> String {
        guard let slash = path.lastIndex(of: "/") else { return "" }
        return String(path[..<slash])
    }

    public static func depth(_ path: String) -> Int { path.reduce(0) { $1 == "/" ? $0 + 1 : $0 } }

    public static func child(_ parent: String, _ name: String) -> String { parent.isEmpty ? name : parent + "/" + name }

    public static func within(_ path: String, _ folder: String) -> Bool {
        folder.isEmpty || path == folder || path.hasPrefix(folder + "/")
    }

    public static func label(_ path: String) -> String { path.split(separator: "/", omittingEmptySubsequences: false).joined(separator: " › ") }

    public static func rename(_ path: String, from: String, to: String) -> String {
        if path == from { return to }
        if path.hasPrefix(from + "/") { return to + path.dropFirst(from.count) }
        return path
    }

    public static func tree<S: Sequence>(_ paths: S) -> [String] where S.Element == String {
        var all = Set<String>()
        for path in paths where !path.trimmingCharacters(in: .whitespaces).isEmpty {
            var at = path
            while true {
                all.insert(at)
                guard at.contains("/") else { break }
                at = parent(at)
            }
        }
        return all.filter { !$0.trimmingCharacters(in: .whitespaces).isEmpty }.sorted(by: before)
    }

    public static func children(_ parent: String, in tree: [String]) -> [String] {
        tree.filter { !$0.isEmpty && $0 != parent && self.parent($0) == parent }.sorted(by: before)
    }

    public static func counts<S: Sequence>(_ folders: S) -> [String: Int] where S.Element == String {
        var out: [String: Int] = [:]
        for folder in folders where !folder.trimmingCharacters(in: .whitespaces).isEmpty {
            var at = folder
            while true {
                out[at, default: 0] += 1
                guard at.contains("/") else { break }
                at = parent(at)
            }
        }
        return out
    }

    public static func problem(_ name: String, in parent: String) -> String? { problemCode(name, in: parent)?.korean }

    public static func problemCode(_ name: String, in parent: String) -> ErrorCode? {
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        if clean.isEmpty { return .edt069 }
        if clean.contains("/") { return .edt070 }
        if child(parent, clean).utf16.count > max { return .edt071 }
        return nil
    }

    static func before(_ a: String, _ b: String) -> Bool {
        let x = a.split(separator: "/", omittingEmptySubsequences: false)
        let y = b.split(separator: "/", omittingEmptySubsequences: false)
        for (p, q) in zip(x, y) where p != q {
            return Array(p.utf16).lexicographicallyPrecedes(Array(q.utf16))
        }
        return x.count < y.count
    }
}
