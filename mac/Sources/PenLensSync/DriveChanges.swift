import Foundation

actor DriveChanges {
    static let shared = DriveChanges()
    private struct State: Codable { var token: String?; var files: [String: RemoteFile]; var pending: Set<String>; var rebuilt: Date? = nil }
    private var states: [String: State] = [:]
    private var ongoing: [String: Task<[RemoteFile], Error>] = [:]
    private var direct: [String: [String: (files: [RemoteFile], at: Date)]] = [:]
    static let directLimit: TimeInterval = 600

    func refresh(_ source: DriveSource) async throws -> [RemoteFile] {
        let scope = try await Self.scope(source)
        if let task = ongoing[scope] { return overlay(try await task.value, scope: scope) }
        let task = Task { try await load(source, scope: scope) }
        ongoing[scope] = task
        defer { ongoing[scope] = nil }
        return overlay(try await task.value, scope: scope)
    }
    func confirm(_ source: DriveSource, name: String, files: [RemoteFile], at time: Date = Date()) async throws {
        let scope = try await Self.scope(source)
        direct[scope, default: [:]][name] = (files.filter { $0.name == name }, time)
    }
    private static func scope(_ source: DriveSource) async throws -> String {
        try await source.indexScope() + (source.indexDirectory?.path ?? "")
    }
    private func overlay(_ listed: [RemoteFile], scope: String, now: Date = Date()) -> [RemoteFile] {
        guard var names = direct[scope], !names.isEmpty else { return listed }
        var result = listed
        for (name, seen) in names {
            let feed = listed.filter { $0.name == name }
            if now.timeIntervalSince(seen.at) > Self.directLimit || Self.caughtUp(feed: feed, direct: seen.files, at: seen.at) {
                names[name] = nil; continue
            }
            result.removeAll { $0.name == name }
            result += seen.files
        }
        direct[scope] = names
        return result
    }
    static func caughtUp(feed: [RemoteFile], direct: [RemoteFile], at: Date) -> Bool {
        if feed.contains(where: { f in !direct.contains { $0.id == f.id } && (f.createdTime ?? .distantPast) > at.addingTimeInterval(-5) }) { return true }
        for seen in direct {
            guard let listed = feed.first(where: { $0.id == seen.id }) else { return false }
            if let a = listed.version.flatMap(Int64.init), let b = seen.version.flatMap(Int64.init), a < b { return false }
        }
        return feed.allSatisfy { f in direct.contains { $0.id == f.id } || (f.createdTime ?? .distantPast) > at.addingTimeInterval(-5) }
    }
    private func load(_ source: DriveSource, scope: String) async throws -> [RemoteFile] {
        let directory: URL
        if let override = source.indexDirectory { directory = override }
        else { directory = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true).appending(path: "PenLens/DriveChanges") }
        let file = directory.appending(path: DeltaFormat.hash(Data(scope.utf8)) + ".json")
        var state = states[scope] ?? (try? Data(contentsOf: file)).flatMap { try? JSONDecoder().decode(State.self, from: $0) } ?? State(token: nil, files: [:], pending: [])
        let emptied = !state.pending.isEmpty
        state.pending = []
        func json(_ path: String, _ query: [String: String]) async throws -> [String: Any] {
            let (data, _) = try await source.get(path, query, limit: 16 << 20)
            guard let value = try JSONSerialization.jsonObject(with: data) as? [String: Any] else { throw DeltaFormat.bad }; return value
        }
        if !(state.rebuilt.map { (0..<86_400).contains(Date().timeIntervalSince($0)) } ?? false) { state.token = nil }
        for attempt in 0...1 {
            do {
                var changed = state.token == nil || emptied
                if state.token == nil {
                    let start = try await json("/drive/v3/changes/startPageToken", ["fields": "startPageToken"])
                    guard let token = start["startPageToken"] as? String, !token.isEmpty else { throw DeltaFormat.bad }
                    state.files = Dictionary(uniqueKeysWithValues: try await source.fullList().map { ($0.id, $0) })
                    state.token = token; state.rebuilt = Date()
                }
                var page = state.token!
                var seen: Set<String> = []
                while true {
                    guard seen.insert(page).inserted else { throw DeltaFormat.bad }
                    let o = try await json("/drive/v3/changes", ["spaces": "appDataFolder", "restrictToMyDrive": "false", "includeRemoved": "true", "pageSize": "1000", "pageToken": page,
                        "fields": "nextPageToken,newStartPageToken,changes(fileId,removed,file(id,name,version,createdTime,modifiedTime,size,properties,trashed))"])
                    guard let rows = o["changes"] as? [[String: Any]] else { throw DeltaFormat.bad }
                    for change in rows {
                        guard let id = change["fileId"] as? String, DriveSource.isDriveId(id) else { continue }
                        guard change["removed"] as? Bool != true, let f = change["file"] as? [String: Any], f["trashed"] as? Bool != true else {
                            if state.files.removeValue(forKey: id) != nil { changed = true }
                            continue
                        }
                        guard let name = f["name"] as? String else { throw DeltaFormat.bad }
                        if !name.hasPrefix("penlens-") { continue }
                        let item = RemoteFile(id: id, name: name, created: f["createdTime"] as? String ?? "", size: (f["size"] as? String).flatMap(Int64.init) ?? (f["size"] as? NSNumber)?.int64Value,
                            version: f["version"] as? String, properties: f["properties"] as? [String: String] ?? [:])
                        if state.files[id] != item { changed = true; state.files[id] = item }
                    }
                    if let next = o["nextPageToken"] as? String, !next.isEmpty { page = next; continue }
                    guard let token = o["newStartPageToken"] as? String, !token.isEmpty else { throw DeltaFormat.bad }
                    state.token = token; break
                }
                try Task.checkCancellation()
                if changed {
                    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
                    let encoder = JSONEncoder(); encoder.outputFormatting = [.sortedKeys]
                    try encoder.encode(state).write(to: file, options: .atomic)
                }
                states[scope] = state
                return Array(state.files.values)
            } catch RemoteError.http(let code, _) where [400,410].contains(code) && attempt == 0 {
                state = State(token: nil, files: [:], pending: [])
            } catch RemoteError.notFound {
                return try await source.fullList()
            } catch RemoteError.http(let code, _) where [405,501].contains(code) {
                return try await source.fullList()
            }
        }
        throw DeltaFormat.bad
    }
}
