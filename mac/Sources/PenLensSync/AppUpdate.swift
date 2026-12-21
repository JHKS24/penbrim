import Foundation
import Security

struct UpdateBundleInfo: Sendable {
    let version: String
    let build: Int64
    let personal: Bool
    init(_ url: URL) throws {
        let path = url.appending(path: "Contents/Info.plist")
        guard url.pathExtension == "app", let input = try? FileHandle(forReadingFrom: path) else {
            throw AppUpdateError(.upd001)
        }
        defer { try? input.close() }
        guard let plist = try? input.read(upToCount: 1024 * 1024 + 1), plist.count <= 1024 * 1024,
              let row = try? PropertyListSerialization.propertyList(from: plist, format: nil) as? [String: Any],
              row["CFBundleIdentifier"] as? String == UpdateLimits.bundleID,
              let text = row["CFBundleVersion"] as? String, text.range(of: "^[0-9]{1,18}$", options: .regularExpression) != nil,
              let build = Int64(text), build > 0 else { throw AppUpdateError(.upd001) }
        self.build = build
        personal = row["PenbrimPersonal"] as? Bool == true
        version = try UpdateLimits.version(row["CFBundleShortVersionString"])
    }
    func requireNewer(than installed: UpdateBundleInfo, entry: MacUpdateEntry) throws {
        guard build > installed.build else { throw AppUpdateError(.upd002) }
        guard personal == installed.personal, build == entry.build, version == entry.version else { throw AppUpdateError(.upd003) }
    }
}

enum UpdateSignature {
    static let flags = SecCSFlags(rawValue: kSecCSStrictValidate | kSecCSCheckAllArchitectures | kSecCSCheckNestedCode)
    private static let adHocFlag: UInt32 = 0x0002
    static func code(at bundle: URL) throws -> SecStaticCode {
        var code: SecStaticCode?
        guard SecStaticCodeCreateWithPath(bundle as CFURL, [], &code) == errSecSuccess, let code else {
            throw AppUpdateError(.upd004)
        }
        return code
    }
    static func requirement(of code: SecStaticCode) throws -> SecRequirement {
        var requirement: SecRequirement?
        guard SecCodeCopyDesignatedRequirement(code, [], &requirement) == errSecSuccess, let requirement else {
            throw AppUpdateError(.upd005)
        }
        return requirement
    }
    static func requireTrustedRunning(_ code: SecStaticCode) throws {
        var information: CFDictionary?
        guard SecCodeCopySigningInformation(code, SecCSFlags(rawValue: kSecCSSigningInformation), &information) == errSecSuccess,
              let info = information as? [String: Any], let flags = info[kSecCodeInfoFlags as String] as? NSNumber,
              flags.uint32Value & adHocFlag == 0,
              let certificates = info[kSecCodeInfoCertificates as String] as? [SecCertificate], !certificates.isEmpty else {
            throw AppUpdateError(.upd006)
        }
        guard SecStaticCodeCheckValidity(code, Self.flags, nil) == errSecSuccess else {
            throw AppUpdateError(.upd007)
        }
    }
    static func validate(_ bundle: URL, against requirement: SecRequirement) throws {
        guard SecStaticCodeCheckValidity(try code(at: bundle), flags, requirement) == errSecSuccess else {
            throw AppUpdateError(.upd008)
        }
    }
}

struct AppUpdateVerifier: @unchecked Sendable {
    let running: URL
    let installed: UpdateBundleInfo
    let requirement: SecRequirement
    init(running: URL) throws {
        self.running = running
        installed = try UpdateBundleInfo(running)
        let code: SecStaticCode
        var live: SecCode?
        if running.standardizedFileURL == Bundle.main.bundleURL.standardizedFileURL {
            var onDisk: SecStaticCode?
            guard SecCodeCopySelf([], &live) == errSecSuccess, let live,
                  SecCodeCopyStaticCode(live, [], &onDisk) == errSecSuccess, let onDisk else {
                throw AppUpdateError(.upd009)
            }
            code = onDisk
        } else {
            code = try UpdateSignature.code(at: running)
        }
        try UpdateSignature.requireTrustedRunning(code)
        requirement = try UpdateSignature.requirement(of: code)
        if let live, SecCodeCheckValidity(live, [], requirement) != errSecSuccess {
            throw AppUpdateError(.upd010)
        }
    }
    func validate(_ bundle: URL, entry: MacUpdateEntry) throws {
        try UpdateBundleInfo(bundle).requireNewer(than: installed, entry: entry)
        try UpdateSignature.validate(bundle, against: requirement)
    }
    func requireWritableLocation() throws {
        guard try UpdateBundleInfo(running).build == installed.build else {
            throw AppUpdateError(.upd011)
        }
        try UpdateSignature.validate(running, against: requirement)
        let parent = running.deletingLastPathComponent()
        guard running.standardizedFileURL == running.resolvingSymlinksInPath().standardizedFileURL,
              FileManager.default.isWritableFile(atPath: parent.path), FileManager.default.isWritableFile(atPath: running.path) else {
            throw AppUpdateError(.upd012)
        }
    }
}

enum AppUpdateArchive {
    static let bundleNames: Set<String> = ["Penbrim.app", "Lectern.app", "PenLens.app"]

    @discardableResult static func preflight(_ zip: URL) throws -> String {
        let data = try Data(contentsOf: zip, options: .mappedIfSafe)
        guard data.count <= UpdateLimits.mac, data.count >= 22 else { throw UpdateLimits.bad() }
        func u16(_ p: Int) -> Int { Int(data[p]) | Int(data[p + 1]) << 8 }
        func u32(_ p: Int) -> Int { u16(p) | u16(p + 2) << 16 }
        let end = stride(from: data.count - 22, through: max(0, data.count - 65_557), by: -1)
            .first { u32($0) == 0x06054b50 && $0 + 22 + u16($0 + 20) == data.count }
        guard let end, u16(end + 4) == 0, u16(end + 6) == 0, u16(end + 8) == u16(end + 10),
              u16(end + 10) <= 30_000, u32(end + 16) + u32(end + 12) == end else { throw UpdateLimits.bad() }
        var at = u32(end + 16), total: Int64 = 0
        var paths = Set<String>(), tops = Set<String>()
        for _ in 0..<u16(end + 10) {
            guard at + 46 <= end, u32(at) == 0x02014b50 else { throw UpdateLimits.bad() }
            let length = u16(at + 28), next = at + 46 + length + u16(at + 30) + u16(at + 32)
            guard next <= end, let name = String(data: data[(at + 46)..<(at + 46 + length)], encoding: .utf8),
                  name.utf8.count <= 1024, !name.contains("\\"), !name.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) else { throw UpdateLimits.bad() }
            let parts = name.split(separator: "/", omittingEmptySubsequences: false)
            guard let top = parts.first.map(String.init), bundleNames.contains(top) || top == "__MACOSX", !parts.contains(".."), !parts.contains("."),
                  !parts.dropLast().contains(""), paths.insert(name.lowercased()).inserted,
                  u16(at + 8) & 1 == 0, u16(at + 10) == 0 || u16(at + 10) == 8,
                  [0, 0x8000, 0x4000].contains((u32(at + 38) >> 16) & 0xf000) else {
                throw AppUpdateError(.upd013)
            }
            if top != "__MACOSX" { tops.insert(top) }
            total += Int64(u32(at + 24))
            guard total <= 1024 * 1024 * 1024 else { throw AppUpdateError(.upd014) }
            let local = u32(at + 42)
            guard local + 30 <= u32(end + 16), u32(local) == 0x04034b50,
                  u16(local + 26) == length, local + 30 + length + u16(local + 28) + u32(at + 20) <= u32(end + 16),
                  data[(local + 30)..<(local + 30 + length)] == data[(at + 46)..<(at + 46 + length)] else { throw UpdateLimits.bad() }
            at = next
        }
        guard at == end else { throw UpdateLimits.bad() }
        guard tops.count == 1, let top = tops.first else { throw AppUpdateError(.upd015) }
        return top
    }

    static func extract(_ zip: URL, into folder: URL) throws -> URL {
        let name = try preflight(zip)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/bin/ditto")
        process.arguments = ["-x", "-k", zip.path, folder.path]
        process.standardOutput = FileHandle.nullDevice; process.standardError = FileHandle.nullDevice
        try process.run(); process.waitUntilExit()
        guard process.terminationStatus == 0 else { throw AppUpdateError(.upd016) }
        let bundle = folder.appending(path: name)
        _ = try UpdateBundleInfo(bundle)
        return bundle
    }
}

enum AppUpdateInstaller {
    static func prepare(zip: URL, directory: URL, entry: MacUpdateEntry, verifier: AppUpdateVerifier) throws -> URL {
        try UpdateDigest.verify(zip, size: entry.size, sha256: entry.sha256)
        let bundle = try AppUpdateArchive.extract(zip, into: directory.appending(path: "Expanded"))
        try verifier.validate(bundle, entry: entry)
        return bundle
    }

    static let bundleName = "Penbrim.app"

    static let waiterPolls = 150

    static func waiterArguments(pid: pid_t, running: String, renamed: String,
                                opener: String = "/usr/bin/open", polls: Int = waiterPolls) -> [String] {
        let script = """
            IFS= read -r proceed || exit 0
            case "$proceed" in go) app="$2" ;; moved) app="$3" ;; *) exit 0 ;; esac
            n=0
            while kill -0 "$1" 2>/dev/null; do
              n=$((n + 1)); [ "$n" -gt "$5" ] && exit 0
              /bin/sleep 0.2
            done
            "$4" "$app"
            """
        return ["-c", script, "penlens-update", String(pid), running, renamed, opener, String(polls)]
    }

    static func replace(bundle: URL, entry: MacUpdateEntry, verifier: AppUpdateVerifier) throws {
        try verifier.requireWritableLocation()
        try verifier.validate(bundle, entry: entry)
        let fm = FileManager.default, parent = verifier.running.deletingLastPathComponent()
        let stage = parent.appending(path: ".PenLens-update-\(UUID().uuidString)")
        try fm.createDirectory(at: stage, withIntermediateDirectories: false)
        defer { try? fm.removeItem(at: stage) }
        let replacement = stage.appending(path: verifier.running.lastPathComponent)
        try fm.copyItem(at: bundle, to: replacement)
        try verifier.validate(replacement, entry: entry)
        let renamed = parent.appending(path: bundleName)
        let signal = Pipe(), waiter = Process()
        waiter.executableURL = URL(fileURLWithPath: "/bin/sh")
        waiter.arguments = waiterArguments(pid: getpid(), running: verifier.running.path, renamed: renamed.path)
        waiter.standardInput = signal; waiter.standardOutput = FileHandle.nullDevice; waiter.standardError = FileHandle.nullDevice
        try waiter.run()
        defer { try? signal.fileHandleForWriting.close() }
        if verifier.running.lastPathComponent != bundleName,
           move(replacement, to: renamed, entry: entry, verifier: verifier) {
            try signal.fileHandleForWriting.write(contentsOf: Data("moved\n".utf8))
            return
        }
        if !fm.fileExists(atPath: replacement.path) {
            try fm.copyItem(at: bundle, to: replacement)
            try verifier.validate(replacement, entry: entry)
        }
        _ = try fm.replaceItemAt(verifier.running, withItemAt: replacement, backupItemName: nil, options: [.usingNewMetadataOnly])
        try signal.fileHandleForWriting.write(contentsOf: Data("go\n".utf8))
    }

    private static func move(_ replacement: URL, to renamed: URL, entry: MacUpdateEntry, verifier: AppUpdateVerifier) -> Bool {
        let fm = FileManager.default
        guard (try? fm.attributesOfItem(atPath: renamed.path)) == nil else { return false }
        guard ErrorLog.attempt("update.install", { try fm.moveItem(at: replacement, to: renamed) }) else { return false }
        do {
            try verifier.validate(renamed, entry: entry)
            try fm.trashItem(at: verifier.running, resultingItemURL: nil)
            return true
        } catch {
            if !ErrorLog.attempt("update.install", { try fm.moveItem(at: renamed, to: replacement) }) { ErrorLog.attempt("update.install") { try fm.removeItem(at: renamed) } }
            return false
        }
    }
}
