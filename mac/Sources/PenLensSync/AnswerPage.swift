import Foundation

public enum AnswerPage {
    public static var baseURL: URL {
        let packaged = Bundle.main.url(forResource: "PenLensMac_PenLensSync", withExtension: "bundle").flatMap(Bundle.init(url:))
        return (packaged ?? Bundle.module).resourceURL!.appendingPathComponent("answer", isDirectory: true)
    }
    public static func html(for markdown: String) -> String {
        let template = try? String(contentsOf: baseURL.appendingPathComponent("answer.html"), encoding: .utf8)
        let data = (try? JSONEncoder().encode(markdown)) ?? Data(#""""#.utf8)
        let literal = String(decoding: data, as: UTF8.self).replacingOccurrences(of: "</", with: "<\\/")
            .replacingOccurrences(of: "\u{2028}", with: "\\u2028").replacingOccurrences(of: "\u{2029}", with: "\\u2029")
        let theme = "<style>:root{--ink:#202431;--muted:#51596A;--accent:#364D9B;--neutral:#F4F5F8;--border:#D9DDE5}" +
            "@media(prefers-color-scheme:dark){:root{--ink:#E3E6EC;--muted:#A7AFBD;--accent:#93A8F2;--neutral:#272B32;--border:#373C46}}</style>"
        return (template ?? "").replacingOccurrences(of: "<!--THEME-->", with: theme)
            .replacingOccurrences(of: "<!--DATA-->", with: "<script>window.ANSWER=\(literal);</script>")
    }
    public static func write(markdown: String, to url: URL) throws {
        let page = html(for: markdown).replacingOccurrences(of: "<head>", with: "<head><base href=\"\(baseURL.absoluteString)\">")
        try Data(page.utf8).write(to: url, options: .atomic)
    }
}
