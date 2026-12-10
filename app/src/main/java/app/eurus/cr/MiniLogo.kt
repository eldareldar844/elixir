package app.eurus.cr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/**
 * Значок свёрнутого оверлея: логотип, обрезанный кругом, и ровное кольцо одного цвета (цвет оверлея).
 * Кольцо рисуется поверх картинки, поэтому края всегда чистые и одинаковые по всей окружности.
 */
class MiniLogo(ctx: Context) : View(ctx) {
    private val logo: Bitmap? = try { BitmapFactory.decodeResource(resources, R.drawable.logo) } catch (_: Throwable) { null }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0A1226.toInt(); style = Paint.Style.FILL }
    private val img = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFF00F0FF.toInt() }
    private val clip = Path()
    private val dst = RectF()

    fun setRing(color: Int, widthPx: Float) {
        ring.color = color or 0xFF000000.toInt()
        ring.strokeWidth = widthPx
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val d = minOf(w, h)
        if (d <= 0f) return
        val cx = w / 2f; val cy = h / 2f; val r = d / 2f
        val rw = ring.strokeWidth.coerceAtLeast(1f)
        // фон и картинка внутри кольца
        c.drawCircle(cx, cy, r, bg)
        val inner = r - rw
        clip.reset(); clip.addCircle(cx, cy, inner + 0.5f, Path.Direction.CW)
        c.save()
        c.clipPath(clip)
        dst.set(cx - inner, cy - inner, cx + inner, cy + inner)
        logo?.let { c.drawBitmap(it, null, dst, img) }
        c.restore()
        // кольцо целиком внутри значка, один цвет по всей окружности
        c.drawCircle(cx, cy, r - rw / 2f, ring)
    }
}

/**
 * Свёрнутый оверлей: тонкая полоска у левого или правого края экрана. Окно шире полоски (зона для пальца),
 * сама полоска нарисована у края. Разворачивается свайпом от края внутрь.
 */
class EdgeTab(ctx: Context) : View(ctx) {
    var right = false
        set(v) { field = v; invalidate() }
    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0xE600F0FF.toInt() }
    private val grip = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = 0xFF0A1226.toInt() }
    private val rect = RectF()

    fun setColor(color: Int) {
        fill.color = (color and 0xFFFFFF) or 0xE6000000.toInt()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val bw = w / 3f                 // видимая часть: треть окна у самого края
        val r = bw / 2f
        // прямоугольник заходит за край окна, поэтому скруглена только внутренняя сторона
        if (right) rect.set(w - bw, 0f, w + r, h) else rect.set(-r, 0f, bw, h)
        c.drawRoundRect(rect, r, r, fill)
        grip.strokeWidth = 2f * d
        val gx = if (right) w - bw / 2f else bw / 2f
        c.drawLine(gx, h * 0.35f, gx, h * 0.65f, grip)
    }
}
