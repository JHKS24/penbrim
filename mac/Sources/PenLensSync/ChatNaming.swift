import Foundation

public enum ChatNaming {
    public static func instruction(language: String) -> String {
        "Name the conversation in \(language), like a tab on a notebook: what it is about, " +
        "2 to 6 words, at most 20 characters for Korean, no quotes, no ending punctuation, no emoji. Output the name only."
    }

    public static func material(question: String, answer: String) -> String {
        "First question:\n" + Quotes.question(question).chatPrefix(1500) + "\n\nAnswer:\n" + answer.chatPrefix(2000)
    }

    static func firstAnswer(_ chat: ChatConversation, completed: String, on: Bool) -> ChatTurn? {
        guard on, stockName(id: chat.id, name: chat.name) else { return nil }
        return chat.turns.first { !$0.answer.isEmpty && ($0.status == nil || $0.status == .complete) }
            .flatMap { $0.id == completed ? $0 : nil }
    }

    static func stockName(id: String, name: String) -> Bool {
        name.isEmpty || name == "새 대화" || (id == "first" && name == "기본 대화")
    }

    static func effort(picked: String?, levels: [String]) -> String? {
        let effort = picked ?? levels.first
        return effort == "auto" ? nil : effort
    }
}

func conversationName(_ raw: String) throws -> String {
    var name = raw.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        .components(separatedBy: "\n").first { !$0.chatBlank }?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    name = name.replacingOccurrences(of: "**", with: "").replacingOccurrences(of: "__", with: "")
    let edges = CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "\"'“”‘’「」『』"))
    while true {
        let before = name
        name = name.trimmingCharacters(in: edges)
        while let last = name.last, ".。!".contains(last) { name.removeLast() }
        name = name.replacingOccurrences(of: "^#+\\s*", with: "", options: .regularExpression)
            .replacingOccurrences(of: "^(제목|Title)\\s*:\\s*", with: "", options: [.regularExpression, .caseInsensitive])
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if name == before { break }
    }
    name = name.replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
        .trimmingCharacters(in: .whitespacesAndNewlines)
    name = String(String.UnicodeScalarView(name.unicodeScalars.prefix(40))).trimmingCharacters(in: .whitespacesAndNewlines)
    guard !name.isEmpty else { throw ChatProblem("이름을 받지 못했어요.") }
    return name
}

public enum ChatNameSettings {
    public static var on: Bool {
        get { enabled(in: .standard) }
        set { UserDefaults.standard.set(newValue, forKey: "name.on") }
    }
    public static var choice: ChatSuggestChoice? {
        get { choice(in: .standard) }
        set {
            if let newValue { UserDefaults.standard.set(newValue.encoded, forKey: "name.choice") }
            else { UserDefaults.standard.removeObject(forKey: "name.choice") }
        }
    }
    static func enabled(in defaults: UserDefaults) -> Bool { defaults.bool(forKey: "name.on") }
    static func choice(in defaults: UserDefaults) -> ChatSuggestChoice? {
        defaults.string(forKey: "name.choice").flatMap { ChatSuggestChoice(encoded: $0) }
    }
}
