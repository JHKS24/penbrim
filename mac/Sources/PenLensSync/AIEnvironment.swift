import Foundation

public struct AIEnvironment: Sendable {
    public static let serviceName = "kr.penbrim.mac"
    public static let current = AIEnvironment(service: serviceName, localOnly: false)
    public let service: String
    let localOnly: Bool

    public static var defaults: UserDefaults { current.defaults }
    var defaults: UserDefaults {
        service == Self.serviceName ? .standard : UserDefaults(suiteName: service) ?? .standard
    }

    public func refuses(_ url: URL?) -> Bool {
        guard let host = url?.host()?.lowercased(), !host.isEmpty else { return true }
        return localOnly && !["localhost", "127.0.0.1", "::1", "[::1]"].contains(host) && !host.hasSuffix(".localhost")
    }
}
