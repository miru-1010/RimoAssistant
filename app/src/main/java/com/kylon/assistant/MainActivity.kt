package com.kylon.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import com.kylon.assistant.presentation.main.MainScreen
import com.kylon.assistant.presentation.theme.RimoTheme
import com.kylon.assistant.system.audio.RimoVoiceService
import com.kylon.assistant.system.audio.VoiceState

class MainActivity : ComponentActivity() {

    private var overlayGranted by mutableStateOf(false)
    private var micGranted by mutableStateOf(false)
    private var pendingVoiceStart = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            micGranted = hasMicPermission()
            if (!micGranted) pendingVoiceStart = false
            startPendingVoice()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        RimoRuntime.init(this)
        RimoRuntime.isUiAlive = true
        micGranted = hasMicPermission()

        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) {
            pendingVoiceStart = isVoiceIntent(intent)
        }
        addOnNewIntentListener { newIntent ->
            setIntent(newIntent)
            if (isVoiceIntent(newIntent)) {
                pendingVoiceStart = true
                if (!hasMicPermission()) requestMicPermission()
                else if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) startPendingVoice()
            }
        }
        requestRuntimePermissions()

        setContent {
            RimoTheme {
                val voice = RimoRuntime.voice
                MainScreen(
                    messages = RimoRuntime.messages,
                    isLoading = RimoRuntime.isLoading,
                    savedKeysText = RimoRuntime.keysText,
                    savedKeyCount = RimoRuntime.keyCount,
                    overlayGranted = overlayGranted,
                    micGranted = micGranted,
                    wakeEnabled = RimoRuntime.isServiceRunning,
                    ttsEnabled = voice.isTtsEnabled,
                    isListening = voice.state == VoiceState.LISTENING_COMMAND ||
                        voice.state == VoiceState.LISTENING_FOLLOW_UP,
                    onSend = RimoRuntime::submit,
                    onSaveKeys = RimoRuntime::saveKeys,
                    onRequestOverlay = ::requestOverlayPermission,
                    onRequestMic = ::requestMicPermission,
                    onToggleWake = ::toggleWake,
                    onToggleTts = { RimoRuntime.setTtsEnabled(!voice.isTtsEnabled) },
                    onMic = ::toggleMic
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        RimoRuntime.voice.resume()
    }

    override fun onResume() {
        super.onResume()
        overlayGranted = Settings.canDrawOverlays(this)
        micGranted = hasMicPermission()
        startPendingVoice()
    }

    override fun onStop() {
        if (!RimoRuntime.isServiceRunning) RimoRuntime.voice.pause()
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) {
            RimoRuntime.isUiAlive = false
            RimoRuntime.releaseVoiceIfUnused()
        }
        super.onDestroy()
    }

    private fun isVoiceIntent(intent: Intent): Boolean =
        intent.getBooleanExtra(EXTRA_START_VOICE, false) ||
            intent.action == Intent.ACTION_ASSIST ||
            intent.action == Intent.ACTION_VOICE_COMMAND ||
            intent.component?.className?.endsWith(".VoiceShortcut") == true

    private fun startPendingVoice() {
        if (!pendingVoiceStart || !hasMicPermission()) return
        pendingVoiceStart = false
        startListening()
    }

    private fun startListening() {
        RimoRuntime.voice.startSingleCommand { RimoRuntime.submit(it) }
    }

    private fun toggleMic() {
        val voice = RimoRuntime.voice
        when {
            !hasMicPermission() -> {
                pendingVoiceStart = true
                requestMicPermission()
            }
            voice.state == VoiceState.LISTENING_COMMAND -> voice.cancelSingleCommand()
            else -> startListening()
        }
    }

    private fun toggleWake() {
        when {
            RimoRuntime.isServiceRunning -> RimoVoiceService.stop(this)
            !hasMicPermission() -> requestMicPermission()
            !Settings.canDrawOverlays(this) -> {
                // 백그라운드에서 다른 앱을 열려면 필요
                RimoRuntime.showNotice("다른 앱 위에 표시를 허용한 뒤 호출 대기를 다시 켜 주세요.")
                requestOverlayPermission()
            }
            else -> runCatching { RimoVoiceService.start(this) }
                .onFailure { RimoRuntime.showNotice("호출 대기를 시작하지 못했습니다.") }
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestMicPermission() {
        permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
    }

    private fun requestOverlayPermission() {
        startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        )
    }

    private fun requestRuntimePermissions() {
        val wanted = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.RECORD_AUDIO)
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.SEND_SMS)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (wanted.isNotEmpty()) permissionLauncher.launch(wanted.toTypedArray())
    }

    companion object {
        const val EXTRA_START_VOICE = "EXTRA_START_VOICE"
    }
}
