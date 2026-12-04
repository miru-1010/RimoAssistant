package com.kylon.assistant.data.remote.llm

import com.kylon.assistant.data.remote.rotator.ApiHttpException
import com.kylon.assistant.data.remote.rotator.KeyProvider
import com.kylon.assistant.data.remote.rotator.MultiKeyRotator
import com.kylon.assistant.domain.tool.AgentTools
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

class LlmClient(
    private val rotator: MultiKeyRotator,
    private val http: HttpClient = defaultHttpClient(),
    private val model: String = DEFAULT_MODEL
) {
    data class ToolCallRequest(val name: String, val args: JsonObject)

    data class LlmResult(
        val text: String?,
        val toolCalls: List<ToolCallRequest>
    )

    suspend fun generate(
        systemPrompt: String,
        contents: List<JsonObject>,
        tools: JsonArray = AgentTools.functionDeclarations()
    ): LlmResult {
        val payload = buildJsonObject {
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", systemPrompt) })
                })
            })
            put("contents", JsonArray(contents))
            put("tools", buildJsonArray {
                add(buildJsonObject { put("functionDeclarations", tools) })
            })
            put("toolConfig", buildJsonObject {
                put("functionCallingConfig", buildJsonObject { put("mode", "AUTO") })
            })
            put("generationConfig", buildJsonObject {
                put("temperature", 0.2)
                put("maxOutputTokens", 1024)
                // 2.5 Flash 계열 전용. 다른 모델로 바꾸면 이 블록을 제거하거나 조정할 것.
                put("thinkingConfig", buildJsonObject { put("thinkingBudget", 0) })
            })
        }.toString()

        val url = "$BASE_URL/models/$model:generateContent"

        val raw = rotator.execute(KeyProvider.GEMINI) { apiKey ->
            val res = http.post(url) {
                header("x-goog-api-key", apiKey)
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            val body = res.bodyAsText()
            if (!res.status.isSuccess()) throw ApiHttpException(res.status.value, body)
            body
        }
        return parse(raw)
    }

    private fun parse(raw: String): LlmResult {
        val root = json.parseToJsonElement(raw) as? JsonObject ?: return LlmResult(null, emptyList())
        val candidate = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
        val parts = ((candidate?.get("content") as? JsonObject)?.get("parts") as? JsonArray)
            ?: return LlmResult(null, emptyList())

        val texts = mutableListOf<String>()
        val calls = mutableListOf<ToolCallRequest>()

        for (part in parts) {
            val obj = part as? JsonObject ?: continue
            val isThought = (obj["thought"] as? JsonPrimitive)?.booleanOrNull == true
            val fc = obj["functionCall"] as? JsonObject
            if (fc != null) {
                val name = (fc["name"] as? JsonPrimitive)?.contentOrNull ?: continue
                val args = fc["args"] as? JsonObject ?: JsonObject(emptyMap())
                calls += ToolCallRequest(name, args)
            } else if (!isThought) {
                (obj["text"] as? JsonPrimitive)?.contentOrNull?.let { texts += it }
            }
        }
        val text = texts.joinToString("").trim().ifEmpty { null }
        return LlmResult(text, calls)
    }

    companion object {
        const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val DEFAULT_MODEL = "gemini-2.5-flash"

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun userContent(text: String): JsonObject = content("user", text)
        fun modelContent(text: String): JsonObject = content("model", text)

        private fun content(role: String, text: String): JsonObject = buildJsonObject {
            put("role", role)
            put("parts", buildJsonArray {
                add(buildJsonObject { put("text", text) })
            })
        }

        fun defaultHttpClient(): HttpClient = HttpClient(OkHttp) {
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 3_000
                requestTimeoutMillis = 7_000
                socketTimeoutMillis = 7_000
            }
        }
    }
}