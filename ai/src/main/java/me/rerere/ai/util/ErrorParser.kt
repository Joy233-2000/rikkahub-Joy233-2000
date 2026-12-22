package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

class HttpException(
    message: String
) : RuntimeException(message)

/** 错误正文最多露多长：够看清服务端说了什么，又不至于把整页 HTML 甩进提示 */
private const val MAX_ERROR_BODY_CHARS = 500

/**
 * 把失败响应的正文转成可读的异常；解不出来就原样退回一段正文，不再抛解析异常。
 *
 * 有的服务商 / 网关出错时会把 JSON 包进流式格式（`data:{"error":...}`），以前直接拿去解析，
 * 解析异常会把真正的错误顶掉，界面只剩一串看不懂的 JSON 报错；这里先剥掉流式外壳再解析。
 */
fun parseErrorBody(bodyRaw: String?): HttpException? {
    val raw = bodyRaw?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val payload = stripSsePrefix(raw)
    val parsed = runCatching { Json.parseToJsonElement(payload) }.getOrNull()
    val detail = parsed?.let { runCatching { it.parseErrorDetail() }.getOrNull() }
    // 解析出来的和兜底原文统一截断：服务端偶尔甩一整页 HTML 或超长报错
    val message = (detail?.message?.takeIf { it.isNotBlank() } ?: raw).trim()
    return HttpException(message.take(MAX_ERROR_BODY_CHARS))
}

/**
 * 剥掉流式响应的外壳：整段只有 `data:` / `event:` / `id:` / `retry:` / 注释行时，
 * 把各条 `data:` 的内容拼回去；不是流式格式就原样返回。
 */
internal fun stripSsePrefix(raw: String): String {
    val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val dataLines = lines.filter { it.startsWith("data:") }
    if (dataLines.isEmpty()) return raw
    val sseFields = listOf("data:", "event:", "id:", "retry:", ":")
    if (!lines.all { line -> sseFields.any { line.startsWith(it) } }) return raw
    return dataLines.joinToString("\n") { it.removePrefix("data:").trimStart() }.trim()
}

fun JsonElement.parseErrorDetail(): HttpException {
    return when (this) {
        is JsonObject -> {
            // 尝试获取常见的错误字段
            val errorFields = listOf("error", "detail", "message", "description")

            // 查找第一个存在的错误字段
            val foundField = errorFields.firstOrNull { this[it] != null }

            if (foundField != null) {
                // 递归解析找到的字段值
                this[foundField]!!.parseErrorDetail()
            } else {
                // 如果没有找到任何错误字段，序列化整个对象
                HttpException(Json.encodeToString(JsonElement.serializer(), this))
            }
        }

        is JsonArray -> {
            if (this.isEmpty()) {
                HttpException("Unknown error: Empty JSON array")
            } else {
                // 递归解析数组的第一个元素
                this.first().parseErrorDetail()
            }
        }

        is JsonPrimitive -> {
            // 对于基本类型，直接使用其内容
            HttpException(this.jsonPrimitive.content)
        }

        else -> {
            // 其他情况，序列化整个元素
            HttpException(Json.encodeToString(JsonElement.serializer(), this))
        }
    }
}
