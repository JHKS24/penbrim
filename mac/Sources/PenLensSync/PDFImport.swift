import Foundation

public enum PDFImport {
    public static func isFolder(_ url: URL) -> Bool {
        (try? url.resourceValues(forKeys: [.isDirectoryKey]))?.isDirectory == true
    }

    public static func files(in urls: [URL]) -> [URL] {
        func isPDF(_ url: URL) -> Bool { url.pathExtension.lowercased() == "pdf" }
        var out: [URL] = []
        var seen = Set<String>()
        func add(_ url: URL) { if seen.insert(url.standardizedFileURL.path).inserted { out.append(url) } }
        for url in urls {
            guard isFolder(url) else { if isPDF(url) { add(url) }; continue }
            let base = url.standardizedFileURL.path
            let found = (FileManager.default.enumerator(at: url, includingPropertiesForKeys: [.isRegularFileKey],
                                                        options: [.skipsHiddenFiles, .skipsPackageDescendants])?
                .compactMap { $0 as? URL } ?? [])
                .filter { isPDF($0) && !isFolder($0) }
            func relative(_ u: URL) -> String { String(u.standardizedFileURL.path.dropFirst(base.count)) }
            found.sorted { relative($0).localizedStandardCompare(relative($1)) == .orderedAscending }.forEach(add)
        }
        return out
    }
}
