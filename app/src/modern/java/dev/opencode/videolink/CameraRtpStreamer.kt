package dev.opencode.videolink

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface

/**
 * Camera2 -> MediaCodec (H.264, surface input) -> RTP/UDP or raw-H264/TCP.
 * Auto-selects the highest frame rate (up to 60) with the largest usable size.
 */
@SuppressLint("MissingPermission")
class CameraRtpStreamer(
    context: Context,
    host: String,
    port: Int,
    useTcp: Boolean,
    private val maxPixels: Long,
    private val useCbr: Boolean,
    private val useLowLatency: Boolean,
    private val ultra: Boolean,
    private val previewTexture: SurfaceTexture?,
    private val statistic: (String) -> Unit
) : RtpStreamer {
    companion object {
        private const val TAG = "VideoLink"
        private const val MAX_FPS = 60
    }

    private val appContext: Context = context.applicationContext
    private val sender = H264Sender(host, port, useTcp)
    private val telemetry: TelemetrySender? = try {
        TelemetrySender(context.applicationContext, host, port + 2)
    } catch (e: Exception) {
        Log.w(TAG, "telemetry init failed: ${e.message}")
        null
    }
    private val cameraThread = HandlerThread("VideoLinkCam").apply { start() }
    private val camHandler = Handler(cameraThread.looper)

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var encoderThread: Thread? = null
    private var running = false
    private var fallbackTried = false
    private var cameraPreviewTarget = false
    private var previewTargetSurface: Surface? = null

    private var width = 1280
    private var height = 720
    private var fps = 30
    private var normalFps = 30
    private var activeCameraId = ""

    private var lastStatsAt = 0L
    private var lastFrames = 0L
    private var lastBytes = 0L
    private var pipeSumMs = 0L
    private var pipeCount = 0L
    private var cbrSupported = false

    override fun start() {
        running = true
        val mgr = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = pickCamera(mgr) ?: throw IllegalStateException("没有可用相机")
        activeCameraId = cameraId
        val chars = mgr.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("相机缺少配置信息")

        val aeRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: arrayOf(Range(30, 30))
        normalFps = aeRanges.maxOf { it.upper }.coerceIn(15, MAX_FPS)

        val mode = chooseMode(map, ultra)
        width = mode.size.width
        height = mode.size.height
        fps = mode.fps
        Log.i(TAG, "selected ${width}x${height}@${fps} highSpeed=${mode.highSpeed} normalFps=$normalFps")

        startEncoder()
        startCamera(mgr, cameraId, mode)

        encoderThread = Thread({ encoderLoop() }, "VideoLinkEnc").also { it.start() }
    }

    private data class Mode(
        val size: Size,
        val fps: Int,
        val highSpeed: Boolean,
        val aeRange: Range<Int>
    )

    private fun pickCamera(mgr: CameraManager): String? {
        val ids = mgr.cameraIdList
        for (id in ids) {
            val facing = mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) return id
        }
        return ids.firstOrNull()
    }

    private fun chooseMode(map: StreamConfigurationMap, ultra: Boolean): Mode {
        val hsSizes = if (Build.VERSION.SDK_INT >= 23) map.highSpeedVideoSizes ?: arrayOf() else arrayOf()

        // Ultra-low-latency mode: drive the sensor at its highest advertised rate (usually 240fps)
        // and encode every frame. Every pipeline stage measured in frames shrinks by ~8x.
        if (ultra && Build.VERSION.SDK_INT >= 23) {
            val preferred = listOf(Size(720, 480), Size(1280, 720), Size(1920, 1080))
            for (size in preferred) {
                if (hsSizes.none { it == size }) continue
                val ranges = try {
                    map.getHighSpeedVideoFpsRangesFor(size)
                } catch (e: Exception) {
                    null
                } ?: continue
                Log.i(TAG, "ultra candidate ${size.width}x${size.height} ranges=${ranges.joinToString()}")
                // Prefer a fixed high-rate range (e.g. [240,240]); variable ranges such as
                // [30,240] let AE pick long exposures, which some HALs reject in high-speed mode.
                val r = ranges.filter { it.lower >= 120 }.maxByOrNull { it.lower }
                    ?: ranges.maxByOrNull { it.upper }
                    ?: continue
                if (r.upper < 120) continue
                return Mode(size, minOf(240, r.upper), true, r)
            }
            Log.w(TAG, "ultra mode not available, falling back")
        }

        val targets = listOf(Size(1920, 1080), Size(1280, 720))
            .filter { it.width.toLong() * it.height <= maxPixels }
            .ifEmpty { listOf(Size(640, 480)) }
        var bestMode: Mode? = null

        fun consider(m: Mode) {
            val b = bestMode
            if (b == null ||
                m.fps > b.fps ||
                (m.fps == b.fps && m.size.width.toLong() * m.size.height > b.size.width.toLong() * b.size.height)
            ) {
                bestMode = m
            }
        }

        // Prefer a high-speed (constrained) configuration when it can reach 60 fps.
        if (Build.VERSION.SDK_INT >= 23) {
            for (size in hsSizes) {
                val ranges = try {
                    map.getHighSpeedVideoFpsRangesFor(size)
                } catch (e: Exception) {
                    null
                } ?: continue
                Log.i(TAG, "high-speed ${size.width}x${size.height} ranges=${ranges.joinToString()}")
                if (size !in targets) continue
                var bestFpsHere = 0
                for (range in ranges) {
                    // High-speed sessions only accept the exact advertised ranges
                    // (e.g. [30,240] on some Qualcomm devices must not be narrowed to [60,60]).
                    val candidate = when {
                        range.lower == MAX_FPS && range.upper == MAX_FPS -> MAX_FPS
                        range.upper <= MAX_FPS -> range.upper
                        else -> continue
                    }
                    if (candidate > bestFpsHere) bestFpsHere = candidate
                }
                if (bestFpsHere > 0) {
                    consider(Mode(size, bestFpsHere, true, Range(bestFpsHere, bestFpsHere)))
                }
            }
        }

        // Normal (non high-speed) fallback at the camera's best AE range.
        val normalSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: arrayOf()
        for (size in targets) {
            if (normalSizes.any { it == size }) {
                consider(Mode(size, normalFps, false, Range(normalFps, normalFps)))
                break
            }
        }

        // Last resort: any size within the requested budget.
        if (bestMode == null) {
            val s = normalSizes
                .filter { it.width.toLong() * it.height <= maxPixels }
                .maxByOrNull { it.width.toLong() * it.height }
                ?: normalSizes.minByOrNull { it.width.toLong() * it.height }
                ?: Size(640, 480)
            val f = minOf(normalFps, 30)
            bestMode = Mode(s, f, false, Range(f, f))
        }
        return bestMode!!
    }

    private fun buildFormat(profile: Boolean, lowLatency: Boolean): MediaFormat {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrateFor(width, height, fps))
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        if (useCbr && cbrSupported) {
            format.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
        }
        if (profile) {
            // Baseline: no B-frames -> no reordering latency.
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
        }
        if (lowLatency) {
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= 23) {
                // 告诉编码器实时运行速率，避免按默认 30fps 之外的保守策略加深缓冲。
                format.setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
            }
            // Qualcomm vendor low-latency hints; ignored by encoders that don't know them.
            format.setInteger("vendor.qti-ext-enc-low-latency.enable", 1)
            format.setInteger("vendor.qti-ext-enc-low-latency.framesize", 2)
        }
        return format
    }

    private fun supportsCbr(): Boolean {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val probe = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            val name = list.findEncoderForFormat(probe) ?: return false
            val info = list.codecInfos.firstOrNull { it.name == name } ?: return false
            info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                .encoderCapabilities
                .isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        } catch (e: Exception) {
            false
        }
    }

    private fun logEncoderCaps() {
        try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val probe = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            val name = list.findEncoderForFormat(probe) ?: return
            val info = list.codecInfos.firstOrNull { it.name == name } ?: return
            val vc = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
            val fps = try {
                vc.getSupportedFrameRatesFor(width, height).toString()
            } catch (e: Exception) {
                "n/a"
            }
            Log.i(TAG, "encoder $name @${width}x${height} fpsRange=$fps")
        } catch (e: Exception) {
            Log.w(TAG, "encoder caps query failed: ${e.message}")
        }
    }

    private fun startEncoder() {
        cbrSupported = useCbr && supportsCbr()
        logEncoderCaps()
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val attempts = if (useLowLatency) {
            listOf(true to true, false to true, false to false)
        } else {
            listOf(true to false, false to false)
        }
        var configured = false
        var lastError: Exception? = null
        for ((profile, ll) in attempts) {
            try {
                c.configure(buildFormat(profile, ll), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                configured = true
                Log.i(TAG, "encoder configured profile=$profile lowLatency=$ll cbr=$cbrSupported")
                break
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "configure profile=$profile lowLatency=$ll failed: ${e.message}")
                try {
                    c.reset()
                } catch (_: Exception) {
                }
            }
        }
        if (!configured) throw lastError ?: IllegalStateException("encoder configure failed")
        inputSurface = c.createInputSurface()
        c.start()
        codec = c
    }

    private fun startCamera(mgr: CameraManager, id: String, mode: Mode) {
        mgr.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                this@CameraRtpStreamer.camera = camera
                createSession(camera, mode)
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                Log.w(TAG, "camera disconnected")
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                Log.e(TAG, "camera error $error")
                running = false
                if (ultra) {
                    statistic("此设备/ROM 不支持高速档（相机错误 $error），请改用 720p 低延迟")
                } else {
                    statistic("相机错误 $error，推流已停止")
                }
            }
        }, camHandler)
    }

    private fun buildRequest(
        camera: CameraDevice,
        surface: Surface,
        targetFps: Int,
        aeRange: Range<Int>
    ): CaptureRequest {
        return camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(surface)
            if (cameraPreviewTarget) previewTargetSurface?.let { addTarget(it) }
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, aeRange)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }.build()
    }

    private fun createSession(camera: CameraDevice, mode: Mode) {
        val surface = inputSurface ?: return
        val targets = mutableListOf(surface)
        if (mode.highSpeed && previewTexture != null) {
            // High-speed sessions require every stream to use the same size.
            previewTexture.setDefaultBufferSize(mode.size.width, mode.size.height)
            val ps = Surface(previewTexture)
            previewTargetSurface = ps
            targets.add(ps)
            cameraPreviewTarget = true
        } else {
            cameraPreviewTarget = false
            previewTargetSurface = null
        }
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (!running) return
                session = s
                try {
                    val req = buildRequest(camera, surface, mode.fps, mode.aeRange)
                    val hs = s as? CameraConstrainedHighSpeedCaptureSession
                    if (mode.highSpeed && hs != null && Build.VERSION.SDK_INT >= 23) {
                        hs.setRepeatingBurst(hs.createHighSpeedRequestList(req), null, camHandler)
                    } else {
                        s.setRepeatingRequest(req, null, camHandler)
                    }
                    Log.i(TAG, "session started highSpeed=${mode.highSpeed}")
                } catch (e: Exception) {
                    Log.e(TAG, "start repeating failed", e)
                    fallbackNormal(camera, surface)
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                Log.e(TAG, "session configure failed")
                fallbackNormal(camera, surface)
            }
        }

        try {
            if (mode.highSpeed && Build.VERSION.SDK_INT >= 23) {
                camera.createConstrainedHighSpeedCaptureSession(targets, callback, camHandler)
            } else {
                camera.createCaptureSession(targets, callback, camHandler)
            }
        } catch (e: Exception) {
            Log.e(TAG, "create session failed", e)
            fallbackNormal(camera, surface)
        }
    }

    private fun fallbackNormal(camera: CameraDevice, surface: Surface) {
        if (fallbackTried) return
        fallbackTried = true
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        fps = normalFps
        Log.i(TAG, "falling back to normal session @$normalFps")
        val targets = mutableListOf(surface)
        cameraPreviewTarget = false
        previewTargetSurface = null
        try {
            camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!running) return
                    session = s
                    try {
                        s.setRepeatingRequest(
                            buildRequest(camera, surface, normalFps, Range(normalFps, normalFps)),
                            null,
                            camHandler
                        )
                        Log.i(TAG, "fallback session started @$normalFps")
                    } catch (e: Exception) {
                        Log.e(TAG, "fallback repeat failed", e)
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    Log.e(TAG, "fallback configure failed")
                }
            }, camHandler)
        } catch (e: Exception) {
            Log.e(TAG, "fallback create session failed", e)
        }
    }

    private fun encoderLoop() {
        val c = codec ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        var spsPps: List<ByteArray> = emptyList()
        lastStatsAt = System.currentTimeMillis()
        while (running) {
            val index = try {
                c.dequeueOutputBuffer(bufferInfo, 10_000)
            } catch (e: IllegalStateException) {
                break
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                Log.i(TAG, "encoder output format ${c.outputFormat}")
                continue
            }
            if (index < 0) continue

            if (bufferInfo.size > 0) {
                val buffer = c.getOutputBuffer(index)
                if (buffer != null) {
                    buffer.position(bufferInfo.offset)
                    buffer.limit(bufferInfo.offset + bufferInfo.size)
                    val data = ByteArray(bufferInfo.size)
                    buffer.get(data)

                    val isConfig = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val isKey = bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0

                    if (isConfig) {
                        spsPps = splitAnnexB(data)
                    } else {
                        var nals = splitAnnexB(data)
                        // Re-send SPS/PPS before every IDR so receivers can join anytime.
                        if (isKey && spsPps.isNotEmpty()) nals = spsPps + nals
                        if (nals.isNotEmpty()) {
                            sender.sendAccessUnit(nals, bufferInfo.presentationTimeUs)
                            val pipeMs = (SystemClock.uptimeMillis() * 1_000_000L - bufferInfo.presentationTimeUs * 1000L) / 1_000_000L
                            pipeSumMs += pipeMs
                            pipeCount++
                        }
                    }
                }
            }
            c.releaseOutputBuffer(index, false)
            reportStats()
        }
        Log.i(TAG, "encoder loop exit")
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
        }
        val line = "${width}x${height}@$fps  ·  ${fpsNow} fps  ·  ${kbps} kbps  ·  cam→enc ${pipeMs}ms$extra"
        Log.i(TAG, line)
        statistic(line)
    }

    private fun bitrateFor(w: Int, h: Int, f: Int): Int {
        // High frame rates get a lower per-pixel budget so the stream still fits in WiFi.
        val factor = if (f > 120) 0.05 else 0.12
        val bits = (w.toLong() * h * f * factor).toLong()
        return bits.coerceIn(2_000_000L, 24_000_000L).toInt()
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

    override fun setTorch(on: Boolean) {
        try {
            if (activeCameraId.isEmpty()) return
            val mgr = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            mgr.setTorchMode(activeCameraId, on)
        } catch (e: Exception) {
            Log.w(TAG, "torch toggle failed: ${e.message}")
        }
    }

    /** 运行中动态调整编码码率（ABR 用）。 */
    override fun setBitrate(bps: Int) {
        val c = codec ?: return
        val safe = bps.coerceIn(800_000, 20_000_000)
        try {
            c.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, safe)
            })
            Log.i(TAG, "bitrate set to ${safe / 1000} kbps")
        } catch (e: Exception) {
            Log.w(TAG, "set bitrate failed: ${e.message}")
        }
    }

    override fun stop() {
        running = false
        telemetry?.close()
        try {
            session?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        try {
            camera?.close()
        } catch (_: Exception) {
        }
        camera = null

        try {
            encoderThread?.join(500)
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
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null
        try {
            previewTargetSurface?.release()
        } catch (_: Exception) {
        }
        previewTargetSurface = null
        sender.close()
        cameraThread.quitSafely()
    }
}

