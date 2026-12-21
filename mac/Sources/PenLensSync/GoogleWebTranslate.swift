import Foundation

public enum GoogleWebTranslate {
    private static let network = ErrorCode.wrd004
    private static let busy = ErrorCode.wrd005
    private static let invalid = ErrorCode.wrd006
    private struct Failure: LocalizedError, CodedError {
        let errorCode: ErrorCode
        init(_ code: ErrorCode) { errorCode = code }
        var errorDescription: String? { errorText() }
    }
    typealias Transport = (URLRequest) async throws -> (Data, HTTPURLResponse)
    private static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false; config.httpCookieStorage = nil
        config.urlCache = nil; config.timeoutIntervalForRequest = 8; config.timeoutIntervalForResource = 8
        return URLSession(configuration: config)
    }()
    private static func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        if AIEnvironment.current.refuses(request.url) { throw Failure(network) }
        let (data, response) = try await session.data(for: request)
        guard let response = response as? HTTPURLResponse else { throw Failure(network) }
        return (data, response)
    }

    public static func code(_ language: String?) -> String {
        let value = (language ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        switch value.lowercased() {
        case "", "auto", "automatic", "자동", "자동 감지": return "auto"
        case "korean", "한국어": return "ko"
        case "english", "영어": return "en"
        case "japanese", "일본어", "日本語": return "ja"
        case "simplified chinese", "chinese", "chinese (simplified)", "중국어", "중국어 간체", "简体中文", "zh-hans": return "zh-CN"
        case "spanish", "스페인어": return "es"
        case "french", "프랑스어": return "fr"
        case "german", "독일어": return "de"
        default: return value
        }
    }
    private static func encoded(_ text: String) -> String {
        text.addingPercentEncoding(withAllowedCharacters: CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"))!
    }
    static func request(_ text: String, source: String?, target: String) -> URLRequest {
        let src = encoded(code(source)), dst = encoded(code(target))
        let url = URL(string: "https://translate.googleapis.com/translate_a/single?client=gtx&sl=\(src)&tl=\(dst)&hl=\(dst)&dt=t&dt=bd&dt=rm&dj=1&q=\(encoded(text))")!
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 8)
        request.httpShouldHandleCookies = false
        request.setValue("Mozilla/5.0", forHTTPHeaderField: "User-Agent")
        return request
    }
    public static func lookup(text: String, source: String?, target: String) async throws -> WordLookup.Lookup {
        try await lookup(text: text, source: source, target: target, transport: send)
    }
    static func lookup(text: String, source: String?, target: String, transport: Transport) async throws -> WordLookup.Lookup {
        let data: Data, response: HTTPURLResponse
        do { (data, response) = try await transport(request(text, source: source, target: target)) }
        catch is CancellationError { throw CancellationError() }
        catch { throw Failure(network) }
        if response.statusCode == 429 || response.statusCode == 503 { throw Failure(busy) }
        guard (200...299).contains(response.statusCode) else { throw Failure(network) }
        return try parse(data)
    }
    public static func translate(_ texts: [String], source: String?, target: String) async throws -> [String] {
        try await translate(texts, source: source, target: target, transport: send)
    }
    static func translate(_ texts: [String], source: String?, target: String, transport: Transport) async throws -> [String] {
        var output: [String] = []
        for text in texts {
            var result = ""
            for part in parts(text) {
                if part.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { result += part }
                else {
                    let leading = String(part.prefix(while: { $0.isWhitespace }))
                    let trailing = String(part.reversed().prefix(while: { $0.isWhitespace }).reversed())
                    let core = part.trimmingCharacters(in: .whitespacesAndNewlines)
                    result += leading + (try await lookup(text: core, source: source, target: target, transport: transport).translation) + trailing
                }
            }
            output.append(result)
        }
        return output
    }
    static func parse(_ data: Data) throws -> WordLookup.Lookup {
        do {
            guard let root = try JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let sentences = root["sentences"] as? [[String: Any]] else { throw Failure(invalid) }
            var translation = "", reading = ""
            for sentence in sentences {
                if let value = sentence["trans"] {
                    guard let value = value as? String else { throw Failure(invalid) }
                    translation += value
                }
                if let value = sentence["src_translit"] {
                    guard let value = value as? String else { throw Failure(invalid) }
                    reading += value
                }
            }
            guard !translation.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { throw Failure(invalid) }
            var senses: [WordLookup.Sense] = []
            if root["dict"] != nil && !(root["dict"] is [[String: Any]]) { throw Failure(invalid) }
            if let dict = root["dict"] as? [[String: Any]] {
                for row in dict {
                    guard let terms = row["terms"] as? [String] else { throw Failure(invalid) }
                    let meaning = terms.prefix(4).joined(separator: ", ")
                    if !meaning.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        senses.append(.init(pos: row["pos"] as? String ?? "", meaning: meaning))
                    }
                }
            }
            return .init(translation: translation, senses: Array(senses.prefix(3)), reading: reading)
        } catch { throw Failure(invalid) }
    }
    static func parts(_ text: String) -> [String] {
        var result: [String] = [], line = "", cost = 0
        func flush() { if !line.isEmpty { result.append(line); line = ""; cost = 0 } }
        for scalar in text.unicodeScalars {
            if scalar == "\r" || scalar == "\n" { flush(); result.append(String(scalar)); continue }
            let value = String(scalar), n = encoded(value).count
            if cost + n > 1700 {
                if let boundary = line.lastIndex(where: { $0.isWhitespace }) {
                    let end = line.index(after: boundary)
                    result.append(String(line[..<end])); line = String(line[end...]); cost = encoded(line).count
                } else { flush() }
            }
            if cost + n > 1700 { flush() }
            line += value; cost += n
        }
        flush()
        return result
    }
}
