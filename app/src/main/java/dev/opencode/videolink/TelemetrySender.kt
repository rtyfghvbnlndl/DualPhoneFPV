package dev.opencode.videolink

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * 无人机端遥测：每秒把电量/温度/WiFi 信号/GPS/链路统计发给地面端（UDP，port+1）。
 *
 * 安全说明：这些数据只用于地面站 OSD 参考显示，不进入 PX4 的 EKF/控制回路；
 * 手机 GPS/传感器不满足飞行器对精度、完好性、延迟和时间同步的要求。
 */
class TelemetrySender(context: Context, host: String, private val telemetryPort: Int) {
    private val appContext = context.applicationContext
    private val socket = DatagramSocket()
    private val address: InetAddress = InetAddress.getByName(host)

    @Volatile
    var batteryPercent = -1
        private set

    @Volatile
    var charging = false
        private set

    @Volatile
    var batteryTempC = 0f
        private set

    @Volatile
    var rssiDbm = -127
        private set

    @Volatile
    var linkMbps = 0
        private set

    // GPS 由 PhoneLocation 在 App 启动时统一采集（无定位时为空）
    init {
        // 定位在 MainActivity.onCreate 已启动；这里只确保进程内曾经初始化过。
        PhoneLocation.init(context.applicationContext)
    }

    fun send(w: Int, h: Int, fps: Int, kbps: Int, camEncMs: Long) {
        sampleBattery()
        sampleWifi()
        try {
            val json = JSONObject()
                .put("type", "tele")
                .put("mode", if (AppMode.car) "car" else "drone")
                .put("w", w)
                .put("h", h)
                .put("fps", fps)
                .put("kbps", kbps)
                .put("camEnc", camEncMs)
                .put("bat", batteryPercent)
                .put("chg", charging)
                .put("temp", batteryTempC.toDouble())
                .put("rssi", rssiDbm)
                .put("link", linkMbps)
            val loc = PhoneLocation.snapshot()
            if (loc != null) {
                val ageSec = (loc.ageMs() / 1000L).coerceAtLeast(0L)
                json.put("lat", loc.lat).put("lon", loc.lon)
                    .put("speed", loc.speedMps.toDouble())
                    .put("alt", loc.altitudeM.toDouble())
                    .put("course", loc.bearingDeg.toDouble())
                    .put("acc", loc.accuracyM.toDouble())
                    .put("age", ageSec)
                    .put("fix", loc.provider)
                    .put("sats", if (PhoneLocation.satellitesUsed > 0) PhoneLocation.satellitesUsed else -1)
            }
            FcBridge.toJson()?.let { json.put("fc", it) }
                ?: json.put(
                    "fc",
                    JSONObject().put("connected", false).put("armed", DroneControl.armed)
                )
            json.put("ai", AiCompanion.toJson())
            val bytes = json.toString().toByteArray()
            socket.send(DatagramPacket(bytes, bytes.size, address, telemetryPort))
        } catch (e: Exception) {
            Log.w("VideoLink", "telemetry send failed: ${e.message}")
        }
    }

    private fun sampleBattery() {
        try {
            val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level >= 0 && scale > 0) {
                batteryPercent = level * 100 / scale
            }
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
            batteryTempC = temp / 10f
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun sampleWifi() {
        try {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val info = wm.connectionInfo
            val r = info.rssi
            if (r > -127 && r < 0) rssiDbm = r
            val link = info.linkSpeed
            if (link > 0) linkMbps = link
        } catch (_: Exception) {
        }
    }

    fun close() {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}
