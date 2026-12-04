package com.kylon.assistant.system.audio

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper

class SoundEffectManager {

    private val handler = Handler(Looper.getMainLooper())
    private var toneGenerator: ToneGenerator? =
        runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, VOLUME) }.getOrNull()

    /** 호출어 감지 확인음 (상승음) */
    fun playWakeChime() = playPair(ToneGenerator.TONE_DTMF_1, ToneGenerator.TONE_DTMF_D)

    /** 인식 종료음 (하강음) */
    fun playEndChime() = playPair(ToneGenerator.TONE_DTMF_D, ToneGenerator.TONE_DTMF_1)

    fun release() {
        handler.removeCallbacksAndMessages(null)
        toneGenerator?.release()
        toneGenerator = null
    }

    private fun playPair(first: Int, second: Int) {
        handler.removeCallbacksAndMessages(null)
        toneGenerator?.startTone(first, TONE_MS)
        handler.postDelayed({ toneGenerator?.startTone(second, TONE_MS) }, GAP_MS)
    }

    private companion object {
        const val VOLUME = 70
        const val TONE_MS = 90
        const val GAP_MS = 110L
    }
}