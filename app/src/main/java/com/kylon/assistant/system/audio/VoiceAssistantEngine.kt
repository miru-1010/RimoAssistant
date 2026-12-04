package com.kylon.assistant.system.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class VoiceState { IDLE, WAKE_WAITING, LISTENING_COMMAND, LISTENING_FOLLOW_UP }

/** 모든 public 함수는 메인 스레드에서 호출해야 합니다. */
class VoiceAssistantEngine(
    context: Context,
    private val soundEffects: SoundEffectManager = SoundEffectManager()
) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val voicePrefs = appContext.getSharedPreferences(VOICE_PREFS, Context.MODE_PRIVATE)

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

    // 내 목소리 누적 학습 상태
    var enrolledCount by mutableStateOf(loadSamples().size)
        private set
    var isVoiceTrained by mutableStateOf(enrolledCount > 0)
        private set
    var voiceProfileSummary by mutableStateOf(buildProfileSummary())
        private set
    var isEnrolling by mutableStateOf(false)
        private set
    var enrollStatus by mutableStateOf("")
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
    private var isScreenOff = false
    private val watchdog = Runnable { handleError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT) }

    // 호출어 발화 패턴 및 말 끊기(Barge-in) 추적용
    private var speechStartMs = 0L
    private var peakWakeRmsDb = -100f
    private var bargeInTriggered = false
    private var lastSpokenNormalized = ""
    private var lastSpeechEndedAt = 0L

    @Volatile
    private var enrollStopped = false

    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private var utteranceCount = 0

    init {
        tts = TextToSpeech(appContext) { status ->
            handler.post { setUpTts(status) }
        }
    }

    // ---------- 내 목소리 누적 학습 (여러 번 반복할수록 정밀도 향상) ----------

    fun startVoiceEnrollment(
        batchSize: Int = DEFAULT_BATCH_SIZE,
        onComplete: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        if (isEnrolling) return
        val hasMic = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            onError("마이크 권한이 필요합니다.")
            onComplete(false, "마이크 권한이 필요합니다.")
            return
        }

        val steps = batchSize.coerceIn(1, 20)
        val wasWakeEnabled = isWakeLoopEnabled
        enrollStopped = false
        isEnrolling = true
        stopSpeaking()
        stopRecognition()
        enrollStatus = "녹음 준비 중..."

        Thread {
            val newlyCollected = mutableListOf<VoiceSample>()
            try {
                for (step in 1..steps) {
                    if (enrollStopped) break
                    val guide = ENROLL_GUIDES[(step - 1) % ENROLL_GUIDES.size]
                    var sample: VoiceSample? = null

                    // 소리가 너무 작으면 한 번 더 기회를 줌
                    for (attempt in 1..2) {
                        if (enrollStopped) break
                        handler.post {
                            enrollStatus = if (attempt == 1) {
                                "$step/${steps}회: $guide '리모야'"
                            } else {
                                "$step/${steps}회 (재시도): 조금 더 또렷하게 '리모야'"
                            }
                            soundEffects.playWakeChime()
                        }
                        Thread.sleep(450L)
                        if (enrollStopped) break

                        sample = recordAndExtractSample()
                        if (sample != null) break
                    }

                    if (sample != null) {
                        newlyCollected += sample
                        handler.post {
                            soundEffects.playEndChime()
                            enrollStatus = "$step/${steps}회 인식 완료 (이번 세션 ${newlyCollected.size}개 저장)"
                        }
                    } else if (!enrollStopped) {
                        handler.post {
                            enrollStatus = "${step}회차 건너뜀 (소리 작음)"
                        }
                    }

                    if (step < steps && !enrollStopped) Thread.sleep(550L)
                }

                if (newlyCollected.isEmpty()) {
                    val msg = if (enrollStopped) "목소리 학습이 중단되었습니다."
                    else "녹음된 음성이 너무 작습니다. 마이크 가까이에서 다시 시도해 주세요."
                    finishEnrollment(wasWakeEnabled, false, msg, onComplete)
                    return@Thread
                }

                val totalCount = appendVoiceSamples(newlyCollected)
                val summary = buildProfileSummary()
                val msg = if (enrollStopped) {
                    "중지 전까지 ${newlyCollected.size}회 추가 저장했습니다. ($summary)"
                } else {
                    "${newlyCollected.size}회 추가 학습 완료! 총 ${totalCount}회 누적됨 ($summary)"
                }
                finishEnrollment(wasWakeEnabled, true, msg, onComplete)
            } catch (e: Exception) {
                finishEnrollment(wasWakeEnabled, false, "녹음 중 오류가 발생했습니다. 다시 시도해 주세요.", onComplete)
            }
        }.start()
    }

    /** 녹음 중 중지해도 직전까지 성공한 샘플은 그대로 누적 저장합니다. */
    fun stopVoiceEnrollment() {
        if (!isEnrolling) return
        enrollStopped = true
    }

    fun clearVoiceProfile() {
        voicePrefs.edit().clear().apply()
        enrolledCount = 0
        isVoiceTrained = false
        voiceProfileSummary = buildProfileSummary()
        enrollStatus = ""
    }

    private fun finishEnrollment(
        restoreWake: Boolean,
        success: Boolean,
        message: String,
        onComplete: (Boolean, String) -> Unit
    ) {
        handler.post {
            isEnrolling = false
            enrollStatus = ""
            enrolledCount = loadSamples().size
            isVoiceTrained = enrolledCount > 0
            voiceProfileSummary = buildProfileSummary()
            if (restoreWake && isWakeLoopEnabled) {
                resumeWakeLoop(RESTART_DELAY_MS)
            }
            onComplete(success, message)
        }
    }

    @SuppressLint("MissingPermission")
    private fun recordAndExtractSample(): VoiceSample? {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null

        val targetSamples = (sampleRate * 2.0).toInt()
        val buffer = ShortArray(targetSamples)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf * 2, targetSamples * 2)
            )
        } catch (e: Exception) {
            return null
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return null
        }

        var readTotal = 0
        try {
            recorder.startRecording()
            while (readTotal < targetSamples && !enrollStopped) {
                val n = recorder.read(buffer, readTotal, targetSamples - readTotal)
                if (n <= 0) break
                readTotal += n
            }
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }

        if (readTotal < sampleRate / 2) return null
        return extractFeatures(buffer.copyOf(readTotal), sampleRate)
    }

    private data class VoiceSample(
        val pitchHz: Double,
        val durationMs: Double,
        val zcr: Double
    )

    private fun extractFeatures(samples: ShortArray, sampleRate: Int): VoiceSample? {
        val frameSize = sampleRate / 50 // 20ms (320 samples)
        val frameCount = samples.size / frameSize
        if (frameCount < 10) return null

        val frameRms = DoubleArray(frameCount)
        var peakRms = 0.0
        for (f in 0 until frameCount) {
            var sumSq = 0.0
            val offset = f * frameSize
            for (i in 0 until frameSize) {
                val v = samples[offset + i].toDouble()
                sumSq += v * v
            }
            val rms = sqrt(sumSq / frameSize)
            frameRms[f] = rms
            if (rms > peakRms) peakRms = rms
        }

        // 무음/너무 작은 소리 필터링
        if (peakRms < 200.0) return null

        val threshold = max(100.0, peakRms * 0.18)
        var startFrame = 0
        while (startFrame < frameCount && frameRms[startFrame] < threshold) startFrame++
        var endFrame = frameCount - 1
        while (endFrame > startFrame && frameRms[endFrame] < threshold) endFrame--

        val activeFrames = endFrame - startFrame + 1
        val durationMs = activeFrames * 20.0
        if (durationMs < 220.0) return null

        val activeStart = startFrame * frameSize
        val activeEnd = minOf(samples.size, (endFrame + 1) * frameSize)
        val activeLen = activeEnd - activeStart
        if (activeLen < frameSize * 4) return null

        // 영교차율(ZCR) 계산
        var crossings = 0
        for (i in (activeStart + 1) until activeEnd) {
            if ((samples[i - 1] >= 0 && samples[i] < 0) || (samples[i - 1] < 0 && samples[i] >= 0)) {
                crossings++
            }
        }
        val zcr = crossings.toDouble() / activeLen

        // 가장 에너지가 큰 60ms 구간에서 기본 주파수(Pitch F0) 추출
        var loudestFrame = startFrame
        for (f in startFrame..endFrame) {
            if (frameRms[f] > frameRms[loudestFrame]) loudestFrame = f
        }
        val winStart = max(activeStart, (loudestFrame - 1) * frameSize)
        val winEnd = minOf(activeEnd, winStart + frameSize * 3)
        val pitchHz = estimatePitch(samples, winStart, winEnd, sampleRate)

        return VoiceSample(
            pitchHz = pitchHz,
            durationMs = durationMs,
            zcr = zcr
        )
    }

    private fun estimatePitch(samples: ShortArray, start: Int, end: Int, sampleRate: Int): Double {
        val len = end - start
        val minLag = sampleRate / 380 // ~42
        val maxLag = sampleRate / 75  // ~213
        if (len <= maxLag + 10) return 150.0

        var bestLag = 0
        var bestCorr = 0.0
        for (lag in minLag..maxLag) {
            var num = 0.0
            var denA = 0.0
            var denB = 0.0
            val limit = len - lag
            for (i in 0 until limit) {
                val a = samples[start + i].toDouble()
                val b = samples[start + i + lag].toDouble()
                num += a * b
                denA += a * a
                denB += b * b
            }
            val denom = sqrt(denA * denB)
            if (denom > 0.0) {
                val corr = num / denom
                if (corr > bestCorr) {
                    bestCorr = corr
                    bestLag = lag
                }
            }
        }
        return if (bestCorr > 0.35 && bestLag > 0) sampleRate.toDouble() / bestLag else 150.0
    }

    private fun loadSamples(): List<VoiceSample> {
        val raw = voicePrefs.getString(KEY_SAMPLES, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.lines().mapNotNull { line ->
            val p = line.split(',')
            if (p.size != 3) return@mapNotNull null
            val pitch = p[0].toDoubleOrNull() ?: return@mapNotNull null
            val dur = p[1].toDoubleOrNull() ?: return@mapNotNull null
            val zcr = p[2].toDoubleOrNull() ?: return@mapNotNull null
            VoiceSample(pitch, dur, zcr)
        }
    }

    private fun appendVoiceSamples(added: List<VoiceSample>): Int {
        val all = (loadSamples() + added).takeLast(MAX_STORED_SAMPLES)
        val serialized = all.joinToString("\n") {
            String.format(Locale.US, "%.2f,%.1f,%.5f", it.pitchHz, it.durationMs, it.zcr)
        }
        val avgPitch = all.map { it.pitchHz }.average()
        val avgDur = all.map { it.durationMs }.average()
        val stdDur = stdDev(all.map { it.durationMs }, avgDur)
        val minDur = max(180.0, avgDur - max(stdDur * 2.4, 260.0))

        voicePrefs.edit()
            .putBoolean(KEY_TRAINED, true)
            .putString(KEY_SAMPLES, serialized)
            .putFloat(KEY_PITCH, avgPitch.toFloat())
            .putFloat(KEY_DURATION, avgDur.toFloat())
            .putFloat(KEY_MIN_DURATION, minDur.toFloat())
            .putInt(KEY_COUNT, all.size)
            .apply()
        return all.size
    }

    private fun stdDev(values: List<Double>, mean: Double): Double {
        if (values.size < 2) return 0.0
        val variance = values.sumOf { (it - mean).pow(2) } / values.size
        return sqrt(variance)
    }

    private fun buildProfileSummary(): String {
        val samples = loadSamples()
        if (samples.isEmpty()) return "미학습 · 5회 이상 녹음 권장 (많을수록 정확)"
        val avgPitch = samples.map { it.pitchHz }.average()
        val stdPitch = stdDev(samples.map { it.pitchHz }, avgPitch).roundToInt()
        val avgDur = samples.map { it.durationMs }.average() / 1000.0
        val grade = when {
            samples.size >= 15 -> "매우 정밀"
            samples.size >= 10 -> "정밀"
            samples.size >= 5 -> "보통"
            else -> "기초"
        }
        return "누적 ${samples.size}회 [$grade] · 기본음 ${avgPitch.roundToInt()}±${stdPitch}Hz · 평균 ${String.format(Locale.KOREA, "%.1f", avgDur)}초"
    }

    // ---------- 화면 켜짐/꺼짐 연동 및 음성 인식 / TTS ----------

    /** 화면이 꺼지면 호출 대기와 마이크 점유를 즉시 해제하고, 화면이 켜지면 다시 재개합니다. */
    fun setScreenInteractive(interactive: Boolean) {
        isScreenOff = !interactive
        if (isScreenOff) {
            if (state == VoiceState.WAKE_WAITING || state == VoiceState.LISTENING_FOLLOW_UP) {
                stopRecognition()
            }
        } else {
            resumeWakeLoop(RESTART_DELAY_MS)
        }
    }

    fun startSingleCommand(onResult: (String) -> Unit) {
        if (isEnrolling || !checkAvailable()) return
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
        if (isPaused || isEnrolling) return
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
        if (!isScreenOff && !isEnrolling && state != VoiceState.LISTENING_COMMAND) {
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

    /** 재생을 시작했으면 true. 말하는 중에도 '리모야' 호출어를 감지해 즉시 끊을 수 있습니다. */
    fun speak(text: String): Boolean {
        val engine = tts ?: return false
        if (!isTtsEnabled || !isTtsReady || isPaused || isEnrolling || text.isBlank()) return false
        if (state == VoiceState.LISTENING_COMMAND) return false

        lastSpokenNormalized = text.replace(WHITESPACE_REGEX, "")
        lastSpeechEndedAt = 0L
        isSpeaking = true
        utteranceCount++

        if (isWakeLoopEnabled && !isScreenOff) {
            // 말하는 중에도 '리모야'를 들을 수 있도록 호출 대기 세션을 유지/재시작
            resumeWakeLoop(120L)
        } else {
            stopRecognition()
        }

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
        stopVoiceEnrollment()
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
        stopVoiceEnrollment()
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
        lastSpeechEndedAt = System.currentTimeMillis()
        onSpeechFinished()
        val next = afterSpeech
        afterSpeech = null
        if (next != null) {
            startSingleCommand(next)
        } else if (state == VoiceState.IDLE && !bargeInTriggered) {
            resumeWakeLoop(RESTART_DELAY_MS)
        }
    }

    private fun stopSpeaking() {
        afterSpeech = null
        val wasSpeaking = isSpeaking
        isSpeaking = false
        if (wasSpeaking) lastSpeechEndedAt = System.currentTimeMillis()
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
        // 화면이 꺼져 있거나 일시중지·학습 중일 때는 호출 대기를 실행하지 않음
        if (!isWakeLoopEnabled || isPaused || isScreenOff || isEnrolling) return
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
        speechStartMs = 0L
        bargeInTriggered = false
        peakWakeRmsDb = -100f
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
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

        override fun onPartialResults(partialResults: Bundle?) {
            if (session != sessionId) return
            if (state != VoiceState.WAKE_WAITING || !isSpeaking || bargeInTriggered) return
            val partials = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                .orEmpty()
            partials.firstOrNull { text ->
                WAKE_WORD.containsMatchIn(text) && !isSelfEcho(text)
            } ?: return

            // 리모가 말하는 중 '리모야'가 중간 인식되면 즉시 발화를 끊고 명령 대기 준비
            bargeInTriggered = true
            stopSpeaking()
            soundEffects.playWakeChime()
            onWakeDetected()
        }

        override fun onError(error: Int) {
            if (session != sessionId) return
            handleError(error)
        }

        override fun onBeginningOfSpeech() {
            if (session == sessionId) {
                speechStartMs = System.currentTimeMillis()
                resetWatchdog()
            }
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (session == sessionId && state == VoiceState.WAKE_WAITING && rmsdB > peakWakeRmsDb) {
                peakWakeRmsDb = rmsdB
            }
        }

        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun handleResults(candidates: List<String>) {
        errorCount = 0
        val finishedState = state
        val wasBargeIn = bargeInTriggered
        bargeInTriggered = false
        val best = candidates.firstOrNull().orEmpty().trim()
        val spokenDurationMs = if (speechStartMs > 0L) (System.currentTimeMillis() - speechStartMs) else 0L
        stopRecognition()

        when (finishedState) {
            VoiceState.WAKE_WAITING -> handleWakeResults(candidates, spokenDurationMs, wasBargeIn)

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

    private fun handleWakeResults(
        candidates: List<String>,
        spokenDurationMs: Long,
        alreadyInterrupted: Boolean
    ) {
        val match = candidates.firstNotNullOfOrNull { text ->
            WAKE_WORD.find(text)?.let { text to it }
        }
        if (match == null) {
            if (alreadyInterrupted) {
                // 중간 인식에서 이미 말 끊기가 발동된 경우 바로 후속 명령 듣기로 전환
                scheduleListening(VoiceState.LISTENING_FOLLOW_UP, 150L)
            } else {
                resumeWakeLoop(RESTART_DELAY_MS)
            }
            return
        }

        val (text, found) = match
        if (!alreadyInterrupted && isSelfEcho(text)) {
            resumeWakeLoop(RESTART_DELAY_MS)
            return
        }

        val command = text.substring(found.range.last + 1).trim(*TRIM_CHARS)

        // 누적 학습된 발화 분포 기준으로 지나치게 짧은 잡음 오인식 필터링
        if (!alreadyInterrupted && isVoiceTrained && command.isEmpty() && spokenDurationMs > 0L) {
            val minDur = voicePrefs.getFloat(KEY_MIN_DURATION, 200f)
            if (spokenDurationMs < minDur) {
                resumeWakeLoop(RESTART_DELAY_MS)
                return
            }
        }

        if (!alreadyInterrupted) {
            if (isSpeaking) stopSpeaking()
            soundEffects.playWakeChime()
            onWakeDetected()
        }

        if (command.isEmpty()) {
            scheduleListening(VoiceState.LISTENING_FOLLOW_UP, if (alreadyInterrupted) 150L else CHIME_DELAY_MS)
        } else {
            resumeWakeLoop(COMMAND_DELAY_MS)
            wakeCallback?.invoke(command)
        }
    }

    private fun isSelfEcho(recognizedText: String): Boolean {
        val recentSpeech = isSpeaking || (System.currentTimeMillis() - lastSpeechEndedAt < 650L)
        if (!recentSpeech || lastSpokenNormalized.isEmpty()) return false
        // 리모가 읽고 있는 문장 자체에 호출어('리모야')가 포함된 경우 자기 목소리 반향으로 간주
        return WAKE_WORD.containsMatchIn(lastSpokenNormalized) &&
            WAKE_WORD.containsMatchIn(recognizedText.replace(WHITESPACE_REGEX, ""))
    }

    private fun handleError(error: Int) {
        val failedState = state
        val wasBargeIn = bargeInTriggered
        bargeInTriggered = false
        stopRecognition()

        if (wasBargeIn) {
            // 중간 인식으로 말 끊기 직후 인식 세션이 종료된 경우 명령 듣기로 바로 진입
            scheduleListening(VoiceState.LISTENING_FOLLOW_UP, 150L)
            return
        }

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
            val delay = when {
                errorCount >= MAX_ERRORS -> LONG_RETRY_MS
                isSilence -> SILENCE_RESTART_DELAY_MS
                else -> RESTART_DELAY_MS * (errorCount + 1)
            }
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
        const val VOICE_PREFS = "rimo_voiceprint"
        const val KEY_TRAINED = "trained"
        const val KEY_SAMPLES = "samples"
        const val KEY_PITCH = "avg_pitch"
        const val KEY_DURATION = "avg_duration"
        const val KEY_MIN_DURATION = "min_duration"
        const val KEY_COUNT = "sample_count"

        const val DEFAULT_BATCH_SIZE = 5
        const val MAX_STORED_SAMPLES = 50
        val ENROLL_GUIDES = listOf(
            "평소 목소리로",
            "조금 또렷하게",
            "조금 부드럽게",
            "약간 빠르게",
            "조금 떨어져서"
        )

        // '리모야' 및 한국어 음성인식기 흔한 유사 발음 변형 포함
        val WAKE_WORD = Regex("""(?<!\S)(?:헤이[\s,]*리\s*모(?:\s*야)?|(?:리|니|이)\s*(?:모|보)\s*야)""")
        val WHITESPACE_REGEX = Regex("""\s+""")
        val TRIM_CHARS = charArrayOf(' ', ',', '.', '!', '?', '~')
        const val RESTART_DELAY_MS = 400L
        const val SILENCE_RESTART_DELAY_MS = 750L
        const val CHIME_DELAY_MS = 450L
        const val COMMAND_DELAY_MS = 1000L
        const val LONG_RETRY_MS = 30_000L
        const val WATCHDOG_MS = 20_000L
        const val MAX_ERRORS = 5
        const val MAX_SPEECH_LENGTH = 200
    }
}