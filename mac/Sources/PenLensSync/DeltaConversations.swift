import Foundation

extension DeltaMerge {
    static let conversationFile = WireKey("attach/penlens-conversations-v1.json")
    static let conversationRevision = WireKey("file/" + conversationFile.text)
    static let entityPrefix = "file/attach/penlens-chat-v1-"
    struct ChatEntity {
        let kind: String, id: WireKey, value: DeltaJSON
        var key: WireKey { DeltaMerge.chatKey(kind, id) }
    }
    static func chatKey(_ kind: String, _ id: WireKey) -> WireKey {
        WireKey(entityPrefix + kind + "-" + DeltaFormat.hash(Data(id.text.utf8)))
    }
    static func chatEntities(_ data: Data?) throws -> [WireKey: ChatEntity] {
        guard let data else { return [:] }
        let json = try DeltaJSON.parse(data, limit: Int64(data.count))
        guard try json["version"].integer == 1 else { throw DeltaFormat.bad }
        var rows: [WireKey: ChatEntity] = [:]
        for kind in ["thread","turn","memo"] {
            for (id, value) in try json[kind + "s"].fields {
                let item = ChatEntity(kind: kind, id: id, value: value)
                rows[item.key] = item
            }
        }
        return rows
    }
    static func chatBytes(_ rows: [WireKey: ChatEntity]) -> Data {
        var body: [WireKey: DeltaJSON] = [WireKey("version"): .number("1")]
        for kind in ["thread","turn","memo"] {
            body[WireKey(kind + "s")] = .object(Dictionary(uniqueKeysWithValues: rows.values.filter { $0.kind == kind }.map { ($0.id,$0.value) }))
        }
        return DeltaJSON.object(body).bytes
    }
}
