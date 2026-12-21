import Combine
import CryptoKit
import Foundation
import Network
import SystemConfiguration

@MainActor public final class NearbyLink: ObservableObject {
    @Published public private(set) var code: String?
    @Published public private(set) var failed = false
    @Published public private(set) var busy = false
    @Published public private(set) var sharing = false
    @Published public private(set) var lastContact: Date?
    public let store: NearbyStore
    public var received: (() -> Void)?
    private var listener: NWListener?
    private var connections: [NWConnection] = []
    private var fingerprint = ""
    private let directory: URL
    private let ai: AISharing

    public convenience init(directory: URL) throws {
        try self.init(directory: directory, ai: .shared)
    }

    init(directory: URL, ai: AISharing) throws {
        self.directory = directory
        self.ai = ai
        store = try NearbyStore(root: directory.appending(path: "Storage"))
    }

    public func share(_ on: Bool) throws {
        if on {
            guard code != nil else { throw ChatProblem(.cht144) }
            try ai.allow(fingerprint)
        } else { ai.disconnect() }
        sharing = on
    }

    public func stop() {
        listener?.cancel()
        listener = nil
        for connection in connections { connection.cancel() }
        connections.removeAll()
        code = nil
        lastContact = nil
        busy = false
        ai.disconnect()
        sharing = false
    }

    public func start(reset: Bool = false) async {
        await start(addresses: nil, port: 48636, reset: reset)
    }

    func start(addresses: [String]?, port: NWEndpoint.Port, reset: Bool) async {
        if reset { stop() }
        guard !busy, listener == nil else { return }
        busy = true
        failed = false
        do {
            let directory = directory
            let (keys, hosts) = try await Task.detached {
                (try PeerIdentity.load(in: directory, reset: reset), addresses ?? Self.addresses())
            }.value
            guard busy else { return }
            guard !hosts.isEmpty else { busy = false; failed = true; return }
            let parameters = try keys.parameters()
            parameters.allowLocalEndpointReuse = true
            let server = try NWListener(using: parameters, on: port)
            let pin = Data(SHA256.hash(data: keys.certificate)).base64EncodedString()
            fingerprint = pin
            sharing = ai.allowed(pin)
            server.stateUpdateHandler = { [weak self, weak server] state in
                Task { @MainActor in
                    guard let self, let server, self.listener === server else { return }
                    switch state {
                    case .ready:
                        guard let p = server.port else { return }
                        let endpoints = hosts.map { "\($0):\(p.rawValue)" }.joined(separator: ",")
                        self.code = "PB2|\(endpoints)|\(pin)|\(keys.token)"
                        self.busy = false
                    case .failed:
                        self.stop()
                        self.failed = true
                    default: break
                    }
                }
            }
            server.newConnectionHandler = { [weak self, weak server] connection in
                Task { @MainActor in
                    guard let self, let server, self.listener === server else { connection.cancel(); return }
                    self.connections.append(connection)
                    connection.start(queue: .global(qos: .utility))
                    let changed = await NearbySession.serve(connection, store: self.store, peer: pin, ai: self.ai) { self.lastContact = Date() }
                    self.connections.removeAll { $0 === connection }
                    if changed { self.received?() }
                }
            }
            listener = server
            server.start(queue: .main)
        } catch {
            ErrorLog.swallowed(error, "nearby.start")
            failed = true
            busy = false
        }
    }

    private nonisolated static func addresses() -> [String] {
        var first: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&first) == 0 else { return [] }
        defer { freeifaddrs(first) }
        var cursor = first
        var result: [String] = []
        while let item = cursor?.pointee {
            cursor = item.ifa_next
            guard let raw = item.ifa_addr, raw.pointee.sa_family == AF_INET, item.ifa_flags & UInt32(IFF_UP) != 0 else { continue }
            let name = String(cString: item.ifa_name)
            guard name.hasPrefix("en") || name.hasPrefix("utun") || name.hasPrefix("bridge") else { continue }
            var host = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            guard getnameinfo(raw, socklen_t(raw.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 else { continue }
            let address = String(decoding: host.prefix { $0 != 0 }.map { UInt8(bitPattern: $0) }, as: UTF8.self)
            let ip = address.split(separator: ".").compactMap { Int($0) }
            guard ip.count == 4, ip[0] == 10 || (ip[0] == 172 && (16...31).contains(ip[1])) ||
                (ip[0] == 192 && ip[1] == 168) || (ip[0] == 100 && (64...127).contains(ip[1])) else { continue }
            if result.contains(address) { continue }
            if name.hasPrefix("en") { result.insert(address, at: 0) }
            else { result.append(address) }
        }
        if !result.isEmpty, let host = SCDynamicStoreCopyLocalHostName(nil) as String?, !host.isEmpty {
            result.append(host + ".local")
        }
        return result
    }
}

private enum NearbySession {
    private struct Request: Decodable {
        let op: String
        let name: String?
        let tag: String?
        let size: Int64?
        let ai: Bool?
    }

    private struct Reply: Encodable {
        let status: Int
        var tag: String?
        var size: Int64 = 0
        var ai: Bool?
    }

    private static func reply(_ connection: NWConnection, _ status: Int, tag: String? = nil, data: Data = Data(), ai: Bool? = nil) async throws {
        let header = Reply(status: status, tag: tag, size: Int64(data.count), ai: ai)
        try await PeerFrames.send(JSONEncoder().encode(header), on: connection)
        for offset in stride(from: 0, to: data.count, by: 131072) {
            try await PeerFrames.send(data.subdata(in: offset..<min(offset + 131072, data.count)), binary: true, on: connection)
        }
    }

    private static func receive(_ connection: NWConnection, size: Int64, to file: URL) async throws {
        guard (0...1 << 30).contains(size) else { throw RemoteError.tooLarge }
        try Data().write(to: file)
        let handle = try FileHandle(forWritingTo: file)
        defer { try? handle.close() }
        var left = size
        while left > 0 {
            let (part, binary) = try await PeerFrames.receive(connection)
            guard binary, !part.isEmpty, part.count <= left else { throw DeltaFormat.bad }
            try handle.write(contentsOf: part)
            left -= Int64(part.count)
        }
    }

    static func serve(_ connection: NWConnection, store: NearbyStore, peer: String, ai: AISharing, connected: @MainActor @Sendable () -> Void) async -> Bool {
        defer { connection.cancel() }
        var changed = false
        var offered = false
        do {
            while true {
                let (data, binary) = try await PeerFrames.receive(connection)
                guard !binary else { throw DeltaFormat.bad }
                let request = try JSONDecoder().decode(Request.self, from: data)
                switch request.op {
                case "hello":
                    await connected()
                    offered = request.ai == true ? await ai.allowed(peer) : false
                    try await reply(connection, 200, ai: offered)
                case "ai":
                    guard offered, await ai.allowed(peer) else { try await reply(connection, 403); continue }
                    let (payload, isBinary) = try await PeerFrames.receive(connection)
                    guard isBinary else { throw DeltaFormat.bad }
                    let merged = try await ai.exchange(payload, peer: peer)
                    try await reply(connection, 200, data: merged)
                case "list":
                    try await reply(connection, 200, data: JSONEncoder().encode(try await store.list()))
                case "get", "head":
                    guard let name = request.name, let file = try await store.lookup(name) else {
                        try await reply(connection, 404)
                        continue
                    }
                    let bytes = request.op == "get" ? try await store.download(file, limit: 1 << 30) : Data()
                    try await reply(connection, 200, tag: file.version, data: bytes)
                case "put":
                    guard let name = request.name, let size = request.size else { throw DeltaFormat.bad }
                    let tmp = store.root.appending(path: UUID().uuidString)
                    defer { if FileManager.default.fileExists(atPath: tmp.path) { try? FileManager.default.removeItem(at: tmp) } }
                    try await receive(connection, size: size, to: tmp)
                    let wrote = try await store.fromTablet(name, temporary: tmp, expected: request.tag)
                    changed = changed || wrote
                    try await reply(connection, wrote ? 200 : 412)
                case "delete":
                    guard let name = request.name, let file = try await store.lookup(name) else {
                        try await reply(connection, 404)
                        continue
                    }
                    if let tag = request.tag, tag != file.version { try await reply(connection, 412); continue }
                    let removed = try await store.removeObject(file)
                    changed = changed || removed
                    try await reply(connection, removed ? 200 : 412)
                case "end":
                    try await reply(connection, 200)
                    return changed
                default: throw DeltaFormat.bad
                }
            }
        } catch {
            if !(error is NWError) { ErrorLog.swallowed(error, "nearby.session") }
        }
        return changed
    }
}
