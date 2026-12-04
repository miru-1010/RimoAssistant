package com.kylon.assistant.data.remote.rotator

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

enum class KeyProvider(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val keyPlaceholder: String
) {
    GEMINI(
        id = "gemini",
        displayName = "Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-2.5-flash",
        keyPlaceholder = "AIza..."
    ),
    GROQ(
        id = "groq",
        displayName = "Groq",
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        defaultModel = "llama-3.3-70b-versatile",
        keyPlaceholder = "gsk_..."
    ),
    OPENROUTER(
        id = "openrouter",
        displayName = "OpenRouter",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "google/gemini-2.0-flash-001",
        keyPlaceholder = "sk-or-..."
    ),
    OPENAI(
        id = "openai",
        displayName = "OpenAI",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        keyPlaceholder = "sk-..."
    ),
    CUSTOM(
        id = "custom",
        displayName = "직접 입력",
        defaultBaseUrl = "",
        defaultModel = "",
        keyPlaceholder = "API 키 입력"
    );

    companion object {
        fun fromId(id: String?): KeyProvider =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: GEMINI
    }
}

class ApiHttpException(val code: Int, val body: String) :
    IOException("HTTP $code: ${body.take(200)}")

class AllKeysCoolingDownException(
    val provider: KeyProvider,
    val retryAfterMs: Long,
    cause: Throwable?
) : IOException("모든 ${provider.displayName} 키가 쿨다운 중 (복구까지 ${retryAfterMs}ms)", cause)

class NoKeyConfiguredException(val provider: KeyProvider) :
    IllegalStateException("${provider.displayName} API 키가 설정되지 않았습니다.")

class MultiKeyRotator(
    geminiKeys: List<String> = emptyList(),
    groqKeys: List<String> = emptyList(),
    providerKeys: Map<KeyProvider, List<String>> = emptyMap(),
    private val cooldownMs: Long = 30_000L,
    private val callTimeoutMs: Long = 16_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private class Slot(val key: String) {
        @Volatile
        var cooldownUntil: Long = 0L
    }

    private class Pool(keys: List<String>) {
        val slots: List<Slot> = keys.map { it.trim() }.filter { it.isNotEmpty() }.distinct().map { Slot(it) }
        val cursor = AtomicInteger(0)
    }

    private val pools: Map<KeyProvider, Pool> = KeyProvider.entries.associateWith { provider ->
        val merged = when (provider) {
            KeyProvider.GEMINI -> geminiKeys + providerKeys[provider].orEmpty()
            KeyProvider.GROQ -> groqKeys + providerKeys[provider].orEmpty()
            else -> providerKeys[provider].orEmpty()
        }
        Pool(merged)
    }

    private fun acquire(pool: Pool): Slot? {
        val n = pool.slots.size
        if (n == 0) return null
        val now = nowMs()
        for (i in 0 until n) {
            val idx = Math.floorMod(pool.cursor.getAndIncrement(), n)
            val slot = pool.slots[idx]
            if (slot.cooldownUntil <= now) return slot
        }
        return null
    }

    private fun coolDown(slot: Slot) {
        slot.cooldownUntil = nowMs() + cooldownMs
    }

    fun availableKeyCount(provider: KeyProvider): Int {
        val now = nowMs()
        return pools.getValue(provider).slots.count { it.cooldownUntil <= now }
    }

    private fun soonestRecoveryMs(pool: Pool): Long {
        val now = nowMs()
        val soonest = pool.slots.minOfOrNull { it.cooldownUntil } ?: now
        return (soonest - now).coerceAtLeast(0L)
    }

    suspend fun <T> execute(provider: KeyProvider, block: suspend (apiKey: String) -> T): T {
        val pool = pools.getValue(provider)
        if (pool.slots.isEmpty()) throw NoKeyConfiguredException(provider)

        var lastError: Throwable? = null
        for (attempt in 0 until pool.slots.size) {
            val slot = acquire(pool) ?: break
            try {
                return withTimeout(callTimeoutMs) { block(slot.key) }
            } catch (e: TimeoutCancellationException) {
                coolDown(slot)
                lastError = e
            } catch (e: ApiHttpException) {
                if (e.code == 429) {
                    coolDown(slot)
                    lastError = e
                } else {
                    throw e
                }
            } catch (e: IOException) {
                coolDown(slot)
                lastError = e
            }
        }
        throw AllKeysCoolingDownException(provider, soonestRecoveryMs(pool), lastError)
    }
}
