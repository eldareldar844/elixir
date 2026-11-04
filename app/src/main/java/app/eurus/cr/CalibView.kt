package app.eurus.cr

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/** Рамка, которую пользователь двигает и растягивает пальцем поверх снимка экрана. */
class CalibView(ctx: Context, init: FloatArray) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val rect = RectF()
    private val start = init.copyOf()
    private val veil = Paint().apply { color = 0xA6000000.toInt() }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00F0FF.toInt(); style = Paint.Style.STROKE; strokeWidth = 3 * d
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF00F0FF.toInt() }
    private var mode = 0
    private var lx = 0f
    private var ly = 0f

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        rect.set(start[0] * w, start[1] * h, start[2] * w, start[3] * h)
    }

    /** x1, y1, x2, y2 в долях экрана */
    fun fractions(): FloatArray {
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        return floatArrayOf(rect.left / w, rect.top / h, rect.right / w, rect.bottom / h)
    }

    private fun corners() = listOf(
        rect.left to rect.top, rect.right to rect.top, rect.left to rect.bottom, rect.right to rect.bottom
    )

    override fun onDraw(c: Canvas) {
        c.save()
        c.clipOutRect(rect)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), veil)
        c.restore()
        c.drawRect(rect, line)
        for (p in corners()) c.drawCircle(p.first, p.second, 8 * d, dot)
    }

    private fun dist(x: Float, y: Float, px: Float, py: Float): Float =
        Math.hypot((x - px).toDouble(), (y - py).toDouble()).toFloat()

    // 1 двигать, 2..5 углы (лв, пв, лн, пн), 6..9 стороны (лев, прав, верх, низ)
    private fun pick(x: Float, y: Float): Int {
        val cs = corners()
        var best = 0
        var bd = 34 * d
        for (i in cs.indices) {
            val dd = dist(x, y, cs[i].first, cs[i].second)
            if (dd < bd) { bd = dd; best = i + 2 }
        }
        if (best != 0) return best
        val tx = minOf(14 * d, rect.width() * 0.3f)
        val ty = minOf(14 * d, rect.height() * 0.3f)
        val inX = x > rect.left - tx && x < rect.right + tx
        val inY = y > rect.top - ty && y < rect.bottom + ty
        if (inY && Math.abs(x - rect.left) < tx) return 6
        if (inY && Math.abs(x - rect.right) < tx) return 7
        if (inX && Math.abs(y - rect.top) < ty) return 8
        if (inX && Math.abs(y - rect.bottom) < ty) return 9
        return if (rect.contains(x, y)) 1 else 0
    }

    private fun clamp() {
        val w = width.toFloat(); val h = height.toFloat()
        rect.left = rect.left.coerceIn(0f, w); rect.right = rect.right.coerceIn(0f, w)
        rect.top = rect.top.coerceIn(0f, h); rect.bottom = rect.bottom.coerceIn(0f, h)
    }

    private fun shiftInside() {
        if (rect.left < 0f) rect.offset(-rect.left, 0f)
        if (rect.top < 0f) rect.offset(0f, -rect.top)
        if (rect.right > width.toFloat()) rect.offset(width.toFloat() - rect.right, 0f)
        if (rect.bottom > height.toFloat()) rect.offset(0f, height.toFloat() - rect.bottom)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lx = e.x; ly = e.y; mode = pick(e.x, e.y) }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - lx; val dy = e.y - ly
                lx = e.x; ly = e.y
                when (mode) {
                    1 -> { rect.offset(dx, dy); shiftInside() }
                    2 -> { rect.left += dx; rect.top += dy }
                    3 -> { rect.right += dx; rect.top += dy }
                    4 -> { rect.left += dx; rect.bottom += dy }
                    5 -> { rect.right += dx; rect.bottom += dy }
                    6 -> rect.left += dx
                    7 -> rect.right += dx
                    8 -> rect.top += dy
                    9 -> rect.bottom += dy
                }
                val minW = 60 * d; val minH = 28 * d
                if (mode != 1) {
                    if (rect.width() < minW) {
                        if (mode == 2 || mode == 4 || mode == 6) rect.left = rect.right - minW else rect.right = rect.left + minW
                    }
                    if (rect.height() < minH) {
                        if (mode == 2 || mode == 3 || mode == 8) rect.top = rect.bottom - minH else rect.bottom = rect.top + minH
                    }
                }
                clamp()
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> mode = 0
        }
        return true
    }
}
