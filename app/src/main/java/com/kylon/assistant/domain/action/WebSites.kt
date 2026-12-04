package com.kylon.assistant.domain.action

import java.net.URLEncoder
import kotlin.math.max
import kotlin.math.min

object WebSites {
    private val known = mapOf(
        "네이버" to "https://www.naver.com",
        "네이바" to "https://www.naver.com",
        "유튜브" to "https://www.youtube.com",
        "유튭" to "https://www.youtube.com",
        "너튜브" to "https://www.youtube.com",
        "구글" to "https://www.google.com",
        "다음" to "https://www.daum.net",
        "쿠팡" to "https://www.coupang.com",
        "깃허브" to "https://github.com",
        "깃헙" to "https://github.com",
        "네이버증권" to "https://finance.naver.com",
        "네이버지도" to "https://map.naver.com",
        "네이버웹툰" to "https://comic.naver.com",
        "인스타그램" to "https://www.instagram.com",
        "인스타" to "https://www.instagram.com",
        "넷플릭스" to "https://www.netflix.com",
        "티빙" to "https://www.tving.com",
        "지메일" to "https://mail.google.com"
    )
    private val domain = Regex("^(https?://)?[\\w-]+(\\.[\\w-]+)+(/\\S*)?$", RegexOption.IGNORE_CASE)

    /** 리스트에서 가장 유사한 사이트 주소를 찾는다 (임계값 0.5 이상) */
    fun exact(site: String): String? {
        val key = site.replace(" ", "").lowercase()
        if (key.isEmpty()) return null
        known[key]?.let { return it }
        if (domain.matches(site.trim())) return site.trim()

        // 포함 관계 우선 확인
        known.entries.firstOrNull { it.key.contains(key) || key.contains(it.key) }
            ?.let { return it.value }

        // 편집 거리(Levenshtein) 기반 유사도 최고점 매칭
        val best = known.entries.maxByOrNull { similarity(key, it.key) }
        return if (best != null && similarity(key, best.key) >= 0.5) best.value else null
    }

    fun resolve(site: String?, inferred: String?): String? {
        val name = site?.trim().orEmpty()
        exact(name)?.let { return it }
        inferred?.trim()?.takeIf { domain.matches(it) }?.let { return it }
        if (name.isEmpty()) return null
        return "https://www.google.com/search?q=" + URLEncoder.encode(name, "UTF-8")
    }

    private fun similarity(a: String, b: String): Double {
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                dp[j] = if (a[i - 1] == b[j - 1]) prev else 1 + min(prev, min(dp[j], dp[j - 1]))
                prev = temp
            }
        }
        return 1.0 - (dp[b.length].toDouble() / maxLen)
    }
}