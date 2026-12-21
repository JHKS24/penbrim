import CryptoKit
import Foundation

struct MacRelease: Sendable, Equatable {
    let entry: MacUpdateEntry
    let asset: Int64
}

protocol MacReleaseSource: Sendable {
    func latest() async throws -> MacRelease?
    func download(_ release: MacRelease, to file: URL, progress: @escaping @Sendable (Double) -> Void) async throws
}

struct MacGitHubReleases: MacReleaseSource {
    static let publicRepo = "JHKS24/penbrim"
    static let legacyRepo = "JHKS24/penlens-site"
    static let lecternRepo = "JHKS24/lectern"
    static let manifestName = "penbrim-update.json"
    let http: UpdateHTTP
    let repo: String
    init(repository saved: String? = nil, session: URLSession = UpdateHTTP.publicSession) {
        repo = Self.effective(saved); http = UpdateHTTP(session: session)
    }

    static func effective(_ saved: String?) -> String {
        let value = (saved ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty, value.caseInsensitiveCompare(legacyRepo) != .orderedSame, value.caseInsensitiveCompare(lecternRepo) != .orderedSame,
              value.range(of: "^[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?/[A-Za-z0-9._-]{1,100}$", options: .regularExpression) != nil,
              !["", ".", ".."].contains(value.split(separator: "/", omittingEmptySubsequences: false).last.map(String.init) ?? "")
        else { return publicRepo }
        return value
    }

    func latest() async throws -> MacRelease? {
        let endpoint = URL(string: "https://api.github.com/repos/\(repo)/releases/latest")!
        let data: Data
        do { data = try await http.read(endpoint, limit: 768 * 1024, redirects: false, json: true) }
        catch UpdateHTTP.Failure.status(404) { return nil }
        let root = try UpdateLimits.json(data, limit: 768 * 1024)
        guard let draft = root["draft"] as? NSNumber, CFGetTypeID(draft) == CFBooleanGetTypeID(), !draft.boolValue,
              let pre = root["prerelease"] as? NSNumber, CFGetTypeID(pre) == CFBooleanGetTypeID(), !pre.boolValue else { return nil }
        guard let assets = root["assets"] as? [[String: Any]], assets.count <= 200 else { throw UpdateLimits.bad() }
        func asset(_ name: String) throws -> Int64 {
            let rows = assets.filter { $0["name"] as? String == name && $0["state"] as? String == "uploaded" }
            guard rows.count == 1 else { throw UpdateLimits.bad() }
            return try UpdateLimits.integer(rows[0]["id"])
        }
        let manifest = try asset(Self.manifestName)
        let body = try await http.read(assetURL(manifest), limit: UpdateLimits.manifest, redirects: true)
        guard try UpdateLimits.json(body)["channel"] as? String != "personal" else { throw UpdateLimits.bad() }
        guard let entry = try MacUpdateEntry.parse(body) else { return nil }
        return MacRelease(entry: entry, asset: try asset(MacUpdateEntry.file))
    }

    func download(_ release: MacRelease, to file: URL, progress: @escaping @Sendable (Double) -> Void) async throws {
        try await http.download(assetURL(release.asset), to: file, size: release.entry.size,
                                sha256: release.entry.sha256, progress: progress)
    }
    private func assetURL(_ id: Int64) -> URL {
        URL(string: "https://api.github.com/repos/\(repo)/releases/assets/\(id)")!
    }
}

struct UpdateHTTP: Sendable {
    enum Failure: Error { case status(Int) }
    let session: URLSession
    static let publicSession: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.urlCredentialStorage = nil; config.httpCookieStorage = nil; config.httpShouldSetCookies = false
        return URLSession(configuration: config)
    }()
    static let cdn: Set<String> = ["release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com"]

    static func allowed(_ url: URL, api: Bool) -> Bool {
        guard let c = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return false }
        return c.scheme == "https" && c.user == nil && c.password == nil && c.fragment == nil &&
            (c.port == nil || c.port == 443) && (cdn.contains(c.host ?? "") || (api && c.host == "api.github.com"))
    }

    func read(_ url: URL, limit: Int64, redirects: Bool, json: Bool = false) async throws -> Data {
        var result = Data()
        try await transfer(url, limit: limit, redirects: redirects, json: json) { result.append($0) }
        return result
    }

    func download(_ url: URL, to file: URL, size: Int64, sha256: String,
                  progress: @escaping @Sendable (Double) -> Void) async throws {
        guard size > 0, size <= UpdateLimits.mac else { throw UpdateLimits.bad() }
        guard FileManager.default.createFile(atPath: file.path, contents: nil) else { throw AppUpdateError(.upd017) }
        do {
            let output = try FileHandle(forWritingTo: file); defer { try? output.close() }
            var hash = SHA256(), count: Int64 = 0
            try await transfer(url, limit: size, redirects: true) { chunk in
                hash.update(data: chunk); count += Int64(chunk.count)
                try output.write(contentsOf: chunk)
                progress(Double(count) / Double(size))
            }
            guard count == size, hash.finalize().map({ String(format: "%02x", $0) }).joined() == sha256 else {
                throw AppUpdateError(.upd018)
            }
        } catch {
            ErrorLog.attempt("update.download") { try FileManager.default.removeItem(at: file) }
            throw error
        }
    }

    private func transfer(_ url: URL, limit: Int64, redirects: Bool, json: Bool = false, consume: (Data) throws -> Void) async throws {
        guard Self.allowed(url, api: true), url.host == "api.github.com" else { throw UpdateLimits.bad() }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 60)
        request.setValue(json ? "application/vnd.github+json" : "application/octet-stream", forHTTPHeaderField: "Accept")
        request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        request.setValue("Penbrim-Mac-Updater", forHTTPHeaderField: "User-Agent")
        request.setValue("2022-11-28", forHTTPHeaderField: "X-GitHub-Api-Version")
        let (bytes, response) = try await session.bytes(for: request, delegate: UpdateRedirects(enabled: redirects))
        defer { bytes.task.cancel() }
        guard let http = response as? HTTPURLResponse else { throw UpdateLimits.bad() }
        guard http.statusCode == 200 else { throw Failure.status(http.statusCode) }
        guard response.expectedContentLength <= limit else { throw AppUpdateError(.upd019) }
        var chunk = Data(); chunk.reserveCapacity(64 * 1024)
        var total: Int64 = 0
        for try await byte in bytes {
            try Task.checkCancellation()
            total += 1
            guard total <= limit else { throw AppUpdateError(.upd019) }
            chunk.append(byte)
            if chunk.count == 64 * 1024 { try consume(chunk); chunk.removeAll(keepingCapacity: true) }
        }
        if !chunk.isEmpty { try consume(chunk) }
    }
}

final class UpdateRedirects: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    private let enabled: Bool
    private let lock = NSLock()
    private var count = 0
    init(enabled: Bool) { self.enabled = enabled }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        let accept = lock.withLock { count += 1; return enabled && count <= 3 }
        guard accept, let url = request.url, url.absoluteString.utf8.count <= 8192,
              UpdateHTTP.allowed(url, api: false) else { completionHandler(nil); return }
        var clean = request
        clean.setValue(nil, forHTTPHeaderField: "Authorization")
        completionHandler(clean)
    }
}
