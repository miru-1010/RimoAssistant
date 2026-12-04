package com.kylon.assistant.data.remote.rotator

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

enum class KeyProvider { GEMINI, GROQ }

class ApiHttpException(val code: Int, val body: String) :
    IOException("HTTP $code: ${body.take(200)}")

class AllKeysCoolingDownException(
    val provider: KeyProvider,
    val retryAfterMs: Long,
    cause: Throwable?
) : IOException("모든 ${provider.name} 키가 쿨다운 중 (복구까지 ${retryAfterMs}ms)", cause)

class NoKeyConfiguredException(val provider: KeyProvider) :
    IllegalStateException("${provider.name} API 키가 설정되지 않았습니다.")

class MultiKeyRotator(
    geminiKeys: List<String>,
    groqKeys: List<String> = emptyList(),
    private val cooldownMs: Long = 30_000L,
    private val callTimeoutMs: Long = 8_000L,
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

    private val pools: Map<KeyProvider, Pool> = mapOf(
        KeyProvider.GEMINI to Pool(geminiKeys),
        KeyProvider.GROQ to Pool(groqKeys)
    )

    /** 라운드 로빈으로 쿨다운 중이 아닌 다음 키를 고른다. 없으면 null. */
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

    /**
     * 키 하나로 [block]을 실행한다.
     * 429 / 타임아웃 / 네트워크 오류 시 해당 키를 쿨다운 격리하고 대기 없이 즉시 다음 키로 전환한다.
     * 그 외 HTTP 오류는 그대로 던진다.
     */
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