import AppKit
import PenLensSync
import SwiftUI
import WebKit

struct AnswerBlock: View {
    let markdown: String
    var zoom: ((String, @escaping () -> Void) -> Void)?
    var quote: ((String) -> Void)?
    @State private var picture: String?
    @State private var copyPicture: (() -> Void)?
    @State private var height: CGFloat = 48
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        AnswerWeb(markdown: markdown, dark: scheme == .dark, height: $height, quote: quote) { source, copy in
            if let zoom { zoom(source, copy) }
            else { picture = source; copyPicture = copy }
        }
            .frame(height: height)
            .frame(maxWidth: .infinity)
            .sheet(isPresented: Binding(get: { picture != nil }, set: { if !$0 { picture = nil; copyPicture = nil } })) {
                if let picture {
                    VStack {
                        AnswerPicture(source: picture)
                        HStack {
                            Button(uiText("answer.copy_image")) { copyPicture?() }
                            Button(uiText("range.close")) { self.picture = nil; copyPicture = nil }
                        }.padding(8)
                    }.frame(width: 540, height: 440)
                }
            }
    }
}

final class AnswerWebView: WKWebView {
    var quote: ((String) -> Void)?

    override func scrollWheel(with event: NSEvent) {
        if abs(event.scrollingDeltaX) > abs(event.scrollingDeltaY) || event.modifierFlags.contains(.shift) { super.scrollWheel(with: event) }
        else { nextResponder?.scrollWheel(with: event) }
    }

    override func willOpenMenu(_ menu: NSMenu, with event: NSEvent) {
        super.willOpenMenu(menu, with: event)
        guard quote != nil, menu.items.contains(where: { $0.identifier?.rawValue == "WKMenuItemIdentifierCopy" }) else { return }
        let item = NSMenuItem(title: uiText("인용"), action: #selector(quoteSelection(_:)), keyEquivalent: "")
        item.target = self
        menu.insertItem(item, at: 0)
        menu.insertItem(.separator(), at: 1)
    }

    @objc private func quoteSelection(_ sender: Any?) {
        evaluateJavaScript("window.penlensSelection ? window.penlensSelection() : ''") { [weak self] value, _ in
            guard let self, let text = value as? String, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
            self.quote?(text)
            self.evaluateJavaScript("window.penlensClearSelection && window.penlensClearSelection()", completionHandler: nil)
        }
    }
}

struct AnswerWeb: NSViewRepresentable {
    let markdown: String
    let dark: Bool
    @Binding var height: CGFloat
    var quote: ((String) -> Void)?
    let zoom: (String, @escaping () -> Void) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeNSView(context: Context) -> AnswerWebView {
        let config = WKWebViewConfiguration()
        config.setURLSchemeHandler(AnswerScheme.shared, forURLScheme: AnswerScheme.scheme)
        config.websiteDataStore = .nonPersistent()
        let bridge = WeakBridge(context.coordinator)
        for name in ["height", "zoom", "copyCode", "loadImage", "copyImage"] {
            config.userContentController.add(bridge, name: name)
        }
        config.userContentController.addUserScript(WKUserScript(source: """
            window.PenLens = {
              height: function (h) { window.webkit.messageHandlers.height.postMessage(h); },
              zoom: (id, source) => window.webkit.messageHandlers.zoom.postMessage([id, source]),
              loadImage: (id, url) => window.webkit.messageHandlers.loadImage.postMessage([id, url]),
              copyCode: text => window.webkit.messageHandlers.copyCode.postMessage(text),
              copyImage: png => window.webkit.messageHandlers.copyImage.postMessage(png)
            };
            """, injectionTime: .atDocumentStart, forMainFrameOnly: true))
        let view = AnswerWebView(frame: .zero, configuration: config)
        view.quote = quote
        view.setValue(false, forKey: "drawsBackground")
        view.navigationDelegate = context.coordinator
        view.allowsMagnification = false
        view.allowsBackForwardNavigationGestures = false
        context.coordinator.load(view)
        return view
    }

    func updateNSView(_ view: AnswerWebView, context: Context) {
        let before = context.coordinator.parent
        context.coordinator.parent = self
        view.quote = quote
        if before.markdown != markdown || before.dark != dark { context.coordinator.load(view) }
    }

    static func dismantleNSView(_ view: AnswerWebView, coordinator: Coordinator) {
        view.stopLoading()
        view.configuration.userContentController.removeAllScriptMessageHandlers()
        AnswerScheme.shared.forget(coordinator.pageID)
    }

    @MainActor
    final class Coordinator: NSObject, WKNavigationDelegate {
        var parent: AnswerWeb
        let pageID = UUID().uuidString
        private var offline = false

        init(_ parent: AnswerWeb) { self.parent = parent }

        func load(_ view: WKWebView) {
            guard let html = AnswerScheme.page(parent.markdown, dark: parent.dark) else { return }
            AnswerScheme.shared.store(pageID, html: html)
            Task { @MainActor in
                if !offline, let rules = await AnswerScheme.offline() { view.configuration.userContentController.add(rules); offline = true }
                view.load(URLRequest(url: URL(string: "\(AnswerScheme.scheme)://answer/\(pageID).html")!))
            }
        }

        func received(_ message: WKScriptMessage) {
            switch message.name {
            case "height":
                guard let css = (message.body as? NSNumber)?.doubleValue, css.isFinite else { return }
                let next = CGFloat(min(200_000, max(1, css))).rounded() + 2
                if abs(next - parent.height) > 0.5 { parent.height = next }
            case "zoom":
                guard let parts = message.body as? [Any], parts.count == 2, let id = parts[0] as? Int,
                      let source = parts[1] as? String, source.hasPrefix("data:image/"), let view = message.webView else { return }
                parent.zoom(source) {
                    view.evaluateJavaScript("window.copyAnswerPicture(\(id))", completionHandler: nil)
                }
            case "copyCode":
                guard let text = message.body as? String else { return }
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setString(text, forType: .string)
            case "copyImage":
                guard let png = message.body as? String, !png.isEmpty, let data = Data(base64Encoded: png) else { NSSound.beep(); return }
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setData(data, forType: .png)
            case "loadImage":
                guard let parts = message.body as? [Any], parts.count == 2, let id = parts[0] as? Int,
                      let address = parts[1] as? String, let view = message.webView else { return }
                Task {
                    var source: String?
                    if let url = URL(string: address), url.scheme?.lowercased() == "https", url.user == nil, url.password == nil, !AIEnvironment.current.refuses(url) {
                        let config = URLSessionConfiguration.ephemeral
                        config.urlCredentialStorage = nil; config.httpCookieStorage = nil
                        let session = URLSession(configuration: config)
                        defer { session.finishTasksAndInvalidate() }
                        if let (file, response) = try? await session.download(from: url), let http = response as? HTTPURLResponse,
                           (200..<300).contains(http.statusCode), http.url?.scheme == "https",
                           let size = try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize, size <= 16 * 1024 * 1024,
                           let data = try? Data(contentsOf: file, options: .mappedIfSafe) {
                            let mime = http.mimeType.flatMap { $0.hasPrefix("image/") ? $0 : nil } ?? "image/png"
                            source = "data:\(mime);base64," + data.base64EncodedString()
                        }
                    }
                    _ = try? await view.callAsyncJavaScript("window.answerImageLoaded(id, src)", arguments: ["id": id, "src": source as Any? ?? NSNull()], in: nil, contentWorld: .page)
                }
            default:
                break
            }
        }

        func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction) async -> WKNavigationActionPolicy {
            guard let url = action.request.url else { return .cancel }
            if url.scheme == AnswerScheme.scheme { return .allow }
            if action.navigationType == .linkActivated, ["http", "https", "mailto"].contains(url.scheme?.lowercased() ?? "") {
                NSWorkspace.shared.open(url)
            }
            return .cancel
        }

        func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
            load(webView)
        }
    }
}

private final class WeakBridge: NSObject, WKScriptMessageHandler {
    weak var target: AnswerWeb.Coordinator?
    init(_ target: AnswerWeb.Coordinator) { self.target = target }
    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        MainActor.assumeIsolated { target?.received(message) }
    }
}

final class AnswerScheme: NSObject, WKURLSchemeHandler, @unchecked Sendable {
    static let scheme = "penlens-answer"
    static let shared = AnswerScheme()
    private let lock = NSLock()
    private var pages: [String: Data] = [:]

    func store(_ id: String, html: String) { lock.lock(); pages[id] = Data(html.utf8); lock.unlock() }
    func forget(_ id: String) { lock.lock(); pages[id] = nil; lock.unlock() }

    static func theme(dark: Bool) -> String {
        func hex(_ light: UInt32, _ night: UInt32) -> String { String(format: "#%06X", (dark ? night : light) & 0xFF_FFFF) }
        return "<style>:root{--ink:\(hex(0xFF20_2431, 0xFFE3_E6EC));--muted:\(hex(0xFF51_596A, 0xFFA7_AFBD));"
            + "--accent:\(hex(0xFF36_4D9B, 0xFF93_A8F2));--neutral:\(hex(0xFFF4_F5F8, 0xFF27_2B32));"
            + "--border:\(hex(0xFFD9_DDE5, 0xFF37_3C46))}"
            + "pre,.table,.katex-display{color-scheme:\(dark ? "dark" : "light")}</style>"
    }

    static func page(_ markdown: String, dark: Bool) -> String? {
        guard let folder = AnswerAssets.folder,
              let template = try? String(contentsOf: folder.appending(path: "answer.html"), encoding: .utf8) else { return nil }
        guard let json = try? JSONSerialization.data(withJSONObject: [LooseMath.marked(markdown)], options: [.fragmentsAllowed]),
              var quoted = String(data: json, encoding: .utf8) else { return nil }
        quoted = String(quoted.dropFirst().dropLast())
            .replacingOccurrences(of: "</", with: "<\\/")
            .replacingOccurrences(of: "\u{2028}", with: "\\u2028")
            .replacingOccurrences(of: "\u{2029}", with: "\\u2029")
        return template.replacingOccurrences(of: "<!--THEME-->", with: theme(dark: dark))
            .replacingOccurrences(of: "<!--DATA-->", with: "<script>window.ANSWER=\(quoted);</script>")
    }

    func webView(_ webView: WKWebView, start task: any WKURLSchemeTask) {
        guard let url = task.request.url else { task.didFailWithError(URLError(.badURL)); return }
        let name = url.path.hasPrefix("/") ? String(url.path.dropFirst()) : url.path
        var body: Data?
        var type = "application/octet-stream"
        if name.hasSuffix(".html"), url.host == "answer" {
            lock.lock(); body = pages[String(name.dropLast(5))]; lock.unlock()
            type = "text/html"
        } else if let folder = AnswerAssets.folder, !name.contains(".."), !name.isEmpty {
            let file = folder.appending(path: name)
            if file.standardizedFileURL.path.hasPrefix(folder.standardizedFileURL.path) { body = try? Data(contentsOf: file) }
            type = Self.mime(name)
        }
        guard let body else { task.didFailWithError(URLError(.fileDoesNotExist)); return }
        task.didReceive(URLResponse(url: url, mimeType: type, expectedContentLength: body.count,
                                    textEncodingName: type.hasPrefix("text/") || type.hasSuffix("javascript") ? "utf-8" : nil))
        task.didReceive(body)
        task.didFinish()
    }

    func webView(_ webView: WKWebView, stop task: any WKURLSchemeTask) {}

    private static func mime(_ name: String) -> String {
        switch (name as NSString).pathExtension.lowercased() {
        case "js": "text/javascript"
        case "css": "text/css"
        case "woff2": "font/woff2"
        case "woff": "font/woff"
        case "ttf": "font/ttf"
        case "svg": "image/svg+xml"
        case "txt": "text/plain"
        default: "application/octet-stream"
        }
    }

    @MainActor private static var rules: WKContentRuleList?
    @MainActor static func offline() async -> WKContentRuleList? {
        if let rules { return rules }
        let entries = ["https?", "wss?", "ftp", "file"].map { scheme in
            #"{"trigger":{"url-filter":"^\#(scheme)://"},"action":{"type":"block"}}"#
        }
        let source = "[" + entries.joined(separator: ",") + "]"
        let made = try? await WKContentRuleListStore.default().compileContentRuleList(forIdentifier: "penlens-answer-offline",
                                                                                     encodedContentRuleList: source)
        rules = made
        return made
    }
}

struct AnswerPicture: NSViewRepresentable {
    let source: String

    func makeNSView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.defaultWebpagePreferences.allowsContentJavaScript = false
        config.websiteDataStore = .nonPersistent()
        let view = WKWebView(frame: .zero, configuration: config)
        view.allowsMagnification = true
        let data = source.replacingOccurrences(of: "&", with: "&amp;").replacingOccurrences(of: "\"", with: "&quot;")
        view.loadHTMLString("<!doctype html><html><head><meta charset=\"utf-8\"><style>html,body{margin:0;background:#fff}"
            + "img{width:100%;height:auto;display:block}</style></head><body><img alt=\"\(uiText("preview.ai_image"))\" "
            + "src=\"\(data)\"></body></html>", baseURL: nil)
        return view
    }

    func updateNSView(_ view: WKWebView, context: Context) {}
}
