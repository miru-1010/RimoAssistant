package com.kylon.assistant

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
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
import com.kylon.assistant.domain.usecase.MessageFlow
import com.kylon.assistant.domain.usecase.RouteCardRequest
import com.kylon.assistant.presentation.main.ChatMessage
import com.kylon.assistant.system.actions.AndroidMessageGateway
import com.kylon.assistant.system.actions.AndroidSystemActions
import com.kylon.assistant.system.audio.VoiceAssistantEngine
import com.kylon.assistant.system.overlay.AssistantOverlayService
import com.kylon.assistant.system.overlay.MessageConfirmOverlay
import com.kylon.assistant.system.overlay.RouteOverlayService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class SavedContactItem(val name: String, val phone: String)

/** 화면(MainActivity)과 대기 서비스가 함께 쓰는 객체. 메인 스레드에서 사용합니다. */
object RimoRuntime {

    private const val PREFS = "rimo_prefs"
    private const val KEY_GEMINI = "gemini_keys"
    private const val KEY_TTS = "tts_enabled"
    private const val KEY_CONTACTS_UI = "saved_contacts_ui"

    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var dao: KylonDao
    private lateinit var actions: AndroidSystemActions
    private lateinit var messageFlow: MessageFlow
    // 키를 다시 저장해도 HTTP 클라이언트는 하나만 재사용
    private val httpClient by lazy { LlmClient.defaultHttpClient() }
    private lateinit var orchestrator: AgentOrchestrator
    private var initialized = false

    private val scope = MainScope()
    private val mutex = Mutex()
    private var pendingCount = 0
    private var engine: VoiceAssistantEngine? = null

    val pendingMessage get() = messageFlow.pending

    val messages = mutableStateListOf<ChatMessage>()
    val savedContacts = mutableStateListOf<SavedContactItem>()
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

        val db = KylonDatabase.getInstance(appContext)
        dao = db.kylonDao()
        actions = AndroidSystemActions(appContext)
        messageFlow = MessageFlow(
            db.contactDao(),
            AndroidMessageGateway(appContext)
        )
        val saved = prefs.getString(KEY_GEMINI, "").orEmpty()
        keysText = saved
        applyKeys(parseKeys(saved))
        loadSavedContactsUi()

        messages.add(ChatMessage("리모입니다. 요청을 입력해 주세요.", false))
        initialized = true
    }

    fun submit(text: String, showOverlay: Boolean = shouldUseOverlay()) {
        engine?.cancelAsk()
        messages.add(ChatMessage(text, true))
        run(showOverlay) { orchestrator.handle(text) }
    }

    fun answerPending(id: Long, approve: Boolean, fromOverlay: Boolean = false) {
        if (messageFlow.pending?.id != id) return
        engine?.cancelAsk()
        MessageConfirmOverlay.hide(appContext)
        run(fromOverlay) { if (approve) messageFlow.confirm(id) else messageFlow.cancel(id) }
    }

    fun registerContact(name: String, phone: String) {
        val cleanName = name.trim()
        val cleanPhone = phone.trim()
        if (cleanName.isEmpty() || cleanPhone.isEmpty()) {
            showNotice("이름과 전화번호를 모두 입력해 주세요.")
            return
        }
        scope.launch {
            val reply = runCatching {
                withContext(Dispatchers.Default) {
                    messageFlow.saveContact(cleanName, cleanPhone, null)
                }
            }.getOrElse { "연락처 저장 중 오류가 발생했습니다." }

            savedContacts.removeAll { it.name == cleanName }
            savedContacts.add(0, SavedContactItem(cleanName, cleanPhone))
            persistContactsUi()
            messages.add(ChatMessage(reply, false))
            Toast.makeText(appContext, reply, Toast.LENGTH_SHORT).show()
        }
    }

    fun enrollMyVoice(batchSize: Int = 5) {
        voice.startVoiceEnrollment(batchSize) { _, msg ->
            messages.add(ChatMessage(msg, false))
            Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun stopMyVoiceEnroll() {
        voice.stopVoiceEnrollment()
    }

    fun clearMyVoice() {
        voice.clearVoiceProfile()
        showNotice("학습된 목소리 데이터를 초기화했습니다.")
    }

    private fun loadSavedContactsUi() {
        val raw = prefs.getString(KEY_CONTACTS_UI, "").orEmpty()
        savedContacts.clear()
        raw.lines().filter { it.contains("|") }.forEach { line ->
            val parts = line.split("|", limit = 2)
            if (parts[0].isNotBlank() && parts[1].isNotBlank()) {
                savedContacts.add(SavedContactItem(parts[0], parts[1]))
            }
        }
    }

    private fun persistContactsUi() {
        val serialized = savedContacts.take(30).joinToString("\n") { "${it.name}|${it.phone}" }
        prefs.edit().putString(KEY_CONTACTS_UI, serialized).apply()
    }

    private fun run(showOverlay: Boolean, block: suspend () -> String) {
        pendingCount++
        isLoading = true
        scope.launch {
            mutex.withLock {
                MessageConfirmOverlay.hide(appContext)
                if (showOverlay) AssistantOverlayService.showThinking(appContext)
                val reply = runCatching { withContext(Dispatchers.Default) { block() } }
                    .getOrElse { "요청 처리 중 오류가 발생했습니다. 다시 시도해 주세요." }
                messages.add(ChatMessage(reply, false))
                val p = messageFlow.pending
                if (p != null) {
                    if (showOverlay) {
                        AssistantOverlayService.hide(appContext)
                        MessageConfirmOverlay.show(
                            appContext, p,
                            onSend = { answerPending(p.id, true, true) },
                            onCancel = { answerPending(p.id, false, true) }
                        )
                    }
                    val hasMic = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                    if (hasMic) voice.speakThenListen(reply) { submit(it, showOverlay) }
                    else engine?.speak(reply)
                } else {
                    val speaking = engine?.speak(reply) == true
                    if (showOverlay) AssistantOverlayService.showReply(appContext, reply, speaking)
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
            messageFlow = messageFlow,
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
