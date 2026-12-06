package dev.opencode.videolink

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log

/**
 * 只读相机能力探测：列出 Camera2 keys / vendor tags / 高速档位。
 * 不打开相机、不修改任何设置；通过 `--ez probe true` 触发。
 */
object CameraProbe {
    private const val TAG = "VideoLinkProbe"

    fun dump(context: Context) {
        try {
            val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (id in mgr.cameraIdList) {
                val c = mgr.getCameraCharacteristics(id)
                Log.i(TAG, "camera=$id facing=${c.get(CameraCharacteristics.LENS_FACING)}")
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                if (map != null) {
                    val hs = map.highSpeedVideoSizes ?: emptyArray()
                    for (s in hs) {
                        val ranges = try {
                            map.getHighSpeedVideoFpsRangesFor(s)?.joinToString()
                        } catch (_: Exception) {
                            null
                        }
                        Log.i(TAG, "highSpeed ${s.width}x${s.height} ranges=$ranges")
                    }
                }
                for (key in c.keys) {
                    val name = key.name
                    val interesting = name.contains("fps", true) ||
                        name.contains("hfr", true) ||
                        name.contains("high", true) ||
                        name.contains("latency", true) ||
                        name.contains("qti", true) ||
                        name.contains("quic", true) ||
                        name.contains("codeaurora", true) ||
                        name.contains("vendor", true) ||
                        name.contains("miui", true) ||
                        name.contains("shoot", true)
                    if (!interesting) continue
                    val value = try {
                        c.get(key)?.toString()
                    } catch (e: Exception) {
                        "ERR ${e.javaClass.simpleName}"
                    }
                    Log.i(TAG, "key $name = $value")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "probe failed: ${e.message}")
        }
    }
}
