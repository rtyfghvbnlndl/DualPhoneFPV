package dev.opencode.videolink

/**
 * 推流器统一接口：主线用 Camera2，兼容版用 Camera1。
 * 这样 Android 4.4 版本不会加载任何 android.hardware.camera2 类。
 */
interface RtpStreamer {
    fun start()
    fun stop()
    fun setBitrate(bps: Int)
    fun setTorch(on: Boolean)
}
