import Combine
import CryptoKit
import Foundation
import Network
import Security
import Speech

struct PeerIdentity: Codable, Sendable {
    let key: Data
    let certificate: Data
    let token: String

    static func load(in directory: URL, reset: Bool) throws -> Self {
        let file = directory.appendingPathComponent("receiver.json")
        if !reset && FileManager.default.fileExists(atPath: file.path) {
            return try JSONDecoder().decode(Self.self, from: Data(contentsOf: file))
        }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        let attributes: [CFString: Any] = [kSecAttrKeyType: kSecAttrKeyTypeRSA, kSecAttrKeySizeInBits: 2048]
        guard let key = SecKeyCreateRandomKey(attributes as CFDictionary, nil),
              let bytes = SecKeyCopyExternalRepresentation(key, nil) as Data? else { throw TranscriptionError.unavailable }
        let config = directory.appendingPathComponent("certificate.cnf")
        try "[req]\ndistinguished_name=dn\nx509_extensions=ext\n[dn]\n[ext]\nsubjectAltName=DNS:penbrim.local\nextendedKeyUsage=serverAuth\n".write(to: config, atomically: true, encoding: .utf8)
        let task = Process()
        task.executableURL = URL(fileURLWithPath: "/usr/bin/openssl")
        task.arguments = ["req", "-new", "-x509", "-keyform", "DER", "-key", "/dev/stdin",
                          "-config", config.path, "-subj", "/CN=penbrim.local", "-days", "3650", "-sha256", "-outform", "DER"]
        let input = Pipe(), output = Pipe()
        task.standardInput = input
        task.standardOutput = output
        try task.run()
        try input.fileHandleForWriting.write(contentsOf: bytes)
        try input.fileHandleForWriting.close()
        let der = output.fileHandleForReading.readDataToEndOfFile()
        task.waitUntilExit()
        guard task.terminationStatus == 0, SecCertificateCreateWithData(nil, der as CFData) != nil else { throw TranscriptionError.unavailable }
        let value = Self(key: bytes, certificate: der, token: UUID().uuidString)
        try JSONEncoder().encode(value).write(to: file, options: .atomic)
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: file.path)
        return value
    }

    func parameters() throws -> NWParameters {
        let attrs = [kSecAttrKeyType: kSecAttrKeyTypeRSA, kSecAttrKeyClass: kSecAttrKeyClassPrivate]
        guard let cert = SecCertificateCreateWithData(nil, certificate as CFData),
              let key = SecKeyCreateWithData(key as CFData, attrs as CFDictionary, nil),
              let identity = SecIdentityCreate(nil, cert, key), let local = sec_identity_create(identity) else { throw TranscriptionError.format }
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_local_identity(tls.securityProtocolOptions, local)
        let params = NWParameters(tls: tls)
        let socket = NWProtocolWebSocket.Options()
        socket.autoReplyPing = true
        socket.maximumMessageSize = 512 * 1024
        socket.setClientRequestHandler(.global()) { [token] _, headers in
            let ok = headers.contains { $0.name.lowercased() == "authorization" && $0.value == "Bearer " + token }
            return .init(status: ok ? .accept : .reject, subprotocol: nil)
        }
        params.defaultProtocolStack.applicationProtocols.insert(socket, at: 0)
        return params
    }
}

@MainActor
public final class TabletSpeechReceiver: ObservableObject {
    public static let shared = TabletSpeechReceiver()
    @Published public private(set) var code: String?
    @Published public private(set) var starting = false
    @Published public private(set) var failed = false
    @Published public private(set) var active = 0
    @Published public private(set) var languages: [String] = []
    private var listener: NWListener?
    private var connections: [NWConnection] = []

    public var enabled: Bool { starting || listener != nil }

    public func stop() {
        listener?.cancel()
        listener = nil
        for connection in connections { connection.cancel() }
        connections.removeAll()
        code = nil
        active = 0
    }

    public func start(reset: Bool = false) async {
        let folder = URL.applicationSupportDirectory.appending(path: "Penbrim/LocalSpeech", directoryHint: .isDirectory)
        await start(in: folder, reset: reset, address: Self.address(), port: 48635)
    }

    public func installModel(_ tag: String) async throws {
        guard #available(macOS 26, *),
              let locale = await SpeechTranscriber.supportedLocale(equivalentTo: Locale(identifier: tag)) else {
            throw TranscriptionError.unavailable
        }
        let module = SpeechTranscriber(locale: locale, transcriptionOptions: [], reportingOptions: [.volatileResults, .fastResults], attributeOptions: [.audioTimeRange])
        if let request = try await AssetInventory.assetInstallationRequest(supporting: [module]) {
            try await request.downloadAndInstall()
        }
        languages = await SpeechTranscriber.installedLocales.map { $0.identifier.replacingOccurrences(of: "_", with: "-") }
    }

    func start(in directory: URL, reset: Bool, address: String?, port: NWEndpoint.Port) async {
        guard !starting else { return }
        stop()
        starting = true
        failed = false
        defer { starting = false }
        guard #available(macOS 26, *), let address, SpeechTranscriber.isAvailable else { failed = true; return }
        do {
            languages = await SpeechTranscriber.installedLocales.map { $0.identifier.replacingOccurrences(of: "_", with: "-") }
            let keys = try await Task.detached { try PeerIdentity.load(in: directory, reset: reset) }.value
            let parameters = try keys.parameters()
            parameters.requiredLocalEndpoint = .hostPort(host: NWEndpoint.Host(address), port: port)
            let server = try NWListener(using: parameters)
            let pin = Data(SHA256.hash(data: keys.certificate)).base64EncodedString()
            server.stateUpdateHandler = { [weak self, weak server] state in
                Task { @MainActor in
                    guard let self, let server, self.listener === server else { return }
                    switch state {
                    case .ready:
                        if let p = server.port { self.code = "PB1|\(address):\(p.rawValue)|\(pin)|\(keys.token)" }
                    case .failed:
                        self.stop()
                        self.failed = true
                    default: break
                    }
                }
            }
            server.newConnectionHandler = { [weak self, weak server] connection in
                Task { @MainActor in
                    guard let self, self.listener === server, server != nil else { connection.cancel(); return }
                    self.connections.append(connection)
                    connection.start(queue: .global(qos: .userInitiated))
                    await TabletSpeechStream.serve(connection) { self.active += 1 }
                    self.connections.removeAll { $0 === connection }
                    self.active = min(self.active, self.connections.count)
                }
            }
            listener = server
            server.start(queue: .main)
        } catch { failed = true }
    }

    private static func address() -> String? {
        var first: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&first) == 0 else { return nil }
        defer { freeifaddrs(first) }
        var cursor = first
        while let info = cursor?.pointee {
            cursor = info.ifa_next
            guard let raw = info.ifa_addr, raw.pointee.sa_family == AF_INET,
                  String(cString: info.ifa_name).hasPrefix("en"), info.ifa_flags & UInt32(IFF_UP) != 0 else { continue }
            var host = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            if getnameinfo(raw, socklen_t(raw.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                return String(decoding: host.prefix { $0 != 0 }.map { UInt8(bitPattern: $0) }, as: UTF8.self)
            }
        }
        return nil
    }
}
