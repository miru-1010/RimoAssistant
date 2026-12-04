package com.kylon.assistant.system.actions

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import com.kylon.assistant.domain.action.*
import com.kylon.assistant.system.accessibility.KakaoSendService
import kotlinx.coroutines.*

class AndroidMessageGateway(context: Context) : MessageGateway {
    private val app = context.applicationContext

    private fun granted(p: String) =
        ContextCompat.checkSelfPermission(app, p) == PackageManager.PERMISSION_GRANTED

    override suspend fun findDeviceContacts(name: String): List<Recipient> = withContext(Dispatchers.IO) {
        if (!granted(Manifest.permission.READ_CONTACTS)) return@withContext emptyList()
        fun query(where: String, arg: String): List<Recipient> = runCatching {
            app.contentResolver.query(
                Phone.CONTENT_URI, arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER), where, arrayOf(arg), null
            )?.use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val n = c.getString(0) ?: continue
                        val number = c.getString(1) ?: continue
                        add(Recipient(n, number))
                    }
                }
            }.orEmpty()
        }.getOrDefault(emptyList())

        query("${Phone.DISPLAY_NAME} = ?", name)
            .ifEmpty { query("${Phone.DISPLAY_NAME} LIKE ?", "%$name%") }
    }

    override suspend fun send(message: PendingMessage): String = when (message.channel) {
        Channel.SMS -> sendSms(message)
        Channel.KAKAO -> sendKakao(message)
    }

    private suspend fun sendSms(m: PendingMessage): String = withContext(Dispatchers.Main) {
        if (!granted(Manifest.permission.SEND_SMS)) {
            return@withContext "문자 권한이 없어 보내지 못했습니다. 앱 설정에서 SMS 권한을 허용해 주세요."
        }
        val action = "${app.packageName}.SMS_SENT.${m.id}"
        val done = CompletableDeferred<Boolean>()
        var receiver: BroadcastReceiver? = null
        try {
            val manager = if (Build.VERSION.SDK_INT >= 31) app.getSystemService(SmsManager::class.java)
            else @Suppress("DEPRECATION") SmsManager.getDefault()
            val parts = manager.divideMessage(m.body)
            var remaining = parts.size
            var ok = true
            receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    if (resultCode != Activity.RESULT_OK) ok = false
                    if (--remaining == 0) done.complete(ok)
                }
            }
            ContextCompat.registerReceiver(app, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            val sent = ArrayList(parts.indices.map {
                PendingIntent.getBroadcast(
                    app, it, Intent(action).setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE
                )
            })
            manager.sendMultipartTextMessage(m.recipient.phone, null, parts, sent, null)
            when (withTimeoutOrNull(15_000L) { done.await() }) {
                true -> "${m.recipient.name}님께 문자를 보냈습니다."
                false -> "문자 발송에 실패했습니다. 메시지 앱에서 확인해 주세요."
                null -> "발송 결과를 확인하지 못했습니다. 다시 보내기 전에 메시지 앱을 확인해 주세요."
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "문자 발송에 실패했습니다. 메시지 앱에서 직접 보내 주세요."
        } finally {
            receiver?.let { runCatching { app.unregisterReceiver(it) } }
        }
    }

    private suspend fun sendKakao(m: PendingMessage): String = withContext(Dispatchers.Main) {
        app.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("리모 메시지", m.body))
        val intent = app.packageManager.getLaunchIntentForPackage("com.kakao.talk")
            ?: return@withContext "카카오톡을 찾지 못했습니다. 메시지는 클립보드에 복사했습니다."
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

        val service = KakaoSendService.instance
        val result = service?.arm(m.recipient.name, m.body)
        if (runCatching { app.startActivity(intent) }.isFailure) {
            service?.disarm()
            return@withContext "카카오톡을 열지 못했습니다. 메시지는 클립보드에 복사했습니다."
        }
        if (result == null) {
            "메시지를 복사했습니다. ${m.recipient.name} 대화방에 붙여넣고 전송해 주세요."
        } else if (withTimeoutOrNull(15_000L) { result.await() } == true) {
            "카카오톡 전송 버튼을 눌렀습니다. 대화방에서 확인해 주세요."
        } else {
            service.disarm()
            "자동 전송을 완료하지 못했습니다. 대화방을 확인하고, 없으면 붙여넣어 보내 주세요."
        }
    }
}