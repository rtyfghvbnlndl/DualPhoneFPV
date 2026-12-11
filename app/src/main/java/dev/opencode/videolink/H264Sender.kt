package dev.opencode.videolink

import android.os.SystemClock
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.random.Random

/**
 * H.264 sender.
 *  - UDP mode: RFC 6184 RTP (single NAL + FU-A), payload type 96.
 *  - TCP mode: raw Annex-B stream (for USB debugging via `adb reverse`).
 */
class H264Sender(host: String, private val port: Int, private val tcp: Boolean) {

    companion object {
        private const val TAG = "VideoLink"
        private const val MAX_PAYLOAD = 1200
    }

    private val address: InetAddress = InetAddress.getByName(host)
    private val udp: DatagramSocket? = if (!tcp) DatagramSocket().apply {
        sendBufferSize = 1 shl 20
        try {
            trafficClass = 0x10 // IPTOS_LOWDELAY
        } catch (_: Exception) {
        }
    } else null
    private val tcpSocket: Socket? = if (tcp) Socket().apply {
        tcpNoDelay = true
        try {
            trafficClass = 0x10
        } catch (_: Exception) {
        }
        connect(InetSocketAddress(address, port), 3000)
        sendBufferSize = 1 shl 20
    } else null
    private val out = tcpSocket?.getOutputStream()

    private val ssrc = Random.nextInt()
    private var seq = Random.nextInt(0x10000)

    @Volatile
    var bytesSent = 0L
        private set

    @Volatile
    var framesSent = 0L
        private set

    fun sendAccessUnit(nals: List<ByteArray>, ptsUs: Long) {
        if (nals.isEmpty()) return
        if (tcp) {
            val o = out ?: return
            try {
                for (nal in nals) {
                    o.write(byteArrayOf(0, 0, 0, 1))
                    o.write(nal)
                    bytesSent += nal.size + 4
                }
                o.flush()
            } catch (e: Exception) {
                Log.w(TAG, "tcp send failed: ${e.message}")
            }
        } else {
            // RTP 时间戳用墙钟采集时刻（与 Orange Pi 端一致）：
            // ptsUs 是 uptime 微秒，换算回采集时的墙钟，控制端据此计算真实端到端时延
            val captureWallMs = System.currentTimeMillis() -
                (SystemClock.uptimeMillis() * 1000L - ptsUs) / 1000L
            val ts = (captureWallMs * 90L).toInt()
            try {
                for (i in nals.indices) {
                    sendNal(nals[i], ts, i == nals.lastIndex)
                }
            } catch (e: Exception) {
                Log.w(TAG, "udp send failed: ${e.message}")
            }
        }
        framesSent++
    }

    private fun sendNal(nal: ByteArray, ts: Int, lastNal: Boolean) {
        if (nal.size <= MAX_PAYLOAD) {
            val pkt = ByteArray(12 + nal.size)
            writeHeader(pkt, ts, lastNal)
            System.arraycopy(nal, 0, pkt, 12, nal.size)
            send(pkt)
            return
        }

        // FU-A fragmentation
        val hdr = nal[0].toInt()
        val indicator = ((hdr and 0xE0) or 28).toByte()
        var offset = 1
        while (offset < nal.size) {
            val size = minOf(MAX_PAYLOAD, nal.size - offset)
            val isLast = offset + size >= nal.size
            val isFirst = offset == 1
            val fu = ((if (isFirst) 0x80 else 0) or
                    (if (isLast) 0x40 else 0) or
                    (hdr and 0x1F)).toByte()

            val pkt = ByteArray(12 + 2 + size)
            writeHeader(pkt, ts, isLast && lastNal)
            pkt[12] = indicator
            pkt[13] = fu
            System.arraycopy(nal, offset, pkt, 14, size)
            send(pkt)
            offset += size
        }
    }

    private fun writeHeader(pkt: ByteArray, ts: Int, marker: Boolean) {
        pkt[0] = 0x80.toByte() // V=2, P=0, X=0, CC=0
        pkt[1] = ((if (marker) 0x80 else 0) or 96).toByte() // M | PT=96
        pkt[2] = (seq shr 8).toByte()
        pkt[3] = seq.toByte()
        seq = (seq + 1) and 0xFFFF
        pkt[4] = (ts ushr 24).toByte()
        pkt[5] = (ts ushr 16).toByte()
        pkt[6] = (ts ushr 8).toByte()
        pkt[7] = ts.toByte()
        pkt[8] = (ssrc ushr 24).toByte()
        pkt[9] = (ssrc ushr 16).toByte()
        pkt[10] = (ssrc ushr 8).toByte()
        pkt[11] = ssrc.toByte()
    }

    private fun send(pkt: ByteArray) {
        val socket = udp ?: return
        socket.send(DatagramPacket(pkt, pkt.size, address, port))
        bytesSent += pkt.size
    }

    fun close() {
        try {
            tcpSocket?.close()
        } catch (_: Exception) {
        }
        try {
            udp?.close()
        } catch (_: Exception) {
        }
    }
}
