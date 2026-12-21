import Foundation

enum ChatKeptPDF {
    static var folder: URL {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appending(path: "kr.penbrim.mac/ai-pdf")
    }

    static func pick(fresh: URL, key: String, continuing: Bool, in folder: URL = folder, now: Date = Date()) -> URL {
        let files = FileManager.default
        ErrorLog.attempt("chat.pdf.keep") { try files.createDirectory(at: folder, withIntermediateDirectories: true) }
        for old in (try? files.contentsOfDirectory(at: folder, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [] {
            if let date = try? old.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate,
               now.timeIntervalSince(date) > 7 * 86_400 { ErrorLog.attempt("chat.pdf.keep") { try files.removeItem(at: old) } }
        }
        let kept = folder.appending(path: "chat-\(key).pdf")
        if continuing, let size = try? kept.resourceValues(forKeys: [.fileSizeKey]).fileSize, size > 0 {
            ErrorLog.attempt("chat.pdf.keep") { try files.setAttributes([.modificationDate: now], ofItemAtPath: kept.path) }
            return kept
        }
        let temp = folder.appending(path: "chat-\(key)-\(UUID().uuidString).tmp")
        do {
            try files.copyItem(at: fresh, to: temp)
            if files.fileExists(atPath: kept.path) { _ = try files.replaceItemAt(kept, withItemAt: temp) }
            else { try files.moveItem(at: temp, to: kept) }
            return kept
        } catch {
            ErrorLog.attempt("chat.pdf.keep") { try files.removeItem(at: temp) }
            return fresh
        }
    }
}
