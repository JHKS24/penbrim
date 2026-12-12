package kr.penlens.provider

import org.json.JSONArray
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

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
                if (total > MAX_BYTES) throw ApiProblem("ChatGPT 응답이 너무 커요.", requestId = requestId)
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
                                throw ApiProblem("ChatGPT 응답을 읽지 못했어요.", requestId = requestId)
                            }
                            val type = event.optString("type").takeIf(String::isNotEmpty) ?: eventName
                            if (eventName != null && eventName != "message" && type != eventName) {
                                throw ApiProblem("ChatGPT 응답 이벤트가 올바르지 않아요.", requestId = requestId)
                            }
                            when (type) {
                                "response.completed" -> {
                                    val response = event.optJSONObject("response")
                                        ?: throw ApiProblem("ChatGPT 최종 응답이 없어요.", requestId = requestId)
                                    val status = response.optString("status")
                                    if (status.isNotEmpty() && status != "completed") {
                                        throw ApiProblem("ChatGPT 응답이 완료되지 않았어요.", requestId = requestId)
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
            throw ApiProblem("ChatGPT 응답이 완료되기 전에 연결이 끊겼어요.", code = "stream_interrupted", requestId = requestId)
        } finally {
            synchronized(parts) { scheduled?.cancel(false); checkpoint() }
        }
    }

    fun unlabeled(body: ByteArray, type: String?, requestId: String? = null, onPartial: ((String) -> Unit)? = null): JSONObject {
        if (body.size > MAX_BYTES) throw ApiProblem("ChatGPT 응답이 너무 커요.", requestId = requestId)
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
                    else -> throw ApiProblem("ChatGPT 응답이 완료되지 않았어요.", requestId = requestId)
                }
            }
            if (json.optJSONObject("error") != null || json.has("detail")) throw failure(json, 200, requestId)
        }
        val named = type?.takeIf { it.matches(Regex("[A-Za-z0-9!#$&^_.+/-]{1,80}(;.{0,80})?")) } ?: "형식 표시 없음"
        throw ApiProblem("ChatGPT가 읽을 수 없는 형식($named)으로 답했어요. 잠시 뒤 다시 시도해 주세요.", requestId = requestId)
    }

    private fun incomplete(response: JSONObject?, requestId: String?) = ApiProblem(
        if (response?.optJSONObject("incomplete_details")?.optString("reason") == "max_output_tokens")
            "ChatGPT가 응답을 끝내지 못했어요. 질문을 나누거나 추론 강도를 낮춰 주세요."
        else "ChatGPT 응답이 완료되지 않았어요.",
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
        var message = when (code) {
            "subscription_sharing_usage_limit_exceeded" -> "ChatGPT 플랜 사용 한도에 도달했어요. ChatGPT 사용량 설정을 확인해 주세요."
            "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable" ->
                "ChatGPT 사용 가능 상태를 확인하지 못했어요. 잠시 뒤 다시 시도해 주세요."
            "subscription_sharing_user_not_eligible" -> "현재 계정 또는 워크스페이스에서는 ChatGPT 플랜 연결을 사용할 수 없어요."
            "subscription_sharing_unsupported_capability" -> when (param?.substringBefore('[')?.substringBefore('.')) {
                "input" -> "현재 ChatGPT 모델에서 이 입력을 처리할 수 없어요. 입력 형식이나 모델을 바꿔 주세요."
                "model" -> "현재 ChatGPT 연결에서 이 모델을 사용할 수 없어요. 모델을 다시 선택해 주세요."
                "reasoning" -> "현재 ChatGPT 모델이 이 추론 설정을 지원하지 않아요. 자동으로 바꿔 주세요."
                else -> {
                    diagnose = true
                    "현재 ChatGPT 연결에서 이 요청의 일부 기능을 사용할 수 없어요."
                }
            }
            "subscription_sharing_route_not_supported" -> "현재 ChatGPT 연결이 이 요청 경로를 허용하지 않아요."
            "subscription_sharing_invalid_user" -> "ChatGPT 계정 연결을 확인하지 못했어요. 설정에서 계정 상태를 확인해 주세요."
            "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context" ->
                "현재 연결에 ChatGPT 플랜을 사용할 권한이 없어요. 승인 상태를 확인해 주세요."
            else -> {
                diagnose = true
                when (status ?: 0) {
                    401 -> "ChatGPT 로그인 또는 허용 권한을 확인해 주세요."
                    403 -> "현재 ChatGPT 계정이나 정책에서 이 요청을 허용하지 않아요."
                    429 -> "ChatGPT 요청 한도에 도달했어요. 사용량 설정을 확인해 주세요."
                    in 500..599 -> "ChatGPT에 일시적으로 연결할 수 없어요. 잠시 뒤 다시 시도해 주세요."
                    else -> "ChatGPT 요청을 완료하지 못했어요."
                }
            }
        }
        if (diagnose) (line(error.opt("message")) ?: line(body.opt("detail")))?.let { message += " 서버: $it" }
        if (param != null) message += " (param=$param)"
        val usageUrl = USAGE_URL.takeIf { code == "subscription_sharing_usage_limit_exceeded" || status == 429 }
        return ApiProblem(message, code, usageUrl, requestId)
    }
}
