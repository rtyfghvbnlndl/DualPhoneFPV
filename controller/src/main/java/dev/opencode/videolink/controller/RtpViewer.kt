package dev.opencode.videolink.controller

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 接收 VideoLink 的 RTP/H.264（payload 96），MediaCodec 硬解，Surface 直接显示。
 * 同时统计链路质量（帧率/码率/丢包），并支持把收到的码流录制为 MP4。
 */
class RtpViewer(
    private val port: Int,
    private val surface: Surface,
    private val onState: (String) -> Unit,
    private val onSize: (Int, Int) -> Unit,
    private val onStats: (fps: Int, kbps: Int, lossPct: Float, queue: Int) -> Unit,
    queueFrames: Int = 1,
    private val debugDecodeDelayMs: Int = 0
) {
    private val tag = "VideoLinkCtl"
    private val ui = Handler(Looper.getMainLooper())

    @Volatile
    private var running = true
    private var socket: DatagramSocket? = null
    // 默认只保留最新一帧；调试时可用 queue_frames 放大队列做对照测试。
    private val aus = LinkedBlockingQueue<AccessUnit>(queueFrames.coerceIn(1, 4))

    private data class AccessUnit(val data: ByteArray, val rtpTs: Long)
    private var latencyCounter = 0L

    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var decoder: MediaCodec? = null

    @Volatile
    var width = 1280
    @Volatile
    var height = 720

    // 录制状态
    private val recLock = Any()
    private var recordingTarget: File? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var recSamples = 0L

    fun start() {
        Thread({ receiveLoop() }, "RtpRx").start()
        Thread({ decodeLoop() }, "RtpDec").start()
    }

    fun startRecording(file: File) {
        synchronized(recLock) {
            closeMuxerLocked()
            recordingTarget = file
            recSamples = 0
        }
    }

    fun stopRecording(): File? {
        synchronized(recLock) {
            val target = recordingTarget
            val samples = recSamples
            closeMuxerLocked()
            recordingTarget = null
            return if (samples > 0) target else null
        }
    }

    fun stop() {
        running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        synchronized(recLock) {
            closeMuxerLocked()
            recordingTarget = null
            recSamples = 0
        }
        try {
            decoder?.stop()
        } catch (_: Exception) {
        }
        try {
            decoder?.release()
        } catch (_: Exception) {
        }
        decoder = null
    }

    private fun receiveLoop() {
        try {
            val s = DatagramSocket(port)
            socket = s
            val buf = ByteArray(65536)
            var fu: ByteArrayOutputStream? = null
            val nals = ArrayList<ByteArray>()

            var lastStatus = 0L
            var lastStats = System.currentTimeMillis()
            var auSince = 0
            var bytesSince = 0L
            var lost = 0L
            var pkts = 0L
            var lastSeq = -1

            while (running) {
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                val len = p.length
                if (len < 13) continue
                val pt = buf[1].toInt() and 0x7F
                if (pt != 96) continue

                // RTP 序号丢包统计
                val seq = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
                if (lastSeq >= 0) {
                    val diff = (seq - lastSeq + 65536) % 65536
                    if (diff in 2..1000) lost += diff - 1
                }
                lastSeq = seq
                pkts++
                bytesSince += len

                val marker = (buf[1].toInt() and 0x80) != 0
                val payloadLen = len - 12
                if (payloadLen <= 0) continue
                val b0 = buf[12].toInt() and 0xFF

                if ((b0 and 0x1F) == 28 && payloadLen >= 3) {
                    val b1 = buf[13].toInt() and 0xFF
                    val start = (b1 and 0x80) != 0
                    val end = (b1 and 0x40) != 0
                    val type = b1 and 0x1F
                    if (start) {
                        fu = ByteArrayOutputStream()
                        fu?.write((b0 and 0xE0) or type)
                    }
                    fu?.write(buf, 14, payloadLen - 2)
                    if (end) {
                        fu?.let { nals.add(it.toByteArray()) }
                        fu = null
                    }
                } else {
                    nals.add(buf.copyOfRange(12, len))
                }

                if (marker && nals.isNotEmpty()) {
                    captureConfig(nals)
                    val key = nals.any { (it[0].toInt() and 0x1F) == 5 }
                    val rtpTs = ((buf[4].toLong() and 0xFF) shl 24) or
                        ((buf[5].toLong() and 0xFF) shl 16) or
                        ((buf[6].toLong() and 0xFF) shl 8) or
                        (buf[7].toLong() and 0xFF)
                    val au = AccessUnit(joinAnnexB(nals), rtpTs)
                    maybeRecord(au.data, key)
                    // 队列满时丢掉最旧一帧，永远优先显示最新画面。
                    if (!aus.offer(au)) {
                        aus.poll()
                        aus.offer(au)
                    }
                    auSince++
                    nals.clear()
                    fu = null

                    val now = System.currentTimeMillis()
                    if (now - lastStatus > 1000) {
                        lastStatus = now
                        ui.post { onState("接收中 ${width}x$height") }
                    }
                    if (now - lastStats >= 1000) {
                        lastStats = now
                        val fps = auSince
                        val kbps = (bytesSince * 8 / 1000).toInt()
                        val total = pkts + lost
                        val lossPct = if (total > 0) lost * 100f / total else 0f
                        val q = aus.size
                        ui.post { onStats(fps, kbps, lossPct, q) }
                        auSince = 0
                        bytesSince = 0
                        lost = 0
                        pkts = 0
                    }
                }
            }
        } catch (e: Exception) {
            if (running) ui.post { onState("接收错误: ${e.message}") }
        }
    }

    private fun closeMuxerLocked() {
        try {
            muxer?.stop()
        } catch (_: Exception) {
        }
        try {
            muxer?.release()
        } catch (_: Exception) {
        }
        muxer = null
        trackIndex = -1
    }

    private fun maybeRecord(au: ByteArray, key: Boolean) {
        synchronized(recLock) {
            val target = recordingTarget ?: return
            val s = sps ?: return
            val p = pps ?: return
            if (muxer == null) {
                if (!key) return
                try {
                    val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
                    fmt.setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + s))
                    fmt.setByteBuffer("csd-1", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + p))
                    val m = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    trackIndex = m.addTrack(fmt)
                    m.start()
                    muxer = m
                } catch (e: Exception) {
                    Log.w(tag, "muxer init failed: ${e.message}")
                    return
                }
            }
            try {
                val info = MediaCodec.BufferInfo()
                info.set(
                    0,
                    au.size,
                    System.nanoTime() / 1000,
                    if (key) MediaCodec.BUFFER_FLAG_SYNC_FRAME else 0
                )
                muxer?.writeSampleData(trackIndex, ByteBuffer.wrap(au), info)
                recSamples++
            } catch (e: Exception) {
                Log.w(tag, "record write failed: ${e.message}")
            }
        }
    }

    private fun captureConfig(nals: List<ByteArray>) {
        for (n in nals) {
            val t = n[0].toInt() and 0x1F
            if (t == 7) sps = n
            if (t == 8) pps = n
        }
    }

    private fun joinAnnexB(nals: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for (n in nals) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(n)
        }
        return out.toByteArray()
    }

    private fun ensureDecoder(): Boolean {
        decoder?.let { return true }
        return try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            val s = sps
            val p = pps
            if (s != null && p != null) {
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + s))
                fmt.setByteBuffer("csd-1", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + p))
            }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                // API 30+ 解码器低延迟模式；不支持的解码器会忽略。
                try {
                    fmt.setInteger("low-latency", 1)
                } catch (_: Exception) {
                }
            }
            val d = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            d.configure(fmt, surface, null, 0)
            d.start()
            decoder = d
            true
        } catch (e: Exception) {
            ui.post { onState("解码器初始化失败: ${e.message}") }
            false
        }
    }

    private fun decodeLoop() {
        while (running) {
            val au = try {
                aus.poll(5, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            }
            if (au == null) continue
            if (!ensureDecoder()) {
                Thread.sleep(50)
                continue
            }
            val codec = decoder ?: continue
            try {
                val idx = codec.dequeueInputBuffer(10_000)
                if (idx < 0) continue
                val input = codec.inputBuffers.getOrNull(idx)
                if (input == null) {
                    codec.queueInputBuffer(idx, 0, 0, 0, 0)
                    continue
                }
                input.clear()
                if (input.remaining() < au.data.size) {
                    codec.queueInputBuffer(idx, 0, 0, 0, 0)
                    continue
                }
                input.put(au.data)
                codec.queueInputBuffer(idx, 0, au.data.size, System.nanoTime() / 1000, 0)
                if (debugDecodeDelayMs > 0) {
                    try {
                        Thread.sleep(debugDecodeDelayMs.toLong())
                    } catch (_: InterruptedException) {
                    }
                }
                drain(codec, au.rtpTs)
            } catch (e: Exception) {
                Log.w(tag, "feed failed: ${e.message}")
            }
        }
    }

    private fun drain(codec: MediaCodec, rtpTs: Long) {
        val info = MediaCodec.BufferInfo()
        val pending = ArrayList<Int>(4)
        while (true) {
            val out = codec.dequeueOutputBuffer(info, 0)
            when {
                out == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    try {
                        val f = codec.outputFormat
                        val w = f.getInteger("width")
                        val h = f.getInteger("height")
                        if (w > 0 && h > 0) {
                            width = w
                            height = h
                            ui.post { onSize(w, h) }
                        }
                    } catch (_: Exception) {
                    }
                    continue
                }
                out >= 0 -> pending.add(out)
                else -> break
            }
        }
        // 一次解码出多帧时只显示最新一帧，避免 Surface 队列再积压。
        for (i in pending.indices) {
            try {
                codec.releaseOutputBuffer(pending[i], i == pending.lastIndex)
            } catch (_: Exception) {
            }
        }
        if (BuildConfig.DEBUG && pending.isNotEmpty()) {
            // 同机调试：源端和接收端共享 System.nanoTime 时基，RTP 90kHz 可直接还原管线延迟。
            val nowRtp = (System.nanoTime() / 1000L * 9L / 100L) and 0xFFFFFFFFL
            var diff = (nowRtp - rtpTs) and 0xFFFFFFFFL
            if (diff > 0x7FFFFFFFL) diff -= 0x100000000L
            if (diff < 0L) diff = 0L
            if (diff in 0L..(90L * 2000L)) {
                latencyCounter++
                if (latencyCounter % 30L == 0L) {
                    Log.i(tag, "e2e=${diff / 90}ms q=${aus.size}")
                    val sampleTs = rtpTs
                    ui.post {
                        Choreographer.getInstance().postFrameCallback {
                            val shownRtp = (System.nanoTime() / 1000L * 9L / 100L) and 0xFFFFFFFFL
                            val shownDiff = (shownRtp - sampleTs) and 0xFFFFFFFFL
                            if (shownDiff in 0L..(90L * 2000L)) {
                                Log.i(tag, "e2e_display=${shownDiff / 90}ms")
                            }
                        }
                    }
                }
            }
        }
    }
}
