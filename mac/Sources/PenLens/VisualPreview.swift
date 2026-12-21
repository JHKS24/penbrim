import PenLensSync
import SwiftUI
import UniformTypeIdentifiers
import WebKit

struct VisualPreview: View {
    let attachment: VisualAttachment
    let select: (CGImage) -> Void
    @State private var scripts = false
    @State private var web: WKWebView?
    @State private var error: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            VisualWeb(attachment: attachment, scripts: scripts, ready: { web = $0 }, failed: { error = $0 })
                .id(scripts).frame(height: 330)
            if let error { Text(error).foregroundStyle(Pal.muted) }
            HStack {
                if attachment.interactive {
                    Toggle(uiText("preview.run_scripts_in_this_file"), isOn: Binding(get: { scripts }, set: {
                        web = nil; error = nil; scripts = $0
                    }))
                }
                Spacer()
                PenButton(label: uiText("preview.use_as_ai_reference"), style: .primary, size: 14, height: 38) {
                    guard let web else { return }
                    Task { @MainActor in
                        do {
                            let image = try await web.takeSnapshot(configuration: nil)
                            if let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil) { select(cg) }
                            else { error = uiText("preview.cannot_capture_the_preview") }
                        } catch { self.error = uiError(error) }
                    }
                }.disabled(web == nil)
            }
        }.padding(.horizontal, 20)
    }
}

struct VisualWeb: NSViewRepresentable {
    let attachment: VisualAttachment
    let scripts: Bool
    let ready: (WKWebView) -> Void
    let failed: (String) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(self) }
    func makeNSView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.setURLSchemeHandler(context.coordinator, forURLScheme: "penlens-visual")
        config.defaultWebpagePreferences.allowsContentJavaScript = scripts
        config.websiteDataStore = .nonPersistent()
        let view = WKWebView(frame: .zero, configuration: config)
        view.navigationDelegate = context.coordinator
        view.allowsMagnification = true
        let coordinator = context.coordinator
        Task { @MainActor [weak view, weak coordinator] in
            let rules = await AnswerScheme.offline()
            guard let view, let parent = coordinator?.parent else { return }
            guard let rules else { parent.failed(uiText("preview.cannot_open_the_offline_preview")); return }
            view.configuration.userContentController.add(rules)
            view.load(URLRequest(url: URL(string: "penlens-visual://local/")!.appending(path: parent.attachment.entry)))
        }
        return view
    }
    func updateNSView(_ view: WKWebView, context: Context) {}

    static func dismantleNSView(_ view: WKWebView, coordinator: Coordinator) {
        coordinator.parent = nil
        view.navigationDelegate = nil
        view.stopLoading()
    }

    final class Coordinator: NSObject, WKURLSchemeHandler, WKNavigationDelegate {
        var parent: VisualWeb?
        init(_ parent: VisualWeb) { self.parent = parent }

        func webView(_ view: WKWebView, start task: WKURLSchemeTask) {
            guard let parent, let url = task.request.url else { task.didFailWithError(URLError(.badURL)); return }
            let path = String(url.path(percentEncoded: false).dropFirst())
            do {
                guard let bytes = try parent.attachment.resource(path) else { throw URLError(.fileDoesNotExist) }
                let ext = url.pathExtension.lowercased()
                let mime = ["js": "text/javascript", "mjs": "text/javascript", "css": "text/css", "svg": "image/svg+xml"][ext]
                    ?? UTType(filenameExtension: ext)?.preferredMIMEType ?? "application/octet-stream"
                let csp = "default-src 'none'; img-src 'self' data: blob:; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; font-src 'self' data:; connect-src 'self'; media-src 'self' blob:; form-action 'none'; base-uri 'none'"
                let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: [
                    "Content-Type": mime + (mime.hasPrefix("text/") || mime == "image/svg+xml" ? "; charset=utf-8" : ""),
                    "Content-Security-Policy": csp
                ])!
                task.didReceive(response); task.didReceive(bytes); task.didFinish()
            } catch { task.didFailWithError(error) }
        }
        func webView(_ view: WKWebView, stop task: WKURLSchemeTask) {}
        func webView(_ view: WKWebView, decidePolicyFor action: WKNavigationAction,
                     decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            decisionHandler(action.request.url?.scheme == "penlens-visual" && action.request.url?.host == "local" ? .allow : .cancel)
        }
        func webView(_ view: WKWebView, didFinish navigation: WKNavigation!) { parent?.ready(view) }
        func webView(_ view: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            parent?.failed(uiError(error))
        }
    }
}
