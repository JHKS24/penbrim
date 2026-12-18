package kr.penlens.provider

import org.json.JSONArray
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kr.penlens.error.ErrorCode
import kr.penlens.error.line
import kr.penlens.error.ErrorLine

internal object ChatGptPlanSse {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private val checkpoints = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "PenLens-answer-checkpoint").apply { isDaemon = true }
    }
    private const val USAGE_URL = "https://chatgpt.com/settings/usage"

    fun read(input: InputStream, requestId: String? = null, onPartial: ((String) -> Unit)? = null): JSONObject {
        val bounded = object : FilterInputStream(input) {
            private var total = 0
            private fun count(bytes: Int) {
                if (bytes > 0) total += bytes
                if (total > MAX_BYTES) throw ApiProblem(ErrorCode.CHT_551.line(), requestId = requestId)
            }
            override fun read(): Int = super.read().also { if (it >= 0) count(1) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also(::count)
        }
        val parts = sortedMapOf<Pair<Int, Int>, Pair<String, StringBuilder>>(
            compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second }
        )
        var dirty = false
        var firstChunk = true
        var scheduled: ScheduledFuture<*>? = null
        fun checkpoint() {
            if (dirty && onPartial != null) {
                onPartial(parts.values.joinToString("\n\n") { it.second.toString() })
                dirty = false
            }
        }
        var eventName: String? = null
        val data = StringBuilder()
        try {
            bounded.bufferedReader(Charsets.UTF_8).use { reader ->
                var firstLine = true
                while (true) {
                    val raw = reader.readLine() ?: break
                    val line = if (firstLine) raw.removePrefix("\uFEFF") else raw
                    firstLine = false
                    if (line.isEmpty()) {
                        if (data.isNotEmpty()) {
                            val encoded = data.toString().trimEnd('\n')
                            if (encoded == "[DONE]") break
                            val event = runCatching { JSONObject(encoded) }.getOrElse {
                                throw ApiProblem(ErrorCode.CHT_552.line(), requestId = requestId)
                            }
                            val type = event.optString("type").takeIf(String::isNotEmpty) ?: eventName
                            if (eventName != null && eventName != "message" && type != eventName) {
                                throw ApiProblem(ErrorCode.CHT_553.line(), requestId = requestId)
                            }
                            when (type) {
                                "response.completed" -> {
                                    val response = event.optJSONObject("response")
                                        ?: throw ApiProblem(ErrorCode.CHT_075.line(), requestId = requestId)
                                    val status = response.optString("status")
                                    if (status.isNotEmpty() && status != "completed") {
                                        throw ApiProblem(ErrorCode.CHT_036.line(), requestId = requestId)
                                    }
                                    if (parts.isNotEmpty() && visibleText(response).isEmpty()) {
                                        val content = JSONArray()
                                        parts.values.forEach { (kind, buffer) ->
                                            content.put(JSONObject().put("type", kind)
                                                .put(if (kind == "refusal") "refusal" else "text", buffer.toString()))
                                        }
                                        response.put("output", JSONArray().put(JSONObject().put("content", content)))
                                    }
                                    synchronized(parts) { dirty = false }
                                    return response
                                }
                                "response.failed" -> throw failure(event.optJSONObject("response") ?: event, null, requestId)
                                "error" -> throw failure(event, null, requestId)
                                "response.incomplete" -> {
                                    val response = event.optJSONObject("response")
                                    if (onPartial != null && response != null) visibleText(response).takeIf(String::isNotEmpty)?.let {
                                        synchronized(parts) { onPartial(it); dirty = false }
                                    }
                                    throw incomplete(response, requestId)
                                }
                                "response.output_text.delta", "response.output_text.done", "response.refusal.delta", "response.refusal.done" -> synchronized(parts) {
                                    val key = event.optInt("output_index") to event.optInt("content_index")
                                    val kind = if (type.startsWith("response.refusal")) "refusal" else "output_text"
                                    val entry = parts.getOrPut(key) { kind to StringBuilder() }.second
                                    if (type.endsWith(".delta")) {
                                        val delta = event.opt("delta") as? String ?: return@synchronized
                                        if (delta.isEmpty()) return@synchronized
                                        entry.append(delta)
                                    } else {
                                        val text = event.opt(if (kind == "refusal") "refusal" else "text") as? String ?: return@synchronized
                                        if (text.contentEquals(entry)) return@synchronized
                                        entry.setLength(0)
                                        entry.append(text)
                                    }
                                    if (onPartial != null) {
                                        dirty = true
                                        if (firstChunk) {
                                            firstChunk = false
                                            checkpoint()
                                        } else if (scheduled == null) {
                                            scheduled = checkpoints.schedule({
                                                synchronized(parts) { scheduled = null; checkpoint() }
                                            }, 750, TimeUnit.MILLISECONDS)
                                        }
                                    }
                                }
                            }
                        }
                        data.setLength(0)
                        eventName = null
                    } else if (line.startsWith("data:")) {
                        data.append(line.substringAfter("data:").removePrefix(" ")).append('\n')
                    } else if (line.startsWith("event:")) {
                        eventName = line.substringAfter("event:").removePrefix(" ").takeIf(String::isNotEmpty)
                    }
                }
            }
            throw ApiProblem(ErrorCode.CHT_134.line(), code = "stream_interrupted", requestId = requestId)
        } finally {
            synchronized(parts) { scheduled?.cancel(false); checkpoint() }
        }
    }

    fun unlabeled(body: ByteArray, type: String?, requestId: String? = null, onPartial: ((String) -> Unit)? = null): JSONObject {
        if (body.size > MAX_BYTES) throw ApiProblem(ErrorCode.CHT_551.line(), requestId = requestId)
        val start = String(body, 0, minOf(body.size, 64), Charsets.UTF_8).trimStart('﻿', ' ', '\t', '\r', '\n')
        if (start.startsWith("event:") || start.startsWith("data:") || start.startsWith(":")) {
            return read((body + "\n\n".toByteArray()).inputStream(), requestId, onPartial)
        }
        val json = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        if (json != null) {
            if (json.optString("object") == "response" || json.optJSONArray("output") != null) {
                return when (json.optString("status").ifEmpty { "completed" }) {
                    "completed" -> json
                    "incomplete" -> {
                        if (onPartial != null) visibleText(json).takeIf(String::isNotEmpty)?.let(onPartial)
                        throw incomplete(json, requestId)
                    }
                    "failed" -> throw failure(json, null, requestId)
                    else -> throw ApiProblem(ErrorCode.CHT_036.line(), requestId = requestId)
                }
            }
            if (json.optJSONObject("error") != null || json.has("detail")) throw failure(json, 200, requestId)
        }
        val named = type?.takeIf { it.matches(Regex("[A-Za-z0-9!#$&^_.+/-]{1,80}(;.{0,80})?")) } ?: "형식 표시 없음"
        throw ApiProblem(ErrorCode.CHT_037.line(named), requestId = requestId)
    }

    private fun incomplete(response: JSONObject?, requestId: String?) = ApiProblem(
        if (response?.optJSONObject("incomplete_details")?.optString("reason") == "max_output_tokens")
            ErrorCode.CHT_136.line()
        else ErrorCode.CHT_036.line(),
        code = "response.incomplete", requestId = requestId
    )

    private fun visibleText(response: JSONObject): String = buildList<String> {
        val output = response.optJSONArray("output") ?: return@buildList
        for (i in 0 until output.length()) {
            val content = output.optJSONObject(i)?.optJSONArray("content") ?: continue
            for (j in 0 until content.length()) {
                val part = content.optJSONObject(j) ?: continue
                val field = when (part.optString("type")) {
                    "output_text" -> "text"
                    "refusal" -> "refusal"
                    else -> continue
                }
                (part.opt(field) as? String)?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
    }.joinToString("\n\n")

    fun failure(body: JSONObject, status: Int?, requestId: String? = null): ApiProblem {
        val error = body.optJSONObject("error") ?: body
        val code = (error.opt("code") as? String)?.takeIf { it.matches(Regex("[a-zA-Z0-9_.-]{1,100}")) }
        fun line(value: Any?) = (value as? String)?.trim()?.lineSequence()?.firstOrNull()?.trimEnd()?.take(160)?.takeIf(String::isNotEmpty)
        val param = line(error.opt("param"))
        var diagnose = status == 400
        val said: ErrorLine = when (code) {
            "subscription_sharing_usage_limit_exceeded" -> ErrorCode.CHT_104.line()
            "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable" ->
                ErrorCode.CHT_105.line()
            "subscription_sharing_user_not_eligible" -> ErrorCode.CHT_106.line()
            "subscription_sharing_unsupported_capability" -> when (param?.substringBefore('[')?.substringBefore('.')) {
                "input" -> ErrorCode.CHT_107.line()
                "model" -> ErrorCode.CHT_108.line()
                "reasoning" -> ErrorCode.CHT_109.line()
                else -> {
                    diagnose = true
                    ErrorCode.CHT_110.line()
                }
            }
            "subscription_sharing_route_not_supported" -> ErrorCode.CHT_111.line()
            "subscription_sharing_invalid_user" -> ErrorCode.CHT_112.line()
            "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context" ->
                ErrorCode.CHT_113.line()
            else -> {
                diagnose = true
                when (status ?: 0) {
                    401 -> ErrorCode.CHT_114.line()
                    403 -> ErrorCode.CHT_115.line()
                    429 -> ErrorCode.CHT_116.line()
                    in 500..599 -> ErrorCode.CHT_117.line()
                    else -> ErrorCode.CHT_118.line()
                }
            }
        }
        var suffix = ""
        if (diagnose) (line(error.opt("message")) ?: line(body.opt("detail")))?.let { suffix += " 서버: $it" }
        if (param != null) suffix += " (param=$param)"
        val usageUrl = USAGE_URL.takeIf { code == "subscription_sharing_usage_limit_exceeded" || status == 429 }
        return ApiProblem(said, suffix, code, usageUrl, requestId)
    }
}
