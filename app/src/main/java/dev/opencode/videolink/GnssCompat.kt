package dev.opencode.videolink

import android.annotation.TargetApi
import android.location.GnssStatus
import android.location.LocationManager

/**
 * API 24+ 的卫星状态回调。单独成类，Android 4.4 启动时不会加载
 * android.location.GnssStatus（4.4 不存在该类）。
 */
@TargetApi(24)
object GnssCompat {
    fun register(
        lm: LocationManager,
        onCounts: (visible: Int, used: Int) -> Unit
    ): Any? {
        return try {
            val cb = object : GnssStatus.Callback() {
                override fun onSatelliteStatusChanged(status: GnssStatus) {
                    var used = 0
                    for (i in 0 until status.satelliteCount) {
                        if (status.usedInFix(i)) used++
                    }
                    onCounts(status.satelliteCount, used)
                }
            }
            lm.registerGnssStatusCallback(cb, null)
            cb
        } catch (_: Exception) {
            null
        }
    }
}
