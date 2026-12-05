package dev.opencode.videolink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * 推流保活前台服务：
 *  - 通知常驻，Android 14 声明 camera|location 类型，熄屏/后台仍可访问相机与定位；
 *  - 持有 PARTIAL_WAKE_LOCK + WiFi HIGH_PERF 锁，避免 CPU 休眠和 WiFi 省电降速；
 *  - 不拥有推流器本身，由 MainActivity 在推流开始时启动、停止时关闭。
 */
class StreamService : Service() {

    companion object {
        private const val TAG = "VideoLink"
        private const val CHANNEL_ID = "videolink_stream"
        private const val NOTIFICATION_ID = 41
        // ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA / LOCATION（API 29+），用字面量避免 4.4 类校验
        private const val FGS_CAMERA = 4
        private const val FGS_LOCATION = 8
        const val ACTION_START = "dev.opencode.videolink.action.START_STREAM_FG"
        const val ACTION_STOP = "dev.opencode.videolink.action.STOP_STREAM_FG"
        const val ACTION_REQUEST_STOP = "dev.opencode.videolink.action.REQUEST_STOP_STREAM"

        fun start(context: Context, withLocation: Boolean): Boolean {
            val i = Intent(context, StreamService::class.java)
                .setAction(ACTION_START)
                .putExtra("location", withLocation)
            return try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "foreground service start failed: ${e.message}")
                false
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, StreamService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // 先满足 startForegroundService 的 5 秒期限；onStartCommand 再按需补 location 类型。
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    FGS_CAMERA
                )
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
        } catch (e: Exception) {
            Log.w(TAG, "early startForeground failed: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            sendBroadcast(
                Intent(ACTION_REQUEST_STOP).setPackage(packageName)
            )
            stopSelf()
            return START_NOT_STICKY
        }
        val withLocation = intent?.getBooleanExtra("location", false) == true &&
            (Build.VERSION.SDK_INT < 23 ||
                checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                var types = FGS_CAMERA
                if (withLocation) types = types or FGS_LOCATION
                startForeground(NOTIFICATION_ID, buildNotification(), types)
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        acquireLocks()
        return START_NOT_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "图传推流",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "熄屏/后台保持图传与遥测"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val immutable = if (Build.VERSION.SDK_INT >= 23) 0x04000000 else 0
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or immutable
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, StreamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or immutable
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("VideoLink 推流中")
            .setContentText("熄屏/后台保持图传与遥测")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止推流", stop)
            .build()
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "VideoLink:stream"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (e: Exception) {
                Log.w(TAG, "wake lock failed: ${e.message}")
            }
        }
        if (wifiLock == null) {
            try {
                @Suppress("DEPRECATION")
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "VideoLink:stream"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (e: Exception) {
                Log.w(TAG, "wifi lock failed: ${e.message}")
            }
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    override fun onDestroy() {
        releaseLocks()
        try {
            stopForeground(true)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

