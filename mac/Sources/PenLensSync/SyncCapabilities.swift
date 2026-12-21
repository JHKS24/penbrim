import Foundation

enum SyncCapabilities {
    static let prefix = "penlens-device-v1-", ownerName = "penlens-format-owner-v1.json", collectorName = "penlens-gc-collector-v1.json"
    static let horizon: Int64 = 30 * 86_400_000
    struct Device: Sendable {
        let host: String; let app: String; let seen: Int64; let reads: Set<Int64>; let writes: Set<Int64>
        var bytes: Data { DeltaJSON.obj([("version", .number("1")), ("host", .string(host)), ("app", .string(app)),
            ("seenAt", .number(String(seen))), ("reads", .array(reads.sorted().map { .number(String($0)) })),
            ("writes", .array(writes.sorted().map { .number(String($0)) }))]).bytes }
        var supportsV2: Bool { reads.contains(2) && writes.contains(2) }
        static func parse(_ bytes: Data) throws -> Device {
            let o = try DeltaJSON.parse(bytes, limit: 16384)
            let host = try o["host"].text, seen = try o["seenAt"].integer, app = try o["app"].text
            guard try o["version"].integer == 1, Catalog.isDevice(host), seen > 0, app.utf8.count <= 256 else { throw DeltaFormat.bad }
            return try Device(host: host, app: app, seen: seen, reads: Set(o["reads"].items.map { try $0.integer }), writes: Set(o["writes"].items.map { try $0.integer }))
        }
    }
    static func owner(devices: [Device], legacy: [String: Int64], now: Int64) -> String? {
        let active = devices.filter { $0.seen >= now - horizon }
        guard !active.isEmpty, active.allSatisfy(\.supportsV2) else { return nil }
        let supported = Set(active.map(\.host))
        guard !legacy.contains(where: { $0.value >= now - horizon && !supported.contains($0.key) }) else { return nil }
        return active.map(\.host).sorted().first
    }
}

extension NotePublisher {
    func collects(formatOwner: String, now: Int64) async throws -> Bool {
        let host = try store.host
        let prior = try await rawRead(SyncCapabilities.collectorName)
        var claim: (host: String, seen: Int64)?
        if let prior, let o = try? DeltaJSON.parse(prior.0, limit: 16384), let h = try? o["host"].text, let at = try? o["seenAt"].integer { claim = (h, at) }
        let current = claim?.host ?? formatOwner, mine = current == host
        if mine, let claim, (0..<86_400_000).contains(now - claim.seen) { return true }
        if !mine {
            var since: Int64 = 0
            if let claim { since = claim.seen }
            else if let device = try await rawRead(SyncCapabilities.prefix + current + ".json") { since = (try? SyncCapabilities.Device.parse(device.0).seen) ?? now }
            if now - since < SyncCapabilities.horizon { return false }
        }
        let bytes = DeltaJSON.obj([("version", .number("1")), ("host", .string(mine ? current : host)), ("seenAt", .number(String(now)))]).bytes
        return try await destination.putControl(name: SyncCapabilities.collectorName, data: bytes, replacing: prior?.1)
    }
    func rawRead(_ name: String, limit: Int64 = 16384) async throws -> (Data, RemoteFile)? {
        guard let file = try await destination.lookup(name) else { return nil }
        return try await (destination.download(file, limit: limit), file)
    }
    func negotiate(now: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) async throws {
        let heartbeat = store.root.appending(path: "capability-heartbeat")
        if folder!.delta != nil, let text = try? String(contentsOf: heartbeat, encoding: .utf8), let last = Int64(text), (0..<3_600_000).contains(now - last) { return }
        let host = try store.host, name = SyncCapabilities.prefix + host + ".json"
        let prior = try await rawRead(name)
        let old = try prior.map { try SyncCapabilities.Device.parse($0.0) }
        if old == nil || now - old!.seen >= 3_600_000 || !old!.supportsV2 {
            let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "development"
            let device = SyncCapabilities.Device(host: host, app: "mac/" + version, seen: now, reads: [1,2], writes: [1,2])
            guard try await destination.putControl(name: name, data: device.bytes, replacing: prior?.1) else { return }
        }
        try NoteFiles.atomic(Data(String(now).utf8), to: heartbeat)
        guard folder!.delta == nil else { return }
        let inventory = try await destination.list()
        var devices: [SyncCapabilities.Device] = []
        for file in inventory where file.name.hasPrefix(SyncCapabilities.prefix) {
            let device = try SyncCapabilities.Device.parse(await destination.download(file, limit: 16384))
            guard file.name == SyncCapabilities.prefix + device.host + ".json" else { throw DeltaFormat.bad }; devices.append(device)
        }
        let catalog = try await live(Catalog.name, limit: Catalog.maxBytes)
        let entries = try catalog.map { try Catalog.parse($0.0) } ?? []
        var legacy: [String: Int64] = [:]
        for entry in entries {
            let date = BackupReader.pick(folder!.remote(Catalog.snapshotName(entry.sha)), in: inventory)?.createdTime
            legacy[entry.host] = max(legacy[entry.host] ?? 0, date.map { Int64($0.timeIntervalSince1970 * 1000) } ?? now)
        }
        guard let elected = SyncCapabilities.owner(devices: devices, legacy: legacy, now: now), elected == host else { return }
        let owner = try await rawRead(SyncCapabilities.ownerName)
        let ownerBytes = DeltaJSON.obj([("version", .number("1")), ("host", .string(host))]).bytes
        if owner?.0 != ownerBytes {
            if let owner {
                let oldHost = try DeltaJSON.parse(owner.0, limit: 16384)["host"].text
                if devices.contains(where: { $0.host == oldHost && $0.seen >= now - SyncCapabilities.horizon }) { return }
            }
            guard try await destination.putControl(name: SyncCapabilities.ownerName, data: ownerBytes, replacing: owner?.1) else { return }
        }
        var legacyJSON = DeltaJSON.null
        if let catalog {
            let c = try store.intern(catalog.0)
            let d = try await reader.read(Deletions.name, in: folder!, limit: Catalog.maxBytes).map { try store.intern($0.0).json } ?? .null
            legacyJSON = .obj([("catalog", c.json), ("deletions", d), ("retainHistoryUntil", .number(String(now + SyncCapabilities.horizon)))])
        }
        let format = DeltaJSON.obj([("version", .number("2")), ("minReader", .number("2")), ("catalog", .string("immutable-rows")), ("owner", .string(host)), ("legacy", legacyJSON)]).bytes
        let journal = SwitchPending(format: format, catalog: catalog?.1)
        try NoteFiles.atomic(JSONEncoder().encode(journal), to: store.root.appending(path: "switch.json"))
        try await resumeSwitch()
    }
    struct SwitchPending: Codable { let format: Data; let catalog: RemoteFile? }
    func resumeSwitch() async throws {
        let path = store.root.appending(path: "switch.json")
        guard FileManager.default.fileExists(atPath: path.path) else { return }
        let pending = try JSONDecoder().decode(SwitchPending.self, from: Data(contentsOf: path))
        let mode = try await reader.open(readCatalog: false)
        guard mode.state == .plain || mode.state == .sealed else { throw DriveOnlyError.locked }
        folder = mode
        if let (existing, _) = try await reader.read(DeltaFormat.formatName, in: mode, limit: 65536) {
            _ = try DeltaFormat.format(existing); try NoteFiles.remove(path); return
        }
        let format = try DeltaFormat.format(pending.format)
        for ref in [format.legacyCatalog, format.legacyDeletions].compactMap({ $0 }) {
            try await put(ref.name, file: store.file(ref.sha256), properties: ["plType":"chunk-v2", "plGen":"1"], exact: true)
        }
        let sentinel = DeltaJSON.obj([("version", .number("2")), ("minReader", .number("2")), ("format", .string(DeltaFormat.formatName)), ("entries", .array([]))]).bytes
        let current = try await live(Catalog.name, limit: Catalog.maxBytes)
        if current?.0 != sentinel {
            if current?.1.id != pending.catalog?.id || current?.1.version != pending.catalog?.version {
                try NoteFiles.remove(path); return
            }
            guard try await control(Catalog.name, bytes: sentinel, replacing: current?.1) else { return }
        }
        guard try await control(DeltaFormat.formatName, bytes: pending.format, replacing: nil) else { return }
        try NoteFiles.remove(path)
    }
}
