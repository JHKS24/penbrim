import Foundation

public struct TestMode: Sendable {
    public static let realService = "kr.penlens.mac"
    public static let sandboxService = "kr.penlens.mac.folder-test"
    public static let current = TestMode(folder: UserDefaults.standard.string(forKey: "PenLensFolder").map { URL(fileURLWithPath: $0) })

    public let folder: URL?
    public var on: Bool { folder != nil }
    public var service: String { on ? Self.sandboxService : Self.realService }

    public init(folder: URL?) { self.folder = folder }

    public static var defaults: UserDefaults { current.defaults }
    public var defaults: UserDefaults {
        on ? UserDefaults(suiteName: Self.sandboxService) ?? .standard : .standard
    }

    public func refuses(_ url: URL?) -> Bool {
        guard on else { return false }
        guard let host = url?.host()?.lowercased() else { return true }
        return !["localhost", "127.0.0.1", "::1", "[::1]"].contains(host) && !host.hasSuffix(".localhost")
    }
}
