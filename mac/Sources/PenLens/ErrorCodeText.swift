import SwiftUI

extension Text {
    init(coded text: String) {
        if let range = text.range(of: #" \([A-Z]{3}-[0-9]{3}\)$"#, options: .regularExpression) {
            self = Text(text[..<range.lowerBound]) + Text(text[range]).font(.caption2)
        } else {
            self.init(text)
        }
    }
}
