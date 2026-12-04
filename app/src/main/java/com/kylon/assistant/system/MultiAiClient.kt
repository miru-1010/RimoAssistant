package com.kylon.assistant.system

import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class AiProvider(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val keyPlaceholder: String
) {
    GEMINI(
        id = "gemini",
        displayName = "Google Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-2.5-flash",
        keyPlaceholder = "AIza..."
    ),
    GROQ(
        id = "groq",
        displayName = "Groq (무료·초고속)",
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        defaultModel = "llama-3.3-70b-versatile",
        keyPlaceholder = "gsk_..."
    ),
    OPENROUTER(
        id = "openrouter",
        displayName = "OpenRouter (통합)",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "google/gemini-2.0-flash-001",
        keyPlaceholder = "sk-or-..."
    ),
    OPENAI(
        id = "openai",
        displayName = "OpenAI (GPT)",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        keyPlaceholder = "sk-..."
    ),
    CUSTOM(
        id = "custom",
        displayName = "직접 입력 (호환 API)",
        defaultBaseUrl = "",
        defaultModel = "",
        keyPlaceholder = "API Key 입력"
    );

    companion object {
        fun fromId(id: String?): AiProvider =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: GEMINI
    }
}

data class AiChatMessage(
    val role: String, // "user" 또는 "assistant"
    val content: String
)

object MultiAiClient {

    suspend fun generateReply(
        provider: AiProvider,
        apiKey: String,
        model: String = "",
        customBaseUrl: String = "",
        systemPrompt: String = "",
        messages: List<AiChatMessage>,
        jsonMode: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        require(cleanKey.isNotEmpty()) { "${provider.displayName} API 키를 입력해 주세요." }

        val resolvedModel = model.trim().ifEmpty { provider.defaultModel }
        require(resolvedModel.isNotEmpty()) { "사용할 모델 이름을 입력해 주세요." }

        if (provider == AiProvider.GEMINI) {
            callGeminiNative(
                apiKey = cleanKey,
                model = resolvedModel,
                systemPrompt = systemPrompt,
                messages = messages,
                jsonMode = jsonMode
            )
        } else {
            val resolvedBaseUrl = customBaseUrl.trim()
                .ifEmpty { provider.defaultBaseUrl }
                .trimEnd('/')
            require(resolvedBaseUrl.startsWith("http")) {
                "올바른 API 서버 주소(https://...)를 입력해 주세요."
            }
            callOpenAiCompatible(
                provider = provider,
                baseUrl = resolvedBaseUrl,
                apiKey = cleanKey,
                model = resolvedModel,
                systemPrompt = systemPrompt,
                messages = messages,
                jsonMode = jsonMode
            )
        }
    }

    private fun callGeminiNative(
        apiKey: String,
        model: String,
        systemPrompt: String,
        messages: List<AiChatMessage>,
        jsonMode: Boolean
    ): String {
        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val body = JSONObject().apply {
            if (systemPrompt.isNotBlank()) {
                put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemPrompt))
                    )
                )
            }
            val contents = JSONArray()
            for (msg in messages) {
                val geminiRole = if (msg.role == "assistant") "model" else "user"
                contents.put(
                    JSONObject()
                        .put("role", geminiRole)
                        .put("parts", JSONArray().put(JSONObject().put("text", msg.content)))
                )
            }
            put("contents", contents)
            if (jsonMode) {
                put(
                    "generationConfig",
                    JSONObject().put("responseMimeType", "application/json")
                )
            }
        }

        val responseText = postJson(endpoint, body.toString(), emptyMap())
        val root = JSONObject(responseText)
        val candidates = root.optJSONArray("candidates")
            ?: throw IllegalStateException("Gemini 응답이 비어 있습니다.")
        val parts = candidates.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?: throw IllegalStateException("Gemini 응답 본문을 읽을 수 없습니다.")

        val reply = buildString {
            for (i in 0 until parts.length()) {
                append(parts.optJSONObject(i)?.optString("text").orEmpty())
            }
        }.trim()

        if (reply.isEmpty()) throw IllegalStateException("Gemini가 빈 응답을 반환했습니다.")
        return reply
    }

    private fun callOpenAiCompatible(
        provider: AiProvider,
        baseUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
        messages: List<AiChatMessage>,
        jsonMode: Boolean
    ): String {
        val endpoint = "$baseUrl/chat/completions"
        val msgArray = JSONArray()
        if (systemPrompt.isNotBlank()) {
            msgArray.put(
                JSONObject()
                    .put("role", "system")
                    .put("content", systemPrompt)
            )
        }
        for (msg in messages) {
            msgArray.put(
                JSONObject()
                    .put("role", msg.role)
                    .put("content", msg.content)
            )
        }

        val body = JSONObject().apply {
            put("model", model)
            put("messages", msgArray)
            if (jsonMode) {
                put("response_format", JSONObject().put("type", "json_object"))
            }
        }

        val headers = mutableMapOf(
            "Authorization" to "Bearer $apiKey"
        )
        if (provider == AiProvider.OPENROUTER) {
            headers["HTTP-Referer"] = "https://rimo.assistant"
            headers["X-Title"] = "RimoAssistant"
        }

        val responseText = postJson(endpoint, body.toString(), headers)
        val root = JSONObject(responseText)
        val reply = root.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content")
            .orEmpty()
            .trim()

        if (reply.isEmpty()) throw IllegalStateException("${provider.displayName} 응답이 비어 있습니다.")
        return reply
    }

    private fun postJson(
        urlString: String,
        jsonBody: String,
        extraHeaders: Map<String, String>
    ): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 45_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
        }

        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(jsonBody)
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (code !in 200..299) {
                val apiMsg = runCatching {
                    JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
                }.getOrDefault("")
                val friendly = when (code) {
                    401, 403 -> "API 키 인증에 실패했습니다. 키를 다시 확인해 주세요."
                    404 -> "모델 이름 또는 API 주소를 찾을 수 없습니다."
                    429 -> "요청 한도를 초과했거나 크레딧 잔액이 부족합니다."
                    else -> "API 오류 (HTTP $code)"
                }
                throw IllegalStateException(if (apiMsg.isNotBlank()) "$friendly ($apiMsg)" else friendly)
            }
            raw
        } finally {
            conn.disconnect()
        }
    }
}
