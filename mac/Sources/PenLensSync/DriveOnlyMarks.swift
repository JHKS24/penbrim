import Foundation

public struct DriveOnlyMarks: Sendable, Equatable, Codable {
    public var notes: Set<String>
    public var folders: Set<String>

    public init(notes: Set<String> = [], folders: Set<String> = []) { self.notes = notes; self.folders = folders }

    public var isEmpty: Bool { notes.isEmpty && folders.isEmpty }

    public func folderMark(_ folder: String) -> String? {
        guard !folder.isEmpty else { return nil }
        return folders.filter { !$0.isEmpty && FolderPath.within(folder, $0) }.min { $0.count < $1.count }
    }

    public func covers(_ note: LocalNote) -> Bool { notes.contains(note.id) || folderMark(note.folder) != nil }

    public func renamingFolder(_ from: String, to: String) -> DriveOnlyMarks {
        var next = self
        next.folders = Set(folders.map { FolderPath.within($0, from) && !from.isEmpty ? FolderPath.rename($0, from: from, to: to) : $0 })
        return next
    }

    public func forgettingFolder(_ path: String) -> DriveOnlyMarks {
        guard !path.isEmpty else { return self }
        var next = self
        next.folders = folders.filter { !FolderPath.within($0, path) }
        return next
    }
}

public enum DriveBatch {
    public static func ready(_ notes: [LocalNote], brought: [String: LocalNote], cancelled: Bool) -> (ready: [LocalNote], missed: Int)? {
        guard !cancelled else { return nil }
        let ready = notes.compactMap { $0.driveOnly ? brought[$0.id] : $0 }
        return (ready, notes.count - ready.count)
    }
}
