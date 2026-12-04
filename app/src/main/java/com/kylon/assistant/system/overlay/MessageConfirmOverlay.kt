package com.kylon.assistant.system.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.kylon.assistant.domain.action.PendingMessage

object MessageConfirmOverlay {
    private var view: View? = null

    fun hide(context: Context) {
        view?.let { runCatching { context.getSystemService(WindowManager::class.java).removeView(it) } }
        view = null
    }

    fun show(context: Context, m: PendingMessage, onSend: () -> Unit, onCancel: () -> Unit) {
        hide(context)
        if (!Settings.canDrawOverlays(context)) return
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        fun bg(color: Long) = GradientDrawable().apply {
            setColor(color.toInt())
            cornerRadius = dp(20).toFloat()
        }
        fun text(value: String, color: Long = 0xFF3E3226) = TextView(context).apply {
            text = value
            textSize = 15f
            setTextColor(color.toInt())
        }
        fun button(value: String, action: () -> Unit) = text(value, 0xFFFFF8F0).apply {
            background = bg(0xFFB08968)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            setOnClickListener { action() }
        }

        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(text(m.recipient.name.take(1), 0xFFFFF8F0).apply {
                gravity = Gravity.CENTER
                background = bg(0xFFB08968)
            }, LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(text("${m.recipient.name} · ${m.channel.label}\n${m.recipient.phone}").apply {
                setPadding(dp(12), 0, 0, 0)
            })
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = bg(0xFFEBE0D0)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(header)
            addView(text(m.body.ifBlank { "(내용을 말씀해 주세요)" }).apply {
                setPadding(0, dp(12), 0, dp(12))
                maxLines = 8
            })
            addView(LinearLayout(context).apply {
                gravity = Gravity.END
                addView(button("취소", onCancel))
                // 8줄을 넘으면 앱에서 전체 내용을 확인하고 보내도록 버튼을 숨김
                if (m.body.isNotBlank() && m.body.length <= 160 && m.body.count { it == '\n' } < 8) {
                    addView(button("전송", onSend), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
                }
            })
        }
        val lp = WindowManager.LayoutParams(
            context.resources.displayMetrics.widthPixels - dp(24), -2,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }
        runCatching {
            context.getSystemService(WindowManager::class.java).addView(card, lp)
            view = card
            card.scaleX = 0.9f
            card.scaleY = 0.9f
            card.animate().scaleX(1f).scaleY(1f).setInterpolator(OvershootInterpolator()).setDuration(300).start()
        }
    }
}