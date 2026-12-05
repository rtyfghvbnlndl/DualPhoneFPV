package dev.opencode.videolink

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * 手机定位（仅用于 OSD / 地图参考，绝不进入 PX4 控制回路）。
 *
 * 与旧实现相比：
 *  - App 启动即注册 GPS + NETWORK + PASSIVE，不再等推流开始；
 *  - 同时监听多个 provider，GPS 优先、网络定位兜底；
 *  - 上次定位持久化，冷启动/室内无 fix 时也能给地图一个真实中心；
 *  - 记录定位时间与卫星数，地面站可区分“实时定位”和“上次位置”。
 */
object PhoneLocation {
    private const val TAG = "VideoLink"
    private const val PREFS = "videolink_loc"

    data class Fix(
        val lat: Double,
        val lon: Double,
        val speedMps: Float,
        val altitudeM: Float,
        val bearingDeg: Float,
        val accuracyM: Float,
        val timeMs: Long,
        val provider: String
    ) {
        fun ageMs(now: Long = System.currentTimeMillis()): Long =
            if (timeMs <= 0L) Long.MAX_VALUE else (now - timeMs).coerceAtLeast(0L)
    }

    @Volatile
    private var fix: Fix? = null

    @Volatile
    var satellitesUsed: Int = 0
        private set

    @Volatile
    var satellitesVisible: Int = 0
        private set

    private var appContext: Context? = null
    private var started = false
    private var lastPersistAt = 0L
    private var lastStartAt = 0L
    private var gnssCallback: Any? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) = accept(location)
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    /** 在 Activity/Service 启动时调用；重复调用安全。 */
    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
            loadCache()
        }
        start()
    }

    fun start() {
        val ctx = appContext ?: return
        if (started) return
        if (!hasPermission(ctx)) return
        val lm = try {
            ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        } catch (_: Exception) {
            return
        }
        started = true
        val firstAttempt = lastStartAt == 0L
        lastStartAt = SystemClock.elapsedRealtime()
        if (firstAttempt) {
            Log.i(
                TAG,
                "location start: fine=${Build.VERSION.SDK_INT >= 23 && ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED} " +
                    "coarse=${Build.VERSION.SDK_INT >= 23 && ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED} " +
                    "gps=${lm.isProviderEnabled(LocationManager.GPS_PROVIDER)} " +
                    "net=${lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)} " +
                    "enabled=${if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled else true}"
            )
        }

        // 先取一次缓存，室内也能马上有位置
        for (p in arrayOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )) {
            try {
                lm.getLastKnownLocation(p)?.let { accept(it) }
            } catch (_: Exception) {
            }
        }

        for (p in arrayOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )) {
            try {
                if (!lm.isProviderEnabled(p)) continue
                lm.requestLocationUpdates(p, 1000L, 0f, listener, Looper.getMainLooper())
            } catch (e: Exception) {
                Log.w(TAG, "location provider $p unavailable: ${e.message}")
            }
        }
        registerGnss(ctx, lm)
    }

    /** 权限授予后调用（onResume / onRequestPermissionsResult）。 */
    fun onPermissionGranted() {
        start()
    }

    /**
     * 定位被系统关闭后重新打开、或长时间没有 fix 时，定期重新注册 provider。
     * 由界面每 2 秒调用一次，内部限流 15 秒。
     */
    fun retryIfNeeded() {
        val ctx = appContext ?: return
        if (!hasPermission(ctx) || !isEnabled()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastStartAt < 15000L) return
        val cur = fix
        if (cur != null && cur.ageMs() < 30000L) return
        started = false
        start()
    }

    fun snapshot(): Fix? = fix

    fun ageMs(): Long = fix?.ageMs() ?: Long.MAX_VALUE

    /** 系统定位总开关是否开启（MIUI 关闭定位时所有 provider 都不可用）。 */
    fun isEnabled(): Boolean {
        val ctx = appContext ?: return false
        return try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            if (Build.VERSION.SDK_INT >= 28) {
                lm.isLocationEnabled
            } else {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun accept(location: Location) {
        val cur = fix
        val isGps = location.provider == LocationManager.GPS_PROVIDER
        val curAge = cur?.ageMs() ?: Long.MAX_VALUE
        val newAcc = if (location.hasAccuracy()) location.accuracy else 999f

        // GPS 优先；网络定位只在 GPS 很久没更新或明显更准时才覆盖
        val take = cur == null ||
            (isGps && (cur.provider != LocationManager.GPS_PROVIDER || newAcc <= cur.accuracyM + 5f)) ||
            (!isGps && cur.provider != LocationManager.GPS_PROVIDER && curAge > 15000L) ||
            newAcc + 10f < cur.accuracyM
        if (!take) return

        val bearing = if (location.hasBearing()) location.bearing else (cur?.bearingDeg ?: 0f)
        fix = Fix(
            lat = location.latitude,
            lon = location.longitude,
            speedMps = if (location.hasSpeed()) location.speed else 0f,
            altitudeM = if (location.hasAltitude()) location.altitude.toFloat() else 0f,
            bearingDeg = bearing,
            accuracyM = newAcc,
            timeMs = if (location.time > 0L) location.time else System.currentTimeMillis(),
            provider = location.provider ?: "?"
        )
        persist(fix!!)
    }

    @android.annotation.SuppressLint("NewApi")
    private fun registerGnss(ctx: Context, lm: LocationManager) {
        if (Build.VERSION.SDK_INT < 24) return
        if (gnssCallback != null) return
        try {
            val cb = object : GnssStatus.Callback() {
                override fun onSatelliteStatusChanged(status: GnssStatus) {
                    satellitesVisible = status.satelliteCount
                    var used = 0
                    for (i in 0 until status.satelliteCount) {
                        if (status.usedInFix(i)) used++
                    }
                    satellitesUsed = used
                }
            }
            lm.registerGnssStatusCallback(cb, null)
            gnssCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "gnss status unavailable: ${e.message}")
        }
    }

    private fun loadCache() {
        val ctx = appContext ?: return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lat = p.getFloat("lat", Float.NaN).toDouble()
        val lon = p.getFloat("lon", Float.NaN).toDouble()
        if (!lat.isNaN() && !lon.isNaN()) {
            fix = Fix(
                lat = lat,
                lon = lon,
                speedMps = 0f,
                altitudeM = p.getFloat("alt", 0f),
                bearingDeg = p.getFloat("bearing", 0f),
                accuracyM = p.getFloat("acc", 0f),
                timeMs = p.getLong("time", 0L),
                provider = p.getString("provider", "cache") ?: "cache"
            )
        }
    }

    private fun persist(f: Fix) {
        val ctx = appContext ?: return
        val now = System.currentTimeMillis()
        if (now - lastPersistAt < 5000L) return
        lastPersistAt = now
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat("lat", f.lat.toFloat())
            .putFloat("lon", f.lon.toFloat())
            .putFloat("alt", f.altitudeM)
            .putFloat("bearing", f.bearingDeg)
            .putFloat("acc", f.accuracyM)
            .putLong("time", f.timeMs)
            .putString("provider", f.provider)
            .apply()
    }

    private fun hasPermission(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }
}
