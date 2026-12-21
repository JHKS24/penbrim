import Foundation

public enum Calculator {
    public enum Error: String, Swift.Error {
        case empty = "EMPTY", syntax = "SYNTAX", domain = "DOMAIN", overflow = "OVERFLOW"
        case divideByZero = "DIVIDE_BY_ZERO"
    }
    public struct Result: Sendable {
        public let value: Double?
        public let error: Error?
    }

    public static func evaluate(_ expression: String, degrees: Bool, ans: Double? = nil) -> Result {
        let parser = Parser(expression, degrees, ans)
        guard parser.peek() != nil else { return Result(value: nil, error: .empty) }
        do {
            let value = try parser.expression()
            guard parser.peek() == nil else { return Result(value: nil, error: .syntax) }
            return Result(value: value, error: nil)
        } catch {
            return Result(value: nil, error: error)
        }
    }

    public static func format(_ value: Double) -> String {
        if value == 0 { return "0" }
        let sign = value < 0 ? "-" : ""
        let parts = String(format: "%.11e", abs(value)).split(separator: "e")
        let exponent = Int(parts[1])!
        var mantissa = String(parts[0])
        while mantissa.last == "0" { mantissa.removeLast() }
        if mantissa.last == "." { mantissa.removeLast() }
        if abs(value) < 1e-6 || abs(value) >= 1e12 { return "\(sign)\(mantissa)E\(exponent)" }
        let digits = mantissa.filter { $0 != "." }
        let point = exponent + 1
        if point <= 0 { return sign + "0." + String(repeating: "0", count: -point) + digits }
        if point >= digits.count { return sign + digits + String(repeating: "0", count: point - digits.count) }
        return sign + digits.prefix(point) + "." + digits.dropFirst(point)
    }

    private final class Parser {
        let s: [Character]
        let degrees: Bool
        let ans: Double?
        var i = 0

        init(_ text: String, _ degrees: Bool, _ ans: Double?) {
            self.s = Array(text.lowercased().replacingOccurrences(of: "−", with: "-"))
            self.degrees = degrees
            self.ans = ans
        }

        func peek() -> Character? {
            while i < s.count && s[i].isWhitespace { i += 1 }
            return i < s.count ? s[i] : nil
        }

        func checked(_ x: Double) throws(Error) -> Double {
            if x.isNaN { throw .domain }
            if !x.isFinite { throw .overflow }
            return x
        }

        func expression(_ minimum: Int = 1) throws(Error) -> Double {
            guard let c = peek() else { throw .syntax }
            i += 1
            var numeric = false
            var x: Double
            switch c {
            case "+": x = try expression(3)
            case "-": x = try -expression(3)
            case "√": x = try sqrt(expression(3))
            case "∛": x = try cbrt(expression(3))
            case "(": x = try group("")
            case "π": x = .pi
            case "0"..."9", ".": numeric = true; x = try number()
            case "a"..."z":
                let start = i - 1
                while i < s.count && ("a"..."z").contains(s[i]) { i += 1 }
                if s[start...].starts(with: "log2") { i += 1 }
                let name = String(s[start..<i])
                switch name {
                case "pi": x = .pi
                case "e": x = M_E
                case "ans":
                    guard let ans else { throw .syntax }
                    x = ans
                default:
                    let inverse = ["sin", "cos", "tan"].contains(name) && s[i...].starts(with: "⁻¹")
                    if inverse { i += 2 }
                    guard peek() == "(" else { throw .syntax }
                    i += 1
                    x = try group(inverse ? "a" + name : name)
                }
            default: throw .syntax
            }
            x = try checked(x)
            while let op = peek() {
                let level: Int
                switch op {
                case "!", "%", "²", "³": level = 5
                case "^": level = 4
                case "*", "×", "·", "/", "÷": level = 2
                case "+", "-": level = 1
                case ")", ",": return x
                case "(", "π", "√", "∛", "a"..."z": level = 2
                case "0"..."9", ".":
                    if numeric { throw .syntax }
                    level = 2
                default: throw .syntax
                }
                if level < minimum { break }
                numeric = false
                if "!%²³^*×·/÷+-".contains(op) { i += 1 }
                switch op {
                case "!":
                    guard (0...170).contains(x), x == floor(x) else { throw .domain }
                    var f = 1.0
                    for k in 1..<(Int(x) + 1) { f *= Double(k) }
                    x = f
                case "%": x /= 100
                case "²": x *= x
                case "³": x = x * x * x
                case "^": x = try pow(x, expression(4))
                case "+": x += try expression(2)
                case "-": x -= try expression(2)
                case "/", "÷":
                    let y = try expression(3)
                    if y == 0 { throw .divideByZero }
                    x /= y
                default: x *= try expression(3)
                }
                x = try checked(x)
            }
            return x
        }

        func number() throws(Error) -> Double {
            i -= 1
            let start = i
            while i < s.count && ("0"..."9").contains(s[i]) { i += 1 }
            if i < s.count && s[i] == "." {
                i += 1
                while i < s.count && ("0"..."9").contains(s[i]) { i += 1 }
            }
            if i < s.count && s[i] == "e" {
                var j = i + 1
                if j < s.count && "+-".contains(s[j]) { j += 1 }
                if j < s.count && ("0"..."9").contains(s[j]) {
                    i = j + 1
                    while i < s.count && ("0"..."9").contains(s[i]) { i += 1 }
                }
            }
            guard let value = Double(String(s[start..<i])) else { throw .syntax }
            return value
        }

        func group(_ name: String) throws(Error) -> Double {
            let x = try expression()
            var r = 0.0
            if name == "ncr" || name == "npr" {
                guard peek() == "," else { throw .syntax }
                i += 1
                r = try expression()
            }
            if let c = peek() {
                if c != ")" { throw .syntax }
                i += 1
            }
            switch name {
            case "": return x
            case "sin", "cos", "tan":
                let a = degrees ? x.truncatingRemainder(dividingBy: 360) : x
                if degrees && a.truncatingRemainder(dividingBy: 90) == 0 {
                    let q = (Int(a) / 90 + 4) % 4
                    if name == "sin" { return [0.0, 1, 0, -1][q] }
                    if name == "cos" { return [1.0, 0, -1, 0][q] }
                    if q % 2 != 0 { throw .domain }
                    return 0
                }
                let t = degrees ? a * .pi / 180 : a
                switch name { case "sin": return sin(t); case "cos": return cos(t); default: return tan(t) }
            case "asin", "arcsin", "acos", "arccos", "atan", "arctan":
                let t: Double
                switch name {
                case "asin", "arcsin": t = asin(x)
                case "acos", "arccos": t = acos(x)
                default: t = atan(x)
                }
                return degrees ? t * 180 / .pi : t
            case "sinh": return sinh(x)
            case "cosh": return cosh(x)
            case "tanh": return tanh(x)
            case "asinh": return asinh(x)
            case "acosh": return acosh(x)
            case "atanh":
                guard abs(x) < 1 else { throw .domain }
                return atanh(x)
            case "ln", "log", "log2":
                guard x > 0 else { throw .domain }
                switch name { case "ln": return log(x); case "log": return log10(x); default: return log2(x) }
            case "exp": return exp(x)
            case "sqrt": return sqrt(x)
            case "cbrt": return cbrt(x)
            case "abs": return abs(x)
            case "floor": return floor(x)
            case "ceil": return ceil(x)
            case "round": return x.rounded(.toNearestOrEven)
            case "ncr", "npr":
                guard x >= 0, r >= 0, r <= x, x == floor(x), r == floor(r) else { throw .domain }
                let count = name == "ncr" ? min(r, x - r) : r
                var value = 1.0, k = 1.0
                while k <= count {
                    value = try checked(value * ((x - count + k) / (name == "ncr" ? k : 1)))
                    k += 1
                }
                return value.rounded(.toNearestOrEven)
            default: throw .syntax
            }
        }
    }
}
