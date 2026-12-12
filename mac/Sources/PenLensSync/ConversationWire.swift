import CryptoKit
import Foundation

enum ConversationWire {
    static let name = "penlens-conversations-v1.json"

    static func stable(_ input: ChatSpace) -> ChatSpace {
        var value = input, ids = Set<String>()
        for i in value.conversations.indices {
            var chat = value.conversations[i], repeats = [String: Int]()
            if chat.order == nil { chat.order = chat.id == "first" ? 0 : Int64(value.conversations.count - i) }
            for j in chat.turns.indices {
                var turn = chat.turns[j]
                if turn.id.map({ !$0.isEmpty && ids.insert($0).inserted }) != true {
                    let seed = [chat.id, turn.question, turn.answer, turn.context, turn.chain].joined(separator: "\u{0}")
                    let occurrence = repeats[seed, default: 0]; repeats[seed] = occurrence + 1
                    let digest = SHA256.hash(data: Data((seed + "\u{0}" + String(occurrence)).utf8))
                    turn.id = "legacy-" + digest.map { String(format: "%02x", $0) }.joined()
                    ids.insert(turn.id!)
                }
                if turn.order == nil { turn.order = Int64(j) }
                chat.turns[j] = turn
            }
            value.conversations[i] = chat
        }
        for i in value.memories.indices where value.memories[i].order == nil { value.memories[i].order = Int64(i) }
        return value
    }

    static func encode(_ value: ChatSpace) -> Data {
        var threads = [WireKey: DeltaJSON](), turns = [WireKey: DeltaJSON](), memos = [WireKey: DeltaJSON]()
        for chat in value.conversations {
            var thread: [(String, DeltaJSON)] = [("name", .string(chat.name)), ("history", .bool(chat.history)), ("order", .number(String(chat.order!)))]
            if let id = chat.openaiConversation { thread.append(("openaiConversation", .string(id))) }
            if let digest = chat.openaiMaterial { thread.append(("openaiMaterial", .string(digest))) }
            threads[WireKey(chat.id)] = .obj(thread)
            for turn in chat.turns {
                var fields: [(String, DeltaJSON)] = [("thread", .string(chat.id)), ("order", .number(String(turn.order!))),
                    ("q", .string(turn.question)), ("a", .string(turn.answer)), ("c", .string(turn.context)),
                    ("r", .string(turn.chain)), ("p", .string(turn.pdf)), ("m", .string(turn.by ?? ""))]
                if let att = turn.preservedAtt ?? ChatTurnFile.wire(turn.files) { fields.append(("att", .string(att))) }
                if let kind = turn.tutorKind { fields.append(("tutorKind", .string(kind))) }
                if let id = turn.tutorSessionID { fields.append(("tutorSessionId", .string(id))) }
                if let note = turn.sourceNoteID { fields.append(("sourceNoteId", .string(note))) }
                if let slot = turn.pageSlot { fields.append(("pageSlot", .number(String(slot)))) }
                if let time = turn.createdAt { fields.append(("createdAt", .number(String(time)))) }
                if let status = turn.status { fields.append(("status", .string(status.rawValue))) }
                if let error = turn.error { fields.append(("error", .string(error))) }
                if let parent = turn.replyTo { fields.append(("replyTo", .string(parent))) }
                if let original = turn.revisionOf { fields.append(("revisionOf", .string(original))) }
                if let usage = turn.usage {
                    fields += [("uModel", .string(usage.model)), ("uIn", .number(String(usage.input))),
                               ("uCached", .number(String(usage.cached))), ("uOut", .number(String(usage.output)))]
                    if usage.plan { fields.append(("uPlan", .bool(true))) }
                }
                turns[WireKey(turn.id!)] = .obj(fields)
            }
        }
        for m in value.memories {
            memos[WireKey(m.id)] = .obj([("text", .string(m.text)), ("on", .bool(m.included)), ("order", .number(String(m.order!)))])
        }
        return DeltaJSON.obj([("version", .number("1")), ("threads", .object(threads)), ("turns", .object(turns)), ("memos", .object(memos))]).bytes
    }

    static func decode(_ data: Data, active: String?) throws -> ChatSpace {
        struct ThreadRow: Decodable { let name: String; let history: Bool; let order: Int64; let openaiConversation: String?; let openaiMaterial: String? }
        struct TurnRow: Decodable { let thread: String; let order: Int64; let q, a: String; let c, r, p, m: String?
            let pageSlot: Int?; let createdAt: Int64?; let status, error, replyTo, revisionOf, sourceNoteId: String?
            let tutorKind, tutorSessionId, att: String?
            let uModel: String?; let uIn, uCached, uOut: Int64?; let uPlan: Bool?
            var usage: ChatUsage? {
                guard uIn != nil || uOut != nil else { return nil }
                let input = max(0, uIn ?? 0)
                return ChatUsage(model: String((uModel ?? "").prefix(200)), input: input, cached: min(max(0, uCached ?? 0), input),
                                 output: max(0, uOut ?? 0), plan: uPlan ?? false)
            }
        }
        struct MemoRow: Decodable { let text: String; let on: Bool; let order: Int64 }
        struct Wire: Decodable { let version: Int; let threads: [String: ThreadRow]; let turns: [String: TurnRow]; let memos: [String: MemoRow] }
        let wire = try JSONDecoder().decode(Wire.self, from: data)
        guard wire.version == 1 else { throw ChatProblem("지원하지 않는 AI 대화 기록 형식이에요.") }
        var turns: [String: [ChatTurn]] = [:]
        for (id, row) in wire.turns {
            var turn = ChatTurn(question: row.q, answer: row.a, context: row.c ?? "",
                chain: row.r ?? "", pdf: row.p ?? "", id: id, by: row.m, order: row.order, pageSlot: row.pageSlot, createdAt: row.createdAt,
                status: row.status.flatMap(ChatTurnStatus.init(rawValue:)), error: row.error, replyTo: row.replyTo, revisionOf: row.revisionOf, sourceNoteID: row.sourceNoteId,
                usage: row.usage, tutorKind: row.tutorKind, tutorSessionID: row.tutorSessionId)
            turn.files = ChatTurnFile.readWire(row.att) { turn.preservedAtt = $0 }
            turns[row.thread, default: []].append(turn)
        }
        var chats: [ChatConversation] = []
        for id in Set(wire.threads.keys).union(turns.keys) {
            let row = wire.threads[id]
            let ordered: [ChatTurn] = (turns[id] ?? []).sorted { left, right in
                if left.order == right.order { return WireKey(left.id!) < WireKey(right.id!) }
                return left.order! < right.order!
            }
            chats.append(ChatConversation(id: id, name: row?.name ?? "복구된 대화", history: row?.history ?? false, turns: ordered, order: row?.order ?? 0, openaiConversation: row?.openaiConversation, openaiMaterial: row?.openaiMaterial))
        }
        chats.sort { $0.order == $1.order ? WireKey($0.id) < WireKey($1.id) : $0.order! > $1.order! }
        if chats.isEmpty { chats = ChatSpace.empty.conversations }
        let memos = wire.memos.map { ChatMemory(id: $0.key, text: $0.value.text, included: $0.value.on, order: $0.value.order) }
            .sorted { $0.order == $1.order ? WireKey($0.id) < WireKey($1.id) : $0.order! < $1.order! }
        return ChatSpace(active: chats.first { $0.id == active }?.id ?? chats.first { !$0.turns.isEmpty }?.id ?? chats[0].id, conversations: chats, memories: memos)
    }
}
