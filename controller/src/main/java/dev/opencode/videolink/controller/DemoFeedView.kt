package dev.opencode.videolink.controller

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 无设备演示画面：动画渐变 + 网格 + 时间戳，用于 UI 体验测试。 */
class DemoFeedView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val start = SystemClock.elapsedRealtime()
    private val handler = Handler(Looper.getMainLooper())
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val tick = object : Runnable {
        override fun run() {
            invalidate()
            handler.postDelayed(this, 33)
        }
    }

    init {
        setBackgroundColor(0xFF05070A.toInt())
        handler.post(tick)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val t = (SystemClock.elapsedRealtime() - start) / 1000f
        paint.shader = LinearGradient(
            0f, 0f, width.toFloat(), height.toFloat(),
            intArrayOf(0xFF0B1B2B.toInt(), 0xFF12324A.toInt(), 0xFF0A0F14.toInt()),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        paint.shader = null

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.5f
        paint.color = 0x2200FF99
        val step = 90f
        val offset = (t * 30f) % step
        var x = -step + offset
        while (x < width) {
            canvas.drawLine(x, 0f, x, height.toFloat(), paint)
            x += step
        }
        var y = -step + offset
        while (y < height) {
            canvas.drawLine(0f, y, width.toFloat(), y, paint)
            y += step
        }

        paint.color = 0x55FFFFFF
        canvas.drawCircle(width / 2f, height / 2f, 64f, paint)
        canvas.drawLine(width / 2f - 90f, height / 2f, width / 2f + 90f, height / 2f, paint)
        canvas.drawLine(width / 2f, height / 2f - 90f, width / 2f, height / 2f + 90f, paint)

        paint.style = Paint.Style.FILL
        paint.textSize = 34f
        paint.color = 0x99FFFFFF.toInt()
        val label = "DEMO FEED"
        canvas.drawText(label, width / 2f - paint.measureText(label) / 2f, height / 2f + 150f, paint)

        paint.textSize = 26f
        paint.color = 0x88FFFFFF.toInt()
        val time = fmt.format(Date())
        canvas.drawText(time, width / 2f - paint.measureText(time) / 2f, height / 2f + 196f, paint)
    }
}
