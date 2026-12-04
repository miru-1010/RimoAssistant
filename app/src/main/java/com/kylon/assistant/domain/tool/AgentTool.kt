package com.kylon.assistant.domain.tool

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

object ToolNames {
    const val NAVIGATE_MAP = "navigate_map"
    const val MANAGE_ROUTINE = "manage_routine"
    const val MANAGE_MEMORY = "manage_memory"
    const val SAVE_CONTACT = "save_contact"
    const val SEND_MESSAGE = "send_message"
    const val LAUNCH_APP = "launch_app"
}

data class GeoPoint(val lat: Double, val lng: Double)

enum class TravelMode { WALK, TRANSIT, CAR }

/** 3단계(system 계층)에서 Context 기반으로 구현한다. 공식 API·Intent·딥링크만 사용. */
interface SystemActions {
    suspend fun currentLocation(): GeoPoint?
    suspend fun geocode(query: String): GeoPoint?
    fun openNaverRoute(origin: GeoPoint, dest: GeoPoint, destName: String, mode: TravelMode): Boolean
    fun openNaverSearch(query: String): Boolean
    fun openWebsite(url: String): Boolean
    fun launchApp(appName: String): Boolean
    fun setAlarm(hour: Int, minute: Int, label: String?): Boolean
    fun setTimer(seconds: Int, label: String?): Boolean
}

data class ToolSpec(
    val name: String,
    val description: String,
    val parameters: JsonObject
)

sealed interface ToolInvocation {
    data class NavigateMap(
        val destination: String,
        val origin: String?,
        val mode: String
    ) : ToolInvocation

    data class ManageRoutine(
        val action: String,
        val title: String?,
        val cycle: String?,
        val dayOfWeek: Int?,
        val dayOfMonth: Int?,
        val month: Int?,
        val time: String?
    ) : ToolInvocation

    data class ManageMemory(
        val action: String,
        val key: String?,
        val value: String?
    ) : ToolInvocation

    data class SaveContact(
        val name: String,
        val phone: String,
        val alias: String?
    ) : ToolInvocation

    data class DraftMessage(
        val recipient: String,
        val channel: String,
        val body: String
    ) : ToolInvocation

    data class LaunchApp(
        val action: String,
        val appName: String?,
        val hour: Int?,
        val minute: Int?,
        val seconds: Int?,
        val label: String?,
        val site: String? = null,
        val url: String? = null
    ) : ToolInvocation

    data class Invalid(val name: String, val reason: String) : ToolInvocation
}

private fun JsonObject.optString(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

private fun JsonObject.optInt(key: String): Int? =
    (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }

object AgentTools {

    private fun strProp(desc: String, enum: List<String>? = null): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", desc)
        if (enum != null) put("enum", JsonArray(enum.map { JsonPrimitive(it) }))
    }

    private fun intProp(desc: String): JsonObject = buildJsonObject {
        put("type", "integer")
        put("description", desc)
    }

    private fun objSchema(props: Map<String, JsonObject>, required: List<String>): JsonObject =
        buildJsonObject {
            put("type", "object")
            put("properties", JsonObject(props))
            if (required.isNotEmpty()) put("required", JsonArray(required.map { JsonPrimitive(it) }))
        }

    val specs: List<ToolSpec> = listOf(
        ToolSpec(
            name = ToolNames.NAVIGATE_MAP,
            description = "목적지까지 길찾기를 네이버 지도에서 연다. 이동수단 미지정 시 mode는 auto.",
            parameters = objSchema(
                mapOf(
                    "destination" to strProp("목적지 이름 또는 별칭"),
                    "origin" to strProp("출발지 이름 또는 별칭. 생략하면 현재 위치"),
                    "mode" to strProp("이동수단. 명시 없으면 auto", listOf("auto", "walk", "transit", "car"))
                ),
                listOf("destination")
            )
        ),
        ToolSpec(
            name = ToolNames.MANAGE_ROUTINE,
            description = "주/월/년 반복 루틴 등록, 목록 조회, 다음 1회 스킵.",
            parameters = objSchema(
                mapOf(
                    "action" to strProp("수행할 작업", listOf("register", "list", "skip_once")),
                    "title" to strProp("루틴 이름. register, skip_once에 필요"),
                    "cycle" to strProp("반복 주기. register에 필요", listOf("weekly", "monthly", "yearly")),
                    "day_of_week" to intProp("요일 월=1 ... 일=7. weekly에 필요"),
                    "day_of_month" to intProp("일(1~31). monthly, yearly에 필요"),
                    "month" to intProp("월(1~12). yearly에 필요"),
                    "time" to strProp("시각 HH:mm (24시간제). register에 필요")
                ),
                listOf("action")
            )
        ),
        ToolSpec(
            name = ToolNames.MANAGE_MEMORY,
            description = "별칭·기억 저장, 단건 조회, 전체 조회. 예: key=집, value=서울시 ... 주소.",
            parameters = objSchema(
                mapOf(
                    "action" to strProp("수행할 작업", listOf("save", "get", "list")),
                    "key" to strProp("별칭 또는 기억 이름. save, get에 필요"),
                    "value" to strProp("저장할 내용. save에 필요")
                ),
                listOf("action")
            )
        ),
        ToolSpec(
            name = ToolNames.SAVE_CONTACT,
            description = "사람의 전화번호를 연락처에 저장.",
            parameters = objSchema(
                mapOf(
                    "name" to strProp("이름"),
                    "phone" to strProp("전화번호"),
                    "alias" to strProp("별칭")
                ),
                listOf("name", "phone")
            )
        ),
        ToolSpec(
            name = ToolNames.SEND_MESSAGE,
            description = "문자/카카오톡 초안 작성. 앱이 사용자 확인 후 발송한다.",
            parameters = objSchema(
                mapOf(
                    "recipient" to strProp("받는 사람"),
                    "channel" to strProp("수단", listOf("sms", "kakao")),
                    "body" to strProp("사용자가 말한 내용 그대로. 없으면 생략")
                ),
                listOf("recipient", "channel")
            )
        ),
        ToolSpec(
            name = ToolNames.LAUNCH_APP,
            description = "앱 실행, 웹사이트 열기, 알람 설정, 타이머 설정.",
            parameters = objSchema(
                mapOf(
                    "action" to strProp("수행할 작업", listOf("open_app", "open_website", "set_alarm", "set_timer")),
                    "app_name" to strProp("실행할 앱 이름. open_app에 필요"),
                    "site" to strProp("사이트 이름. open_website에 필요"),
                    "url" to strProp("사이트 URL. 확실할 때만"),
                    "hour" to intProp("알람 시(0~23). set_alarm에 필요"),
                    "minute" to intProp("알람 분(0~59). set_alarm에 필요"),
                    "seconds" to intProp("타이머 길이(초). set_timer에 필요"),
                    "label" to strProp("알람/타이머 이름. 선택")
                ),
                listOf("action")
            )
        )
    )

    /** Gemini `tools[0].functionDeclarations` 에 그대로 들어가는 배열. */
    fun functionDeclarations(): JsonArray = JsonArray(
        specs.map { spec ->
            buildJsonObject {
                put("name", spec.name)
                put("description", spec.description)
                put("parameters", spec.parameters)
            }
        }
    )

    fun parse(name: String, args: JsonObject): ToolInvocation = when (name) {
        ToolNames.NAVIGATE_MAP -> {
            val dest = args.optString("destination")
            if (dest == null) {
                ToolInvocation.Invalid(name, "목적지가 없습니다.")
            } else {
                ToolInvocation.NavigateMap(
                    destination = dest,
                    origin = args.optString("origin"),
                    mode = args.optString("mode") ?: "auto"
                )
            }
        }

        ToolNames.MANAGE_ROUTINE -> {
            val action = args.optString("action")
            if (action == null) {
                ToolInvocation.Invalid(name, "작업 종류가 없습니다.")
            } else {
                ToolInvocation.ManageRoutine(
                    action = action,
                    title = args.optString("title"),
                    cycle = args.optString("cycle"),
                    dayOfWeek = args.optInt("day_of_week"),
                    dayOfMonth = args.optInt("day_of_month"),
                    month = args.optInt("month"),
                    time = args.optString("time")
                )
            }
        }

        ToolNames.MANAGE_MEMORY -> {
            val action = args.optString("action")
            if (action == null) {
                ToolInvocation.Invalid(name, "작업 종류가 없습니다.")
            } else {
                ToolInvocation.ManageMemory(
                    action = action,
                    key = args.optString("key"),
                    value = args.optString("value")
                )
            }
        }

        ToolNames.SAVE_CONTACT -> {
            val n = args.optString("name")
            val p = args.optString("phone")
            if (n == null || p == null) ToolInvocation.Invalid(name, "이름과 번호가 필요합니다.")
            else ToolInvocation.SaveContact(n, p, args.optString("alias"))
        }

        ToolNames.SEND_MESSAGE -> {
            val r = args.optString("recipient")
            val c = args.optString("channel")
            if (r == null || c == null) ToolInvocation.Invalid(name, "받는 사람과 수단이 필요합니다.")
            else ToolInvocation.DraftMessage(r, c, args.optString("body").orEmpty())
        }

        ToolNames.LAUNCH_APP -> {
            val appName = args.optString("app_name")
            val site = args.optString("site")
            val action = args.optString("action")
                ?: when {
                    site != null -> "open_website"
                    appName != null -> "open_app"
                    else -> null
                }
            if (action == null) {
                ToolInvocation.Invalid(name, "작업 종류가 없습니다.")
            } else {
                ToolInvocation.LaunchApp(
                    action = action,
                    appName = appName,
                    hour = args.optInt("hour"),
                    minute = args.optInt("minute"),
                    seconds = args.optInt("seconds"),
                    label = args.optString("label"),
                    site = site,
                    url = args.optString("url")
                )
            }
        }

        else -> ToolInvocation.Invalid(name, "알 수 없는 도구입니다.")
    }
}