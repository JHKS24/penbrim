import Foundation

public enum MathCatalog {
    public struct Symbol: Decodable, Equatable, Sendable {
        public let tex, glyph, ko, en: String
    }

    public struct SymbolGroup: Decodable, Equatable, Sendable {
        public let id, ko, en: String
        public let items: [Symbol]
    }

    public struct Template: Decodable, Equatable, Sendable {
        public let id, ko, en, tex: String
        public let caret: Int
        public let glyph: String
    }

    public struct Formula: Decodable, Equatable, Sendable {
        public let id, ko, en, tex: String
    }

    public struct FormulaGroup: Decodable, Equatable, Sendable {
        public let id, ko, en: String
        public let items: [Formula]
    }

    public struct Catalog: Decodable, Equatable, Sendable {
        fileprivate let version: Int
        public let symbols: [SymbolGroup]
        public let templates: [Template]
        public let formulas: [FormulaGroup]
    }

    public static func parse(_ data: Data) throws -> Catalog {
        let catalog = try JSONDecoder().decode(Catalog.self, from: data)
        guard catalog.version == 1 else {
            throw DecodingError.dataCorrupted(.init(codingPath: [], debugDescription: "Unsupported math catalog version"))
        }
        for item in catalog.templates {
            guard let slot = item.tex.range(of: "{}"), slot.lowerBound.utf16Offset(in: item.tex) + 1 == item.caret else {
                throw DecodingError.dataCorrupted(.init(codingPath: [], debugDescription: "Invalid template caret for \(item.id)"))
            }
        }
        return catalog
    }

    private static let bundled: Catalog = {
        let url = Bundle.module.url(forResource: "catalog", withExtension: "json", subdirectory: "math")!
        do {
            return try parse(Data(contentsOf: url))
        } catch {
            ErrorLog.swallowed(error, "math.catalog")
            return Catalog(version: 1, symbols: [], templates: [], formulas: [])
        }
    }()

    public static func load() -> Catalog { bundled }

    public static func showSlots(_ tex: String) -> String {
        tex.replacingOccurrences(of: #"(?<!\\)\{\}"#, with: #"{\\square}"#, options: .regularExpression)
    }

    public static func search(_ catalog: Catalog, query: String) -> [Formula] {
        let words = query.lowercased().split(whereSeparator: \.isWhitespace)
        return catalog.formulas.flatMap(\.items).filter { formula in
            let text = "\(formula.ko) \(formula.en) \(formula.tex)".lowercased()
            return words.allSatisfy { text.contains($0) }
        }
    }
}
