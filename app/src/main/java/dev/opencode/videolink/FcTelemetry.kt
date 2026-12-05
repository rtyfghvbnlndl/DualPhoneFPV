package dev.opencode.videolink

import org.json.JSONObject

/**
 * PX4 飞控遥测占位（后续通过 USB OTG + MAVLink 接入）。
 *
 * 方向：飞控 -> 手机 -> 地面站（只读展示），不向飞控注入传感器数据。
 * 手机 GPS/IMU 精度、延迟与完好性不满足飞行要求，禁止参与 EKF/控制。
 *
 * 计划解析的 MAVLink 消息：
 *  - HEARTBEAT (#0)          -> armed / custom_mode
 *  - SYS_STATUS (#1)         -> 电压等
 *  - BATTERY_STATUS (#147)   -> 剩余电量
 *  - GPS_RAW_INT (#24)       -> 卫星数 / fix 类型
 *  - ATTITUDE (#30)          -> 姿态
 *  - GLOBAL_POSITION_INT (#33) -> 相对高度 / 地速 / 航向
 *  - VFR_HUD (#74)           -> 空速 / 升降速度
 *
 * 接入后填充 [FcBridge.data]，TelemetrySender 会自动把它放进 "fc" 字段
 * 发给地面站，地面站 OSD 预留了一行 "FC" 显示。
 */
data class FcData(
    val volt: Float = 0f,
    val batteryPercent: Int = -1,
    val altRel: Float = 0f,
    val altMsl: Float = 0f,
    val groundSpeed: Float = 0f,
    val heading: Float = 0f,
    val sats: Int = -1,
    val fixType: Int = 0,
    val mode: String = "",
    val armed: Boolean = false
)

object FcBridge {
    @Volatile
    var data: FcData? = null

    fun toJson(): JSONObject? {
        val fc = data ?: return null
        return JSONObject()
            .put("connected", true)
            .put("volt", fc.volt.toDouble())
            .put("bat", fc.batteryPercent)
            .put("altRel", fc.altRel.toDouble())
            .put("altMsl", fc.altMsl.toDouble())
            .put("gs", fc.groundSpeed.toDouble())
            .put("hdg", fc.heading.toDouble())
            .put("sats", fc.sats)
            .put("fix", fc.fixType)
            .put("mode", fc.mode)
            .put("armed", fc.armed)
    }
}
