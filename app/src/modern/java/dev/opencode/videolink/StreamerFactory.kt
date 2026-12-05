package dev.opencode.videolink

import android.content.Context
import android.graphics.SurfaceTexture

/** 主线（Android 5.0+）：Camera2 + MediaCodec Surface 输入。 */
object StreamerFactory {
    fun create(
        context: Context,
        host: String,
        port: Int,
        useTcp: Boolean,
        maxPixels: Long,
        useCbr: Boolean,
        useLowLatency: Boolean,
        ultra: Boolean,
        previewTexture: SurfaceTexture?,
        statistic: (String) -> Unit
    ): RtpStreamer = CameraRtpStreamer(
        context, host, port, useTcp, maxPixels, useCbr, useLowLatency, ultra,
        previewTexture, statistic
    )
}
