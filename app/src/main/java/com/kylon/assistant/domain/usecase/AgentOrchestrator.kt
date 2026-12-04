package com.kylon.assistant.domain.usecase

import com.kylon.assistant.data.local.KylonDao
import com.kylon.assistant.data.local.entity.MemoryEntity
import com.kylon.assistant.data.local.entity.PlaceEntity
import com.kylon.assistant.data.local.entity.RoutineEntity
import com.kylon.assistant.data.remote.llm.LlmClient
import com.kylon.assistant.data.remote.rotator.NoKeyConfiguredException
import com.kylon.assistant.domain.action.Channel
import com.kylon.assistant.domain.action.WebSites
import com.kylon.assistant.domain.prompt.KylonSystemPrompt
import com.kylon.assistant.domain.tool.AgentTools
import com.kylon.assistant.domain.tool.GeoPoint
import com.kylon.assistant.domain.tool.SystemActions
import com.kylon.assistant.domain.tool.ToolInvocation
import com.kylon.assistant.domain.tool.TravelMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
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
    private val messageFlow: MessageFlow,
    private val showRouteCard: (RouteCardRequest) -> Boolean = { false }
) {
    suspend fun handle(rawInput: String): String {
        val text = stripWakeWord(rawInput)
        if (text.isBlank()) return "요청 내용을 입력해 주세요."
        messageFlow.handle(text)?.let { return it }
        tryWebsite(text)?.let { return it }
        tryTimer(text)?.let { return it }
        tryAlarm(text)?.let { return it }
        tryRoute(text)?.let { return it }
        tryLaunch(text)?.let { return it }
        return handleWithLlm(text)
    }

    // ---------- 로컬 즉답 ----------

    private fun stripWakeWord(s: String): String =
        s.replace(Regex("^\\s*(?:헤이\\s*리모|리모야)[\\s,.!?]*"), "").trim()

    private val webRegex = Regex(
        "^(.+?)\\s*(?:(?:웹\\s*사이트|사이트|홈페이지|웹)(?:으로|로|에)?\\s*(?:접속|열어|띄워|켜|들어가)|접속)(?:\\s*해)?(?:\\s*(?:줘|줄래|주세요))?[.!]?$"
    )

    private fun tryWebsite(text: String): String? {
        val site = webRegex.find(text)?.groupValues?.get(1)?.trim() ?: return null
        val url = WebSites.exact(site) ?: return null // 모르는 이름은 LLM이 추론
        return openSite(site, url)
    }

    private fun openSite(label: String, url: String): String =
        if (actions.openWebsite(url)) "$label 사이트를 열었습니다."
        else "사이트를 열지 못했습니다. 브라우저에서 직접 접속해 주세요."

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
            dao.observeFavoriteRouteTargets().first().map { FavoritePlace(it.name, GeoPoint(it.latitude, it.longitude)) }
        }.getOrDefault(emptyList())

    private fun modeLabel(mode: TravelMode): String = when (mode) {
        TravelMode.WALK -> "도보"
        TravelMode.TRANSIT -> "대중교통"
        TravelMode.CAR -> "자차"
    }

    private suspend fun navigate(
        destQuery: String,
        explicit: TravelMode?,
        originQuery: String? = null
    ): String {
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
        val origin: GeoPoint
        val originName: String
        val from = originQuery?.trim()?.takeUnless { it.isBlank() || it == "현재 위치" || it == "여기" }
        if (from == null) {
            origin = actions.currentLocation()
                ?: return "현재 위치를 확인하지 못했습니다. 위치 권한과 GPS를 확인하시거나, 네이버 지도에서 목적지를 검색할까요?"
            originName = "현재 위치"
        } else {
            val found = lookupPlace(from)
            if (found.candidates.size > 1) {
                return "'$from'에 해당하는 장소가 여러 곳입니다. 어느 곳인가요? " +
                    found.candidates.joinToString(" / ") { it.name }
            }
            origin = found.place?.let { GeoPoint(it.latitude, it.longitude) }
                ?: actions.geocode(from)
                ?: return "출발지 '$from' 위치를 찾지 못했습니다. 정확한 주소나 상호명을 알려주세요."
            originName = found.place?.name ?: from
        }
        val meters = haversineMeters(origin.lat, origin.lng, dest.lat, dest.lng)
        val mode = explicit ?: if (meters <= 800.0) TravelMode.WALK else TravelMode.TRANSIT
        val request = RouteCardRequest(
            origin = origin,
            originName = originName,
            destination = dest,
            destinationName = destName,
            mode = mode,
            favorites = loadFavorites()
        )
        if (showRouteCard(request)) {
            return "${destName}까지 직선거리 약 ${formatDistance(meters)}, ${modeLabel(mode)} 기준 안내 카드를 열었습니다."
        }
        return if (actions.openNaverRoute(origin, dest, destName, mode))
            "${destName}까지 직선거리 약 ${formatDistance(meters)}, 네이버 지도에서 ${modeLabel(mode)} 경로를 열었습니다."
        else "네이버 지도를 열지 못했습니다. 앱 설치 여부를 확인해 주세요."
    }

    // ---------- LLM ----------

    private suspend fun handleWithLlm(text: String): String {
        val result: LlmClient.LlmResult = try {
            llm.generate(
                systemPrompt = KylonSystemPrompt.build(nowText(), memorySummary()),
                contents = listOf(LlmClient.userContent(text))
            )
        } catch (e: NoKeyConfiguredException) {
            return "API 키가 없습니다. 설정에서 Gemini API 키를 저장해 주세요."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return "응답을 받지 못했습니다. API 키와 네트워크 상태를 확인하신 뒤 다시 시도해 주세요."
        }

        if (result.toolCalls.isEmpty()) {
            return result.text ?: "응답이 비어 있습니다. 다시 말씀해 주세요."
        }

        val replies = mutableListOf<String>()
        for (call in result.toolCalls) {
            replies += try {
                execute(AgentTools.parse(call.name, call.args))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "요청을 실행하지 못했습니다. 잠시 후 다시 시도해 주세요."
            }
        }
        return replies.joinToString("\n")
    }

    private fun nowText(): String {
        val now = LocalDateTime.now()
        val dow = now.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.KOREAN)
        return "${now.toLocalDate()} ($dow) ${"%02d:%02d".format(now.hour, now.minute)}"
    }

    private suspend fun memorySummary(): String =
        runCatching { dao.getAllMemories() }.getOrDefault(emptyList())
            .take(30)
            .joinToString("\n") { "${it.key}=${it.value}" }
            .ifBlank { "없음" }

    private suspend fun execute(call: ToolInvocation): String = when (call) {
        is ToolInvocation.NavigateMap -> navigate(call.destination, parseMode(call.mode), call.origin)
        is ToolInvocation.ManageRoutine -> manageRoutine(call)
        is ToolInvocation.ManageMemory -> manageMemory(call)
        is ToolInvocation.SaveContact -> messageFlow.saveContact(call.name, call.phone, call.alias)
        is ToolInvocation.DraftMessage -> messageFlow.draft(
            call.recipient, if (call.channel == "kakao") Channel.KAKAO else Channel.SMS, call.body
        )
        is ToolInvocation.LaunchApp -> launch(call)
        is ToolInvocation.Invalid -> "${call.reason} 다시 말씀해 주세요."
    }

    private fun launch(call: ToolInvocation.LaunchApp): String = when (call.action) {
        "open_app" -> call.appName?.let { launchReply(it, null) } ?: "실행할 앱 이름을 알려주세요."
        "open_website" -> WebSites.resolve(call.site, call.url)
            ?.let { openSite(call.site ?: it, it) } ?: "열 사이트를 알려주세요."
        "set_alarm" -> {
            val h = call.hour
            val m = call.minute ?: 0
            if (h == null || h !in 0..23 || m !in 0..59) "알람 시각을 알려주세요."
            else setAlarmReply(h, m, call.label)
        }
        "set_timer" -> {
            val sec = call.seconds
            if (sec == null || sec <= 0) "타이머 시간을 알려주세요."
            else setTimerReply(sec, call.label)
        }
        else -> "요청을 이해하지 못했습니다. 다시 말씀해 주세요."
    }

    // ---------- 루틴 ----------

    private suspend fun manageRoutine(call: ToolInvocation.ManageRoutine): String =
        when (call.action) {
            "list" -> {
                val all = dao.getAllRoutines()
                if (all.isEmpty()) "등록된 루틴이 없습니다."
                else all.joinToString("\n") { "${it.id}. ${it.title} (${it.timeString}, ${it.rrule})" }
            }
            "register" -> registerRoutine(call)
            "skip_once" -> skipRoutine(call.title)
            else -> "루틴 요청을 이해하지 못했습니다. 다시 말씀해 주세요."
        }

    private suspend fun registerRoutine(call: ToolInvocation.ManageRoutine): String {
        val title = call.title ?: return "루틴 이름을 알려주세요."
        val match = call.time?.let { Regex("(\\d{1,2}):(\\d{2})").matchEntire(it) }
            ?: return "루틴 시간을 알려주세요."
        val hour = match.groupValues[1].toInt()
        val minute = match.groupValues[2].toInt()
        if (hour > 23 || minute > 59) return "루틴 시간을 다시 알려주세요."

        val day = call.dayOfMonth?.takeIf { it in 1..31 }
        val rrule = when (call.cycle) {
            "weekly" -> {
                val d = call.dayOfWeek?.takeIf { it in 1..7 } ?: return "무슨 요일인가요?"
                "FREQ=WEEKLY;BYDAY=${WEEKDAYS[d - 1]}"
            }
            "monthly" -> "FREQ=MONTHLY;BYMONTHDAY=${day ?: return "매월 며칠인가요?"}"
            "yearly" -> {
                val month = call.month?.takeIf { it in 1..12 } ?: return "몇 월인가요?"
                "FREQ=YEARLY;BYMONTH=$month;BYMONTHDAY=${day ?: return "며칠인가요?"}"
            }
            else -> return "반복 주기를 알려주세요. 매주, 매월, 매년 중 하나입니다."
        }
        dao.insertRoutine(
            RoutineEntity(
                title = title,
                rrule = rrule,
                timeString = "%02d:%02d".format(hour, minute)
            )
        )
        return "$title 루틴을 등록했습니다."
    }

    private suspend fun skipRoutine(title: String?): String {
        if (title == null) return "건너뛸 루틴 이름을 알려주세요."
        val matches = dao.searchRoutines(title)
        if (matches.isEmpty()) return "해당 루틴을 찾지 못했습니다. 루틴 목록을 보여드릴까요?"
        if (matches.size > 1) {
            return "어느 루틴인가요? " + matches.take(3)
                .mapIndexed { i, r -> "${i + 1}) ${r.title} ${r.timeString}" }
                .joinToString(" / ")
        }
        val routine = matches.first()
        val date = nextDate(routine)
            ?: return "다음 일정을 계산하지 못했습니다. 루틴을 다시 등록해 주세요."
        dao.addSkippedDate(routine.id, date.toString())
        return "${routine.title} 루틴을 $date 하루 건너뜁니다."
    }

    /** 아직 지나지 않았고 건너뛰지 않은 가장 가까운 실행일 */
    private fun nextDate(routine: RoutineEntity): LocalDate? {
        val rule = routine.rrule.split(';').associate {
            it.substringBefore('=') to it.substringAfter('=', "")
        }
        val days = rule["BYDAY"]?.split(',')
        val monthDay = rule["BYMONTHDAY"]?.toIntOrNull()
        val month = rule["BYMONTH"]?.toIntOrNull()
        val today = LocalDate.now()
        val time = runCatching { LocalTime.parse(routine.timeString) }.getOrNull()
        val first = if (time != null && time <= LocalTime.now()) today.plusDays(1) else today
        // 2월 29일 루틴까지 찾을 수 있도록 8년 범위
        return (0L..2922L).asSequence()
            .map { first.plusDays(it) }
            .firstOrNull { d ->
                (days == null || WEEKDAYS[d.dayOfWeek.value - 1] in days) &&
                    (monthDay == null || d.dayOfMonth == monthDay) &&
                    (month == null || d.monthValue == month) &&
                    d.toString() !in routine.skippedDates
            }
    }

    // ---------- 기억 ----------

    private suspend fun manageMemory(call: ToolInvocation.ManageMemory): String =
        when (call.action) {
            "save" -> saveMemory(call.key, call.value)
            "get" -> {
                val key = call.key
                if (key == null) "조회할 항목 이름을 알려주세요."
                else dao.getMemoryByKey(key)?.value ?: "$key 항목에 저장된 내용이 없습니다."
            }
            "list" -> {
                val all = dao.getAllMemories()
                if (all.isEmpty()) "저장된 기억이 없습니다."
                else all.joinToString("\n") { "${it.key}: ${it.value}" }
            }
            else -> "기억 요청을 이해하지 못했습니다. 다시 말씀해 주세요."
        }

    private suspend fun saveMemory(key: String?, value: String?): String {
        if (key == null) return "저장할 항목 이름을 알려주세요."
        if (value == null) return "저장할 내용을 알려주세요."
        val now = System.currentTimeMillis()
        val existing = dao.getMemoryByKey(key)
        dao.upsertMemory(
            existing?.copy(value = value, updatedAt = now)
                ?: MemoryEntity(key = key, value = value, updatedAt = now)
        )
        return "$key 항목을 기억했습니다."
    }

    private companion object {
        val WEEKDAYS = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")
    }
}
