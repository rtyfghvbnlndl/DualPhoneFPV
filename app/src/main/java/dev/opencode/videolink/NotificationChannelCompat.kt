package dev.opencode.videolink

import android.annotation.TargetApi
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/** API 26+ 通知渠道；单独成类，Android 4.4 不加载 NotificationChannel。 */
@TargetApi(26)
object NotificationChannelCompat {
    fun create(context: Context, id: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            id,
            "图传推流",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "熄屏/后台保持图传与遥测"
            setShowBadge(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(ch)
    }
}
