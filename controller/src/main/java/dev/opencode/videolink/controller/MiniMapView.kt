package dev.opencode.videolink.controller

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.LruCache
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 游戏 HUD 风格小地图：
 *  - 高德瓦片（暗色反相滤镜、磁盘缓存；无 GPS 用上次位置/默认点）
 *  - 拖动平移；点击回调（打开全屏）；全屏下双指缩放
 *  - 发光航迹 / 航向光锥 / 回家虚线 / 罗盘刻度 / 比例尺 / 精度圈 / NO GPS 徽标
 */
class MiniMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        private const val TILE = 256
        private const val MIN_ZOOM = 14
        private const val MAX_ZOOM = 18
        private const val MAX_TRAIL = 140
    }

    var onTap: (() -> Unit)? = null
    var interactive = true
    var fullscreenMode = false

    private var lat = Double.NaN
    private var lon = Double.NaN
    private var heading = 0f
    private var speedMps = 0f

    private var homeLat = Double.NaN
    private var homeLon = Double.NaN
    private val trail = ArrayList<Pair<Double, Double>>(MAX_TRAIL + 4)

    @Volatile
    var accuracyM: Float = 0f

    private var gcjEnabled = true
    private var zoom = 17
    private var offsetX = 0f
    private var offsetY = 0f

    private var fallbackLat = 39.9042
    private var fallbackLon = 116.4074

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(2)
    private val memCache = LruCache<String, Bitmap>(96)
    private val pending = Collections.synchronizedSet(HashSet<String>())
    private val tileDir = File(context.cacheDir, "osm_tiles").apply { mkdirs() }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(
            ColorMatrix().apply {
                setSaturation(0f)
                postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            -1f, 0f, 0f, 0f, 255f,
                            0f, -1f, 0f, 0f, 255f,
                            0f, 0f, -1f, 0f, 255f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
        )
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        color = 0xFFB9FFD9.toInt()
    }
    private val path = Path()
    private val rect = RectF()
    private val clipPath = Path()

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (!fullscreenMode) return false
            val nz = when {
                detector.scaleFactor > 1.08f -> zoom + 1
                detector.scaleFactor < 0.92f -> zoom - 1
                else -> zoom
            }
            if (nz != zoom) {
                zoom = nz.coerceIn(MIN_ZOOM, MAX_ZOOM)
                invalidate()
            }
            return true
        }
    })

    private var attached = false
    private val pulse = object : Runnable {
        override fun run() {
            invalidate()
            handler.postDelayed(this, 600)
        }
    }

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    fun setFallback(la: Double, lo: Double) {
        if (!la.isNaN() && !lo.isNaN()) {
            fallbackLat = la
            fallbackLon = lo
        }
    }

    fun setHome(la: Double, lo: Double) {
        homeLat = la
        homeLon = lo
        invalidate()
    }

    fun setGcjEnabled(enabled: Boolean) {
        gcjEnabled = enabled
        invalidate()
    }

    fun recenter() {
        offsetX = 0f
        offsetY = 0f
        invalidate()
    }

    fun zoomBy(delta: Int) {
        zoom = (zoom + delta).coerceIn(MIN_ZOOM, MAX_ZOOM)
        invalidate()
    }

    fun update(la: Double, lo: Double, hd: Float, speed: Float) {
        if (la.isNaN() || lo.isNaN()) return
        lat = la
        lon = lo
        heading = ((hd % 360f) + 360f) % 360f
        speedMps = speed
        if (trail.isEmpty() || distanceM(trail.last().first, trail.last().second, la, lo) > 1.5) {
            trail.add(la to lo)
            if (trail.size > MAX_TRAIL) trail.removeAt(0)
        }
        invalidate()
    }

    fun syncStateTo(other: MiniMapView) {
        other.homeLat = homeLat
        other.homeLon = homeLon
        other.fallbackLat = fallbackLat
        other.fallbackLon = fallbackLon
        other.zoom = zoom
        other.trail.clear()
        other.trail.addAll(trail)
        other.recenter()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        handler.post(pulse)
    }

    override fun onDetachedFromWindow() {
        attached = false
        handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return false
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress) {
            moved = true
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                moved = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - lastX
                val dy = event.y - lastY
                if (!moved && hypot(event.x - downX, event.y - downY) > touchSlop) {
                    moved = true
                }
                if (moved) {
                    offsetX += dx
                    offsetY += dy
                    invalidate()
                }
                lastX = event.x
                lastY = event.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!moved) onTap?.invoke()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                moved = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun hasFix(): Boolean = !lat.isNaN() && !lon.isNaN()

    private fun drawLat(): Double = if (hasFix()) lat else fallbackLat
    private fun drawLon(): Double = if (hasFix()) lon else fallbackLon

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = 16f * resources.displayMetrics.density

        rect.set(0f, 0f, w, h)
        clipPath.reset()
        clipPath.addRoundRect(rect, radius, radius, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)
        drawBackdrop(canvas, w, h)

        drawTiles(canvas, w, h)
        drawDarkening(canvas, w, h)
        drawGridAndRings(canvas, w, h)

        if (hasFix()) {
            drawTrail(canvas, w, h)
            drawHome(canvas, w, h)
            drawHeadingCone(canvas, w, h)
        }
        drawDrone(canvas, w, h)
        drawHud(canvas, w, h)
        canvas.restore()

        line.color = 0x6600FF9C
        line.strokeWidth = 2.5f
        rect.set(1.5f, 1.5f, w - 1.5f, h - 1.5f)
        canvas.drawRoundRect(rect, radius, radius, line)

        line.color = 0xFF6BFFC4.toInt()
        line.strokeWidth = 4f
        val c = 22f
        val m = 8f
        drawCorner(canvas, m, m, c, c, 1f, 1f)
        drawCorner(canvas, w - m, m, c, c, -1f, 1f)
        drawCorner(canvas, m, h - m, c, c, 1f, -1f)
        drawCorner(canvas, w - m, h - m, c, c, -1f, -1f)
    }

    private fun drawCorner(canvas: Canvas, x: Float, y: Float, c: Float, c2: Float, sx: Float, sy: Float) {
        canvas.drawLine(x, y, x + c * sx, y, line)
        canvas.drawLine(x, y, x, y + c2 * sy, line)
    }

    private fun drawBackdrop(canvas: Canvas, w: Float, h: Float) {
        bgPaint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(0xFF07131A.toInt(), 0xFF031018.toInt(), 0xFF02090D.toInt()),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        bgPaint.shader = null
    }

    private fun drawTiles(canvas: Canvas, w: Float, h: Float) {
        val g = wgs2gcj(drawLat(), drawLon())
        val cx = lonToPx(g.second, zoom)
        val cy = latToPx(g.first, zoom)
        val tileSpan = 1 shl zoom
        val minX = floor((cx - w / 2 - offsetX) / TILE).toInt()
        val maxX = ceil((cx + w / 2 - offsetX) / TILE).toInt()
        val minY = floor((cy - h / 2 - offsetY) / TILE).toInt()
        val maxY = ceil((cy + h / 2 - offsetY) / TILE).toInt()

        for (tx in minX..maxX) {
            for (ty in minY..maxY) {
                if (tx < 0 || ty < 0 || tx >= tileSpan || ty >= tileSpan) continue
                val bmp = getTile(zoom, tx, ty) ?: continue
                val left = (tx * TILE - cx + w / 2 + offsetX).toFloat()
                val top = (ty * TILE - cy + h / 2 + offsetY).toFloat()
                canvas.drawBitmap(bmp, left, top, tilePaint)
            }
        }
    }

    private fun drawDarkening(canvas: Canvas, w: Float, h: Float) {
        bgPaint.color = 0x66020A0E
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        bgPaint.color = 0x1A00FF9C
        canvas.drawRect(0f, 0f, w, h, bgPaint)
    }

    private fun drawGridAndRings(canvas: Canvas, w: Float, h: Float) {
        val cx = w / 2f + offsetX
        val cy = h / 2f + offsetY
        val r = min(w, h) / 2f - 10f
        line.color = 0x1A00FF9C
        line.strokeWidth = 1f
        var x = 0f
        while (x < w) {
            canvas.drawLine(x, 0f, x, h, line)
            x += 32f * resources.displayMetrics.density
        }
        var y = 0f
        while (y < h) {
            canvas.drawLine(0f, y, w, y, line)
            y += 32f * resources.displayMetrics.density
        }
        line.color = 0x3300FF9C
        line.strokeWidth = 1.5f
        canvas.drawCircle(cx, cy, r * 0.33f, line)
        canvas.drawCircle(cx, cy, r * 0.66f, line)
        canvas.drawCircle(cx, cy, r, line)
    }

    private fun drawTrail(canvas: Canvas, w: Float, h: Float) {
        if (trail.size < 2) return
        val g = wgs2gcj(drawLat(), drawLon())
        val cx = lonToPx(g.second, zoom)
        val cy = latToPx(g.first, zoom)
        path.reset()
        for (i in trail.indices) {
            val tg = wgs2gcj(trail[i].first, trail[i].second)
            val px = (lonToPx(tg.second, zoom) - cx + w / 2 + offsetX).toFloat()
            val py = (latToPx(tg.first, zoom) - cy + h / 2 + offsetY).toFloat()
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        line.color = 0x3300FF9C
        line.strokeWidth = 9f
        canvas.drawPath(path, line)
        line.color = 0xCC6BFFC4.toInt()
        line.strokeWidth = 3f
        canvas.drawPath(path, line)
    }

    private fun drawHome(canvas: Canvas, w: Float, h: Float) {
        if (homeLat.isNaN()) return
        val g = wgs2gcj(drawLat(), drawLon())
        val hg = wgs2gcj(homeLat, homeLon)
        val cx = lonToPx(g.second, zoom)
        val cy = latToPx(g.first, zoom)
        val hx = (lonToPx(hg.second, zoom) - cx + w / 2 + offsetX).toFloat()
        val hy = (latToPx(hg.first, zoom) - cy + h / 2 + offsetY).toFloat()
        val dcx = w / 2f + offsetX
        val dcy = h / 2f + offsetY

        line.color = 0x66FFB020
        line.strokeWidth = 2f
        line.pathEffect = android.graphics.DashPathEffect(floatArrayOf(10f, 10f), 0f)
        canvas.drawLine(dcx, dcy, hx, hy, line)
        line.pathEffect = null

        fill.color = 0xFFFFB020.toInt()
        path.reset()
        path.moveTo(hx, hy - 9f)
        path.lineTo(hx + 9f, hy)
        path.lineTo(hx, hy + 9f)
        path.lineTo(hx - 9f, hy)
        path.close()
        canvas.drawPath(path, fill)
        text.color = 0xFFFFB020.toInt()
        text.textSize = 18f
        text.textAlign = Paint.Align.CENTER
        canvas.drawText("H", hx, hy + 30f, text)
    }

    private fun drawHeadingCone(canvas: Canvas, w: Float, h: Float) {
        if (heading == 0f) return
        val cx = w / 2f + offsetX
        val cy = h / 2f + offsetY
        canvas.save()
        canvas.rotate(heading, cx, cy)
        fill.color = 0x2200FF9C
        path.reset()
        path.moveTo(cx, cy)
        path.lineTo(cx - 70f, cy - 220f)
        path.lineTo(cx + 70f, cy - 220f)
        path.close()
        canvas.drawPath(path, fill)
        canvas.restore()
    }

    private fun drawDrone(canvas: Canvas, w: Float, h: Float) {
        if (!hasFix()) return
        val cx = w / 2f + offsetX
        val cy = h / 2f + offsetY

        if (accuracyM > 0.5f) {
            val mpp = 156543.03392 * cos(Math.toRadians(lat)) / (1 shl zoom)
            val rpx = (accuracyM / mpp).toFloat().coerceIn(8f, min(w, h) / 2f)
            fill.color = 0x1400E5FF
            canvas.drawCircle(cx, cy, rpx, fill)
            line.color = 0x6600E5FF
            line.strokeWidth = 1.5f
            canvas.drawCircle(cx, cy, rpx, line)
        }

        val glow = RadialGradient(
            cx, cy, 46f,
            intArrayOf(0x9900FF9C.toInt(), 0x0000FF9C),
            null, Shader.TileMode.CLAMP
        )
        fill.shader = glow
        canvas.drawCircle(cx, cy, 46f, fill)
        fill.shader = null

        canvas.save()
        canvas.rotate(heading, cx, cy)
        fill.color = 0xFF7CFFB2.toInt()
        path.reset()
        path.moveTo(cx, cy - 15f)
        path.lineTo(cx + 10f, cy + 12f)
        path.lineTo(cx, cy + 6f)
        path.lineTo(cx - 10f, cy + 12f)
        path.close()
        canvas.drawPath(path, fill)
        canvas.restore()
    }

    private fun drawHud(canvas: Canvas, w: Float, h: Float) {
        val cx = w / 2f + offsetX
        val cy = h / 2f + offsetY
        val r = min(w, h) / 2f - 12f
        line.color = 0x5500FF9C
        line.strokeWidth = 1.5f
        text.textSize = 18f
        text.color = 0xAAFFFFFF.toInt()
        text.textAlign = Paint.Align.CENTER
        canvas.drawText("N", cx, cy - r + 20f, text)

        if (!hasFix()) {
            fill.color = 0xCC2A0A0E.toInt()
            rect.set(w / 2f - 62f, 12f, w / 2f + 62f, 42f)
            canvas.drawRoundRect(rect, 8f, 8f, fill)
            text.color = 0xFFFF6B6B.toInt()
            text.textSize = 16f
            text.textAlign = Paint.Align.CENTER
            canvas.drawText("NO GPS", w / 2f, 33f, text)
        }

        val homeDist = if (!homeLat.isNaN() && hasFix()) {
            distanceM(homeLat, homeLon, lat, lon)
        } else {
            Double.NaN
        }
        text.textAlign = Paint.Align.LEFT
        text.textSize = 15f
        text.color = 0xAAFFFFFF.toInt()
        canvas.drawText(if (homeDist.isNaN()) "H --" else String.format("H %.0fm", homeDist), 12f, h - 26f, text)
        canvas.drawText(String.format("%.0f km/h", speedMps * 3.6f), 12f, h - 9f, text)

        val mpp = 156543.03392 * cos(Math.toRadians(if (hasFix()) lat else fallbackLat)) / (1 shl zoom)
        val targetMeters = 100.0
        val barPx = (targetMeters / mpp).toFloat()
        if (barPx < w - 40f) {
            val bx = w - 14f - barPx
            val by = h - 14f
            line.color = 0xAA6BFFC4.toInt()
            line.strokeWidth = 2f
            canvas.drawLine(bx, by, w - 14f, by, line)
            canvas.drawLine(bx, by - 4f, bx, by + 4f, line)
            canvas.drawLine(w - 14f, by - 4f, w - 14f, by + 4f, line)
            text.textAlign = Paint.Align.CENTER
            text.textSize = 12f
            canvas.drawText("100m", bx + barPx / 2f, by - 8f, text)
        }

        text.textAlign = Paint.Align.RIGHT
        text.textSize = 11f
        text.color = 0x77FFFFFF.toInt()
        canvas.drawText("© 高德地图", w - 12f, 18f, text)
    }

    private fun getTile(z: Int, x: Int, y: Int): Bitmap? {
        val key = "$z/$x/$y"
        memCache.get(key)?.let { return it }
        val f = File(tileDir, "${z}_${x}_${y}.png")
        if (f.exists()) {
            val bmp = BitmapFactory.decodeFile(f.absolutePath)
            if (bmp != null) {
                memCache.put(key, bmp)
                return bmp
            }
        }
        if (pending.add(key)) {
            executor.execute {
                try {
                    val sub = (x + y) % 4 + 1
                    val url = "https://webrd0$sub.is.autonavi.com/appmaptile" +
                        "?lang=zh_cn&size=1&scale=1&style=8&x=$x&y=$y&z=$z"
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 4000
                    conn.readTimeout = 4000
                    conn.setRequestProperty("User-Agent", "Mozilla/5.0")
                    conn.inputStream.use { input ->
                        val bmp = BitmapFactory.decodeStream(input)
                        if (bmp != null) {
                            memCache.put(key, bmp)
                            try {
                                f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                            } catch (_: Exception) {
                            }
                            handler.post { if (attached) invalidate() }
                        }
                    }
                    conn.disconnect()
                } catch (_: Exception) {
                } finally {
                    pending.remove(key)
                }
            }
        }
        return null
    }

    /** WGS84 -> GCJ-02（高德瓦片坐标）。可关闭以排查手机/ROM 已返回 GCJ 的情况。 */
    private fun wgs2gcj(lat: Double, lon: Double): Pair<Double, Double> {
        if (!gcjEnabled) return lat to lon
        if (lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271) return lat to lon
        val a = 6378245.0
        val ee = 0.00669342162296594323
        val dLat = transformLat(lon - 105.0, lat - 35.0)
        val dLon = transformLon(lon - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1 - ee * magic * magic
        val sqrtMagic = kotlin.math.sqrt(magic)
        val dLat2 = (dLat * 180.0) / ((a * (1 - ee)) / (magic * sqrtMagic) * PI)
        val dLon2 = (dLon * 180.0) / (a / sqrtMagic * cos(radLat) * PI)
        return (lat + dLat2) to (lon + dLon2)
    }

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * kotlin.math.sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * PI) + 320 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLon(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * kotlin.math.sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return ret
    }

    private fun lonToPx(lon: Double, z: Int): Double =
        (lon + 180.0) / 360.0 * (TILE.toDouble() * (1 shl z))

    private fun latToPx(lat: Double, z: Int): Double {
        val s = sin(Math.toRadians(lat))
        return (0.5 - ln((1 + s) / (1 - s)) / (4 * PI)) * (TILE.toDouble() * (1 shl z))
    }

    private fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dy = (lat1 - lat2) * 110540.0
        val dx = (lon1 - lon2) * 111320.0 * cos(Math.toRadians(lat2))
        return hypot(dx, dy)
    }
}
