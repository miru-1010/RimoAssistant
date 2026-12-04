package com.kylon.assistant.domain.usecase

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kylon.assistant.data.local.ContactDao
import com.kylon.assistant.data.local.entity.ContactEntity
import com.kylon.assistant.domain.action.*

class MessageFlow(private val dao: ContactDao, private val gateway: MessageGateway) {

    var pending by mutableStateOf<PendingMessage?>(null)
        private set

    private val saveRegex = Regex(
        "^(.+?)\\s*(?:의\\s*)?(?:전화\\s*|휴대폰\\s*|핸드폰\\s*)?번호(?:는|를)?\\s*(\\+?\\d[\\d\\- ]{7,}\\d)" +
            "\\s*(?:이야|야|이에요|예요|입니다|(?:로\\s*)?(?:저장|기억).*)?[.!]?$"
    )
    private val aliasRegex = Regex("^(.+?)\\s*(?:의\\s*)?(?:별명|별칭)은\\s*(.+?)(?:이야|야)[.!]?$")
    private val sendRegex = Regex(
        "^(.+?)(?:한테|에게|께)\\s*(.+?)\\s*(?:보내|전송해)(?:\\s*(?:줘|줄래|주세요))?[.!?]?$"
    )
    private val channelWord = "(?:카카오톡|카톡|문자|메시지)(?:\\s*메시지)?(?:으로|로|를)?"
    private val quoted = Regex("['\"‘“](.+)['\"’”]")

    private val yes = setOf("응", "어", "네", "예", "그래", "좋아", "보내", "보내줘", "응보내", "응보내줘", "그래보내", "전송", "전송해")
    private val no = setOf("아니", "아니야", "아니요", "취소", "취소해", "취소해줘", "보내지마", "하지마", "안돼")

    /** 메시지·연락처 관련이면 응답, 아니면 null */
    suspend fun handle(text: String): String? {
        pending?.let { p ->
            val word = text.replace(Regex("[\\s,.!?~]"), "")
            val expired = System.currentTimeMillis() - p.createdAt > 120_000L
            when {
                expired -> pending = null
                word in no -> return cancel(p.id)
                p.body.isBlank() -> return setPending(p.copy(body = text.trim()))
                word in yes -> return confirm(p.id)
                else -> pending = null // 다른 요청이면 대기 메시지는 폐기
            }
        }
        saveRegex.find(text)?.let { return saveContact(it.groupValues[1], it.groupValues[2], null) }
        aliasRegex.find(text)?.let { m ->
            // 저장된 연락처가 아니면 일반 기억 처리로 넘긴다
            val contact = dao.findByName(m.groupValues[1].trim()) ?: return null
            return saveContact(contact.name, contact.phone, m.groupValues[2])
        }
        val m = sendRegex.find(text) ?: return null
        val rest = m.groupValues[2]
        if (!Regex("카카오톡|카톡|문자|메시지").containsMatchIn(rest)) return null
        val q = quoted.find(rest)
        val outside = if (q != null) rest.removeRange(q.range) else rest
        val channel = if (Regex("카카오톡|카톡").containsMatchIn(outside)) Channel.KAKAO else Channel.SMS
        val body = q?.groupValues?.get(1) ?: rest
            .replace(Regex("^$channelWord\\s*|\\s*$channelWord$"), "")
            .replace(Regex("\\s*(?:이라고|라고)$"), "")
        return draft(m.groupValues[1], channel, body)
    }

    suspend fun saveContact(rawName: String, rawPhone: String, alias: String?): String {
        val name = rawName.trim().removeSuffix("님")
        val phone = rawPhone.filter { it.isDigit() || it == '+' }
        if (name.isEmpty() || phone.length < 8) return "이름과 전화번호를 다시 알려주세요."
        val old = dao.findByName(name)
        val aliases = (old?.aliases.orEmpty() + listOfNotNull(alias?.trim())).distinct()
        dao.upsert(ContactEntity(old?.id ?: 0L, name, phone, aliases))
        return "$name 연락처를 저장했습니다."
    }

    /** 초안만 만든다. 발송은 confirm()에서만 한다. */
    suspend fun draft(who: String, channel: Channel, body: String): String {
        pending = null
        val trimmed = who.trim()
        val names = listOf(trimmed, trimmed.removeSuffix("님")).distinct()
        var found = names.firstNotNullOfOrNull { dao.findByName(it) }
            ?.let { listOf(Recipient(it.name, it.phone)) }
            ?: names.flatMap { dao.findByAlias(it) }.map { Recipient(it.name, it.phone) }
        if (found.isEmpty()) found = gateway.findDeviceContacts(names.last())
        found = found.distinctBy { it.phone.filter(Char::isDigit) }
        return when {
            found.isEmpty() -> "'$trimmed' 연락처를 찾지 못했습니다. 번호를 알려주시거나 연락처 권한을 확인해 주세요."
            found.size > 1 -> "연락처가 여러 개입니다. " +
                found.take(3).mapIndexed { i, r -> "${i + 1}) ${r.name} ${r.phone}" }.joinToString(" / ") +
                " 정확한 이름으로 다시 요청하거나 번호를 저장해 주세요."
            else -> setPending(PendingMessage(found[0], channel, body.trim()))
        }
    }

    private fun setPending(p: PendingMessage): String {
        pending = p
        return p.question()
    }

    suspend fun confirm(id: Long): String {
        val p = pending?.takeIf { it.id == id && it.body.isNotBlank() }
            ?: return "보낼 메시지가 없습니다."
        pending = null // 중복 발송 방지
        return gateway.send(p)
    }

    fun cancel(id: Long): String {
        if (pending?.id != id) return "취소할 메시지가 없습니다."
        pending = null
        return "발송을 취소했습니다."
    }
}