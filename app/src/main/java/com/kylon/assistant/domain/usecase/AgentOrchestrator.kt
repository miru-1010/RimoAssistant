package com.kylon.assistant.domain.usecase

import com.kylon.assistant.data.local.KylonDao
import com.kylon.assistant.data.local.entity.MemoryEntity
import com.kylon.assistant.data.local.entity.PlaceEntity
import com.kylon.assistant.data.local.entity.RoutineEntity
import com.kylon.assistant.data.remote.llm.LlmClient
import com.kylon.assistant.domain.tool.GeoPoint
import com.kylon.assistant.domain.tool.SystemActions
import com.kylon.assistant.domain.tool.TravelMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class FavoritePlace(val name: String, val point: GeoPoint)

data class RouteCardRequest(
    val origin: GeoPoint,
    val originName: String,
    val destination: GeoPoint,
    val destinationName: String,
    val mode: TravelMode,
    val favorites: List<FavoritePlace>
)

fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
    val r = 6371000.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLng = Math.toRadians(lng2 - lng1)
    val a = sin(dLat / 2).pow(2) +
        cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2).pow(2)
    return 2 * r * asin(sqrt(a))
}

fun formatDistance(meters: Double): String =
    if (meters < 1000) "${meters.roundToInt()}m"
    else String.format(Locale.KOREA, "%.1fkm", meters / 1000.0)

class AgentOrchestrator(
    private val dao: KylonDao,
    private val llm: LlmClient,
    private val actions: SystemActions,
    private val showRouteCard: (RouteCardRequest) -> Boolean = { false }
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun handle(rawInput: String): String {
        val text = stripWakeWord(rawInput)
        if (text.isBlank()) return "요청 내용을 입력해 주세요."
        tryTimer(text)?.let { return it }
        tryAlarm(text)?.let { return it }
        tryRoute(text)?.let { return it }
        tryLaunch(text)?.let { return it }
        return handleWithLlm(text)
    }

    // ---------- 로컬 즉답 ----------

    private fun stripWakeWord(s: String): String =
        s.replace(Regex("^\\s*(?:헤이\\s*리모|리모야)[\\s,.!?]*"), "").trim()

    private fun tryTimer(text: String): String? {
        if (!text.contains("타이머") || Regex("취소|삭제|끄|해제").containsMatchIn(text)) return null
        val h = Regex("(\\d+)\\s*시간").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val m = Regex("(\\d+)\\s*분").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val s = Regex("(\\d+)\\s*초").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val total = h * 3600 + m * 60 + s
        if (total <= 0) return null
        return setTimerReply(total, null)
    }

    private fun setTimerReply(seconds: Int, label: String?): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        val desc = buildString {
            if (h > 0) append("${h}시간 ")
            if (m > 0) append("${m}분 ")
            if (s > 0) append("${s}초 ")
        }.trim()
        return if (actions.setTimer(seconds, label)) "$desc 타이머를 설정했습니다."
        else "타이머를 설정하지 못했습니다. 시계 앱에서 직접 설정해 주세요."
    }

    private fun tryAlarm(text: String): String? {
        if (!text.contains("알람") || Regex("취소|삭제|끄|해제|목록").containsMatchIn(text)) return null
        val now = LocalDateTime.now()
        Regex("(\\d{1,3})\\s*(분|시간)\\s*(?:뒤|후)").find(text)?.let { m ->
            val n = m.groupValues[1].toLong()
            val t = if (m.groupValues[2] == "분") now.plusMinutes(n) else now.plusHours(n)
            return setAlarmReply(t.hour, t.minute, null)
        }
        val m = Regex("(오전|오후|아침|저녁|밤|새벽)?\\s*(\\d{1,2})\\s*시\\s*(?:(\\d{1,2})\\s*분|(반))?")
            .find(text) ?: return null
        var h = m.groupValues[2].toInt()
        val min = when {
            m.groupValues[4].isNotEmpty() -> 30
            m.groupValues[3].isNotEmpty() -> m.groupValues[3].toInt()
            else -> 0
        }
        when (m.groupValues[1]) {
            "오후", "저녁", "밤" -> if (h < 12) h += 12
            "오전", "아침", "새벽" -> if (h == 12) h = 0
        }
        if (h > 23 || min > 59) return null
        return setAlarmReply(h, min, null)
    }

    private fun setAlarmReply(hour: Int, minute: Int, label: String?): String {
        val h12 = if (hour % 12 == 0) 12 else hour % 12
        val desc = "${if (hour < 12) "오전" else "오후"} ${h12}시" + if (minute > 0) " ${minute}분" else ""
        return if (actions.setAlarm(hour, minute, label)) "$desc 알람을 설정했습니다."
        else "알람을 설정하지 못했습니다. 시계 앱에서 직접 설정해 주세요."
    }

    private val routeRegex = Regex(
        "^(.+?)\\s*(?:까지|으로|로)?\\s*(?:가는\\s*길|길\\s*찾|길찾기|길\\s*안내|경로|어떻게\\s*가|가는\\s*방법)"
    )
    private val modeWords = Regex("도보로|걸어서|대중교통으로|대중교통|지하철로|버스로|자차로|자동차로|차로|운전해서")

    private suspend fun tryRoute(text: String): String? {
        val m = routeRegex.find(text) ?: return null
        val dest = m.groupValues[1].replace(modeWords, "").trim()
        if (dest.isBlank()) return null
        return navigate(dest, parseMode(text))
    }

    private fun tryLaunch(text: String): String? {
        if (Regex("알람|타이머").containsMatchIn(text)) return null
        val m = Regex("^(.{1,20}?)\\s*(?:앱\\s*)?(?:열어|실행|켜|띄워)").find(text) ?: return null
        val app = m.groupValues[1].trim()
        if (app.isBlank()) return null
        return launchReply(app, null)
    }

    private fun launchReply(app: String, okReply: String?): String =
        if (actions.launchApp(app)) okReply?.takeIf { it.isNotBlank() } ?: "$app 앱을 실행했습니다."
        else "$app 앱을 찾지 못했습니다. 앱 이름을 다시 알려주시거나 네이버에서 검색할까요?"

    private fun parseMode(s: String?): TravelMode? {
        if (s.isNullOrBlank()) return null
        val t = s.lowercase()
        return when {
            Regex("walk|도보|걸어").containsMatchIn(t) -> TravelMode.WALK
            Regex("transit|public|대중교통|버스|지하철").containsMatchIn(t) -> TravelMode.TRANSIT
            Regex("car|drive|자차|자동차|운전|차로").containsMatchIn(t) -> TravelMode.CAR
            else -> null
        }
    }

    // ---------- 길찾기 ----------

    private class PlaceLookup(val place: PlaceEntity?, val candidates: List<PlaceEntity>)

    private suspend fun lookupPlace(q: String): PlaceLookup {
        dao.findPlaceByExactName(q)?.let { return PlaceLookup(it, listOf(it)) }
        val byAlias = dao.findPlacesByExactAlias(q)
        return when (byAlias.size) {
            0 -> PlaceLookup(null, emptyList())
            1 -> PlaceLookup(byAlias[0], byAlias)
            else -> PlaceLookup(null, byAlias)
        }
    }

    private suspend fun loadFavorites(): List<FavoritePlace> =
        runCatching {
            dao.getFavoritePlaces().map { FavoritePlace(it.name, GeoPoint(it.latitude, it.longitude)) }
        }.getOrDefault(emptyList())

    private fun modeLabel(mode: TravelMode): String = when (mode) {
        TravelMode.WALK -> "도보"
        TravelMode.TRANSIT -> "대중교통"
        TravelMode.CAR -> "자차"
    }

    private suspend fun navigate(destQuery: String, explicit: TravelMode?): String {
        val q = destQuery.trim()
        val lookup = lookupPlace(q)
        if (lookup.candidates.size > 1) {
            return "'$q'에 해당하는 장소가 여러 곳입니다. 어느 곳인가요? " +
                lookup.candidates.joinToString(" / ") { it.name }
        }
        val destName: String
        val dest: GeoPoint
        val place = lookup.place
        if (place != null) {
            destName = place.name
            dest = GeoPoint(place.latitude, place.longitude)
        } else {
            val g = actions.geocode(q)
            if (g == null) {
                return if (actions.openNaverSearch(q)) "'$q' 위치를 찾지 못해 네이버 지도 검색으로 열었습니다."
                else "'$q' 위치를 찾지 못했습니다. 정확한 주소나 상호명을 알려주세요."
            }
            destName = q
            dest = g
        }
        val origin = actions.currentLocation()
            ?: return "현재 위치를 확인하지 못했습니다. 위치 권한과 GPS를 확인하시거나, 네이버 지도에서 목적지를 검색할까요?"
        val meters = haversineMeters(origin.latitude, origin.longitude, dest.latitude, dest.longitude)
        val mode = explicit ?: if (meters <= 800.0) TravelMode.WALK else TravelMode.TRANSIT
        val request = RouteCardRequest(
            origin = origin,
            originName = "현재 위치",
            destination = dest,
            destinationName = destName,
            mode = mode,
            favorites = loadFavorites()
        )
        if (showRouteCard(request)) {
            return "$destName까지 직선거리 약 ${formatDistance(meters)}, ${modeLabel(mode)} 기준 안내 카드를 열었습니다."
        }
        return if (actions.openNaverRoute(origin, dest, destName, mode))
            "$destName까지 직선거리 약 ${formatDistance(meters)}, 네이버 지도에서 ${modeLabel(mode)} 경로를 열었습니다."
        else "네이버 지도를 열지 못했습니다. 앱 설치 여부를 확인해 주세요."
    }

    // ---------- LLM ----------

    private suspend fun handleWithLlm(text: String): String {
        val raw = runCatching { llm.generate(SYSTEM_PROMPT, buildContext(text)) }
            .getOrElse { return "응답을 받지 못했습니다. API 키 상태를 확인하신 뒤 다시 시도해 주세요." }
        val root = parseJson(raw) ?: return raw.trim().ifBlank { "응답이 비어 있습니다. 다시 말씀해 주세요." }
        val reply = root.str("reply") ?: ""
        val action = root["action"] as? JsonObject ?: return reply.ifBlank { "요청을 이해하지 못했습니다. 다시 말씀해 주세요." }
        return runCatching { executeAction(action, reply) }
            .getOrElse { "요청을 실행하지 못했습니다. 잠시 후 다시 시도해 주세요." }
    }

    private suspend fun buildContext(text: String): String {
        val now = LocalDateTime.now()
        val dow = now.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.KOREAN)
        val memories = runCatching { dao.getAllMemories() }.getOrDefault(emptyList())
            .take(30).joinToString("; ") { "${it.key}=${it.value}" }
        val routines = runCatching { dao.getAllRoutines() }.getOrDefault(emptyList())
            .joinToString("\n") {
                "id=${it.id} | ${it.title} | ${it.timeString} | ${it.rrule} | 건너뜀=${it.skippedDates.joinToString(",")}"
            }
        return buildString {
            appendLine("[현재 시각] ${now.toLocalDate()} ($dow) ${"%02d:%02d".format(now.hour, now.minute)}")
            appendLine("[기억] ${memories.ifBlank { "없음" }}")
            appendLine("[루틴] ${routines.ifBlank { "없음" }}")
            append("[사용자 요청] $text")
        }
    }

    private fun parseJson(raw: String): JsonObject? {
        val s = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { json.parseToJsonElement(s.substring(start, end + 1)) as? JsonObject }.getOrNull()
    }

    private suspend fun executeAction(a: JsonObject, reply: String): String {
        return when (a.str("tool")) {
            "navigate_map" -> {
                val dest = a.str("destination") ?: return reply.ifBlank { "목적지를 알려주세요." }
                navigate(dest, parseMode(a.str("mode")))
            }
            "manage_routine" -> manageRoutine(a, reply)
            "manage_memory" -> manageMemory(a, reply)
            "launch_app" -> {
                val app = a.str("app") ?: return reply.ifBlank { "실행할 앱 이름을 알려주세요." }
                launchReply(app, reply)
            }
            "set_alarm" -> {
                val h = a.int("hour")
                val m = a.int("minute") ?: 0
                if (h == null || h !in 0..23 || m !in 0..59) return reply.ifBlank { "알람 시각을 알려주세요." }
                if (actions.setAlarm(h, m, a.str("label"))) reply.ifBlank { setAlarmReply(h, m, null) }
                else "알람을 설정하지 못했습니다. 시계 앱에서 직접 설정해 주세요."
            }
            "set_timer" -> {
                val sec = a.int("seconds")
                if (sec == null || sec <= 0) return reply.ifBlank { "타이머 시간을 알려주세요." }
                if (actions.setTimer(sec, a.str("label"))) reply.ifBlank { setTimerReply(sec, null) }
                else "타이머를 설정하지 못했습니다. 시계 앱에서 직접 설정해 주세요."
            }
            else -> reply.ifBlank { "요청을 이해하지 못했습니다. 다시 말씀해 주세요." }
        }
    }

    // ---------- 루틴 ----------

    private suspend fun manageRoutine(a: JsonObject, reply: String): String {
        return when (a.str("op")) {
            "list" -> {
                val all = dao.getAllRoutines()
                if (all.isEmpty()) "등록된 루틴이 없습니다."
                else all.joinToString("\n") { "${it.id}. ${it.title} (${it.timeString}, ${it.rrule})" }
            }
            "add" -> {
                val title = a.str("title") ?: return "루틴 이름을 알려주세요."
                val time = a.str("time") ?: return "루틴 시간을 알려주세요."
                val place = a.str("place")?.let { lookupPlace(it).place }
                dao.insertRoutine(
                    RoutineEntity(
                        id = 0,
                        title = title,
                        rrule = a.str("rrule") ?: "FREQ=DAILY",
                        timeString = time,
                        placeId = place?.id,
                        supplies = a.strList("supplies"),
                        preAlertMinutes = a.int("preAlertMinutes") ?: 0,
                        skippedDates = emptyList()
                    )
                )
                reply.ifBlank { "$title 루틴을 등록했습니다." }
            }
            "skip" -> {
                val all = dao.getAllRoutines()
                val idText = a.str("routineId")
                val title = a.str("title")
                val routine = all.firstOrNull { idText != null && it.id.toString() == idText }
                    ?: all.firstOrNull { title != null && it.title.contains(title) }
                if (routine == null) "해당 루틴을 찾지 못했습니다. 루틴 목록을 보여드릴까요?"
                else {
                    dao.addSkippedDate(routine.id, a.str("date") ?: LocalDate.now().toString())
                    reply.ifBlank { "${routine.title} 루틴을 해당 날짜에 건너뛰도록 설정했습니다." }
                }
            }
            else -> reply.ifBlank { "루틴 요청을 이해하지 못했습니다. 다시 말씀해 주세요." }
        }
    }

    // ---------- 기억 ----------

    private suspend fun manageMemory(a: JsonObject, reply: String): String {
        return when (a.str("op")) {
            "save" -> {
                val key = a.str("key") ?: return "저장할 항목 이름을 알려주세요."
                val value = a.str("value") ?: return "저장할 내용을 알려주세요."
                val now = System.currentTimeMillis()
                val existing = dao.getMemoryByKey(key)
                dao.upsertMemory(
                    existing?.copy(value = value, updatedAt = now)
                        ?: MemoryEntity(id = 0, key = key, value = value, updatedAt = now)
                )
                reply.ifBlank { "$key 항목을 기억했습니다." }
            }
            "get" -> {
                val key = a.str("key") ?: return "조회할 항목 이름을 알려주세요."
                dao.getMemoryByKey(key)?.value ?: "$key 항목에 저장된 내용이 없습니다."
            }
            "list" -> {
                val all = dao.getAllMemories()
                if (all.isEmpty()) "저장된 기억이 없습니다."
                else all.joinToString("\n") { "${it.key}: ${it.value}" }
            }
            else -> reply.ifBlank { "기억 요청을 이해하지 못했습니다. 다시 말씀해 주세요." }
        }
    }

    // ---------- JSON 헬퍼 ----------

    private fun JsonObject.str(k: String): String? =
        (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }

    private fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.strList(k: String): List<String> =
        (this[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()

    private companion object {
        val SYSTEM_PROMPT = """
당신은 1인용 모바일 AI 비서 '리모(RIMO)'입니다.
말투: 호칭 생략, 감탄사·사과·이모지·부연 설명 없이 건조하고 담백한 존댓말. reply는 결과와 확인 질문만 1~2문장.
실행은 아래 tool로만 요청합니다. 다른 앱 제어와 메시지 전송은 하지 않습니다.
확인 규칙:
1) 되돌릴 수 있고 사용자에게만 영향이 있으면 확인 없이 바로 실행하고 한 줄로 보고합니다.
2) 외부에 영향이 있으면 tool을 none으로 두고 초안을 보여준 뒤 "보낼까요?"라고 묻습니다.
3) 대상이 모호하면 tool을 none으로 두고 선택지를 제시합니다.
4) 실패하거나 불가능하면 대안을 함께 제시합니다.
이동수단: 사용자가 명시하지 않으면 mode는 null입니다(앱이 직선거리 800m 이하 도보, 초과 대중교통으로 결정).
출력은 JSON 객체 하나만, 코드블록과 설명 없이:
{"reply":"...","action":{"tool":"none"}}
tool별 필드:
- navigate_map: destination(문자열), mode("walk"|"transit"|"car"|null)
- manage_routine: op("add"|"list"|"skip"), title, rrule(RFC5545 예: FREQ=WEEKLY;BYDAY=MO,WE), time("HH:mm"), place(장소명 또는 null), supplies(문자열 배열), preAlertMinutes(정수), routineId(정수), date("yyyy-MM-dd")
- manage_memory: op("save"|"get"|"list"), key, value
- launch_app: app
- set_alarm: hour, minute, label
- set_timer: seconds, label
reply는 실행 성공 시 사용자에게 그대로 보여줄 보고 문장이며, 확인이 필요하면 질문 문장입니다.
        """.trimIndent()
    }
}