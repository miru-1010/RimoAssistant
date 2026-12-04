package com.kylon.assistant.system.audio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.kylon.assistant.MainActivity
import com.kylon.assistant.RimoRuntime

class RimoVoiceService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        RimoRuntime.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startAsForeground()) {
            RimoRuntime.showNotice("호출 대기를 시작하지 못했습니다. 권한을 확인해 주세요.")
            stopSelf()
            return START_NOT_STICKY
        }
        RimoRuntime.isServiceRunning = true
        RimoRuntime.onVoiceFatal = { stopSelf() }
        val voice = RimoRuntime.voice
        voice.startWakeWordLoop { command -> RimoRuntime.submit(command) }
        if (!voice.isWakeLoopEnabled) stopSelf()
        // 마이크 서비스는 백그라운드에서 자동 재시작할 수 없음
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        RimoRuntime.onVoiceFatal = null
        RimoRuntime.voice.stopWakeWordLoop()
        RimoRuntime.isServiceRunning = false
        RimoRuntime.releaseVoiceIfUnused()
        super.onDestroy()
    }

    private fun startAsForeground(): Boolean = runCatching {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "호출 대기", NotificationManager.IMPORTANCE_LOW)
        )
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, RimoVoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "중지",
            stop
        ).build()
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("리모 대기 중")
            .setContentText("\"리모야\" 또는 \"헤이 리모\"라고 부르세요.")
            .setContentIntent(openApp)
            .addAction(stopAction)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 30) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            // 백그라운드 길찾기에서 현재 위치를 읽기 위해 필요
            if (hasLocationPermission()) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            startForeground(NOTIF_ID, notification, type)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }.isSuccess

    private fun hasLocationPermission(): Boolean =
        listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ).any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    companion object {
        private const val CHANNEL_ID = "rimo_voice"
        private const val NOTIF_ID = 1002
        private const val ACTION_STOP = "com.kylon.assistant.action.STOP_VOICE"

        /** 앱 화면이 보이는 상태에서만 호출 */
        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, RimoVoiceService::class.java)
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RimoVoiceService::class.java))
        }
    }
}