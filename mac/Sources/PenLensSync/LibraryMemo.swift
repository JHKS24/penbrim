import Foundation

public final class Memo<Key: Equatable, Value> {
    private var stored: (key: Key, value: Value)?

    public init() {}

    public func value(_ key: Key, make: () -> Value) -> Value {
        if let stored, stored.key == key { return stored.value }
        let made = make()
        stored = (key, made)
        return made
    }
}

public enum RelativeTime {
    private final class Cache: @unchecked Sendable {
        let lock = NSLock()
        var made: [String: RelativeDateTimeFormatter] = [:]
    }

    private static let cache = Cache()

    public static func formatter(locale: Locale, style: RelativeDateTimeFormatter.UnitsStyle,
                                 numeric: Bool = false) -> RelativeDateTimeFormatter {
        let key = "\(locale.identifier)|\(style.rawValue)|\(numeric)"
        cache.lock.lock(); defer { cache.lock.unlock() }
        if let made = cache.made[key] { return made }
        let format = RelativeDateTimeFormatter()
        format.locale = locale
        format.unitsStyle = style
        if numeric { format.dateTimeStyle = .numeric }
        cache.made[key] = format
        return format
    }
}

extension LocalNote {
    public static func attachmentStamp(_ rows: [(name: String, file: String)], where include: (String) -> Bool) -> String {
        rows.filter { include($0.name) }.map { $0.name + "=" + $0.file }.sorted().joined(separator: "\n")
    }

    public func attachmentStamp(where include: (String) -> Bool) -> String {
        Self.attachmentStamp(manifest(), where: include)
    }

    public var tagStamp: String {
        "\(sha)|\(driveOnly)|\(received.timeIntervalSince1970)|" + (driveOnly ? "" : attachmentStamp(where: NoteTags.isTagFile))
    }

    public var cardStamp: String { attachmentStamp(where: ReviewCardFiles.isCardFile) }

    public var searchStamp: String {
        id + sha + "|\(driveOnly)|\(received.timeIntervalSince1970)" + (editedHere.map { ":\($0.timeIntervalSince1970)" } ?? "")
    }
}

extension LibraryTextIndex {
    public static func kept(_ notes: [LocalNote]) -> Set<String> {
        Set(notes.filter { !$0.driveOnly }.map(\.id))
    }
}
