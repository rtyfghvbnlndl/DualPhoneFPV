package dev.opencode.videolink.controller

import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/** 接收无人机端遥测（UDP 5002）。 */
class TelemetryReceiver(
    telemetryPort: Int,
    private val onTelemetry: (JSONObject) -> Unit
) {
    @Volatile
    private var running = true
    private val socket = DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(telemetryPort))
    }
    private val thread = Thread({ loop() }, "TelemetryRx").apply { start() }

    private fun loop() {
        val buf = ByteArray(4096)
        while (running) {
            try {
                val p = DatagramPacket(buf, buf.size)
                socket.receive(p)
                val json = try {
                    JSONObject(String(p.data, 0, p.length))
                } catch (_: Exception) {
                    continue
                }
                if (json.optString("type") == "tele") {
                    onTelemetry(json)
                }
            } catch (e: Exception) {
                if (running) Log.w("VideoLinkCtl", "telemetry rx: ${e.message}")
            }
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
