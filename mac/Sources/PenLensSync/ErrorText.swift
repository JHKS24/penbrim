import Foundation
import os

public protocol CodedError: Error {
    var errorCode: ErrorCode { get }
    var errorArguments: [String] { get }
}

extension CodedError {
    public var errorArguments: [String] { [] }
    public func errorText(language: String = "ko") -> String { ErrorText.text(errorCode, errorArguments, language: language) }
}

extension ErrorCode {
    public static func of(_ error: Error) -> ErrorCode { (error as? CodedError)?.errorCode ?? .sys001 }
    public var korean: String { ErrorText.text(self) }
    public func korean(_ arguments: String...) -> String { ErrorText.text(self, arguments) }
    public var isUserCancel: Bool { self == .drv012 }
}

public enum ErrorText {
    static let tables: [String: [String: String]] = ["ko": load("ko"), "en": load("en")]

    private static func load(_ language: String) -> [String: String] {
        guard let url = Bundle.module.url(forResource: language, withExtension: "strings", subdirectory: "errors"),
              let table = NSDictionary(contentsOf: url) as? [String: String] else { return [:] }
        return table
    }

    public static func template(_ code: ErrorCode, language: String = "ko") -> String {
        tables[language]?[code.rawValue] ?? tables["ko"]?[code.rawValue] ?? code.rawValue
    }

    public static func text(_ code: ErrorCode, _ arguments: [String] = [], language: String = "ko") -> String {
        fill(template(code, language: language), arguments)
    }

    static func fill(_ template: String, _ arguments: [String]) -> String {
        var out = ""
        var rest = Substring(template)
        var next = arguments.makeIterator()
        while let mark = rest.range(of: "%@") {
            out += rest[..<mark.lowerBound]
            out += next.next() ?? ""
            rest = rest[mark.upperBound...]
        }
        return out + rest
    }

    public static func match(_ text: String) -> (code: ErrorCode, arguments: [String])? {
        if let code = exact[text] { return (code, []) }
        for (code, pattern) in patterns {
            guard let found = pattern.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)) else { continue }
            let arguments = (1..<found.numberOfRanges).map { index in
                Range(found.range(at: index), in: text).map { String(text[$0]) } ?? ""
            }
            return (code, arguments)
        }
        return nil
    }

    private static let exact: [String: ErrorCode] = {
        var out: [String: ErrorCode] = [:]
        for code in ErrorCode.allCases {
            let template = ErrorText.template(code)
            if !template.contains("%@"), out[template] == nil { out[template] = code }
        }
        return out
    }()

    private static let patterns: [(ErrorCode, NSRegularExpression)] = ErrorCode.allCases.compactMap { code in
        let template = ErrorText.template(code)
        let fixed = template.replacingOccurrences(of: "%@", with: "")
        guard template.contains("%@"), !fixed.isEmpty else { return nil }
        let pattern = template.components(separatedBy: "%@").map(NSRegularExpression.escapedPattern(for:)).joined(separator: "(.*)")
        return (try? NSRegularExpression(pattern: "^" + pattern + "$", options: [.dotMatchesLineSeparators])).map { (code, $0) }
    }.sorted { ErrorText.template($0.0).count > ErrorText.template($1.0).count }
}

public enum ErrorLog {
    static let logger = Logger(subsystem: UpdateLimits.bundleID, category: "errors")

    public static func swallowed(_ error: Error, _ place: String) {
        if error is CancellationError { return }
        let code = ErrorCode.of(error)
        guard code == .sys001 else {
            logger.error("\(code.rawValue, privacy: .public) \(place, privacy: .public)")
            return
        }
        let system = error as NSError
        logger.error("\(code.rawValue, privacy: .public) \(place, privacy: .public) \(system.domain, privacy: .public) \(system.code, privacy: .public)")
    }

    static func missing(_ error: Error) -> Bool {
        let system = error as NSError
        return system.domain == NSCocoaErrorDomain && [NSFileNoSuchFileError, NSFileReadNoSuchFileError].contains(system.code)
            || system.domain == NSPOSIXErrorDomain && system.code == Int(ENOENT)
    }

    @discardableResult
    public static func attempt(_ place: String, _ work: () throws -> Void) -> Bool {
        do {
            try work()
            return true
        } catch {
            if !missing(error) { swallowed(error, place) }
            return false
        }
    }
}
