import Foundation
import CryptoKit

struct WireKey: Hashable, Sendable, Comparable {
    let text: String
    init(_ text: String) { self.text = text }
    static func == (a: Self, b: Self) -> Bool { a.text.utf8.elementsEqual(b.text.utf8) }
    func hash(into h: inout Hasher) { h.combine(Data(text.utf8)) }
    static func < (a: Self, b: Self) -> Bool { a.text.utf8.lexicographicallyPrecedes(b.text.utf8) }
}
indirect enum DeltaJSON: Sendable {
    case object([WireKey: DeltaJSON]), array([DeltaJSON]), string(String), number(String), bool(Bool), null
    var fields: [WireKey: DeltaJSON] { get throws { guard case .object(let o) = self else { throw DeltaFormat.bad }; return o } }
    var items: [DeltaJSON] { get throws { guard case .array(let a) = self else { throw DeltaFormat.bad }; return a } }
    var text: String { get throws { guard case .string(let s) = self else { throw DeltaFormat.bad }; return s } }
    var integer: Int64 { get throws { guard case .number(let s) = self, !s.contains("."), !s.contains("e"), !s.contains("E"), let n = Int64(s) else { throw DeltaFormat.bad }; return n } }
    subscript(_ key: String) -> DeltaJSON { get throws { guard let value = try fields[WireKey(key)] else { throw DeltaFormat.bad }; return value } }
    static func obj(_ pairs: [(String, DeltaJSON)]) -> DeltaJSON { .object(Dictionary(uniqueKeysWithValues: pairs.map { (WireKey($0.0), $0.1) })) }
    var bytes: Data {
        func quote(_ s: String) -> String { String(decoding: (try? JSONSerialization.data(withJSONObject: s, options: [.fragmentsAllowed, .withoutEscapingSlashes])) ?? Data(#""""#.utf8), as: UTF8.self) }
        func text(_ value: Self) -> String {
            switch value {
            case .object(let o): return "{" + o.keys.sorted().map { quote($0.text) + ":" + text(o[$0]!) }.joined(separator: ",") + "}"
            case .array(let a): return "[" + a.map(text).joined(separator: ",") + "]"
            case .string(let s): return quote(s)
            case .number(let n): return n
            case .bool(let b): return b ? "true" : "false"
            case .null: return "null"
            }
        }
        return Data(text(self).utf8)
    }
    static func parse(_ data: Data, limit: Int64) throws -> Self {
        guard data.count <= limit, String(data: data, encoding: .utf8) != nil else { throw DeltaFormat.bad }
        var p = Parser(bytes: Array(data)); let value = try p.value(0); p.space()
        guard p.at == p.bytes.count else { throw DeltaFormat.bad }; return value
    }
    private struct Parser {
        let bytes: [UInt8]; var at = 0
        mutating func space() { while at < bytes.count && [9,10,13,32].contains(bytes[at]) { at += 1 } }
        mutating func take(_ c: UInt8) -> Bool { space(); guard at < bytes.count, bytes[at] == c else { return false }; at += 1; return true }
        mutating func string() throws -> String {
            space(); let start = at; guard take(34) else { throw DeltaFormat.bad }
            var escaped = false
            while at < bytes.count {
                let c = bytes[at]; at += 1
                if c == 34 && !escaped {
                    guard let s = try JSONSerialization.jsonObject(with: Data(bytes[start..<at]), options: [.fragmentsAllowed]) as? String else { throw DeltaFormat.bad }
                    return s
                }
                if c < 32 { throw DeltaFormat.bad }
                if escaped { escaped = false } else { escaped = c == 92 }
            }
            throw DeltaFormat.bad
        }
        mutating func value(_ depth: Int) throws -> DeltaJSON {
            guard depth <= 64 else { throw DeltaFormat.bad }; space(); guard at < bytes.count else { throw DeltaFormat.bad }
            if take(123) {
                var o: [WireKey: DeltaJSON] = [:]
                if take(125) { return .object(o) }
                repeat { let key = WireKey(try string()); guard o[key] == nil, take(58) else { throw DeltaFormat.bad }; o[key] = try value(depth + 1) } while take(44)
                guard take(125) else { throw DeltaFormat.bad }; return .object(o)
            }
            if take(91) {
                var a: [DeltaJSON] = []; if take(93) { return .array(a) }
                repeat { a.append(try value(depth + 1)) } while take(44)
                guard take(93) else { throw DeltaFormat.bad }; return .array(a)
            }
            if bytes[at] == 34 { return .string(try string()) }
            let start = at
            while at < bytes.count && ![44,93,125,9,10,13,32].contains(bytes[at]) { at += 1 }
            let s = String(decoding: bytes[start..<at], as: UTF8.self)
            switch s { case "true": return .bool(true); case "false": return .bool(false); case "null": return .null; default: break }
            guard s.range(of: #"^-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?$"#, options: .regularExpression) != nil else { throw DeltaFormat.bad }
            return .number(s)
        }
    }
}
typealias DeltaClock = [String: Int64]
enum DeltaFormat {
    static let bad = BackupFormatError.damaged(.bak019)
    static let formatName = "penlens-format-v2.json"
    static let maxCounter: Int64 = 9_007_199_254_740_991
    static let maxManifest: Int64 = 8 << 20
    struct Ref: Sendable, Equatable {
        var name: String; let sha256: String; let size: Int64
        var fields: [WireKey: DeltaJSON] { [WireKey("name"): .string(name), WireKey("sha256"): .string(sha256), WireKey("size"): .number(String(size))] }
        var json: DeltaJSON { .object(fields) }
    }
    struct FileRef: Sendable { let path: WireKey; var ref: Ref }
    struct Slot: Sendable { let slot: Int; let birth: String; var v: DeltaClock }
    struct Manifest: Sendable {
        var id: String; var clock: DeltaClock; var files: [FileRef]; var slots: [Slot]; var revisions: [WireKey: DeltaClock]
        var originalHash: String = ""
        var byPath: [WireKey: Ref] { Dictionary(uniqueKeysWithValues: files.map { ($0.path, $0.ref) }) }
        var bytes: Data {
            DeltaJSON.obj([("version", .number("2")), ("id", .string(id)), ("clock", clockJSON(clock)),
                ("files", .array(files.sorted { $0.path < $1.path }.map { file in
                    var fields = file.ref.fields; fields[WireKey("path")] = .string(file.path.text); return .object(fields)
                })), ("slots", .array(slots.map { .obj([("slot", .number(String($0.slot))), ("birth", .string($0.birth)), ("v", clockJSON($0.v))]) })),
                ("revisions", .object(revisions.mapValues(clockJSON)))]).bytes
        }
    }
    struct Row: Sendable { let id: String; let host: String; let seq: Int64; let clock: DeltaClock; let deleted: Bool; let manifest: Ref?
        var recoveredInto: String? = nil
        var name: String { "penlens-row-v2-\(hash(Data((id + "\0" + host).utf8)))-\(seq).json" }
        var bytes: Data {
            var fields: [(String, DeltaJSON)] = [("version", .number("2")), ("id", .string(id)), ("host", .string(host)),
                ("seq", .number(String(seq))), ("clock", clockJSON(clock)), ("deleted", .bool(deleted))]
            if let manifest { fields.append(("manifest", manifest.json)) }
            if let recoveredInto { fields.append(("recoveredInto", .string(recoveredInto))) }
            return DeltaJSON.obj(fields).bytes
        }
    }
    struct Format: Sendable { let owner: String; let legacyCatalog: Ref?; let legacyDeletions: Ref? }
    static func hash(_ data: Data) -> String { SHA256.hash(data: data).hex }
    static func hash(_ url: URL) throws -> String {
        let file = try FileHandle(forReadingFrom: url); defer { try? file.close() }; var h = SHA256()
        while let data = try file.read(upToCount: 65536), !data.isEmpty { try Task.checkCancellation(); h.update(data: data) }
        return h.finalize().hex
    }
    static func clockJSON(_ c: DeltaClock) -> DeltaJSON { .obj(c.map { ($0.key, .number(String($0.value))) }) }
    static func clock(_ json: DeltaJSON) throws -> DeltaClock {
        let fields = try json.fields; guard (1...16).contains(fields.count) else { throw bad }
        var out: DeltaClock = [:]
        for (host, n) in fields { let value = try n.integer; guard Catalog.isDevice(host.text), (1...maxCounter).contains(value) else { throw bad }; out[host.text] = value }
        return out
    }
    static func join(_ clocks: [DeltaClock]) throws -> DeltaClock {
        var result: DeltaClock = [:]; for c in clocks { for (h,n) in c { result[h] = max(result[h] ?? 0, n) } }
        guard result.count <= 16 else { throw bad }; return result
    }
    static func covers(_ a: DeltaClock, _ b: DeltaClock) -> Bool { b.allSatisfy { (a[$0.key] ?? 0) >= $0.value } }
    static func before(_ a: DeltaClock, _ b: DeltaClock) -> Bool { a != b && covers(b,a) }
    static func ref(_ j: DeltaJSON, manifest: Bool = false) throws -> Ref {
        let name = try j["name"].text, hash = try j["sha256"].text, size = try j["size"].integer
        let pattern = manifest ? #"^penlens-manifest-v2-g([1-9][0-9]*)-([a-f0-9]{64})\.json$"# : #"^penlens-chunk-v2-g([1-9][0-9]*)-([a-f0-9]{64})\.bin$"#
        let regex = try NSRegularExpression(pattern: pattern); let ns = name as NSString
        guard let m = regex.firstMatch(in: name, range: NSRange(location: 0, length: ns.length)), let g = Int64(ns.substring(with: m.range(at: 1))),
              (1...Int64(Int32.max)).contains(g), ns.substring(with: m.range(at: 2)) == hash, size >= 0, size <= (manifest ? maxManifest : 1 << 30) else { throw bad }
        return Ref(name: name, sha256: hash, size: size)
    }
    static func format(_ data: Data) throws -> Format {
        let j = try DeltaJSON.parse(data, limit: 65536)
        guard try j["version"].integer == 2, try j["minReader"].integer == 2, try j["catalog"].text == "immutable-rows" else { throw BackupFormatError.unsupportedCatalog }
        let owner = try j["owner"].text; guard Catalog.isDevice(owner) else { throw bad }
        if case .null = try j["legacy"] { return Format(owner: owner, legacyCatalog: nil, legacyDeletions: nil) }
        let legacy = try j["legacy"]; let catalog = try ref(legacy["catalog"])
        let deletions: Ref?; if case .null = try legacy["deletions"] { deletions = nil } else { deletions = try ref(legacy["deletions"]) }
        guard try legacy["retainHistoryUntil"].integer > 0 else { throw bad }
        return Format(owner: owner, legacyCatalog: catalog, legacyDeletions: deletions)
    }
    static func row(_ data: Data) throws -> Row {
        let j = try DeltaJSON.parse(data, limit: 4096)
        guard try j["version"].integer == 2 else { throw BackupFormatError.unsupportedCatalog }
        let id = try j["id"].text, host = try j["host"].text, seq = try j["seq"].integer, c = try clock(j["clock"])
        guard Catalog.isNoteId(id), Catalog.isDevice(host), (1...maxCounter).contains(seq), c[host] == seq, case .bool(let deleted) = try j["deleted"] else { throw bad }
        if try deleted && j.fields[WireKey("manifest")] != nil { throw bad }
        let parent = try j.fields[WireKey("recoveredInto")]?.text
        if let parent, !deleted || !Catalog.isNoteId(parent) || parent == id { throw bad }
        return Row(id: id, host: host, seq: seq, clock: c, deleted: deleted, manifest: deleted ? nil : try ref(j["manifest"], manifest: true), recoveredInto: parent)
    }
    static func manifest(_ data: Data) throws -> Manifest {
        let j = try DeltaJSON.parse(data, limit: maxManifest)
        guard try j["version"].integer == 2 else { throw BackupFormatError.unsupportedCatalog }
        let id = try j["id"].text, c = try clock(j["clock"]); guard Catalog.isNoteId(id) else { throw bad }
        let values = try j["files"].items; guard (1...8000).contains(values.count) else { throw bad }
        let files = try values.map { v -> FileRef in
            let path = WireKey(try v["path"].text), r = try ref(v)
            guard safePath(path.text), path.text != "notebook.json" || r.size <= 65536, !path.text.hasPrefix("ink/") || r.size <= 16 << 20 else { throw bad }
            return FileRef(path: path, ref: r)
        }
        let paths = files.map(\.path)
        guard Set(paths).count == files.count, paths == paths.sorted(), paths.contains(WireKey("notebook.json")), files.reduce(Int64(0), { $0 + $1.ref.size }) <= 2 << 30 else { throw bad }
        let slots = try j["slots"].items.map { v -> Slot in
            let n = try v["slot"].integer, birth = try v["birth"].text, version = try clock(v["v"])
            guard (0...4999).contains(n), birth.isLowerHex(count: 64), covers(c, version) else { throw bad }
            return Slot(slot: Int(n), birth: birth, v: version)
        }.sorted { $0.slot < $1.slot }
        guard (1...5000).contains(slots.count), slots.map(\.slot) == Array(slots.indices),
              files.filter({ $0.path.text.hasPrefix("ink/") }).allSatisfy({ (Int($0.path.text.dropFirst(4).dropLast(5)) ?? .max) < slots.count }) else { throw bad }
        let revisions = try j["revisions"].fields.mapValues(clock)
        guard revisions.count <= 16000, ["meta/name","meta/folder","layout","paper"].allSatisfy({ revisions[WireKey($0)] != nil }) else { throw bad }
        for (key, v) in revisions {
            let k = key.text
            guard covers(c,v), ["meta/name","meta/folder","layout","paper"].contains(k) ||
                (k.hasPrefix("recording/") && NoteLibrary.isRecording(String(k.dropFirst(10)))) || (k.hasPrefix("file/") && safePath(String(k.dropFirst(5)))) else { throw bad }
        }
        return Manifest(id: id, clock: c, files: files, slots: slots, revisions: revisions, originalHash: hash(data))
    }
    static func safePath(_ p: String) -> Bool {
        p == "notebook.json" || p == "source.pdf" || NoteLibrary.isInkPath(p) ||
            (p.hasPrefix("audio/") && NoteLibrary.isRecording(String(p.dropFirst(6)))) || (p.hasPrefix("attach/") && NoteLibrary.isAttachmentName(String(p.dropFirst(7))))
    }
    static func birth(_ id: String, _ slot: Int) -> String { hash(Data("penlens slot v2:\(id):\(slot)".utf8)) }
    static func conflictID(_ sha: String) -> String {
        var b = Array(Insecure.MD5.hash(data: Data("penlens-conflict-v1:\(sha)".utf8))); b[6] = (b[6] & 15) | 48; b[8] = (b[8] & 63) | 128
        let h = b.hex; return [String(h.prefix(8)), String(h.dropFirst(8).prefix(4)), String(h.dropFirst(12).prefix(4)), String(h.dropFirst(16).prefix(4)), String(h.dropFirst(20))].joined(separator: "-")
    }
}
