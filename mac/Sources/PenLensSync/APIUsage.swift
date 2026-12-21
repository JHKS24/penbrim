import Foundation

public enum APIPrices {
    public struct Tokens: Sendable {
        public let input: Double, cachedInput: Double, output: Double
        init(_ input: Double, _ cachedInput: Double, _ output: Double) { self.input = input; self.cachedInput = cachedInput; self.output = output }
    }

    public static let checked = "2026-12-08"

    public static let tokens: [String: Tokens] = [
        "gpt-6.2-astra": .init(8.00, 0.40, 40.00),
        "gpt-6.2-sol": .init(2.00, 0.10, 10.00),
        "gpt-6-astra": .init(10.00, 1.00, 50.00),
        "gpt-6.1-sol": .init(2.00, 0.10, 10.00),
        "gpt-6.1-terra": .init(1.00, 0.05, 5.00),
        "gpt-6-luna": .init(0.10, 0.01, 0.50),
        "gpt-6-sol": .init(2.00, 0.20, 10.00),
        "gpt-5.6-sol": .init(5.00, 0.50, 30.00),
        "gpt-5.6-terra": .init(2.00, 0.20, 12.00),
        "gpt-5.6-luna": .init(0.20, 0.02, 1.20),
        "gpt-5.5": .init(5.00, 0.50, 30.00),
        "gpt-5.5-pro": .init(30.00, 30.00, 180.00),
        "gpt-5.4": .init(2.50, 0.25, 15.00),
        "gpt-5.4-pro": .init(30.00, 30.00, 180.00),
        "gpt-5.4-mini": .init(0.75, 0.075, 4.50),
        "gpt-5.4-nano": .init(0.20, 0.02, 1.25),
        "gpt-5.2": .init(1.75, 0.175, 14.00),
        "gpt-5.2-pro": .init(21.00, 21.00, 168.00),
        "gpt-5.1": .init(1.25, 0.125, 10.00),
        "gpt-5": .init(1.25, 0.125, 10.00),
        "gpt-5-mini": .init(0.25, 0.025, 2.00),
        "gpt-5-nano": .init(0.05, 0.005, 0.40),
        "gpt-5-pro": .init(15.00, 15.00, 120.00),
        "gpt-4.1": .init(2.00, 0.50, 8.00),
        "gpt-4.1-mini": .init(0.40, 0.10, 1.60),
        "gpt-4o": .init(2.50, 1.25, 10.00),
        "gpt-4o-mini": .init(0.15, 0.075, 0.60),
        "chat-latest": .init(5.00, 0.50, 30.00),
        "claude-fable-5-2": .init(8.00, 0.20, 40.00),
        "claude-opus-5-5": .init(4.00, 0.20, 20.00),
        "claude-sonnet-5-5": .init(2.00, 0.10, 10.00),
        "claude-haiku-5-5": .init(0.10, 0.01, 0.50),
        "claude-fable-5-1": .init(10.00, 0.25, 50.00),
        "claude-fable-5": .init(10.00, 1.00, 50.00),
        "claude-opus-5": .init(5.00, 0.50, 25.00),
        "claude-opus-4-8": .init(5.00, 0.50, 25.00),
        "claude-opus-4-7": .init(5.00, 0.50, 25.00),
        "claude-opus-4-6": .init(5.00, 0.50, 25.00),
        "claude-opus-4-5": .init(5.00, 0.50, 25.00),
        "claude-sonnet-5": .init(2.00, 0.20, 10.00),
        "claude-sonnet-4-6": .init(3.00, 0.30, 15.00),
        "claude-haiku-4-5": .init(1.00, 0.10, 5.00),
        "gemini-4-carbon": .init(4.00, 4.00, 20.00),
        "gemini-4-neon": .init(3.00, 3.00, 15.00),
        "gemini-4-hydrogen": .init(1.50, 1.50, 7.50),
        "gemini-4-argon": .init(4.00, 4.00, 20.00),
        "gemini-3.8-flash": .init(0.75, 0.75, 3.75),
        "gemini-3.6-flash": .init(0.75, 0.75, 3.75),
        "gemini-3.5-flash-lite": .init(0.30, 0.30, 2.50),
        "gemini-3.1-flash-lite": .init(0.25, 0.25, 1.50),
        "gemini-3.1-pro-preview": .init(2.00, 2.00, 12.00),
        "gemini-3-flash-preview": .init(0.50, 0.50, 3.00),
        "gemini-2.5-flash-lite": .init(0.10, 0.10, 0.40),
    ]

    public static func tokens(for model: String) -> Tokens? {
        let name = model.hasPrefix("models/") ? String(model.dropFirst(7)) : model
        if let exact = tokens[name] { return exact }
        return tokens.filter { name.hasPrefix($0.key + "-") }.max { $0.key.count < $1.key.count }?.value
    }

    public static func chat(_ model: String, input: Int64, cached: Int64, output: Int64) -> Double? {
        guard let price = tokens(for: model) else { return nil }
        let fresh = max(0, input - cached)
        return (Double(fresh) * price.input + Double(max(0, cached)) * price.cachedInput + Double(max(0, output)) * price.output) / 1_000_000
    }

    public static func dollars(_ amount: Double) -> String {
        if amount <= 0 { return "$0" }
        if amount < 0.01 { return "$0.01 미만" }
        return String(format: "$%.2f", amount)
    }
}

public final class APIUsage: @unchecked Sendable {
    public struct Month: Sendable {
        public let tokens: [String: [Int64]]
        public var tokenCount: Int64 { tokens.values.reduce(0) { $0 + $1[0] + $1[2] } }
        public func cost() -> (dollars: Double, unpriced: [String]) {
            var sum = 0.0
            var unpriced: [String] = []
            for (model, t) in tokens.sorted(by: { $0.key < $1.key }) {
                if let value = APIPrices.chat(model, input: t[0], cached: t[1], output: t[2]) { sum += value } else { unpriced.append(model) }
            }
            return (sum, unpriced)
        }
    }

    public static let shared = APIUsage()
    public static let changed = Notification.Name("kr.penlens.api-usage-changed")

    private let defaults: UserDefaults
    private let lock = NSLock()

    public init(defaults: UserDefaults = AIEnvironment.defaults) { self.defaults = defaults }

    public static func key(for date: Date) -> String {
        let parts = Calendar(identifier: .gregorian).dateComponents([.year, .month], from: date)
        return String(format: "%04d-%02d", parts.year ?? 0, parts.month ?? 0)
    }

    private func storeKey(_ month: String) -> String { "api-usage-" + month }

    public func add(model: String, input: Int64, cached: Int64, output: Int64, at date: Date = Date()) {
        guard !model.isEmpty, input + output > 0 else { return }
        lock.lock()
        let key = storeKey(Self.key(for: date))
        var all = defaults.dictionary(forKey: key) as? [String: [Int64]] ?? [:]
        let row = all[model] ?? [0, 0, 0]
        all[model] = [row[0] + input, row[1] + max(0, cached), row[2] + output]
        defaults.set(all, forKey: key)
        lock.unlock()
        NotificationCenter.default.post(name: Self.changed, object: nil)
    }

    public func month(_ month: String = APIUsage.key(for: Date())) -> Month {
        lock.lock(); defer { lock.unlock() }
        let raw = defaults.dictionary(forKey: storeKey(month)) ?? [:]
        var tokens: [String: [Int64]] = [:]
        for (model, value) in raw {
            guard let numbers = value as? [NSNumber], numbers.count == 3 else { continue }
            tokens[model] = numbers.map(\.int64Value)
        }
        return Month(tokens: tokens)
    }

    public func clear(_ month: String = APIUsage.key(for: Date())) {
        lock.lock()
        defaults.removeObject(forKey: storeKey(month))
        lock.unlock()
        NotificationCenter.default.post(name: Self.changed, object: nil)
    }

    public func record(_ provider: ChatProvider, body: [String: Any]) {
        guard provider != .chatGPT, let turn = Self.turn(provider, body: body, model: "") else { return }
        add(model: turn.model, input: turn.input, cached: turn.cached, output: turn.output)
    }

    public static func turn(_ provider: ChatProvider, body: [String: Any], model fallback: String) -> ChatUsage? {
        func int(_ value: Any?) -> Int64 { (value as? NSNumber)?.int64Value ?? 0 }
        guard let usage = body["usage"] as? [String: Any], !usage.isEmpty else { return nil }
        let model = (body["model"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? fallback
        let result: ChatUsage
        switch provider {
        case .chatGPT, .openAI:
            result = ChatUsage(model: model, input: int(usage["input_tokens"]),
                               cached: int((usage["input_tokens_details"] as? [String: Any])?["cached_tokens"]),
                               output: int(usage["output_tokens"]), plan: provider == .chatGPT)
        case .claude:
            let read = int(usage["cache_read_input_tokens"])
            result = ChatUsage(model: model, input: int(usage["input_tokens"]) + read + int(usage["cache_creation_input_tokens"]),
                               cached: read, output: int(usage["output_tokens"]))
        case .compatible:
            let details = int((usage["prompt_tokens_details"] as? [String: Any])?["cached_tokens"])
            result = ChatUsage(model: model, input: int(usage["prompt_tokens"]),
                               cached: details > 0 ? details : int(usage["prompt_cache_hit_tokens"]), output: int(usage["completion_tokens"]))
        }
        return result.input > 0 || result.output > 0 ? result : nil
    }
}

public struct ChatUsage: Codable, Sendable, Equatable {
    public let model: String
    public let input: Int64
    public let cached: Int64
    public let output: Int64
    public let plan: Bool
    public init(model: String, input: Int64, cached: Int64, output: Int64, plan: Bool = false) {
        self.model = model; self.input = input; self.cached = cached; self.output = output; self.plan = plan
    }
    public var cacheRate: Double { input > 0 ? Double(cached) / Double(input) : 0 }
    public var dollars: Double? { APIPrices.chat(model, input: input, cached: cached, output: output) }
}
