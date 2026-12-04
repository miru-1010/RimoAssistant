package com.kylon.assistant.system.audio

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

enum class VoiceState { IDLE, WAKE_WAITING, LISTENING_COMMAND, LISTENING_FOLLOW_UP }

/** 모든 public 함수는 메인 스레드에서 호출해야 합니다. */
class VoiceAssistantEngine(
    context: Context,
    private val soundEffects: SoundEffectManager = SoundEffectManager()
) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())

    var state by mutableStateOf(VoiceState.IDLE)
        private set
    var isWakeLoopEnabled by mutableStateOf(false)
        private set
    var isSpeaking by mutableStateOf(false)
        private set
    // setTtsEnabled()와의 JVM 시그니처 충돌 방지
    @set:JvmName("updateTtsEnabledState")
    var isTtsEnabled by mutableStateOf(true)
        private set

    var onError: (String) -> Unit = {}
    var onWakeLoopFatal: () -> Unit = {}
    var onWakeDetected: () -> Unit = {}
    var onFollowUpEmpty: () -> Unit = {}
    var onSpeechFinished: () -> Unit = {}

    private var recognizer: SpeechRecognizer? = null
    private var sessionId = 0
    private var pendingStart: Runnable? = null
    private var singleCallback: ((String) -> Unit)? = null
    private var wakeCallback: ((String) -> Unit)? = null
    private var afterSpeech: ((String) -> Unit)? = null
    private var errorCount = 0
    private var isPaused = false
    private val watchdog = Runnable { handleError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT) }

    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private var utteranceCount = 0

    init {
        tts = TextToSpeech(appContext) { status ->
            handler.post { setUpTts(status) }
        }
    }

    fun startSingleCommand(onResult: (String) -> Unit) {
        if (!checkAvailable()) return
        isPaused = false
        stopSpeaking()
        stopRecognition()
        singleCallback = onResult
        scheduleListening(VoiceState.LISTENING_COMMAND, 0L)
    }

    fun cancelSingleCommand() {
        if (state != VoiceState.LISTENING_COMMAND) return
        stopRecognition()
        singleCallback = null
        resumeWakeLoop(RESTART_DELAY_MS)
    }

    fun speakThenListen(text: String, onResult: (String) -> Unit) {
        if (isPaused) return
        afterSpeech = onResult
        if (!speak(text)) {
            afterSpeech = null
            startSingleCommand(onResult)
        }
    }

    fun cancelAsk() {
        afterSpeech = null
        cancelSingleCommand()
    }

    fun startWakeWordLoop(onCommandRecognized: (String) -> Unit) {
        if (!checkAvailable()) return
        isPaused = false
        wakeCallback = onCommandRecognized
        isWakeLoopEnabled = true
        errorCount = 0
        if (state != VoiceState.LISTENING_COMMAND) {
            stopRecognition()
            resumeWakeLoop(0L)
        }
    }

    fun stopWakeWordLoop() {
        isWakeLoopEnabled = false
        wakeCallback = null
        if (state != VoiceState.LISTENING_COMMAND) stopRecognition()
    }

    fun setTtsEnabled(enabled: Boolean) {
        isTtsEnabled = enabled
        if (!enabled && isSpeaking) {
            stopSpeaking()
            resumeWakeLoop(RESTART_DELAY_MS)
        }
    }

    /** 재생을 시작했으면 true. 이 경우 끝날 때 onSpeechFinished가 호출됩니다. */
    fun speak(text: String): Boolean {
        val engine = tts ?: return false
        if (!isTtsEnabled || !isTtsReady || isPaused || text.isBlank()) return false
        if (state == VoiceState.LISTENING_COMMAND) return false

        // 자기 목소리를 인식하지 않도록 듣기를 멈춤
        stopRecognition()
        isSpeaking = true
        utteranceCount++
        val result = engine.speak(
            text.take(MAX_SPEECH_LENGTH),
            TextToSpeech.QUEUE_FLUSH,
            null,
            utteranceCount.toString()
        )
        if (result == TextToSpeech.ERROR) {
            finishSpeaking(utteranceCount.toString())
            return false
        }
        return true
    }

    /** 대기 서비스가 없을 때 Activity onStop에서 호출 */
    fun pause() {
        isPaused = true
        stopSpeaking()
        stopRecognition()
        singleCallback = null
    }

    fun resume() {
        if (!isPaused) return
        isPaused = false
        resumeWakeLoop(RESTART_DELAY_MS)
    }

    fun destroy() {
        afterSpeech = null
        isWakeLoopEnabled = false
        wakeCallback = null
        singleCallback = null
        stopRecognition()
        handler.removeCallbacksAndMessages(null)
        stopSpeaking()
        isTtsReady = false
        tts?.shutdown()
        tts = null
        soundEffects.release()
    }

    private fun setUpTts(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) return
        val languageResult = engine.setLanguage(Locale.KOREA)
        if (languageResult == TextToSpeech.LANG_MISSING_DATA ||
            languageResult == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            onError("한국어 음성 데이터가 없습니다.")
            return
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                handler.post { finishSpeaking(utteranceId) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                handler.post { finishSpeaking(utteranceId) }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                handler.post { finishSpeaking(utteranceId) }
            }
        })
        isTtsReady = true
    }

    private fun finishSpeaking(utteranceId: String?) {
        if (!isSpeaking || utteranceId != utteranceCount.toString()) return
        isSpeaking = false
        onSpeechFinished()
        val next = afterSpeech
        afterSpeech = null
        if (next != null) startSingleCommand(next) else resumeWakeLoop(RESTART_DELAY_MS)
    }

    private fun stopSpeaking() {
        afterSpeech = null
        val wasSpeaking = isSpeaking
        isSpeaking = false
        utteranceCount++
        tts?.stop()
        if (wasSpeaking) onSpeechFinished()
    }

    private fun checkAvailable(): Boolean {
        val available = SpeechRecognizer.isRecognitionAvailable(appContext)
        if (!available) onError("이 기기에서 음성 인식을 사용할 수 없습니다.")
        return available
    }

    private fun resumeWakeLoop(delayMs: Long) {
        if (!isWakeLoopEnabled || isPaused || isSpeaking) return
        if (state == VoiceState.LISTENING_COMMAND) return
        scheduleListening(VoiceState.WAKE_WAITING, delayMs)
    }

    private fun scheduleListening(target: VoiceState, delayMs: Long) {
        stopRecognition()
        state = target
        val task = Runnable {
            pendingStart = null
            beginRecognition()
        }
        pendingStart = task
        handler.postDelayed(task, delayMs)
    }

    private fun beginRecognition() {
        val currentSession = ++sessionId
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        }
        try {
            recognizer = SpeechRecognizer.createSpeechRecognizer(appContext).also {
                it.setRecognitionListener(createListener(currentSession))
                it.startListening(intent)
            }
            resetWatchdog()
        } catch (e: Exception) {
            handleError(SpeechRecognizer.ERROR_CLIENT)
        }
    }

    private fun resetWatchdog() {
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_MS)
    }

    private fun stopRecognition() {
        handler.removeCallbacks(watchdog)
        pendingStart?.let { handler.removeCallbacks(it) }
        pendingStart = null
        sessionId++ // 이전 세션의 늦은 콜백 무시
        recognizer?.let {
            runCatching { it.cancel() }
            runCatching { it.destroy() }
        }
        recognizer = null
        state = VoiceState.IDLE
    }

    private fun createListener(session: Int) = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            if (session != sessionId) return
            val candidates = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                .orEmpty()
            handleResults(candidates)
        }

        override fun onError(error: Int) {
            if (session != sessionId) return
            handleError(error)
        }

        override fun onBeginningOfSpeech() {
            if (session == sessionId) resetWatchdog()
        }

        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun handleResults(candidates: List<String>) {
        errorCount = 0
        val finishedState = state
        val best = candidates.firstOrNull().orEmpty().trim()
        stopRecognition()

        when (finishedState) {
            VoiceState.WAKE_WAITING -> handleWakeResults(candidates)

            VoiceState.LISTENING_COMMAND -> {
                val callback = singleCallback
                singleCallback = null
                soundEffects.playEndChime()
                resumeWakeLoop(COMMAND_DELAY_MS)
                val command = stripWakeWord(best)
                if (command.isNotEmpty()) callback?.invoke(command)
            }

            VoiceState.LISTENING_FOLLOW_UP -> {
                soundEffects.playEndChime()
                resumeWakeLoop(COMMAND_DELAY_MS)
                val command = stripWakeWord(best)
                if (command.isNotEmpty()) wakeCallback?.invoke(command) else onFollowUpEmpty()
            }

            VoiceState.IDLE -> Unit
        }
    }

    private fun handleWakeResults(candidates: List<String>) {
        val match = candidates.firstNotNullOfOrNull { text ->
            WAKE_WORD.find(text)?.let { text to it }
        }
        if (match == null) {
            resumeWakeLoop(RESTART_DELAY_MS)
            return
        }
        val (text, found) = match
        val command = text.substring(found.range.last + 1).trim(*TRIM_CHARS)

        soundEffects.playWakeChime()
        onWakeDetected()
        if (command.isEmpty()) {
            scheduleListening(VoiceState.LISTENING_FOLLOW_UP, CHIME_DELAY_MS)
        } else {
            resumeWakeLoop(COMMAND_DELAY_MS)
            wakeCallback?.invoke(command)
        }
    }

    private fun handleError(error: Int) {
        val failedState = state
        stopRecognition()
        if (failedState == VoiceState.LISTENING_FOLLOW_UP) onFollowUpEmpty()

        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            singleCallback = null
            stopWakeWordLoop()
            onError("마이크 권한이 필요합니다.")
            onWakeLoopFatal()
            return
        }

        val isSilence = error == SpeechRecognizer.ERROR_NO_MATCH ||
            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT

        if (failedState == VoiceState.WAKE_WAITING) {
            errorCount = if (isSilence) 0 else errorCount + 1
            // 다른 앱의 마이크 사용 등: 끄지 않고 간격을 늘려 재시도
            val delay = if (errorCount >= MAX_ERRORS) LONG_RETRY_MS
            else RESTART_DELAY_MS * (errorCount + 1)
            resumeWakeLoop(delay)
        } else {
            singleCallback = null
            soundEffects.playEndChime()
            onError(if (isSilence) "듣지 못했습니다." else "음성 인식에 실패했습니다. (코드 $error)")
            resumeWakeLoop(COMMAND_DELAY_MS)
        }
    }

    private fun stripWakeWord(text: String): String {
        val found = WAKE_WORD.find(text) ?: return text
        if (found.range.first != 0) return text
        return text.substring(found.range.last + 1).trim(*TRIM_CHARS)
    }

    private companion object {
        val WAKE_WORD = Regex("""(?<!\S)(?:헤이[\s,]*리\s*모(?:\s*야)?|리\s*모\s*야)""")
        val TRIM_CHARS = charArrayOf(' ', ',', '.', '!', '?', '~')
        const val RESTART_DELAY_MS = 400L
        const val CHIME_DELAY_MS = 450L
        const val COMMAND_DELAY_MS = 1000L
        const val LONG_RETRY_MS = 30_000L
        const val WATCHDOG_MS = 20_000L
        const val MAX_ERRORS = 5
        const val MAX_SPEECH_LENGTH = 200
    }
}