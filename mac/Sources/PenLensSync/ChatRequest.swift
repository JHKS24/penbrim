import Foundation
import CryptoKit
import CoreGraphics
import ImageIO
import UniformTypeIdentifiers
import PDFKit

struct ChatPDF: Sendable {
    let data: Data
    let digest: String
    static func limit(_ provider: ChatProvider) -> Int { (provider == .claude ? 20 : 45) * 1024 * 1024 }
    static let pageLimit = 600
    static func load(_ url: URL, provider: ChatProvider) throws -> (ChatPDF?, String?) {
        guard url.isFileURL else { throw ChatProblem("노트 PDF 파일을 확인해 주세요.") }
        var refreshed = url
        refreshed.removeAllCachedResourceValues()
        let size = try refreshed.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        let limit = limit(provider)
        if size > limit { return (nil, "노트 PDF가 \(limit / (1024 * 1024))MB를 넘어 PDF 없이 보냈어요.") }
        guard size > 0, let document = PDFDocument(url: url) else { throw ChatProblem("노트 PDF를 읽지 못했어요.") }
        if document.pageCount > pageLimit { return (nil, "노트가 \(pageLimit)쪽을 넘어 PDF 없이 보냈어요.") }
        let data = try Data(contentsOf: url, options: .mappedIfSafe)
        if data.count > limit { return (nil, "노트 PDF가 \(limit / (1024 * 1024))MB를 넘어 PDF 없이 보냈어요.") }
        return (ChatPDF(data: data, digest: SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()), nil)
    }
}

enum ChatRequestBuilder {
    static func cacheKey(space: String, conversation: String) -> String {
        SHA256.hash(data: Data("penlens-chat:\(space):\(conversation)".utf8)).prefix(16).map { String(format: "%02x", $0) }.joined()
    }
    static func jpeg(_ image: CGImage, edge: Double = 1440) throws -> String {
        let scale = min(1, edge / Double(max(image.width, image.height)))
        let width = max(1, Int(Double(image.width) * scale)), height = max(1, Int(Double(image.height) * scale))
        guard let canvas = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
                                     space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else {
            throw ChatProblem("선택 영역 이미지를 준비하지 못했어요.")
        }
        canvas.setFillColor(CGColor(gray: 1, alpha: 1)); canvas.fill(CGRect(x: 0, y: 0, width: width, height: height))
        canvas.interpolationQuality = .high
        canvas.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        let bytes = NSMutableData()
        guard let scaled = canvas.makeImage(), let dest = CGImageDestinationCreateWithData(bytes, UTType.jpeg.identifier as CFString, 1, nil) else {
            throw ChatProblem("선택 영역 이미지를 준비하지 못했어요.")
        }
        CGImageDestinationAddImage(dest, scaled, [kCGImageDestinationLossyCompressionQuality: 0.86] as CFDictionary)
        guard CGImageDestinationFinalize(dest) else { throw ChatProblem("선택 영역 이미지를 준비하지 못했어요.") }
        return (bytes as Data).base64EncodedString()
    }

    static func body(provider: ChatProvider, model: String, effort: String?, question: String, context: String?,
                     memos: String = "", imageJPEG: String? = nil, history: [ChatTurn] = [], pdf: ChatPDF? = nil,
                     web: Bool = false, cacheKey: String? = nil, cache: Bool = true, keep: Bool = false, previous: String? = nil,
                     conversation: String? = nil, conversationHasHistory: Bool = false, materialUnchanged: Bool = false, pdfUnchanged: Bool = false,
                     metadata: ChatModel? = nil, pictures: [String] = [], files: [(name: String, data: Data)] = [],
                     texts: [(name: String, text: String)] = [], instructionOverride: String? = nil, tutorDirections: String? = nil) throws -> [String: Any] {
        let instruction = tutorDirections != nil ? ChatInstructions.system : instructionOverride ?? ChatInstructions.system
        guard ChatCapabilities.validChoice(provider, model) else { throw ChatProblem("모델 ID 형식을 확인해 주세요.") }
        if web && !ChatCapabilities.supportsWebSearch(provider, model, metadata) {
            throw ChatProblem("이 모델의 웹 검색 지원을 확인하지 못했어요. 다른 모델을 선택하거나 웹 검색을 꺼 주세요.")
        }
        let pictured = imageJPEG != nil || !pictures.isEmpty
        if pictured && provider == .chatGPT && !ChatCapabilities.knownImage(provider, model) {
            throw ChatProblem("이 ChatGPT 모델의 이미지 입력 지원을 확인하지 못했어요. 다른 모델을 골라 주세요.")
        }
        if (pictured || pdf != nil || !files.isEmpty) && metadata?.imageInput == false && provider != .compatible {
            throw ChatProblem("이 모델은 이미지와 PDF를 받지 않아요. 다른 모델을 선택해 주세요.")
        }
        if !files.isEmpty && provider == .compatible { throw ChatProblem("이 연결은 PDF를 받지 않아요. 첨부한 PDF를 빼거나 다른 AI를 골라 주세요.") }
        let keeping = keep && provider == .openAI
        let server = keeping ? conversation : nil
        let chain = (server == nil ? previous : nil).flatMap { keeping && $0.chatMatches("[A-Za-z0-9_-]{1,200}") ? $0 : nil }
        let old = chain == nil && !(server != nil && conversationHasHistory) ? history : []
        let document = chain == nil && !(server != nil && pdfUnchanged) ? pdf : nil
        if let document, document.data.isEmpty || document.data.count > ChatPDF.limit(provider) { throw ChatProblem("노트 PDF가 너무 커서 보낼 수 없어요.") }
        if files.contains(where: { $0.data.isEmpty }) || files.reduce(document?.data.count ?? 0, { $0 + $1.data.count }) > ChatPDF.limit(provider) {
            throw ChatProblem("첨부한 PDF가 너무 커서 보낼 수 없어요. 노트 PDF와 합쳐 \(ChatPDF.limit(provider) / (1024 * 1024))MB까지 보낼 수 있어요.")
        }
        func safeName(_ name: String) -> String {
            let kept = String(name.unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) && $0 != "\"" && $0 != "\\" })
            let trimmed = kept.trimmingCharacters(in: .whitespaces).chatPrefix(120)
            return trimmed.isEmpty ? "file" : trimmed
        }
        let attachedText = texts.map { "\n\n<attached_file name=\"\(safeName($0.name))\">\n\($0.text.chatPrefix(ChatLimits.textCharacters))\n</attached_file>" }.joined()
        let efforts = ChatCapabilities.efforts(provider, model, metadata)
        let chosen = effort.flatMap { efforts.contains($0) ? $0 : nil }
        let budget = ChatCapabilities.outputBudget(provider, efforts, chosen, metadata)
        let extra = (memos.chatBlank ? [] : [memos]) + (tutorDirections.map { ["Directions for this question:\n" + $0] } ?? []) + (web ? [ChatInstructions.web.trimmingCharacters(in: .whitespacesAndNewlines)] : [])
        let pdfNote = cache ? ChatInstructions.pdf : ChatInstructions.pdfNow
        func turnText(_ q: String, _ c: String?) -> String {
            q + (c.flatMap { $0.chatBlank ? nil : "\n\nOCR reference (may contain errors):\n" + $0.chatPrefix(8000) } ?? "")
        }
        if provider == .compatible {
            var messages: [[String: Any]] = [["role": "system", "content": instruction]]
            for turn in old {
                messages.append(["role": "user", "content": turnText(turn.question, turn.context)])
                messages.append(["role": "assistant", "content": turn.answer])
            }
            let text = ([turnText(question, context) + attachedText] + extra).joined(separator: "\n\n")
            let images = metadata?.imageInput == false ? [] : (imageJPEG.map { [$0] } ?? []) + pictures
            if !images.isEmpty {
                messages.append(["role": "user", "content": [["type": "text", "text": text]] + images.map { ["type": "image_url", "image_url": ["url": "data:image/jpeg;base64," + $0]] }])
            } else { messages.append(["role": "user", "content": text]) }
            return ["model": OtherAPIs.split(model)!.model, "messages": messages, "max_tokens": budget, "stream": false]
        }
        if provider != .claude {
            func text(_ s: String) -> [String: Any] { ["type": "input_text", "text": s] }
            var input: [[String: Any]] = []
            for turn in old {
                input.append(["role": "user", "content": [text(turnText(turn.question, turn.context))]])
                input.append(["type": "message", "role": "assistant", "content": [["type": "output_text", "text": turn.answer]]])
            }
            var parts: [[String: Any]] = [text(turnText(question, server != nil && materialUnchanged ? nil : context) + attachedText)] + extra.map(text)
            for picture in ((server != nil && materialUnchanged ? nil : imageJPEG).map { [$0] } ?? []) + pictures {
                parts.append(["type": "input_image", "image_url": "data:image/jpeg;base64," + picture, "detail": "auto"])
            }
            for file in files {
                parts.append(["type": "input_file", "filename": safeName(file.name), "file_data": "data:application/pdf;base64," + file.data.base64EncodedString()])
            }
            input.append(["role": "user", "content": parts])
            if let document {
                var first = input[0]["content"] as! [[String: Any]]
                first.insert(contentsOf: [["type": "input_file", "filename": "note.pdf", "file_data": "data:application/pdf;base64," + document.data.base64EncodedString()], text(pdfNote)], at: 0)
                input[0]["content"] = first
            }
            var body: [String: Any] = ["model": model, "store": keeping, "instructions": instruction, "input": input]
            if let server { body["conversation"] = server }
            if let chain { body["previous_response_id"] = chain }
            if cache, let cacheKey { body["prompt_cache_key"] = cacheKey }
            if provider == .chatGPT { body["stream"] = true } else { body["max_output_tokens"] = budget }
            if let chosen { body["reasoning"] = ["effort": chosen] }
            if web {
                body["tools"] = [["type": "web_search", "search_context_size": "medium"]]
                body["tool_choice"] = "required"; body["max_tool_calls"] = ChatLimits.webSearches
            }
            return body
        }
        func text(_ s: String) -> [String: Any] { ["type": "text", "text": s] }
        var messages: [[String: Any]] = []
        for turn in old {
            messages.append(["role": "user", "content": [text(turnText(turn.question, turn.context))]])
            messages.append(["role": "assistant", "content": [text(turn.answer)]])
        }
        var parts: [[String: Any]] = []
        for picture in (imageJPEG.map { [$0] } ?? []) + pictures {
            parts.append(["type": "image", "source": ["type": "base64", "media_type": "image/jpeg", "data": picture]])
        }
        for file in files {
            parts.append(["type": "document", "title": safeName(file.name),
                          "source": ["type": "base64", "media_type": "application/pdf", "data": file.data.base64EncodedString()]])
        }
        parts.append(text(turnText(question, context) + attachedText)); parts += extra.map(text)
        messages.append(["role": "user", "content": parts])
        if let document {
            var first = messages[0]["content"] as! [[String: Any]]
            var pdfPart: [String: Any] = ["type": "document", "source": ["type": "base64", "media_type": "application/pdf", "data": document.data.base64EncodedString()]]
            if cache { pdfPart["cache_control"] = ["type": "ephemeral"] }
            first.insert(contentsOf: [pdfPart, text(pdfNote)], at: 0)
            messages[0]["content"] = first
        }
        var body: [String: Any] = ["model": model, "max_tokens": budget, "system": instruction, "messages": messages]
        if cache { body["cache_control"] = ["type": "ephemeral"] }
        if let chosen {
            body["output_config"] = ["effort": chosen]
            if ChatCapabilities.adaptive(provider, model, metadata) { body["thinking"] = ["type": "adaptive"] }
            else if ["claude-opus-4-5", "claude-opus-4-5-20251101"].contains(model) {
                let thinking = chosen == "high" ? 8192 : chosen == "medium" ? 4096 : 2048
                if thinking < budget { body["thinking"] = ["type": "enabled", "budget_tokens": thinking] }
            }
        }
        if web { body["tools"] = [["type": "web_search_20250305", "name": "web_search", "max_uses": ChatLimits.webSearches]] }
        return body
    }
}
