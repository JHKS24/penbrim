import Foundation
import Observation
import PenLensSync

@Observable final class InterfaceLanguage: @unchecked Sendable {
    enum Choice: String, CaseIterable { case system, ko, en }
    static let shared = InterfaceLanguage()
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private let lock = NSLock()
    @ObservationIgnored private var stored: Choice
    @ObservationIgnored private var systemLanguage: String
    @ObservationIgnored private let tables: [String: Bundle]

    init(defaults: UserDefaults = .standard, resources: Bundle? = nil) {
        self.defaults = defaults
        stored = defaults.string(forKey: "interfaceLanguage").flatMap(Choice.init(rawValue:)) ?? .system
        systemLanguage = Self.preferred()
        let bundle = resources ?? (Bundle.main.url(forResource: "en", withExtension: "lproj") == nil ? Bundle.module : .main)
        tables = Dictionary(uniqueKeysWithValues: ["en", "ko"].compactMap { code in
            bundle.url(forResource: code, withExtension: "lproj").flatMap(Bundle.init(url:)).map { (code, $0) }
        })
    }

    private static func preferred() -> String {
        Locale.preferredLanguages.lazy.compactMap { Locale(identifier: $0).language.languageCode?.identifier }
            .first { $0 == "ko" || $0 == "en" } ?? "en"
    }

    var choice: Choice {
        get { access(keyPath: \.choice); return lock.withLock { stored } }
        set {
            guard choice != newValue else { return }
            withMutation(keyPath: \.choice) {
                lock.withLock { stored = newValue }
                defaults.set(newValue.rawValue, forKey: "interfaceLanguage")
            }
        }
    }
    private var code: String {
        let picked = choice
        return picked == .system ? lock.withLock { systemLanguage } : picked.rawValue
    }
    var locale: Locale {
        let system = Locale.autoupdatingCurrent
        var components = Locale.Components(locale: system)
        components.languageComponents = .init(languageCode: Locale.LanguageCode(code), region: system.region)
        components.hourCycle = system.hourCycle
        return Locale(components: components)
    }
    func systemChanged() {
        let current = Self.preferred()
        guard current != lock.withLock({ systemLanguage }) else { return }
        withMutation(keyPath: \.choice) { lock.withLock { systemLanguage = current } }
    }
    func message(_ message: String) -> String {
        tables[code]?.localizedString(forKey: message, value: message, table: "RuntimeMessages") ?? message
    }
    func text(_ key: String, arguments: [CVarArg] = []) -> String {
        let language = code
        let format = tables[language]?.localizedString(forKey: key, value: nil, table: nil) ?? key
        return arguments.isEmpty ? format : String(format: format, locale: Locale(identifier: language), arguments: arguments)
    }
}

func uiText(_ key: String, _ arguments: CVarArg...) -> String {
    InterfaceLanguage.shared.text(key, arguments: arguments)
}

func uiMessage(_ message: String) -> String {
    if let cut = message.range(of: " 서버: ") {
        let language = InterfaceLanguage.shared
        return language.message(String(message[..<cut.lowerBound])) + language.message(" 서버: ") + message[cut.upperBound...]
    }
    return InterfaceLanguage.shared.message(message)
}

func uiError(_ error: Error) -> String {
    switch error {
    case BackupFormatError.damagedNote(let detail): return uiText("error.note_backup", uiMessage(detail))
    case RemoteError.http(let code, let detail): return uiText("error.drive_request", "\(code)", detail)
    case RemoteError.offline(let detail): return uiText("error.drive_offline", detail)
    case DriveAuthError.denied(let detail): return uiText("error.google_denied", detail)
    case DriveAuthError.exchangeFailed(let detail): return uiText("error.google_exchange", detail)
    default: return uiMessage(describe(error))
    }
}
