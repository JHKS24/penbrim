package kr.penlens.math

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal object MathCatalog {
    data class Symbol(val tex: String, val glyph: String, val ko: String, val en: String)
    data class SymbolGroup(val id: String, val ko: String, val en: String, val items: List<Symbol>)
    data class Template(val id: String, val ko: String, val en: String, val tex: String, val caret: Int, val glyph: String)
    data class Formula(val id: String, val ko: String, val en: String, val tex: String)
    data class FormulaGroup(val id: String, val ko: String, val en: String, val items: List<Formula>)
    data class Catalog(val symbols: List<SymbolGroup>, val templates: List<Template>, val formulas: List<FormulaGroup>)

    private var cached: Catalog? = null

    @Synchronized
    fun load(context: Context): Catalog = cached ?: context.assets.open("math/catalog.json")
        .bufferedReader().use { parse(it.readText()) }.also { cached = it }

    fun parse(json: String): Catalog {
        val root = mathJson(json)
        require(root.get("version") == 1) { "Unsupported math catalog version" }
        return Catalog(
            root.rows("symbols") {
                SymbolGroup(string("id"), string("ko"), string("en"), rows("items") {
                    Symbol(string("tex"), string("glyph"), string("ko"), string("en"))
                })
            },
            root.rows("templates") {
                val tex = string("tex")
                val caret = get("caret") as? Int ?: throw JSONException("Expected integer caret")
                require(caret > 0 && tex.indexOf("{}") + 1 == caret) { "Invalid template caret" }
                Template(string("id"), string("ko"), string("en"), tex, caret, string("glyph"))
            },
            root.rows("formulas") {
                FormulaGroup(string("id"), string("ko"), string("en"), rows("items") {
                    Formula(string("id"), string("ko"), string("en"), string("tex"))
                })
            }
        )
    }

    private val emptySlot = Regex("""(?<!\\)\{\}""")

    fun showSlots(tex: String): String = emptySlot.replace(tex, Regex.escapeReplacement("{\\square}"))

    fun search(catalog: Catalog, query: String): List<Formula> {
        val words = query.lowercase().split(Regex("[\\s\\p{Z}]+")).filter { it.isNotEmpty() }
        return catalog.formulas.flatMap { it.items }.filter {
            val text = "${it.ko} ${it.en} ${it.tex}".lowercase()
            words.all { word -> word in text }
        }
    }
}

internal fun JSONObject.string(key: String): String = get(key) as? String ?: throw JSONException("Expected string $key")

internal fun <T> JSONObject.rows(key: String, decode: JSONObject.() -> T): List<T> {
    val array = getJSONArray(key)
    return List(array.length()) { array.getJSONObject(it).decode() }
}

internal fun mathJson(text: String): JSONObject {
    val tokens = JSONTokener(text)
    val root = JSONObject(tokens)
    if (tokens.nextClean() != '\u0000') throw JSONException("Unexpected data after object")
    return root
}
