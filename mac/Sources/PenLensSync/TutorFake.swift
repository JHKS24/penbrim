import Foundation

public enum TutorFake {
    public static func script(_ anchors: PageAnchors, korean: Bool = true) -> String {
        var out = ""
        func say(_ ko: String, _ en: String) { out += (korean ? ko : en) + "\n" }
        if let line = anchors.printed.first(where: { $0.text.utf16.count >= 4 }) {
            let word = line.text.components(separatedBy: .whitespacesAndNewlines).first { $0.utf16.count >= 2 }
            out += "@@ " + line.id + (word.map { " | " + $0 } ?? "") + "\n"
            say(#"(개발판 시험 응답) 이 줄부터 볼게. 식은 그대로 보여야 해: $\frac{\beta}{\theta} \le \nabla \rho$, 그리고 $a < b$ & $c > d$."#,
                #"(Development test answer) Start with this line. Math must show as written: $\frac{\beta}{\theta} \le \nabla \rho$, and $a < b$ & $c > d$."#)
        }
        if let h = anchors.written.first {
            out += "@@ " + h.id + "\n"
            say("여기가 네가 쓴 줄이야. 이 줄에서 무엇을 했는지 먼저 말해 볼래?", "This is a line you wrote. Can you say what you did here first?")
        }
        let g = anchors.grid
        let mid = g.column(max(0, g.columns / 2 - 1)) + String(max(1, g.rows / 2)) + "-" + g.column(min(g.columns - 1, g.columns / 2)) + String(min(g.rows, g.rows / 2 + 1))
        out += "@@ G:" + mid + "\n"
        say("그림처럼 글자 위치를 모르는 곳은 격자 칸으로 가리켜. 모양으로 보면 이래:\n\n" + svg + "\n\n$$\\int_0^1 x^2\\,dx = \\tfrac{1}{3}$$",
            "Where no text position is known, the grid points. As a shape it looks like this:\n\n" + svg + "\n\n$$\\int_0^1 x^2\\,dx = \\tfrac{1}{3}$$")
        out += "@@ -\n"
        say("다음 단계는 직접 써 보고 [내 풀이 봐줘]를 눌러.", "Write the next step yourself, then tap Check my work.")
        out += "@@ remember | topic\n"
        say("개발판 시험 기억 후보", "Development test memory proposal")
        return out.tutorTrimEnd
    }
    static let svg = "```svg\n<svg viewBox=\"0 0 240 120\" xmlns=\"http://www.w3.org/2000/svg\">"
        + "<line x1=\"16\" y1=\"100\" x2=\"228\" y2=\"100\" stroke=\"#8A8F99\" stroke-width=\"1.5\"/>"
        + "<path d=\"M16 100 C 80 100 120 20 228 18\" fill=\"none\" stroke=\"#3A63C9\" stroke-width=\"3\"/>"
        + "<text x=\"222\" y=\"114\" font-size=\"13\" text-anchor=\"end\" fill=\"#4D5361\">x</text>"
        + "<text x=\"24\" y=\"30\" font-size=\"13\" fill=\"#4D5361\">y = x\u{00B2}</text></svg>\n```"
    public static func pieces(_ text: String, size: Int = 14) -> [String] {
        stride(from: size, to: text.utf16.count, by: size).map { text.chatPrefix($0) } + [text]
    }
}
