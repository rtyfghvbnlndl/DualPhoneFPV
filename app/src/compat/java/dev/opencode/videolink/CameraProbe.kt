package dev.opencode.videolink

import android.content.Context

/** 兼容版没有 Camera2，probe 为空实现。 */
object CameraProbe {
    fun dump(context: Context) {
        // no-op
    }
}
