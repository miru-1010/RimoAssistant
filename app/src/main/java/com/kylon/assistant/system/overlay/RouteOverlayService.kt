package com.kylon.assistant.system.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.kylon.assistant.domain.tool.GeoPoint
import com.kylon.assistant.domain.tool.TravelMode
import com.kylon.assistant.domain.usecase.RouteCardRequest
import com.kylon.assistant.domain.usecase.formatDistance
import com.kylon.assistant.domain.usecase.haversineMeters
import com.kylon.assistant.system.actions.AndroidSystemActions
import kotlin.math.roundToInt

class RouteOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var card: LinearLayout? = null
    private val handler = Handler(Looper.getMainLooper())
    private val autoClose = Runnable { stopSelf() }

    private var originName = "현재 위치"
    private var oLat = 0.0
    private var oLng = 0.0
    private var destName = ""
    private var dLat = 0.0
    private var dLng = 0.0
    private var mode = TravelMode.WALK
    private var favNames: Array<String> = emptyArray()
    private var favLats: DoubleArray = DoubleArray(0)
    private var favLngs: DoubleArray = DoubleArray(0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (intent == null || !Settings.canDrawOverlays(this) || !readRequest(intent)) {
            stopSelf()
            return START_NOT_STICKY
        }
        showCard()
        resetAutoClose()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(autoClose)
        card?.let { runCatching { windowManager.removeView(it) } }
        card = null
        AssistantOverlayService.onRouteCardClosed()
        super.onDestroy()
    }

    // ---------- 포그라운드 ----------

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "길찾기 카드", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle("리모")
            .setContentText("길찾기 카드를 표시하고 있습니다.")
            .setOngoing(true)
            .build()
        startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    // ---------- 요청 파싱 ----------

    private fun readRequest(i: Intent): Boolean {
        if (!i.hasExtra(EX_DEST_NAME)) return false
        originName = i.getStringExtra(EX_ORIGIN_NAME) ?: "현재 위치"
        oLat = i.getDoubleExtra(EX_ORIGIN_LAT, 0.0)
        oLng = i.getDoubleExtra(EX_ORIGIN_LNG, 0.0)
        destName = i.getStringExtra(EX_DEST_NAME) ?: return false
        dLat = i.getDoubleExtra(EX_DEST_LAT, 0.0)
        dLng = i.getDoubleExtra(EX_DEST_LNG, 0.0)
        mode = runCatching { TravelMode.valueOf(i.getStringExtra(EX_MODE) ?: "") }.getOrDefault(TravelMode.WALK)
        favNames = i.getStringArrayExtra(EX_FAV_NAMES) ?: emptyArray()
        favLats = i.getDoubleArrayExtra(EX_FAV_LATS) ?: DoubleArray(0)
        favLngs = i.getDoubleArrayExtra(EX_FAV_LNGS) ?: DoubleArray(0)
        val n = minOf(favNames.size, favLats.size, favLngs.size)
        favNames = favNames.copyOf(n).requireNoNulls()
        favLats = favLats.copyOf(n)
        favLngs = favLngs.copyOf(n)
        return true
    }

    // ---------- 카드 UI ----------

    private fun showCard() {
        AssistantOverlayService.onRouteCardShown(this)
        if (card == null) {
            val c = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(16))
                background = rounded(COLOR_CARD, 20)
                elevation = dp(8).toFloat()
                alpha = 0f
                translationY = -dp(36).toFloat()
                scaleX = 0.94f
                scaleY = 0.94f
            }
            val lp = WindowManager.LayoutParams(
                resources.displayMetrics.widthPixels - dp(32),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(56)
            }
            windowManager.addView(c, lp)
            card = c
            c.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(340L)
                .setInterpolator(android.view.animation.OvershootInterpolator(1.35f))
                .start()
        }
        rebuild()
    }

    private fun rebuild() {
        val c = card ?: return
        c.removeAllViews()
        c.addView(headerRow())
        c.addView(routeRow("출발", originName, false, 10))
        c.addView(routeRow("도착", destName, true, 4))
        val meters = haversineMeters(oLat, oLng, dLat, dLng)
        c.addView(label("직선거리 약 ${formatDistance(meters)}", 12f, COLOR_ACCENT, false).also {
            it.layoutParams = lpMatch(top = 6)
        })
        c.addView(tabRow())
        if (favNames.isNotEmpty()) c.addView(favBlock())
        c.addView(openButton())
    }

    private fun headerRow(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(label("길찾기", 13f, COLOR_ACCENT, true).also {
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        addView(label("닫기", 13f, COLOR_TEXT, false).also {
            it.setPadding(dp(8), dp(4), dp(4), dp(4))
            it.setOnClickListener { stopSelf() }
        })
    }

    private fun routeRow(title: String, value: String, bold: Boolean, top: Int): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = lpMatch(top = top)
            addView(label(title, 13f, COLOR_ACCENT, true).also {
                it.layoutParams = LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            addView(label(value, 16f, COLOR_TEXT, bold))
        }

    private fun tabRow(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = lpMatch(top = 12)
        val tabs = listOf(
            TravelMode.WALK to "도보",
            TravelMode.TRANSIT to "대중교통",
            TravelMode.CAR to "자차"
        )
        tabs.forEachIndexed { idx, (m, name) ->
            val selected = m == mode
            addView(label(name, 14f, if (selected) COLOR_ON_ACCENT else COLOR_TEXT, selected).also {
                it.gravity = Gravity.CENTER
                it.setPadding(dp(8), dp(10), dp(8), dp(10))
                it.background = rounded(if (selected) COLOR_ACCENT else COLOR_BG, 20)
                it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < tabs.lastIndex) marginEnd = dp(6)
                }
                it.setOnClickListener {
                    mode = m
                    resetAutoClose()
                    rebuild()
                }
            })
        }
    }

    private fun favBlock(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = lpMatch(top = 12)
        addView(label("즐겨찾기", 12f, COLOR_ACCENT, true))
        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = lpMatch(top = 6)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                favNames.forEachIndexed { i, name ->
                    val selected = name == destName
                    addView(label(name, 13f, if (selected) COLOR_ON_ACCENT else COLOR_TEXT, selected).also {
                        it.setPadding(dp(14), dp(8), dp(14), dp(8))
                        it.background = rounded(if (selected) COLOR_SUCCESS else COLOR_BG, 20)
                        it.layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = dp(8) }
                        it.setOnClickListener {
                            destName = name
                            dLat = favLats[i]
                            dLng = favLngs[i]
                            resetAutoClose()
                            rebuild()
                        }
                    })
                }
            })
        })
    }

    private fun openButton(): View = label("네이버 지도로 열기", 15f, COLOR_ON_ACCENT, true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(13), dp(12), dp(13))
        background = rounded(COLOR_ACCENT, 20)
        layoutParams = lpMatch(top = 14)
        setOnClickListener {
            val ok = AndroidSystemActions(applicationContext).openNaverRoute(
                GeoPoint(oLat, oLng), GeoPoint(dLat, dLng), destName, mode
            )
            if (ok) stopSelf()
            else {
                resetAutoClose()
                Toast.makeText(applicationContext, "네이버 지도를 열지 못했습니다.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---------- 헬퍼 ----------

    private fun resetAutoClose() {
        handler.removeCallbacks(autoClose)
        handler.postDelayed(autoClose, AUTO_CLOSE_MS)
    }

    private fun label(text: String, sp: Float, color: Int, bold: Boolean) = TextView(this).apply {
        this.text = text
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun lpMatch(top: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(top) }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val CHANNEL_ID = "rimo_overlay"
        private const val NOTIF_ID = 1001
        private const val AUTO_CLOSE_MS = 15_000L

        private const val COLOR_BG = 0xFFF5EFE6.toInt()
        private const val COLOR_CARD = 0xFFEBE0D0.toInt()
        private const val COLOR_ACCENT = 0xFFB08968.toInt()
        private const val COLOR_TEXT = 0xFF3E3226.toInt()
        private const val COLOR_SUCCESS = 0xFF7A8F6A.toInt()
        private const val COLOR_ON_ACCENT = 0xFFFFF8F0.toInt()

        private const val EX_ORIGIN_NAME = "origin_name"
        private const val EX_ORIGIN_LAT = "origin_lat"
        private const val EX_ORIGIN_LNG = "origin_lng"
        private const val EX_DEST_NAME = "dest_name"
        private const val EX_DEST_LAT = "dest_lat"
        private const val EX_DEST_LNG = "dest_lng"
        private const val EX_MODE = "mode"
        private const val EX_FAV_NAMES = "fav_names"
        private const val EX_FAV_LATS = "fav_lats"
        private const val EX_FAV_LNGS = "fav_lngs"

        fun createIntent(context: Context, req: RouteCardRequest): Intent =
            Intent(context, RouteOverlayService::class.java).apply {
                putExtra(EX_ORIGIN_NAME, req.originName)
                putExtra(EX_ORIGIN_LAT, req.origin.latitude)
                putExtra(EX_ORIGIN_LNG, req.origin.longitude)
                putExtra(EX_DEST_NAME, req.destinationName)
                putExtra(EX_DEST_LAT, req.destination.latitude)
                putExtra(EX_DEST_LNG, req.destination.longitude)
                putExtra(EX_MODE, req.mode.name)
                putExtra(EX_FAV_NAMES, req.favorites.map { it.name }.toTypedArray())
                putExtra(EX_FAV_LATS, req.favorites.map { it.point.latitude }.toDoubleArray())
                putExtra(EX_FAV_LNGS, req.favorites.map { it.point.longitude }.toDoubleArray())
            }
    }
}