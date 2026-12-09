import Foundation

public enum ChatExportFormat: String, CaseIterable, Sendable {
    case markdown = "md", text = "txt", json

    public var label: String {
        switch self {
        case .markdown: "Markdown"
        case .text: "TXT"
        case .json: "JSON"
        }
    }
}

extension ChatConversation {
    public func exported(as format: ChatExportFormat, note: String, heading: (String) -> String = { $0 }) -> Data {
        if format == .json {
            let selected = ChatSpace(active: id, conversations: [self], memories: [])
            return ConversationWire.encode(ConversationWire.stable(selected))
        }
        let md = format == .markdown
        var sections = [(md ? "# " : "") + displayTitle, heading("노트") + " · " + note]
        let clock = ISO8601DateFormatter()
        clock.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        for (i, turn) in turns.enumerated() {
            var meta = [String]()
            if let stamp = turn.createdAt { meta.append(clock.string(from: Date(timeIntervalSince1970: Double(stamp) / 1000))) }
            if let by = turn.by, !by.isEmpty { meta.append(by) }
            if let source = turn.sourceNoteID { meta.append(heading("참조 노트 ID") + " " + source) }
            if let slot = turn.pageSlot { meta.append(heading("원본 쪽 ID") + " \(slot)") }
            if let status = turn.status { meta.append(status.rawValue) }
            sections.append((md ? "## " : "") + heading("질문") + " \(i + 1)")
            if !meta.isEmpty { sections.append(meta.joined(separator: " · ")) }
            sections.append(turn.question)
            sections.append((md ? "### " : "") + heading("답변"))
            sections.append(turn.answer)
            if let error = turn.error { sections.append(heading("오류") + " · " + error) }
        }
        return Data((sections.joined(separator: "\n\n") + "\n").utf8)
    }
}
