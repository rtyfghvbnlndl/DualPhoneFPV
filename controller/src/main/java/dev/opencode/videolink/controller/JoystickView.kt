package dev.opencode.videolink.controller

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * 简易虚拟摇杆：输出归一化 [-1,1]。
 * x 右为正，y 上为正（屏幕向上 = 前进）。
 */
class JoystickView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onChange: ((Float, Float) -> Unit)? = null

    private var nx = 0f
    private var ny = 0f
    private var active = false

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x2200FF66
        style = Paint.Style.FILL
    }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC00FF66.toInt()
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) / 2f - 10f
        canvas.drawCircle(cx, cy, radius, fill)
        canvas.drawCircle(cx, cy, radius, stroke)
        canvas.drawCircle(cx, cy, radius * 0.12f, stroke)

        val tx = cx + nx * radius * 0.72f
        val ty = cy - ny * radius * 0.72f
        canvas.drawCircle(tx, ty, radius * 0.22f, thumb)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                active = true
                val cx = width / 2f
                val cy = height / 2f
                val radius = min(width, height) / 2f - 10f
                var dx = (event.x - cx) / radius
                var dy = (cy - event.y) / radius
                val len = hypot(dx, dy)
                if (len > 1f) {
                    dx /= len
                    dy /= len
                }
                nx = dx
                ny = dy
                invalidate()
                onChange?.invoke(nx, ny)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                active = false
                resetInternal()
            }
        }
        return true
    }

    fun reset() {
        resetInternal()
    }

    private fun resetInternal() {
        nx = 0f
        ny = 0f
        invalidate()
        onChange?.invoke(0f, 0f)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
