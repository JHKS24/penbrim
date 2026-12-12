package kr.penlens.domain

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.*

internal object Calculator {
    enum class Error { EMPTY, SYNTAX, DOMAIN, OVERFLOW, DIVIDE_BY_ZERO }
    data class Result(val value: Double?, val error: Error?)

    fun evaluate(expression: String, degrees: Boolean, ans: Double? = null): Result {
        val parser = Parser(expression.lowercase().replace('−', '-'), degrees, ans)
        return try {
            if (parser.peek() == null) return Result(null, Error.EMPTY)
            val value = parser.expression()
            if (parser.peek() != null) throw Failure(Error.SYNTAX)
            Result(value, null)
        } catch (failure: Failure) {
            Result(null, failure.error)
        }
    }

    fun format(value: Double): String {
        if (value == 0.0) return "0"
        val rounded = BigDecimal(value).round(MathContext(12, RoundingMode.HALF_EVEN)).stripTrailingZeros()
        if (abs(value) >= 1e-6 && abs(value) < 1e12) return rounded.toPlainString()
        val exponent = rounded.precision() - rounded.scale() - 1
        return rounded.movePointLeft(exponent).toPlainString() + "E" + exponent
    }

    private class Failure(val error: Error) : Exception()

    private class Parser(val s: String, val degrees: Boolean, val ans: Double?) {
        var i = 0

        fun peek(): Char? {
            while (i < s.length && (s[i].isWhitespace() || s[i] == '\u0085')) i++
            return s.getOrNull(i)
        }

        private fun checked(x: Double): Double = when {
            x.isNaN() -> throw Failure(Error.DOMAIN)
            !x.isFinite() -> throw Failure(Error.OVERFLOW)
            else -> x
        }

        fun expression(minimum: Int = 1): Double {
            val c = peek() ?: throw Failure(Error.SYNTAX)
            i++
            var numeric = false
            var x = checked(when (c) {
                '+' -> expression(3)
                '-' -> -expression(3)
                '√' -> sqrt(expression(3))
                '∛' -> cbrt(expression(3))
                '(' -> group("")
                'π' -> PI
                in '0'..'9', '.' -> { numeric = true; number() }
                in 'a'..'z' -> {
                    val start = i - 1
                    while (i < s.length && s[i] in 'a'..'z') i++
                    if (s.startsWith("log2", start)) i++
                    val name = s.substring(start, i)
                    when (name) {
                        "pi" -> PI
                        "e" -> E
                        "ans" -> ans ?: throw Failure(Error.SYNTAX)
                        else -> {
                            val inverse = name in listOf("sin", "cos", "tan") && s.startsWith("⁻¹", i)
                            if (inverse) i += 2
                            if (peek() != '(') throw Failure(Error.SYNTAX)
                            i++
                            group(if (inverse) "a$name" else name)
                        }
                    }
                }
                else -> throw Failure(Error.SYNTAX)
            })
            while (true) {
                val op = peek() ?: break
                val level = when (op) {
                    '!', '%', '²', '³' -> 5
                    '^' -> 4
                    '*', '×', '·', '/', '÷' -> 2
                    '+', '-' -> 1
                    ')', ',' -> break
                    '(', 'π', '√', '∛', in 'a'..'z' -> 2
                    in '0'..'9', '.' -> if (numeric) throw Failure(Error.SYNTAX) else 2
                    else -> throw Failure(Error.SYNTAX)
                }
                if (level < minimum) break
                numeric = false
                if (op in "!%²³^*×·/÷+-") i++
                x = checked(when (op) {
                    '!' -> {
                        if (x !in 0.0..170.0 || x != floor(x)) throw Failure(Error.DOMAIN)
                        var f = 1.0
                        for (k in 2..x.toInt()) f *= k
                        f
                    }
                    '%' -> x / 100
                    '²' -> x * x
                    '³' -> x * x * x
                    '^' -> x.pow(expression(4))
                    '+' -> x + expression(2)
                    '-' -> x - expression(2)
                    '/', '÷' -> {
                        val y = expression(3)
                        if (y == 0.0) throw Failure(Error.DIVIDE_BY_ZERO)
                        x / y
                    }
                    else -> x * expression(3)
                })
            }
            return x
        }

        private fun number(): Double {
            val start = --i
            while (i < s.length && s[i] in '0'..'9') i++
            if (s.getOrNull(i) == '.') {
                i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (s.getOrNull(i) == 'e') {
                var j = i + 1
                if (j < s.length && s[j] in "+-") j++
                if (j < s.length && s[j] in '0'..'9') {
                    i = j + 1
                    while (i < s.length && s[i] in '0'..'9') i++
                }
            }
            return s.substring(start, i).toDoubleOrNull() ?: throw Failure(Error.SYNTAX)
        }

        private fun group(name: String): Double {
            val x = expression()
            val pair = name == "ncr" || name == "npr"
            var r = 0.0
            if (pair) {
                if (peek() != ',') throw Failure(Error.SYNTAX)
                i++
                r = expression()
            }
            if (peek() != null) {
                if (s[i] != ')') throw Failure(Error.SYNTAX)
                i++
            }
            return when (name) {
                "" -> x
                "sin", "cos", "tan" -> {
                    val a = if (degrees) x % 360 else x
                    if (degrees && a % 90 == 0.0) {
                        val q = (a.toInt() / 90 + 4) % 4
                        when (name) {
                            "sin" -> doubleArrayOf(0.0, 1.0, 0.0, -1.0)[q]
                            "cos" -> doubleArrayOf(1.0, 0.0, -1.0, 0.0)[q]
                            else -> if (q % 2 == 0) 0.0 else throw Failure(Error.DOMAIN)
                        }
                    } else {
                        val t = if (degrees) a * PI / 180 else a
                        when (name) { "sin" -> sin(t); "cos" -> cos(t); else -> tan(t) }
                    }
                }
                "asin", "arcsin", "acos", "arccos", "atan", "arctan" -> {
                    val t = when (name) {
                        "asin", "arcsin" -> asin(x)
                        "acos", "arccos" -> acos(x)
                        else -> atan(x)
                    }
                    if (degrees) t * 180 / PI else t
                }
                "sinh" -> sinh(x)
                "cosh" -> cosh(x)
                "tanh" -> tanh(x)
                "asinh" -> asinh(x)
                "acosh" -> acosh(x)
                "atanh" -> if (abs(x) < 1) atanh(x) else throw Failure(Error.DOMAIN)
                "ln", "log", "log2" -> {
                    if (x <= 0) throw Failure(Error.DOMAIN)
                    when (name) { "ln" -> ln(x); "log" -> log10(x); else -> log2(x) }
                }
                "exp" -> exp(x)
                "sqrt" -> sqrt(x)
                "cbrt" -> cbrt(x)
                "abs" -> abs(x)
                "floor" -> floor(x)
                "ceil" -> ceil(x)
                "round" -> round(x)
                "ncr", "npr" -> {
                    if (x < 0 || r < 0 || r > x || x != floor(x) || r != floor(r)) throw Failure(Error.DOMAIN)
                    val count = if (name == "ncr") min(r, x - r) else r
                    var value = 1.0
                    var k = 1
                    while (k <= count) {
                        value = checked(value * ((x - count + k) / (if (name == "ncr") k else 1)))
                        k++
                    }
                    round(value)
                }
                else -> throw Failure(Error.SYNTAX)
            }
        }
    }
}
