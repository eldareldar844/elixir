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
