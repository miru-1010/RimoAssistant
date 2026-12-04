package com.kylon.assistant.domain.action

enum class Channel(val label: String) { SMS("문자"), KAKAO("카카오톡") }

data class Recipient(val name: String, val phone: String)

data class PendingMessage(
    val recipient: Recipient,
    val channel: Channel,
    val body: String,
    val id: Long = System.nanoTime(),
    val createdAt: Long = System.currentTimeMillis()
) {
    fun question(): String {
        if (body.isBlank()) return "${recipient.name}님께 뭐라고 보낼까요?"
        val preview = if (body.length > 100) body.take(100) + " 이하 생략" else body
        return "${recipient.name}님께 ${channel.label}으로 '$preview'라고 이렇게 보낼까요?"
            .replace("문자으로", "문자로")
    }
}

interface MessageGateway {
    suspend fun findDeviceContacts(name: String): List<Recipient>
    /** 결과 안내 문구를 반환 */
    suspend fun send(message: PendingMessage): String
}