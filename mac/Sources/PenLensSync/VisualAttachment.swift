import Foundation

public struct VisualAttachment {
    public let entry: String
    public let interactive: Bool
    private let file: Data
    private let bundle: StoredZip?

    public static let extensions = ["png", "jpg", "jpeg", "gif", "webp", "avif", "heic", "heif", "svg", "html", "htm", "zip"]

    public init(file: Data, name: String) throws {
        let ext = (name as NSString).pathExtension.lowercased()
        guard Self.extensions.contains(ext) else { throw NoteEditError(.edt066) }
        guard file.count <= 36 << 20 else { throw NoteEditError(.edt067) }
        self.file = file
        if ext == "zip" {
            let zip = try StoredZip(file, webBundle: true)
            bundle = zip
            let pages = zip.entries.map(\.name).filter {
                !$0.split(separator: "/").contains(where: { $0.hasPrefix(".") || $0 == "__MACOSX" || $0 == "node_modules" }) &&
                    ["html", "htm"].contains(($0 as NSString).pathExtension.lowercased())
            }
            if let meta = zip.entry("penlens-artifact.json"),
               let fields = try JSONSerialization.jsonObject(with: zip.read(meta)) as? [String: Any],
               let path = fields["entry"] as? String, fields["type"] as? String == "web", zip.entry("content/" + path) != nil {
                entry = "content/" + path
            } else if let page = pages.filter({ ($0 as NSString).lastPathComponent.lowercased() == "index.html" })
                .sorted(by: { ($0.components(separatedBy: "/").count, $0) < ($1.components(separatedBy: "/").count, $1) }).first ?? (pages.count == 1 ? pages.first : nil) {
                entry = page
            } else { throw NoteEditError(.edt068) }
            interactive = true
        } else {
            entry = "index." + ext
            bundle = nil
            interactive = ["html", "htm", "svg"].contains(ext)
        }
    }

    public func resource(_ path: String) throws -> Data? {
        if let bundle { return try bundle.entry(path).map(bundle.read) }
        return path == entry ? file : nil
    }
}
