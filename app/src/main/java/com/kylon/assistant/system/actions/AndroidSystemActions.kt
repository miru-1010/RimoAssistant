package com.kylon.assistant.system.actions

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.AlarmClock
import androidx.core.content.ContextCompat
import com.kylon.assistant.domain.tool.GeoPoint
import com.kylon.assistant.domain.tool.SystemActions
import com.kylon.assistant.domain.tool.TravelMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min

class AndroidSystemActions(context: Context) : SystemActions {

    private val appContext: Context = context.applicationContext
    private val pm: PackageManager get() = appContext.packageManager

    // ---------- 위치 ----------

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    override suspend fun currentLocation(): GeoPoint? {
        if (!hasLocationPermission()) return null
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val enabled = runCatching { lm.getProviders(true) }.getOrDefault(emptyList())
        val candidates = listOf(
            LocationManager.FUSED_PROVIDER,
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER
        ).filter { it in enabled }

        for (p in candidates) {
            val loc = withTimeoutOrNull(6000L) { requestCurrent(lm, p) }
            if (loc != null) return GeoPoint(loc.latitude, loc.longitude)
        }
        val last = candidates.mapNotNull { p ->
            try { lm.getLastKnownLocation(p) } catch (e: SecurityException) { null }
        }.maxByOrNull { it.time }
        return last?.let { GeoPoint(it.latitude, it.longitude) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestCurrent(lm: LocationManager, provider: String): Location? =
        suspendCancellableCoroutine { cont ->
            val signal = CancellationSignal()
            cont.invokeOnCancellation { signal.cancel() }
            try {
                lm.getCurrentLocation(provider, signal, ContextCompat.getMainExecutor(appContext)) { loc: Location? ->
                    if (cont.isActive) cont.resume(loc)
                }
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }

    // ---------- 지오코딩 ----------

    @Suppress("DEPRECATION")
    override suspend fun geocode(query: String): GeoPoint? {
        if (query.isBlank() || !Geocoder.isPresent()) return null
        val geocoder = Geocoder(appContext, Locale.KOREA)
        return try {
            val list: List<Address>? = if (Build.VERSION.SDK_INT >= 33) {
                withTimeoutOrNull(8000L) {
                    suspendCancellableCoroutine<List<Address>?> { cont ->
                        geocoder.getFromLocationName(query, 1, object : Geocoder.GeocodeListener {
                            override fun onGeocode(addresses: MutableList<Address>) {
                                if (cont.isActive) cont.resume(addresses)
                            }

                            override fun onError(errorMessage: String?) {
                                if (cont.isActive) cont.resume(null)
                            }
                        })
                    }
                }
            } else {
                withContext(Dispatchers.IO) { geocoder.getFromLocationName(query, 1) }
            }
            list?.firstOrNull()?.let { GeoPoint(it.latitude, it.longitude) }
        } catch (e: Exception) {
            null
        }
    }

    // ---------- 네이버 지도 ----------

    private fun isNaverMapInstalled(): Boolean = pm.getLaunchIntentForPackage(NAVER_MAP_PKG) != null

    override fun openNaverRoute(origin: GeoPoint, dest: GeoPoint, destName: String, mode: TravelMode): Boolean {
        val appSeg = when (mode) {
            TravelMode.WALK -> "walk"
            TravelMode.TRANSIT -> "public"
            TravelMode.CAR -> "car"
        }
        val webSeg = when (mode) {
            TravelMode.WALK -> "walk"
            TravelMode.TRANSIT -> "transit"
            TravelMode.CAR -> "car"
        }
        val startName = "현재 위치"
        if (isNaverMapInstalled()) {
            val uri = Uri.parse(
                "nmap://route/$appSeg" +
                    "?slat=${origin.lat}&slng=${origin.lng}&sname=${Uri.encode(startName)}" +
                    "&dlat=${dest.lat}&dlng=${dest.lng}&dname=${Uri.encode(destName)}" +
                    "&appname=${appContext.packageName}"
            )
            if (start(Intent(Intent.ACTION_VIEW, uri).setPackage(NAVER_MAP_PKG))) return true
        }
        val web = "https://map.naver.com/p/directions/" +
            "${origin.lng},${origin.lat},${Uri.encode(startName)}/" +
            "${dest.lng},${dest.lat},${Uri.encode(destName)}/-/$webSeg"
        return start(Intent(Intent.ACTION_VIEW, Uri.parse(web)))
    }

    override fun openNaverSearch(query: String): Boolean {
        if (query.isBlank()) return false
        if (isNaverMapInstalled()) {
            val uri = Uri.parse("nmap://search?query=${Uri.encode(query)}&appname=${appContext.packageName}")
            if (start(Intent(Intent.ACTION_VIEW, uri).setPackage(NAVER_MAP_PKG))) return true
        }
        return start(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://m.search.naver.com/search.naver?query=${Uri.encode(query)}"))
        )
    }

    // ---------- 웹사이트 열기 ----------

    override fun openWebsite(url: String): Boolean {
        val raw = url.trim()
        if (raw.isEmpty()) return false
        val full = if (raw.contains("://")) raw else "https://$raw"
        val uri = Uri.parse(full)
        if (uri.scheme?.lowercase() !in listOf("http", "https")) return false
        return start(Intent(Intent.ACTION_VIEW, uri))
    }

    // ---------- 앱 실행 (유사도 기반 자동 매칭) ----------

    @Suppress("DEPRECATION")
    override fun launchApp(appName: String): Boolean {
        val raw = normalize(appName)
        if (raw.isBlank()) return false
        val target = ALIASES[raw] ?: raw
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val labeled = try {
            pm.queryIntentActivities(main, 0).map { it to normalize(it.loadLabel(pm).toString()) }
        } catch (e: Exception) {
            return false
        }
        val match = labeled.firstOrNull { it.second == target }
            ?: labeled.firstOrNull { it.second.contains(target) }
            ?: labeled.firstOrNull { it.second.length >= 2 && target.contains(it.second) }
            ?: labeled.maxByOrNull { similarity(target, it.second) }
                ?.takeIf { similarity(target, it.second) >= 0.45 }
        val pkg = match?.first?.activityInfo?.packageName ?: return false
        val intent = pm.getLaunchIntentForPackage(pkg) ?: return false
        return start(intent)
    }

    private fun normalize(s: String): String = s.lowercase(Locale.ROOT).replace(Regex("\\s+"), "")

    private fun similarity(a: String, b: String): Double {
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                dp[j] = if (a[i - 1] == b[j - 1]) prev else 1 + min(prev, min(dp[j], dp[j - 1]))
                prev = temp
            }
        }
        return 1.0 - (dp[b.length].toDouble() / maxLen)
    }

    // ---------- 알람/타이머 ----------

    override fun setAlarm(hour: Int, minute: Int, label: String?): Boolean {
        if (hour !in 0..23 || minute !in 0..59) return false
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (!label.isNullOrBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        return start(intent)
    }

    override fun setTimer(seconds: Int, label: String?): Boolean {
        if (seconds !in 1..86400) return false
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (!label.isNullOrBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        return start(intent)
    }

    // ---------- 공통 ----------

    private fun start(intent: Intent): Boolean = try {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(intent)
        true
    } catch (e: Exception) {
        false
    }

    private companion object {
        const val NAVER_MAP_PKG = "com.nhn.android.nmap"
        val ALIASES = mapOf(
            "카톡" to "카카오톡",
            "카카오" to "카카오톡",
            "유튜브" to "youtube",
            "유튭" to "youtube",
            "너튜브" to "youtube",
            "크롬" to "chrome",
            "지메일" to "gmail",
            "구글지도" to "maps",
            "구글맵" to "maps",
            "플레이스토어" to "play스토어",
            "인스타" to "instagram",
            "인스타그램" to "instagram",
            "페북" to "facebook",
            "배민" to "배달의민족",
            "당근" to "당근마켓"
        )
    }
}