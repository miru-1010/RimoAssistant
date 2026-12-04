package com.kylon.assistant

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.kylon.assistant.data.local.KylonDao
import com.kylon.assistant.data.local.KylonDatabase
import com.kylon.assistant.data.remote.llm.LlmClient
import com.kylon.assistant.data.remote.rotator.MultiKeyRotator
import com.kylon.assistant.domain.usecase.AgentOrchestrator
import com.kylon.assistant.domain.usecase.RouteCardRequest
import com.kylon.assistant.presentation.main.ChatMessage
import com.kylon.assistant.system.actions.AndroidSystemActions
import com.kylon.assistant.system.audio.VoiceAssistantEngine
import com.kylon.assistant.system.overlay.AssistantOverlayService
import com.kylon.assistant.system.overlay.RouteOverlayService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 화면(MainActivity)과 대기 서비스가 함께 쓰는 객체. 메인 스레드에서 사용합니다. */
object RimoRuntime {

    private const val PREFS = "rimo_prefs"
    private const val KEY_GEMINI = "gemini_keys"
    private const val KEY_TTS = "tts_enabled"

    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var dao: KylonDao
    private lateinit var actions: AndroidSystemActions
    // 키를 다시 저장해도 HTTP 클라이언트는 하나만 재사용
    private val httpClient by lazy { LlmClient.defaultHttpClient() }
    private lateinit var orchestrator: AgentOrchestrator
    private var initialized = false

    private val scope = MainScope()
    private val mutex = Mutex()
    private var pendingCount = 0
    private var engine: VoiceAssistantEngine? = null

    val messages = mutableStateListOf<ChatMessage>()
    var isLoading by mutableStateOf(false)
        private set
    var keysText by mutableStateOf("")
        private set
    var keyCount by mutableIntStateOf(0)
        private set

    var isServiceRunning by mutableStateOf(false)
    var isUiAlive = false

    /** 대기 서비스가 설정하는 콜백 */
    var onVoiceFatal: (() -> Unit)? = null

    val voice: VoiceAssistantEngine
        get() = engine ?: VoiceAssistantEngine(appContext).also { created ->
            created.setTtsEnabled(prefs.getBoolean(KEY_TTS, true))
            created.onError = ::showNotice
            created.onWakeLoopFatal = { onVoiceFatal?.invoke() }
            created.onWakeDetected = {
                if (shouldUseOverlay()) AssistantOverlayService.showListening(appContext)
            }
            created.onFollowUpEmpty = { AssistantOverlayService.onListeningCancelled() }
            created.onSpeechFinished = { AssistantOverlayService.onSpeechFinished() }
            engine = created
        }

    fun init(context: Context) {
        if (initialized) return
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        dao = KylonDatabase.getInstance(appContext).kylonDao()
        actions = AndroidSystemActions(appContext)
        val saved = prefs.getString(KEY_GEMINI, "").orEmpty()
        keysText = saved
        applyKeys(parseKeys(saved))

        messages.add(ChatMessage("리모입니다. 요청을 입력해 주세요.", false))
        initialized = true
    }

    fun submit(text: String, showOverlay: Boolean = shouldUseOverlay()) {
        messages.add(ChatMessage(text, true))
        pendingCount++
        isLoading = true
        scope.launch {
            mutex.withLock {
                if (showOverlay) AssistantOverlayService.showThinking(appContext)
                val reply = runCatching {
                    withContext(Dispatchers.Default) { orchestrator.handle(text) }
                }.getOrElse { "요청 처리 중 오류가 발생했습니다. 다시 시도해 주세요." }
                messages.add(ChatMessage(reply, false))
                val speaking = engine?.speak(reply) == true
                if (showOverlay) {
                    AssistantOverlayService.showReply(appContext, reply, speaking)
                }
            }
            pendingCount--
            isLoading = pendingCount > 0
        }
    }

    fun saveKeys(raw: String) {
        val keys = parseKeys(raw)
        val normalized = keys.joinToString("\n")
        prefs.edit().putString(KEY_GEMINI, normalized).apply()
        keysText = normalized
        applyKeys(keys)
        messages.add(ChatMessage("API 키 ${keys.size}개를 저장했습니다.", false))
    }

    fun setTtsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TTS, enabled).apply()
        voice.setTtsEnabled(enabled)
    }

    fun showNotice(message: String) {
        messages.add(ChatMessage(message, false))
        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
    }

    /** 화면과 서비스가 모두 없을 때만 음성 자원을 해제 */
    fun releaseVoiceIfUnused() {
        if (isUiAlive || isServiceRunning) return
        engine?.destroy()
        engine = null
    }

    /** 대기 서비스가 동작 중이고 앱 화면이 앞에 없을 때만 팝업 사용 */
    private fun shouldUseOverlay(): Boolean {
        if (!isServiceRunning || !Settings.canDrawOverlays(appContext)) return false
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun parseKeys(raw: String): List<String> =
        raw.split('\n', ',', '\r').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    private fun applyKeys(keys: List<String>) {
        keyCount = keys.size
        // MultiKeyRotator의 키 목록은 생성 시 고정되므로 새로 만든다
        orchestrator = AgentOrchestrator(
            dao = dao,
            llm = LlmClient(MultiKeyRotator(geminiKeys = keys), httpClient),
            actions = actions,
            showRouteCard = ::launchRouteCard
        )
    }

    private fun launchRouteCard(request: RouteCardRequest): Boolean {
        if (!Settings.canDrawOverlays(appContext)) return false
        return runCatching {
            ContextCompat.startForegroundService(
                appContext,
                RouteOverlayService.createIntent(appContext, request)
            )
            AssistantOverlayService.onRouteCardShown(appContext)
            true
        }.getOrDefault(false)
    }
}