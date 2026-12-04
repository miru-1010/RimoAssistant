package com.kylon.assistant.system.overlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.kylon.assistant.RimoRuntime

class AssistantOverlayService : Service() {

    private enum class Mode { LISTENING, THINKING, REPLY }

    private val handler = Handler(Looper.getMainLooper())
    private val autoClose = Runnable { stopSelf() }

    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var bodyView: TextView? = null
    private var inputRow: LinearLayout? = null
    private var inputView: EditText? = null

    private var mode = Mode.LISTENING
    private var isInputMode = false
    private var spoke = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        RimoRuntime.init(this)
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == null || isRouteCardVisible ||
            !Settings.canDrawOverlays(this) || !ensureCard()
        ) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_LISTENING -> render(Mode.LISTENING, "듣고 있습니다...")
            ACTION_THINKING -> render(Mode.THINKING, "생각 중...")
            ACTION_REPLY -> {
                spoke = isReplySpeaking
                render(Mode.REPLY, intent.getStringExtra(EXTRA_TEXT).orEmpty())
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (instance === this) instance = null
        hideKeyboard()
        rootView?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        rootView = null
        params = null
        bodyView = null
        inputRow = null
        inputView = null
        super.onDestroy()
    }

    private fun render(newMode: Mode, text: String) {
        mode = newMode
        bodyView?.text = text
        scheduleClose()
    }

    /** 현재 상태에 맞춰 자동 닫힘 타이머를 다시 건다. 입력 중에는 걸지 않는다. */
    private fun scheduleClose() {
        handler.removeCallbacks(autoClose)
        if (isInputMode) return
        val delay = when {
            mode != Mode.REPLY -> SAFETY_TIMEOUT_MS
            isReplySpeaking -> SAFETY_TIMEOUT_MS
            spoke -> AFTER_SPEECH_MS
            else -> NO_SPEECH_MS
        }
        handler.postDelayed(autoClose, delay)
    }

    // ---------- 입력 모드 ----------

    private fun enterInputMode() {
        if (isInputMode) return
        val root = rootView ?: return
        val lp = params ?: return
        isInputMode = true
        handler.removeCallbacks(autoClose)

        bodyView?.maxLines = EXPANDED_LINES
        inputRow?.apply {
            visibility = View.VISIBLE
            alpha = 0f
            translationY = -dp(8).toFloat()
            animate().alpha(1f).translationY(0f).setDuration(180L).start()
        }

        // 포커스를 받되, 바깥 터치는 아래 앱으로 전달하고 감지만 한다
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        runCatching { windowManager?.updateViewLayout(root, lp) }
        inputView?.requestFocus()
        // 창이 이미 포커스를 가진 경우. 아니면 onWindowFocusChanged에서 처리
        if (root.hasWindowFocus()) showKeyboard()
    }

    private fun exitInputMode() {
        if (!isInputMode) return
        isInputMode = false
        hideKeyboard()
        inputView?.clearFocus()
        inputRow?.visibility = View.GONE
        bodyView?.maxLines = COLLAPSED_LINES

        val root = rootView ?: return
        val lp = params ?: return
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        runCatching { windowManager?.updateViewLayout(root, lp) }
        scheduleClose()
    }

    private fun showKeyboard() {
        val input = inputView ?: return
        input.requestFocus()
        input.post {
            if (isInputMode) {
                getSystemService(InputMethodManager::class.java)
                    .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun hideKeyboard() {
        val token = inputView?.windowToken ?: return
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(token, 0)
    }

    private fun send() {
        val text = inputView?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        inputView?.text?.clear()
        exitInputMode()
        render(Mode.THINKING, "생각 중...")
        RimoRuntime.submit(text, showOverlay = true)
    }

    // ---------- 카드 UI ----------

    private fun ensureCard(): Boolean {
        if (rootView != null) return true
        val manager = getSystemService(WindowManager::class.java)

        val title = label("리모", 15f, COLOR_ACCENT).apply {
            setTypeface(typeface, Typeface.BOLD)
        }
        val close = label("✕", 16f, COLOR_TEXT).apply {
            contentDescription = "닫기"
            gravity = Gravity.CENTER
            setOnClickListener { stopSelf() }
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(close, LinearLayout.LayoutParams(dp(40), dp(40)))
        }

        val body = label("", 15f, COLOR_TEXT).apply {
            maxLines = COLLAPSED_LINES
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, dp(8), 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setOnClickListener { enterInputMode() }
        }

        val input = EditText(this).apply {
            hint = "이어서 물어보세요"
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = rounded(COLOR_INPUT)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    send()
                    true
                } else false
            }
        }
        val sendButton = label("전송", 14f, COLOR_INPUT).apply {
            gravity = Gravity.CENTER
            background = rounded(COLOR_ACCENT)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener { send() }
        }
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), dp(8), 0)
            addView(input, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(sendButton, LinearLayout.LayoutParams(WRAP, WRAP).apply {
                marginStart = dp(8)
            })
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(8), dp(14))
            background = rounded(COLOR_CARD)
            elevation = dp(6).toFloat()
            addView(header, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(body, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
            setOnClickListener { enterInputMode() }
        }

        val root = object : FrameLayout(this) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    exitInputMode()
                    return true
                }
                return super.dispatchTouchEvent(event)
            }

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (isInputMode && event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) exitInputMode()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus && isInputMode) showKeyboard()
            }
        }.apply {
            setPadding(dp(12), 0, dp(12), dp(8))
            clipToPadding = false
            addView(card, FrameLayout.LayoutParams(MATCH, WRAP))
        }

        val lp = WindowManager.LayoutParams(
            MATCH,
            WRAP,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP
            y = dp(48)
        }

        return runCatching {
            manager.addView(root, lp)
            windowManager = manager
            rootView = root
            params = lp
            bodyView = body
            inputRow = row
            inputView = input

            card.alpha = 0f
            card.translationY = -dp(16).toFloat()
            card.animate().alpha(1f).translationY(0f).setDuration(220L).start()
        }.isSuccess
    }

    private fun label(value: String, sp: Float, color: Int) = TextView(this).apply {
        text = value
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(20).toFloat()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val ACTION_LISTENING = "com.kylon.assistant.overlay.LISTENING"
        private const val ACTION_THINKING = "com.kylon.assistant.overlay.THINKING"
        private const val ACTION_REPLY = "com.kylon.assistant.overlay.REPLY"
        private const val EXTRA_TEXT = "extra_text"

        private const val AFTER_SPEECH_MS = 2_000L
        private const val NO_SPEECH_MS = 5_000L
        // 완료 콜백이나 응답이 끝내 오지 않을 때의 안전장치
        private const val SAFETY_TIMEOUT_MS = 60_000L

        private const val COLLAPSED_LINES = 3
        private const val EXPANDED_LINES = 8

        private const val COLOR_CARD = 0xFFEBE0D0.toInt()
        private const val COLOR_ACCENT = 0xFFB08968.toInt()
        private const val COLOR_TEXT = 0xFF3E3226.toInt()
        private const val COLOR_INPUT = 0xFFFFF8F0.toInt()

        private const val MATCH = WindowManager.LayoutParams.MATCH_PARENT
        private const val WRAP = WindowManager.LayoutParams.WRAP_CONTENT

        @Volatile
        private var isRouteCardVisible = false

        private var instance: AssistantOverlayService? = null
        private var isReplySpeaking = false

        fun showListening(context: Context): Boolean =
            start(context, ACTION_LISTENING)

        fun showThinking(context: Context): Boolean =
            start(context, ACTION_THINKING)

        fun showReply(context: Context, text: String, speaking: Boolean): Boolean {
            isReplySpeaking = speaking
            return start(context, ACTION_REPLY, text)
        }

        /** TTS 완료, 오류, 중단 시 메인 스레드에서 호출 */
        fun onSpeechFinished() {
            if (!isReplySpeaking) return
            isReplySpeaking = false
            instance?.let {
                it.spoke = true
                if (it.mode == Mode.REPLY) it.scheduleClose()
            }
        }

        /** 호출 후 명령 없이 듣기가 끝난 경우 */
        fun onListeningCancelled() {
            val service = instance ?: return
            if (service.mode != Mode.LISTENING || service.isInputMode) return
            service.handler.removeCallbacks(service.autoClose)
            service.handler.postDelayed(service.autoClose, AFTER_SPEECH_MS)
        }

        fun hide(context: Context) {
            context.stopService(Intent(context, AssistantOverlayService::class.java))
        }

        fun onRouteCardShown(context: Context) {
            isRouteCardVisible = true
            hide(context)
        }

        fun onRouteCardClosed() {
            isRouteCardVisible = false
        }

        private fun start(context: Context, action: String, text: String? = null): Boolean {
            if (isRouteCardVisible || !Settings.canDrawOverlays(context)) return false
            val intent = Intent(context, AssistantOverlayService::class.java)
                .setAction(action)
                .putExtra(EXTRA_TEXT, text)
            return runCatching { context.startService(intent) != null }.getOrDefault(false)
        }
    }
}