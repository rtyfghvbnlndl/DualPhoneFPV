package dev.opencode.videolink

import android.content.Context
import android.graphics.SurfaceTexture

/** 兼容版（Android 4.4 / API 19+）：Camera1 + 软件色彩转换 + MediaCodec。 */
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
    ): RtpStreamer = Camera1RtpStreamer(
        context, host, port, useTcp, maxPixels, useCbr, useLowLatency, ultra,
        previewTexture, statistic
    )
}
