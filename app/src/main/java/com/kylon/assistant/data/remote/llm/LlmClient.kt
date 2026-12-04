package com.kylon.assistant.data.remote.llm

import com.kylon.assistant.data.remote.rotator.AllKeysCoolingDownException
import com.kylon.assistant.data.remote.rotator.ApiHttpException
import com.kylon.assistant.data.remote.rotator.KeyProvider
import com.kylon.assistant.data.remote.rotator.MultiKeyRotator
import com.kylon.assistant.data.remote.rotator.NoKeyConfiguredException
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
import kotlinx.serialization.json.JsonNull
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
    private val model: String = DEFAULT_MODEL,
    private val provider: KeyProvider = KeyProvider.GEMINI,
    private val customBaseUrl: String = "",
    private val providerConfigs: Map<KeyProvider, ProviderConfig> = emptyMap(),
    private val autoRouteEnabled: Boolean = false,
    private val fastProvider: KeyProvider = provider,
    private val complexProvider: KeyProvider = provider,
    private val onRouteSelected: ((isComplex: Boolean, config: ProviderConfig) -> Unit)? = null
) {
    data class ProviderConfig(
        val provider: KeyProvider,
        val model: String,
        val customBaseUrl: String = ""
    )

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
        if (!autoRouteEnabled) {
            val active = resolveConfig(provider)
            onRouteSelected?.invoke(false, active)
            return executeWithConfig(active, systemPrompt, contents, tools)
        }

        val isComplex = isComplexRequest(extractLatestUserText(contents))
        val primaryTarget = if (isComplex) complexProvider else fastProvider
        val fallbackTarget = if (isComplex) fastProvider else complexProvider

        val primaryConfig = resolveConfig(primaryTarget)
        return try {
            onRouteSelected?.invoke(isComplex, primaryConfig)
            executeWithConfig(primaryConfig, systemPrompt, contents, tools)
        } catch (e: NoKeyConfiguredException) {
            if (fallbackTarget != primaryTarget && rotator.availableKeyCount(fallbackTarget) > 0) {
                val fallbackConfig = resolveConfig(fallbackTarget)
                onRouteSelected?.invoke(isComplex, fallbackConfig)
                executeWithConfig(fallbackConfig, systemPrompt, contents, tools)
            } else {
                throw e
            }
        } catch (e: AllKeysCoolingDownException) {
            if (fallbackTarget != primaryTarget && rotator.availableKeyCount(fallbackTarget) > 0) {
                val fallbackConfig = resolveConfig(fallbackTarget)
                onRouteSelected?.invoke(isComplex, fallbackConfig)
                executeWithConfig(fallbackConfig, systemPrompt, contents, tools)
            } else {
                throw e
            }
        }
    }

    private fun resolveConfig(target: KeyProvider): ProviderConfig {
        val stored = providerConfigs[target]
        if (stored != null) {
            return stored.copy(model = stored.model.trim().ifEmpty { target.defaultModel })
        }
        val fallbackModel = if (target == provider) model.trim().ifEmpty { target.defaultModel } else target.defaultModel
        val fallbackUrl = if (target == provider) customBaseUrl else target.defaultBaseUrl
        return ProviderConfig(target, fallbackModel, fallbackUrl)
    }

    private suspend fun executeWithConfig(
        config: ProviderConfig,
        systemPrompt: String,
        contents: List<JsonObject>,
        tools: JsonArray
    ): LlmResult {
        val resolvedModel = config.model.trim().ifEmpty { config.provider.defaultModel }
        return if (config.provider == KeyProvider.GEMINI) {
            generateGemini(systemPrompt, contents, tools, resolvedModel)
        } else {
            generateOpenAiCompatible(config, systemPrompt, contents, tools, resolvedModel)
        }
    }

    private fun extractLatestUserText(contents: List<JsonObject>): String {
        for (i in contents.indices.reversed()) {
            val item = contents[i]
            val role = (item["role"] as? JsonPrimitive)?.contentOrNull ?: continue
            if (role != "user") continue
            val parts = item["parts"] as? JsonArray ?: continue
            val text = parts.mapNotNull { partEl ->
                ((partEl as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull
            }.joinToString(" ").trim()
            if (text.isNotEmpty()) return text
        }
        return ""
    }

    private fun isComplexRequest(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        if (clean.length >= 65 || clean.contains('\n')) return true

        val lower = clean.lowercase()
        return COMPLEX_KEYWORDS.any { keyword -> lower.contains(keyword) }
    }

    private suspend fun generateGemini(
        systemPrompt: String,
        contents: List<JsonObject>,
        tools: JsonArray,
        resolvedModel: String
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
                if (resolvedModel.contains("2.5")) {
                    put("thinkingConfig", buildJsonObject { put("thinkingBudget", 0) })
                }
            })
        }.toString()

        val url = "$BASE_URL/models/$resolvedModel:generateContent"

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
        return parseGemini(raw)
    }

    private suspend fun generateOpenAiCompatible(
        config: ProviderConfig,
        systemPrompt: String,
        contents: List<JsonObject>,
        tools: JsonArray,
        resolvedModel: String
    ): LlmResult {
        val baseUrl = config.customBaseUrl.trim()
            .ifEmpty { config.provider.defaultBaseUrl }
            .trimEnd('/')
        require(baseUrl.startsWith("http")) {
            "API 서버 주소(https://...)를 입력해 주세요."
        }

        val openAiMessages = buildOpenAiMessages(systemPrompt, contents)
        val openAiTools = buildOpenAiTools(tools)

        val payload = buildJsonObject {
            put("model", resolvedModel)
            put("messages", openAiMessages)
            put("temperature", 0.2)
            put("max_tokens", 1024)
            if (openAiTools.isNotEmpty()) {
                put("tools", openAiTools)
                put("tool_choice", "auto")
            }
        }.toString()

        val url = "$baseUrl/chat/completions"

        val raw = rotator.execute(config.provider) { apiKey ->
            val res = http.post(url) {
                header("Authorization", "Bearer $apiKey")
                if (config.provider == KeyProvider.OPENROUTER) {
                    header("HTTP-Referer", "https://rimo.assistant")
                    header("X-Title", "RimoAssistant")
                }
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            val body = res.bodyAsText()
            if (!res.status.isSuccess()) throw ApiHttpException(res.status.value, body)
            body
        }
        return parseOpenAi(raw)
    }

    private fun buildOpenAiMessages(
        systemPrompt: String,
        contents: List<JsonObject>
    ): JsonArray {
        val pendingCallIdsByName = mutableMapOf<String, ArrayDeque<String>>()
        var callSeq = 0

        return buildJsonArray {
            if (systemPrompt.isNotBlank()) {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                })
            }

            for (item in contents) {
                val rawRole = (item["role"] as? JsonPrimitive)?.contentOrNull ?: "user"
                val role = if (rawRole == "model") "assistant" else "user"
                val parts = item["parts"] as? JsonArray ?: continue

                val textChunks = mutableListOf<String>()
                val toolCallsArray = mutableListOf<JsonObject>()
                val toolResponses = mutableListOf<Pair<String, JsonElement>>()

                for (partEl in parts) {
                    val part = partEl as? JsonObject ?: continue
                    val fc = part["functionCall"] as? JsonObject
                    val fr = part["functionResponse"] as? JsonObject
                    val txt = (part["text"] as? JsonPrimitive)?.contentOrNull

                    when {
                        fc != null -> {
                            val fnName = (fc["name"] as? JsonPrimitive)?.contentOrNull ?: continue
                            val argsObj = fc["args"] as? JsonObject ?: JsonObject(emptyMap())
                            val callId = "call_${++callSeq}_$fnName"
                            pendingCallIdsByName.getOrPut(fnName) { ArrayDeque() }.addLast(callId)

                            toolCallsArray += buildJsonObject {
                                put("id", callId)
                                put("type", "function")
                                put("function", buildJsonObject {
                                    put("name", fnName)
                                    put("arguments", json.encodeToString(JsonObject.serializer(), argsObj))
                                })
                            }
                        }
                        fr != null -> {
                            val fnName = (fr["name"] as? JsonPrimitive)?.contentOrNull ?: "tool"
                            val respEl = fr["response"] ?: JsonObject(emptyMap())
                            toolResponses += fnName to respEl
                        }
                        txt != null -> textChunks += txt
                    }
                }

                if (toolCallsArray.isNotEmpty()) {
                    add(buildJsonObject {
                        put("role", "assistant")
                        val joined = textChunks.joinToString("").trim()
                        if (joined.isEmpty()) put("content", JsonNull) else put("content", joined)
                        put("tool_calls", JsonArray(toolCallsArray))
                    })
                } else if (textChunks.isNotEmpty()) {
                    add(buildJsonObject {
                        put("role", role)
                        put("content", textChunks.joinToString(""))
                    })
                }

                for ((fnName, respEl) in toolResponses) {
                    val matchedId = pendingCallIdsByName[fnName]?.removeFirstOrNull()
                        ?: "call_${++callSeq}_$fnName"
                    add(buildJsonObject {
                        put("role", "tool")
                        put("tool_call_id", matchedId)
                        put("content", json.encodeToString(JsonElement.serializer(), respEl))
                    })
                }
            }
        }
    }

    private fun buildOpenAiTools(geminiDeclarations: JsonArray): JsonArray = buildJsonArray {
        for (declEl in geminiDeclarations) {
            val decl = declEl as? JsonObject ?: continue
            val name = (decl["name"] as? JsonPrimitive)?.contentOrNull ?: continue
            val desc = (decl["description"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val rawParams = decl["parameters"] ?: buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {})
            }
            val normalizedParams = normalizeJsonSchema(rawParams)

            add(buildJsonObject {
                put("type", "function")
                put("function", buildJsonObject {
                    put("name", name)
                    put("description", desc)
                    put("parameters", normalizedParams)
                })
            })
        }
    }

    private fun normalizeJsonSchema(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(
            element.mapValues { (k, v) ->
                if (k == "type" && v is JsonPrimitive && v.isString) {
                    JsonPrimitive(v.content.lowercase())
                } else {
                    normalizeJsonSchema(v)
                }
            }
        )
        is JsonArray -> JsonArray(element.map { normalizeJsonSchema(it) })
        else -> element
    }

    private fun parseGemini(raw: String): LlmResult {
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

    private fun parseOpenAi(raw: String): LlmResult {
        val root = json.parseToJsonElement(raw) as? JsonObject ?: return LlmResult(null, emptyList())
        val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        val message = choice?.get("message") as? JsonObject ?: return LlmResult(null, emptyList())

        val text = (message["content"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
        val calls = mutableListOf<ToolCallRequest>()
        val toolCalls = message["tool_calls"] as? JsonArray

        if (toolCalls != null) {
            for (tcEl in toolCalls) {
                val tc = tcEl as? JsonObject ?: continue
                val fn = tc["function"] as? JsonObject ?: continue
                val name = (fn["name"] as? JsonPrimitive)?.contentOrNull ?: continue
                val argsElement = fn["arguments"]
                val argsObj = when (argsElement) {
                    is JsonObject -> argsElement
                    is JsonPrimitive -> runCatching {
                        json.parseToJsonElement(argsElement.content) as? JsonObject
                    }.getOrNull() ?: JsonObject(emptyMap())
                    else -> JsonObject(emptyMap())
                }
                calls += ToolCallRequest(name, argsObj)
            }
        }
        return LlmResult(text, calls)
    }

    companion object {
        const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val DEFAULT_MODEL = "gemini-2.5-flash"

        private val COMPLEX_KEYWORDS = listOf(
            "분석", "비교", "차이", "장단점", "원인", "이유", "설명", "자세히",
            "전략", "계획", "추천", "요약", "정리", "작성", "써줘", "초안",
            "기획", "번역", "코드", "코딩", "함수", "에러", "디버깅",
            "계산", "수식", "통계", "리포트", "보고서", "이메일", "자기소개서", "자소서",
            "python", "kotlin", "java", "sql", "html", "css", "javascript"
        )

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
                connectTimeoutMillis = 4_000
                requestTimeoutMillis = 15_000
                socketTimeoutMillis = 15_000
            }
        }
    }
}
