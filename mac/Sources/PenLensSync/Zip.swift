import Foundation
import Compression

public enum ZipError: Error, Equatable, CustomStringConvertible, CodedError {
    case damaged
    case compressed(String)
    case unsafeName(String)
    case tooLarge(String)
    case badChecksum(String)

    public var errorCode: ErrorCode {
        switch self {
        case .damaged: .zip001
        case .compressed: .zip002
        case .unsafeName: .zip003
        case .tooLarge: .zip004
        case .badChecksum: .zip005
        }
    }
    public var errorArguments: [String] {
        switch self {
        case .damaged: []
        case .compressed(let name), .unsafeName(let name), .tooLarge(let name), .badChecksum(let name): [name]
        }
    }
    public var description: String { errorText() }
}

public struct StoredZip: Sendable {
    public struct Entry: Sendable {
        public let name: String
        public let size: Int
        let offset: Int
        let crc: UInt32
        let deflatedSize: Int?
    }

    public static let maxEntries = 20_000

    public let data: Data
    public let entries: [Entry]

    public init(_ data: Data) throws {
        try self.init(data, webBundle: false)
    }

    init(_ data: Data, webBundle: Bool) throws {
        self.data = data
        let bytes = Bytes(data)
        guard bytes.count >= 22 else { throw ZipError.damaged }
        var eocd = -1
        var i = bytes.count - 22
        let floor = max(0, bytes.count - 22 - 65_535)
        while i >= floor {
            if bytes.u32(i) == 0x0605_4b50 { eocd = i; break }
            i -= 1
        }
        guard eocd >= 0 else { throw ZipError.damaged }
        let count = Int(bytes.u16(eocd + 10))
        let dirSize = Int(bytes.u32(eocd + 12))
        let dirOffset = Int(bytes.u32(eocd + 16))
        guard count <= Self.maxEntries, dirOffset + dirSize <= eocd else { throw ZipError.damaged }
        var list: [Entry] = []
        list.reserveCapacity(count)
        var p = dirOffset
        var expanded = 0
        for _ in 0..<count {
            guard p + 46 <= eocd, bytes.u32(p) == 0x0201_4b50 else { throw ZipError.damaged }
            let flags = bytes.u16(p + 8)
            let method = bytes.u16(p + 10)
            let crc = bytes.u32(p + 16)
            let packed = Int(bytes.u32(p + 20))
            let size = Int(bytes.u32(p + 24))
            let nameLength = Int(bytes.u16(p + 28))
            let extraLength = Int(bytes.u16(p + 30))
            let commentLength = Int(bytes.u16(p + 32))
            let local = Int(bytes.u32(p + 42))
            guard p + 46 + nameLength <= eocd else { throw ZipError.damaged }
            guard let name = String(data: bytes.slice(p + 46, nameLength), encoding: .utf8), flags & 1 == 0 else {
                throw ZipError.damaged
            }
            let folder = webBundle && name.hasSuffix("/")
            guard Self.isSafe(folder ? String(name.dropLast()) : name) else { throw ZipError.unsafeName(name) }
            guard method == 0 || (webBundle && method == 8) else { throw ZipError.compressed(name) }
            guard method != 0 || packed == size else { throw ZipError.damaged }
            guard local + 30 <= dirOffset, bytes.u32(local) == 0x0403_4b50 else { throw ZipError.damaged }
            let start = local + 30 + Int(bytes.u16(local + 26)) + Int(bytes.u16(local + 28))
            guard start + packed <= dirOffset else { throw ZipError.damaged }
            if webBundle {
                expanded += size
                guard count <= 514, size <= 16 << 20, expanded <= 32 << 20 else { throw ZipError.tooLarge(name) }
            }
            if !folder { list.append(Entry(name: name, size: size, offset: start, crc: crc, deflatedSize: method == 8 ? packed : nil)) }
            p += 46 + nameLength + extraLength + commentLength
        }
        guard Set(list.map { Data($0.name.utf8) }).count == list.count else { throw ZipError.damaged }
        entries = list
    }

    public func read(_ entry: Entry) throws -> Data {
        let offset = data.startIndex + entry.offset
        let body: Data
        if let packed = entry.deflatedSize, entry.size > 0 {
            var decoded = Data(count: entry.size)
            let count = decoded.withUnsafeMutableBytes { (destination: UnsafeMutableRawBufferPointer) in
                data.withUnsafeBytes { (source: UnsafeRawBufferPointer) in
                    compression_decode_buffer(destination.bindMemory(to: UInt8.self).baseAddress!, entry.size,
                                              source.bindMemory(to: UInt8.self).baseAddress! + entry.offset, packed, nil, COMPRESSION_ZLIB)
                }
            }
            guard count == entry.size else { throw ZipError.damaged }
            body = decoded
        } else { body = data.subdata(in: offset..<(offset + entry.size)) }
        guard CRC32.of(body) == entry.crc else { throw ZipError.badChecksum(entry.name) }
        return body
    }

    public func entry(_ name: String) -> Entry? { entries.first { $0.name == name } }

    static func isSafe(_ name: String) -> Bool {
        guard !name.isEmpty, name.utf8.count <= 512, !name.hasPrefix("/"), !name.hasSuffix("/") else { return false }
        for scalar in name.unicodeScalars {
            let v = scalar.value
            if v < 0x20 || (0x7F...0x9F).contains(v) || v == 0x5C { return false }
        }
        return !name.split(separator: "/", omittingEmptySubsequences: false).contains { $0.isEmpty || $0 == "." || $0 == ".." }
    }
}

struct Bytes {
    let data: Data
    let base: Int
    init(_ data: Data) { self.data = data; base = data.startIndex }
    var count: Int { data.count }
    func u8(_ i: Int) -> UInt8 { data[base + i] }
    func u16(_ i: Int) -> UInt16 { UInt16(u8(i)) | UInt16(u8(i + 1)) << 8 }
    func u32(_ i: Int) -> UInt32 { UInt32(u16(i)) | UInt32(u16(i + 2)) << 16 }
    func slice(_ i: Int, _ length: Int) -> Data { data.subdata(in: (base + i)..<(base + i + length)) }
}

enum CRC32 {
    static let table: [UInt32] = (0..<256).map { n -> UInt32 in
        var c = UInt32(n)
        for _ in 0..<8 { c = (c & 1) != 0 ? 0xEDB8_8320 ^ (c >> 1) : c >> 1 }
        return c
    }

    static func of(_ data: Data) -> UInt32 {
        var c: UInt32 = 0xFFFF_FFFF
        data.withUnsafeBytes { raw in
            for byte in raw.bindMemory(to: UInt8.self) { c = table[Int((c ^ UInt32(byte)) & 0xFF)] ^ (c >> 8) }
        }
        return c ^ 0xFFFF_FFFF
    }
}
