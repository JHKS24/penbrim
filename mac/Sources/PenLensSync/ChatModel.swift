import Foundation

public struct ChatModel: Identifiable, Codable, Sendable, Equatable {
    public let id: String
    public let label: String
    public let effortLevels: [String]?
    public let defaultEffort: String?
    public let effortDescriptions: [String: String]?
    public let imageInput: Bool?
    public let adaptiveThinking: Bool?
    public let enabledThinking: Bool?
    public let maxOutputTokens: Int?
    public let lifecycle: String?
    private let declaredWebSearch: Bool?
    public let supportsSearchTool: Bool?
    public let webSearchToolType: String?
    public var webSearch: Bool? {
        declaredWebSearch ?? supportsSearchTool ?? webSearchToolType.map { $0 != "none" }
    }
    public let contextWindow: Int?
    private enum CodingKeys: String, CodingKey {
        case id, label, effortLevels, defaultEffort, effortDescriptions, imageInput, adaptiveThinking, enabledThinking
        case maxOutputTokens, lifecycle, supportsSearchTool, webSearchToolType, contextWindow
        case declaredWebSearch = "webSearch"
    }
    public init(id: String, label: String? = nil, effortLevels: [String]? = nil, imageInput: Bool? = nil,
                adaptiveThinking: Bool? = nil, maxOutputTokens: Int? = nil, lifecycle: String? = nil, webSearch: Bool? = nil,
                contextWindow: Int? = nil, defaultEffort: String? = nil, effortDescriptions: [String: String]? = nil,
                supportsSearchTool: Bool? = nil, webSearchToolType: String? = nil, enabledThinking: Bool? = nil) {
        self.id = id; self.label = label ?? id; self.effortLevels = effortLevels; self.imageInput = imageInput
        self.adaptiveThinking = adaptiveThinking; self.maxOutputTokens = maxOutputTokens; self.lifecycle = lifecycle
        self.declaredWebSearch = webSearch
        self.contextWindow = contextWindow
        self.defaultEffort = defaultEffort; self.effortDescriptions = effortDescriptions
        self.supportsSearchTool = supportsSearchTool; self.webSearchToolType = webSearchToolType
        self.enabledThinking = enabledThinking
    }
}

enum ChatCapabilities {
    static let order = ["low", "medium", "high", "xhigh", "max"]
    struct Known { let efforts: [String]; var adaptive = false }
    static let openAi: [String: Known] = [
        "gpt-5.4-mini": Known(efforts: ["none"] + Array(order.prefix(4))),
        "gpt-6.1-terra": Known(efforts: ["none"] + order),
        "gpt-6.2-sol": Known(efforts: order),
        "gpt-6-luna": Known(efforts: ["none"] + order),
        "gpt-5.6-terra": Known(efforts: ["none"] + order),
        "gpt-5.6-sol": Known(efforts: ["none"] + order),
        "gpt-5.6-luna": Known(efforts: ["none"] + order),
        "gpt-6.1-sol": Known(efforts: order),
        "gpt-6-sol": Known(efforts: ["none"] + order),
        "gpt-5.5": Known(efforts: ["none"] + Array(order.prefix(4))),
        "gpt-5.4": Known(efforts: ["none"] + Array(order.prefix(4))),
        "gpt-6.2-astra": Known(efforts: order),
        "gpt-6-astra": Known(efforts: order),
        "gpt-5.2": Known(efforts: ["none"] + Array(order.prefix(4))),
        "gpt-5.4-nano": Known(efforts: ["none"] + Array(order.prefix(4))),
        "gpt-5.1": Known(efforts: ["none"] + Array(order.prefix(3))),
        "gpt-5-mini": Known(efforts: ["minimal"] + Array(order.prefix(3))),
        "gpt-5": Known(efforts: ["minimal"] + Array(order.prefix(3))),
        "gpt-5-nano": Known(efforts: ["minimal"] + Array(order.prefix(3))),
        "o3": Known(efforts: Array(order.prefix(3)))
    ]
    static let claude: [String: Known] = [
        "claude-sonnet-5-5": Known(efforts: order, adaptive: true),
        "claude-haiku-5-5": Known(efforts: order, adaptive: true),
        "claude-sonnet-5": Known(efforts: order, adaptive: true),
        "claude-sonnet-4-6": Known(efforts: Array(order.prefix(3)) + ["max"], adaptive: true),
        "claude-opus-5-5": Known(efforts: order, adaptive: true),
        "claude-opus-5": Known(efforts: order, adaptive: true),
        "claude-opus-4-8": Known(efforts: order, adaptive: true),
        "claude-opus-4-7": Known(efforts: order, adaptive: true),
        "claude-opus-4-6": Known(efforts: Array(order.prefix(3)) + ["max"], adaptive: true),
        "claude-fable-5-2": Known(efforts: order, adaptive: true),
        "claude-fable-5-1": Known(efforts: order, adaptive: true),
        "claude-fable-5": Known(efforts: order, adaptive: true),
        "claude-opus-4-5": Known(efforts: Array(order.prefix(3))),
        "claude-sonnet-4-5": Known(efforts: []),
        "claude-haiku-4-5": Known(efforts: [])
    ]
    static let webModels: Set<String> = ["gpt-5.4-mini", "gpt-5.4", "gpt-5.5", "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna", "gpt-6.1-terra", "gpt-6.2-sol", "gpt-6-luna", "gpt-6.2-astra"]
    static func family(_ id: String) -> String {
        id.replacingOccurrences(of: "-(?:[0-9]{4}-[0-9]{2}-[0-9]{2}|[0-9]{8})$", with: "", options: .regularExpression)
    }
    static func validID(_ id: String) -> Bool { id != "." && id != ".." && id.chatMatches("[A-Za-z0-9._:-]{1,150}") }
    static func validChoice(_ provider: ChatProvider, _ id: String) -> Bool { provider == .compatible ? OtherAPIs.split(id) != nil : validID(id) }
    static func known(_ provider: ChatProvider, _ id: String) -> Known? { (provider == .claude ? claude : openAi)[family(id)] }
    static func efforts(_ provider: ChatProvider, _ id: String, _ metadata: ChatModel?) -> [String] { metadata?.effortLevels ?? known(provider, id)?.efforts ?? [] }
    static func seesPictures(_ provider: ChatProvider, _ id: String, _ metadata: ChatModel?) -> Bool {
        metadata?.imageInput ?? (provider != .chatGPT || known(provider, id) != nil)
    }
    static func adaptive(_ provider: ChatProvider, _ id: String, _ metadata: ChatModel?) -> Bool { metadata?.adaptiveThinking ?? known(provider, id)?.adaptive ?? false }
    static func supportsWebSearch(_ provider: ChatProvider, _ id: String, _ metadata: ChatModel?) -> Bool {
        if metadata?.lifecycle == "retired" { return false }
        switch provider {
        case .openAI: return webModels.contains(family(id))
        case .chatGPT: return metadata?.webSearch == true
        case .claude: return metadata?.webSearch ?? (known(provider, id) != nil)
        case .compatible: return false
        }
    }
    static func outputBudget(_ provider: ChatProvider, _ efforts: [String], _ effort: String?, _ metadata: ChatModel?) -> Int {
        let desired: Int
        switch effort {
        case "none", "minimal", "low": desired = 4096
        case "medium": desired = 8192
        case "high": desired = 12288
        case "xhigh": desired = 16384
        case "max": desired = 24576
        default: desired = provider == .compatible || !efforts.isEmpty ? 8192 : 4096
        }
        return min(desired, metadata?.maxOutputTokens.flatMap { $0 > 0 ? $0 : nil } ?? Int.max)
    }
}
