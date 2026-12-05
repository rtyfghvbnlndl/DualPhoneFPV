package dev.opencode.videolink

import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * UDP 控制服务（默认 5001）。
 *
 * 安全：
 *  - 被控端生成 8 位配对码；控制端所有动作包为 {"p":"<json>","sig":"<hmac>"}；
 *  - 未签名/签名错误只回 error=auth，不执行；连续失败 5 次封禁来源 IP 60 秒；
 *  - 带 seq 的包做去重，旧包/重放包不执行；
 *  - 未配对时只响应 discover 的“存在”提示，不泄露状态。
 *
 * 命令：
 *   {"cmd":"discover"}                      -> 状态 / 需要配对
 *   {"cmd":"start","host":"1.2.3.4","port":5000,"quality":"720p|1080p|ultra","tcp":false}
 *   {"cmd":"stop"}
 */
class ControlServer(
    private val ctrlPort: Int = 5001,
    private val tokenProvider: () -> String,
    private val onStart: (host: String, streamPort: Int, quality: String, tcp: Boolean) -> Unit,
    private val onStop: () -> Unit,
    private val onTorch: (Boolean) -> Unit,
    private val onQuality: (String) -> Unit,
    private val onBitrate: (Int) -> Unit,
    private val onCtrl: (Float, Float, Float, Float) -> Unit,
    private val onArm: (Boolean) -> Unit,
    private val onCar: (Float, Float) -> Unit,
    private val onAi: (Boolean, Boolean) -> Unit,
    private val onAiPtt: (Boolean) -> Unit,
    private val onAiStop: () -> Unit,
    private val statusProvider: () -> JSONObject
) {
    private class AuthState {
        var failures = 0
        var banUntil = 0L
    }

    @Volatile
    private var running = true
    private val socket = DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(ctrlPort))
    }
    private val thread = Thread({ loop() }, "ControlServer").apply { start() }

    private val authStates = ConcurrentHashMap<String, AuthState>()
    private val lastSeq = ConcurrentHashMap<String, Long>()
    private val lastSeqAt = ConcurrentHashMap<String, Long>()

    private fun loop() {
        val buf = ByteArray(4096)
        while (running) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                socket.receive(packet)
                val ip = packet.address.hostAddress ?: "?"
                val text = String(packet.data, 0, packet.length)
                val envelope = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    continue // ignore non-JSON broadcasts on the LAN
                }

                val token = tokenProvider()
                val payload: JSONObject
                if (envelope.has("p")) {
                    val body = envelope.optString("p")
                    if (token.isNotEmpty() &&
                        !Pairing.verify(token, body, envelope.optString("sig"))
                    ) {
                        rejectAuth(packet, ip)
                        continue
                    }
                    payload = try {
                        JSONObject(body)
                    } catch (_: Exception) {
                        continue
                    }
                } else {
                    if (token.isNotEmpty()) {
                        if (envelope.optString("cmd") == "discover") {
                            reply(
                                packet,
                                JSONObject().put("ok", true).put("pairing", true)
                            )
                        } else {
                            rejectAuth(packet, ip)
                        }
                        continue
                    }
                    payload = envelope
                }
                authStates.remove(ip)

                val seq = payload.optLong("seq", 0L)
                val now = System.currentTimeMillis()
                if (seq > 0L) {
                    val old = lastSeq[ip]
                    val oldAt = lastSeqAt[ip] ?: 0L
                    if (old != null && seq <= old && now - oldAt < 600_000L) {
                        reply(packet, JSONObject().put("ok", false).put("error", "replay"))
                        continue
                    }
                    lastSeq[ip] = seq
                    lastSeqAt[ip] = now
                }

                val cmd = payload.optString("cmd")
                Log.i("VideoLink", "control: $cmd from $ip")
                when (cmd) {
                    "discover", "status" -> reply(
                        packet,
                        statusProvider().put("ok", true).put("paired", token.isNotEmpty())
                    )
                    "start" -> {
                        onStart(
                            payload.optString("host"),
                            payload.optInt("port", 5000),
                            payload.optString("quality", "720p"),
                            payload.optBoolean("tcp", false)
                        )
                        reply(packet, statusProvider().put("ok", true))
                    }
                    "stop" -> {
                        onStop()
                        reply(packet, statusProvider().put("ok", true))
                    }
                    "torch" -> {
                        onTorch(payload.optBoolean("on", false))
                        reply(packet, statusProvider().put("ok", true))
                    }
                    "quality" -> {
                        onQuality(payload.optString("quality", "720p"))
                        reply(packet, statusProvider().put("ok", true))
                    }
                    "bitrate" -> {
                        onBitrate(payload.optInt("bps", 0))
                        reply(packet, statusProvider().put("ok", true))
                    }
                    "ctrl" -> {
                        onCtrl(
                            payload.optDouble("x", 0.0).toFloat(),
                            payload.optDouble("y", 0.0).toFloat(),
                            payload.optDouble("r", 0.0).toFloat(),
                            payload.optDouble("z", 0.0).toFloat()
                        )
                        // 10Hz 摇杆不回复，避免控制包与视频抢带宽
                    }
                    "arm" -> {
                        onArm(payload.optBoolean("on", false))
                        reply(packet, statusProvider().put("ok", true))
                    }
                    "car" -> {
                        onCar(
                            payload.optDouble("t", 0.0).toFloat(),
                            payload.optDouble("s", 0.0).toFloat()
                        )
                    }
                    "ai" -> {
                        onAi(
                            payload.optBoolean("enabled", false),
                            payload.optBoolean("autonomy", false)
                        )
                        reply(packet, statusProvider().put("ok", true))
                    }
                    "aiptt" -> {
                        onAiPtt(payload.optBoolean("on", false))
                        reply(packet, statusProvider().put("ok", true))
                    }
                    "aistop" -> {
                        onAiStop()
                        reply(packet, statusProvider().put("ok", true))
                    }
                    else -> reply(packet, JSONObject().put("ok", false).put("error", "unknown cmd"))
                }
            } catch (e: Exception) {
                if (running) Log.w("VideoLink", "control error: ${e.message}")
            }
        }
    }

    /** 签名失败：限速提示，连续失败 5 次封禁 60 秒，期间不回复。 */
    private fun rejectAuth(packet: DatagramPacket, ip: String) {
        val now = System.currentTimeMillis()
        val st = authStates.getOrPut(ip) { AuthState() }
        synchronized(st) {
            if (now < st.banUntil) {
                Log.w("VideoLink", "control auth banned: $ip")
                return
            }
            st.failures++
            if (st.failures >= 5) {
                st.banUntil = now + 60_000L
                st.failures = 0
                Log.w("VideoLink", "control auth ban 60s: $ip")
                return
            }
        }
        Log.w("VideoLink", "control auth failed: $ip")
        reply(packet, JSONObject().put("ok", false).put("error", "auth"))
    }

    private fun reply(request: DatagramPacket, json: JSONObject) {
        try {
            val bytes = json.toString().toByteArray()
            socket.send(DatagramPacket(bytes, bytes.size, request.address, request.port))
        } catch (_: Exception) {
        }
    }

    fun close() {
        running = false
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}
