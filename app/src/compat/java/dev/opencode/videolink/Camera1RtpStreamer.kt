package dev.opencode.videolink

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * 兼容版（Android 4.4 / API 19+）推流：
 * Camera1 -> SurfaceTexture -> GLES -> MediaCodec 输入 Surface -> H.264。
 *
 * 不引用 android.hardware.camera2，也不要求编码器支持 YUV 输入；
 * 独立 GL 线程消费预览帧，熄屏后不依赖 Activity 的 TextureView。
 */
@Suppress("DEPRECATION", "UNUSED_PARAMETER")
class Camera1RtpStreamer(
    context: Context,
    host: String,
    port: Int,
    useTcp: Boolean,
    private val maxPixels: Long,
    useCbr: Boolean,
    useLowLatency: Boolean,
    ultra: Boolean,
    previewTexture: SurfaceTexture?,
    private val statistic: (String) -> Unit
) : RtpStreamer {

    companion object {
        private const val TAG = "VideoLink"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
    }

    private val appContext = context.applicationContext
    private val sender = H264Sender(host, port, useTcp)
    private val telemetry: TelemetrySender? = try {
        TelemetrySender(context.applicationContext, host, port + 2)
    } catch (e: Exception) {
        Log.w(TAG, "telemetry init failed: ${e.message}")
        null
    }
    private val cameraThread = HandlerThread("VideoLinkCam1").apply { start() }
    private val camHandler = Handler(cameraThread.looper)
    private val renderThread = HandlerThread("VideoLinkCam1GL").apply { start() }
    private val renderHandler = Handler(renderThread.looper)

    private var camera: Camera? = null
    private var codec: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var encoderThread: Thread? = null
    private var outputBuffers: Array<ByteBuffer> = emptyArray()

    @Volatile
    private var renderer: Camera1GlRenderer? = null

    @Volatile
    private var running = false
    private var width = 640
    private var height = 480
    private var fps = 30
    private var configuredBitrate = 2_000_000

    private var lastStatsAt = 0L
    private var lastFrames = 0L
    private var lastBytes = 0L
    private var pipeSumMs = 0L
    private var pipeCount = 0L
    private var dropped = 0L

    override fun start() {
        running = true
        val latch = CountDownLatch(1)
        var failure: Exception? = null
        val posted = camHandler.post {
            try {
                openAndStart()
            } catch (e: Exception) {
                failure = e
                running = false
                Log.e(TAG, "camera1 open failed", e)
            } finally {
                latch.countDown()
            }
        }
        if (!posted) {
            running = false
            throw IllegalStateException("相机线程未启动")
        }
        if (!latch.await(10, TimeUnit.SECONDS)) {
            running = false
            throw IllegalStateException("Camera1 启动超时")
        }
        failure?.let { throw it }
    }

    private fun openAndStart() {
        val c = Camera.open()
        camera = c
        val params = c.parameters
        val size = choosePreviewSize(params)
        width = size.width
        height = size.height
        configureFps(params)
        params.previewFormat = ImageFormat.NV21
        params.setPreviewSize(width, height)
        try {
            params.setRecordingHint(true)
        } catch (_: Exception) {
        }
        try {
            val focus = params.supportedFocusModes
            if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
            }
        } catch (_: Exception) {
        }
        c.parameters = params

        startEncoderSurface()
        createRenderer()
        val st = renderer?.surfaceTexture
            ?: throw IllegalStateException("GL 渲染器初始化失败")
        c.setPreviewTexture(st)
        encoderThread = Thread({ encoderLoop() }, "VideoLinkEnc1").apply { start() }
        c.startPreview()
        Log.i(TAG, "camera1 started ${width}x${height}@$fps surface input")
    }

    private fun createRenderer() {
        val surface = encoderSurface ?: throw IllegalStateException("编码 Surface 未就绪")
        val latch = CountDownLatch(1)
        var error: Exception? = null
        renderHandler.post {
            try {
                val r = Camera1GlRenderer(surface, width, height)
                renderer = r
                val st = r.surfaceTexture
                st.setOnFrameAvailableListener {
                    val active = renderer ?: return@setOnFrameAvailableListener
                    try {
                        active.drawFrame(st.timestamp)
                    } catch (e: Exception) {
                        Log.w(TAG, "camera1 gl draw failed: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                error = e
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(5, TimeUnit.SECONDS)) {
            throw IllegalStateException("GL 渲染器启动超时")
        }
        error?.let { throw it }
    }

    private fun startEncoderSurface() {
        configuredBitrate = (width.toLong() * height * fps * 0.12).toLong()
            .coerceIn(1_000_000L, 8_000_000L).toInt()
        val c = MediaCodec.createEncoderByType(MIME)
        val format = MediaFormat.createVideoFormat(MIME, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, configuredBitrate)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val input = try {
            c.createInputSurface()
        } catch (e: Exception) {
            try {
                c.release()
            } catch (_: Exception) {
            }
            throw IllegalStateException("编码器不支持 Surface 输入", e)
        }
        c.start()
        codec = c
        encoderSurface = input
        outputBuffers = c.outputBuffers
        Log.i(TAG, "camera1 encoder surface ${width}x${height}@$fps ${configuredBitrate / 1000}kbps")
    }

    private fun choosePreviewSize(params: Camera.Parameters): Camera.Size {        val sizes = params.supportedPreviewSizes
        if (sizes.isNullOrEmpty()) {
            return params.previewSize
                ?: throw IllegalStateException("相机没有可用预览尺寸")
        }
        val cores = Runtime.getRuntime().availableProcessors()
        val hardCap = if (cores < 4) 640L * 480 else 1280L * 720
        val limit = maxPixels.coerceAtMost(hardCap).coerceAtLeast(320L * 240)
        val under = sizes.filter { it.width.toLong() * it.height <= limit }
        val pool = if (under.isNotEmpty()) under else sizes
        val wide = pool.filter { abs(it.width * 9 - it.height * 16) <= it.width }
        return (if (wide.isNotEmpty()) wide else pool).maxByOrNull {
            it.width.toLong() * it.height
        } ?: sizes.minByOrNull { it.width.toLong() * it.height }!!
    }

    private fun configureFps(params: Camera.Parameters) {
        val ranges = params.supportedPreviewFpsRange
        if (ranges.isNullOrEmpty()) {
            fps = 30
            return
        }
        Log.i(TAG, "camera1 fps ranges=" + ranges.joinToString { "${it[0] / 1000}-${it[1] / 1000}" })
        val fixed30 = ranges.firstOrNull { it[0] >= 30000 && it[1] <= 30000 }
        val best = fixed30
            ?: ranges.filter { it[1] in 1..30000 }.maxByOrNull { it[0] }
            ?: ranges.minByOrNull { it[1] }
        if (best == null || best[1] <= 0) {
            fps = 30
            return
        }
        try {
            params.setPreviewFpsRange(best[0], best[1])
        } catch (_: Exception) {
        }
        fps = (best[1] / 1000).coerceIn(10, 30)
    }

    private fun encoderLoop() {
        val c = codec ?: return
        val info = MediaCodec.BufferInfo()
        var spsPps: List<ByteArray> = emptyList()
        lastStatsAt = System.currentTimeMillis()
        while (running) {
            val index = try {
                c.dequeueOutputBuffer(info, 10_000)
            } catch (e: Exception) {
                if (running) Log.w(TAG, "encoder dequeue failed: ${e.message}")
                break
            }
            if (index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                outputBuffers = c.outputBuffers
                continue
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                Log.i(TAG, "camera1 encoder format ${c.outputFormat}")
                continue
            }
            if (index < 0) continue

            if (info.size > 0) {
                val buffer = outputBuffers.getOrNull(index) ?: c.outputBuffers.getOrNull(index)
                if (buffer != null) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val data = ByteArray(info.size)
                    buffer.get(data)

                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val isKey = info.flags and MediaCodec.BUFFER_FLAG_SYNC_FRAME != 0
                    if (isConfig) {
                        spsPps = splitAnnexB(data)
                    } else {
                        var nals = splitAnnexB(data)
                        if (isKey && spsPps.isNotEmpty()) nals = spsPps + nals
                        if (nals.isNotEmpty()) {
                            sender.sendAccessUnit(nals, info.presentationTimeUs)
                            val pipeMs = (System.nanoTime() / 1000 - info.presentationTimeUs) / 1000
                            pipeSumMs += pipeMs.coerceAtLeast(0)
                            pipeCount++
                        }
                    }
                }
            }
            try {
                c.releaseOutputBuffer(index, false)
            } catch (_: Exception) {
            }
            reportStats()
        }
        Log.i(TAG, "camera1 encoder loop exit")
    }

    private fun reportStats() {
        val now = System.currentTimeMillis()
        if (now - lastStatsAt < 1000) return
        val dt = (now - lastStatsAt) / 1000.0
        val bytes = sender.bytesSent
        val frames = sender.framesSent
        val kbps = (((bytes - lastBytes) * 8) / 1000.0 / dt).toInt()
        val fpsNow = ((frames - lastFrames) / dt).toInt()
        val pipeMs = if (pipeCount > 0) pipeSumMs / pipeCount else 0L
        lastStatsAt = now
        lastBytes = bytes
        lastFrames = frames
        pipeSumMs = 0
        pipeCount = 0

        val tele = telemetry
        tele?.send(width, height, fpsNow, kbps, pipeMs)
        val bat = tele?.batteryPercent ?: -1
        val rssi = tele?.rssiDbm ?: -127
        val extra = buildString {
            if (bat in 0..100) append("  ·  BAT ${bat}%")
            if (rssi < 0) append("  ·  ${rssi}dBm")
            if (dropped > 0) append("  ·  DROP $dropped")
        }
        val line = "${width}x${height}@$fps  ·  ${fpsNow} fps  ·  ${kbps} kbps  ·  cam→enc ${pipeMs}ms$extra"
        Log.i(TAG, line)
        statistic(line)
    }

    override fun setTorch(on: Boolean) {
        camHandler.post {
            try {
                val c = camera ?: return@post
                val p = c.parameters
                p.flashMode = if (on) Camera.Parameters.FLASH_MODE_TORCH
                else Camera.Parameters.FLASH_MODE_OFF
                c.parameters = p
            } catch (e: Exception) {
                Log.w(TAG, "camera1 torch failed: ${e.message}")
            }
        }
    }

    override fun setBitrate(bps: Int) {
        val c = codec ?: return
        val safe = bps.coerceIn(600_000, 8_000_000)
        try {
            c.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, safe)
            })
            Log.i(TAG, "camera1 bitrate set to ${safe / 1000} kbps")
        } catch (e: Exception) {
            Log.w(TAG, "camera1 set bitrate failed: ${e.message}")
        }
    }

    override fun stop() {
        running = false
        telemetry?.close()
        try {
            camera?.setPreviewTexture(null)
        } catch (_: Exception) {
        }
        try {
            camera?.stopPreview()
        } catch (_: Exception) {
        }
        try {
            camera?.release()
        } catch (_: Exception) {
        }
        camera = null

        val renderLatch = CountDownLatch(1)
        renderHandler.post {
            try {
                renderer?.release()
            } catch (_: Exception) {
            }
            renderer = null
            renderLatch.countDown()
        }
        try {
            renderLatch.await(1, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }

        try {
            encoderThread?.join(800)
        } catch (_: InterruptedException) {
        }
        encoderThread = null
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
        try {
            encoderSurface?.release()
        } catch (_: Exception) {
        }
        encoderSurface = null
        outputBuffers = emptyArray()
        sender.close()
        try {
            camHandler.removeCallbacksAndMessages(null)
            cameraThread.quitSafely()
            renderHandler.removeCallbacksAndMessages(null)
            renderThread.quitSafely()
        } catch (_: Exception) {
        }
    }

    private fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var start = -1
        var i = 0
        while (i + 2 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                if (start >= 0) out.add(trimTrailingZeros(data, start, i))
                start = i + 3
                i += 3
            } else {
                i++
            }
        }
        if (start >= 0) out.add(trimTrailingZeros(data, start, data.size))
        return out.filter { it.isNotEmpty() }
    }

    private fun trimTrailingZeros(d: ByteArray, from: Int, to: Int): ByteArray {
        var end = to
        while (end > from && d[end - 1] == 0.toByte()) end--
        return d.copyOfRange(from, end)
    }
}
