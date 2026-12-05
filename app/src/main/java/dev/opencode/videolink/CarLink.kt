package dev.opencode.videolink

import android.util.Log
import java.util.Locale

/**
 * 遥控车模式：把差速指令通过 UDP 发给 ESP32（ESP32 输出两路 ESC PWM）。
 *
 * 协议（ASCII，简单可靠，ESP32 端无需 JSON 库）：
 *   DRIVE <left> <right>\n   范围 [-1,1]
 *   STOP\n
 *
 * 安全：
 *  - 500ms 无新指令自动发 STOP（ESP32 端还有 400ms 看门狗双保险）；
 *  - 无霍尔/编码器 => 开环，打滑/坡度会影响实际速度，GPS 速度只做显示；
 *  - 转向混控在手机上完成，左右轮独立限幅。
 */
class CarLink(private val writer: (ByteArray) -> Boolean) {
    @Volatile
    private var lastCmdAt = 0L

    @Volatile
    var lastError = ""
        private set

    @Volatile
    var connected = false
        private set

    private val watchdog = Thread({
        while (true) {
            try {
                Thread.sleep(100)
                if (lastCmdAt > 0 && System.currentTimeMillis() - lastCmdAt > 500) {
                    lastCmdAt = 0
                    sendRaw("STOP\n")
                }
            } catch (_: InterruptedException) {
            }
        }
    }, "CarWatchdog").apply { isDaemon = true; start() }

    /** throttle/steer ∈ [-1,1]；左右轮差速混控。 */
    fun drive(throttle: Float, steer: Float) {
        val t = throttle.coerceIn(-1f, 1f)
        val s = steer.coerceIn(-1f, 1f)
        val left = (t - s).coerceIn(-1f, 1f)
        val right = (t + s).coerceIn(-1f, 1f)
        lastCmdAt = System.currentTimeMillis()
        sendRaw(String.format(Locale.US, "DRIVE %.3f %.3f\n", left, right))
    }

    /** 切换 ESP32 输出的数字接收机协议：off / sbus / crsf / ibus。PWM/PPM 始终输出。 */
    fun sendProto(name: String) {
        sendRaw("PROTO ${name.uppercase(Locale.US)}\n")
    }

    private fun sendRaw(text: String) {
        try {
            val bytes = text.toByteArray()
            connected = writer(bytes)
            lastError = if (connected) "" else "发送失败（ESP32 未连接？）"
        } catch (e: Exception) {
            connected = false
            lastError = e.message ?: "发送失败"
        }
    }

    fun close() {
        try {
            sendRaw("STOP\n")
        } catch (_: Exception) {
        }
    }
}
