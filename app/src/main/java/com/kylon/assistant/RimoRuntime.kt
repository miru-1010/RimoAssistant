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
import com.kylon.assistant.data.remote.rotator.KeyProvider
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
    private const val KEY_PROVIDER = "ai_provider"
    private const val KEY_KEYS_PREFIX = "ai_keys_"
    private const val KEY_MODEL_PREFIX = "ai_model_"
    private const val KEY_CUSTOM_URL = "ai_custom_base_url"
    private const val KEY_AUTO_ROUTE = "ai_auto_route"
    private const val KEY_FAST_PROVIDER = "ai_fast_provider"
    private const val KEY_COMPLEX_PROVIDER = "ai_complex_provider"
    private const val KEY_TTS = "tts_enabled"
    private const val KEY_CONTACTS_UI = "saved_contacts_ui"

    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var dao: KylonDao
    private lateinit var actions: AndroidSystemActions
    private lateinit var messageFlow: MessageFlow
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
    var selectedProvider by mutableStateOf(KeyProvider.GEMINI)
        private set
    var modelInputText by mutableStateOf(KeyProvider.GEMINI.defaultModel)
        private set
    var customBaseUrlText by mutableStateOf("")
        private set
    var keysText by mutableStateOf("")
        private set
    var keyCount by mutableIntStateOf(0)
        private set

    var autoRouteEnabled by mutableStateOf(false)
        private set
    var fastProvider by mutableStateOf(KeyProvider.GROQ)
        private set
    var complexProvider by mutableStateOf(KeyProvider.GEMINI)
        private set
    var activeRouteBadge by mutableStateOf("")
        private set

    var isServiceRunning by mutableStateOf(false)
    var isUiAlive = false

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

        autoRouteEnabled = prefs.getBoolean(KEY_AUTO_ROUTE, false)
        fastProvider = KeyProvider.fromId(prefs.getString(KEY_FAST_PROVIDER, KeyProvider.GROQ.id))
        complexProvider = KeyProvider.fromId(prefs.getString(KEY_COMPLEX_PROVIDER, KeyProvider.GEMINI.id))

        val savedProvider = KeyProvider.fromId(prefs.getString(KEY_PROVIDER, KeyProvider.GEMINI.id))
        loadProviderState(savedProvider)
        loadSavedContactsUi()

        messages.add(ChatMessage("리모입니다. 요청을 입력해 주세요.", false))
        initialized = true
    }

    fun selectProvider(provider: KeyProvider) {
        prefs.edit().putString(KEY_PROVIDER, provider.id).apply()
        loadProviderState(provider)
    }

    fun fun updateAutoRouteEnabled(enabled: Boolean) {
        autoRouteEnabled = enabled
        prefs.edit().putBoolean(KEY_AUTO_ROUTE, enabled).apply()
        if (!enabled) activeRouteBadge = ""
        rebuildOrchestrator()
    }

    fun updateFastProvider(provider: KeyProvider) {
        fastProvider = provider
        prefs.edit().putString(KEY_FAST_PROVIDER, provider.id).apply()
        rebuildOrchestrator()
    }

    fun updateComplexProvider(provider: KeyProvider) {
        complexProvider = provider
        prefs.edit().putString(KEY_COMPLEX_PROVIDER, provider.id).apply()
        rebuildOrchestrator()
    }

    fun hasKeysFor(provider: KeyProvider): Boolean =
        parseKeys(loadRawKeysFor(provider)).isNotEmpty()

    private fun loadProviderState(provider: KeyProvider) {
        selectedProvider = provider
        val savedKeys = loadRawKeysFor(provider)
        val savedModel = loadModelFor(provider)
        val savedUrl = prefs.getString(KEY_CUSTOM_URL, "").orEmpty()

        keysText = savedKeys
        modelInputText = savedModel
        customBaseUrlText = savedUrl
        keyCount = parseKeys(savedKeys).size
        rebuildOrchestrator()
    }

    private fun loadRawKeysFor(provider: KeyProvider): String {
        val current = prefs.getString(KEY_KEYS_PREFIX + provider.id, null)
        if (current != null) return current
        return if (provider == KeyProvider.GEMINI) prefs.getString(KEY_GEMINI, "").orEmpty() else ""
    }

    private fun loadModelFor(provider: KeyProvider): String =
        prefs.getString(KEY_MODEL_PREFIX + provider.id, "").orEmpty()
            .ifBlank { provider.defaultModel }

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
                    .getOrElse { "요청 처리 중 오류가 발생했습니다. API 키와 모델명을 확인해 주세요." }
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
        saveAiSettings(raw, modelInputText, customBaseUrlText)
    }

    fun saveAiSettings(rawKeys: String, rawModel: String, rawCustomBaseUrl: String = customBaseUrlText) {
        val provider = selectedProvider
        val keys = parseKeys(rawKeys)
        val normalizedKeys = keys.joinToString("\n")
        val resolvedModel = rawModel.trim().ifEmpty { provider.defaultModel }
        val resolvedUrl = rawCustomBaseUrl.trim()

        prefs.edit().apply {
            putString(KEY_PROVIDER, provider.id)
            putString(KEY_KEYS_PREFIX + provider.id, normalizedKeys)
            if (provider == KeyProvider.GEMINI) {
                putString(KEY_GEMINI, normalizedKeys)
            }
            putString(KEY_MODEL_PREFIX + provider.id, resolvedModel)
            if (provider == KeyProvider.CUSTOM) {
                putString(KEY_CUSTOM_URL, resolvedUrl)
            }
        }.apply()

        keysText = normalizedKeys
        modelInputText = resolvedModel
        customBaseUrlText = resolvedUrl
        keyCount = keys.size
        rebuildOrchestrator()
        messages.add(
            ChatMessage("${provider.displayName} 설정 저장 완료 (키 ${keys.size}개 · 모델: $resolvedModel)", false)
        )
    }

    fun setTtsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TTS, enabled).apply()
        voice.setTtsEnabled(enabled)
    }

    fun showNotice(message: String) {
        messages.add(ChatMessage(message, false))
        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
    }

    fun releaseVoiceIfUnused() {
        if (isUiAlive || isServiceRunning) return
        engine?.destroy()
        engine = null
    }

    private fun shouldUseOverlay(): Boolean {
        if (!isServiceRunning || !Settings.canDrawOverlays(appContext)) return false
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun parseKeys(raw: String): List<String> =
        raw.split('\n', ',', '\r').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    private fun rebuildOrchestrator() {
        val allKeys = KeyProvider.entries.associateWith { p ->
            parseKeys(loadRawKeysFor(p))
        }
        val savedCustomUrl = prefs.getString(KEY_CUSTOM_URL, "").orEmpty()
        val allConfigs = KeyProvider.entries.associateWith { p ->
            LlmClient.ProviderConfig(
                provider = p,
                model = loadModelFor(p),
                customBaseUrl = if (p == KeyProvider.CUSTOM) savedCustomUrl else p.defaultBaseUrl
            )
        }

        val rotator = MultiKeyRotator(providerKeys = allKeys)
        orchestrator = AgentOrchestrator(
            dao = dao,
            llm = LlmClient(
                rotator = rotator,
                http = httpClient,
                model = loadModelFor(selectedProvider),
                provider = selectedProvider,
                customBaseUrl = if (selectedProvider == KeyProvider.CUSTOM) savedCustomUrl else selectedProvider.defaultBaseUrl,
                providerConfigs = allConfigs,
                autoRouteEnabled = autoRouteEnabled,
                fastProvider = fastProvider,
                complexProvider = complexProvider,
                onRouteSelected = { isComplex, cfg ->
                    scope.launch {
                        activeRouteBadge = if (autoRouteEnabled) {
                            val label = if (isComplex) "복잡" else "빠름"
                            "$label · ${cfg.provider.displayName}"
                        } else {
                            ""
                        }
                    }
                }
            ),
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
