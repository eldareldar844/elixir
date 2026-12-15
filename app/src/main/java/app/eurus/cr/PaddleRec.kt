package app.eurus.cr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.TimeUnit

/**
 * Распознавание строки моделью PP-OCRv5 через ONNX Runtime. lang: eslav (русский, украинский, белорусский + латиница), thai, greek.
 * Модель (около 8 МБ) и словарь скачиваются один раз при первом запуске. Работает на телефонах (ARM) и эмуляторах (x86).
 * Читает две картинки: исходную строку и строку, обрезанную по тексту (по цвету букв), берёт ту, что увереннее.
 */
class PaddleRec(private val dir: File, private val lang: String = "eslav", private val rtl: Boolean = false, private val alt: String? = null) {
    private val modelFile get() = File(dir, "rec.onnx")
    private val dictFile get() = File(dir, "dict.txt")

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var chars: List<String> = emptyList()
    @Volatile private var failed = false

    fun ready(): Boolean = !failed && modelFile.length() > 1_000_000 && dictFile.length() > 100

    /** Скачивает модель и словарь. Вызывать не из главного потока. */
    fun ensureFiles() {
        if (ready()) return
        val http = OkHttpClient.Builder().callTimeout(180, TimeUnit.SECONDS).build()
        // alt: запасное имя папки на случай, если основное не найдётся
        val bases = (listOf(lang) + listOfNotNull(alt)).map { "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/$it/" }
        dir.mkdirs()
        for ((name, min) in listOf("dict.txt" to 100L, "rec.onnx" to 1_000_000L)) {
            val f = File(dir, name)
            for (base in bases) {
                if (f.length() > min) break
                try {
                    http.newCall(Request.Builder().url(base + name).build()).execute().use { r ->
                        if (!r.isSuccessful) return@use
                        val part = File(f.path + ".part")
                        r.body!!.byteStream().use { inp -> part.outputStream().use { out -> inp.copyTo(out) } }
                        if (part.length() > min) part.renameTo(f) else part.delete()
                    }
                } catch (_: Exception) { /* попробуем при следующем запуске */ }
            }
        }
    }
    /** Загружает модель и словарь (лениво). Возвращает сессию или null, если не вышло. */
    @Synchronized private fun open(): OrtSession? {
        session?.let { return it }
        if (!ready()) return null
        return try {
            val e = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
            val s = e.createSession(modelFile.absolutePath, opts)
            chars = dictFile.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }
            env = e
            session = s
            s
        } catch (_: Throwable) {
            failed = true
            null
        }
    }

    fun read(strip: Bitmap, nickLine: Boolean): Pair<String, Int>? {
        if (open() == null) return null
        val a = run(strip)
        val crop = try { cropToText(strip, nickLine) } catch (_: Throwable) { null }
        val b = if (crop != null && crop !== strip) { try { run(crop) } finally { crop.recycle() } } else null
        return when {
            a == null -> b
            b == null -> a
            b.second > a.second -> b
            else -> a
        }
    }

    private fun run(src: Bitmap): Pair<String, Int>? {
        val s = session ?: return null
        val e = env ?: return null
        if (src.width < 4 || src.height < 4) return null
        val h = 48
        val w = Math.ceil(h.toDouble() * src.width / src.height).toInt().coerceIn(h, 3200)
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        scaled.getPixels(px, 0, w, 0, 0, w, h)
        if (scaled !== src) scaled.recycle()
        val data = FloatArray(3 * h * w)
        val plane = h * w
        for (i in 0 until plane) {
            val c = px[i]
            // порядок каналов BGR, как у PaddleOCR; нормализация (x/255 - 0.5) / 0.5
            data[i] = ((c and 255) / 255f - 0.5f) / 0.5f
            data[plane + i] = ((c shr 8 and 255) / 255f - 0.5f) / 0.5f
            data[2 * plane + i] = ((c shr 16 and 255) / 255f - 0.5f) / 0.5f
        }
        val tensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(data), longArrayOf(1, 3, h.toLong(), w.toLong()))
        try {
            s.run(mapOf(s.inputNames.first() to tensor)).use { res ->
                @Suppress("UNCHECKED_CAST")
                val out = (res[0].value as Array<Array<FloatArray>>)[0]
                return decode(out)
            }
        } catch (_: Throwable) {
            return null
        } finally { tensor.close() }
    }

    // CTC: 0 = пустой символ; словарь идёт со сдвигом 1; если классов на один больше, последний символ = пробел
    private fun decode(out: Array<FloatArray>): Pair<String, Int>? {
        if (out.isEmpty()) return null
        val n = out[0].size
        val table = ArrayList<String>(chars.size + 2).apply { add(""); addAll(chars); if (n == chars.size + 2) add(" ") }
        val sb = StringBuilder(); var sum = 0f; var cnt = 0; var last = 0
        for (row in out) {
            var bi = 0; var bv = row[0]
            for (k in 1 until row.size) if (row[k] > bv) { bv = row[k]; bi = k }
            if (bi != 0 && bi != last && bi < table.size) { sb.append(table[bi]); sum += bv; cnt++ }
            last = bi
        }
        val t = sb.toString().trim()
        if (t.isEmpty()) return null
        return (if (rtl) reverseRtl(t) else t) to ((sum / cnt) * 100).toInt().coerceIn(0, 100)
    }
    // Модель выдаёт арабский в порядке слева направо. Как в PaddleOCR: куски из латиницы, цифр и знаков остаются целыми, остальное
    // идёт в обратном порядке.
    private fun reverseRtl(s: String): String {
        val parts = ArrayList<String>(); val cur = StringBuilder()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i); val n = Character.charCount(cp)
            val ch = s.substring(i, i + n)
            val keep = cp < 128 && (Character.isLetterOrDigit(cp) || " :*./%+-".indexOf(cp.toChar()) >= 0)
            if (!keep) { if (cur.isNotEmpty()) { parts.add(cur.toString()); cur.setLength(0) }; parts.add(ch) } else cur.append(ch)
            i += n
        }
        if (cur.isNotEmpty()) parts.add(cur.toString())
        return parts.reversed().joinToString("")
    }

    // Обрезка полоски по самому крупному скоплению «цветных» пикселей текста (отсекает фон и значки справа)
    private fun cropToText(src: Bitmap, nick: Boolean): Bitmap? {
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val ink = BooleanArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
            val sat = if (mx == 0) 0f else (mx - mn).toFloat() / mx
            val v = mx / 255f
            ink[i] = if (nick) (v >= 0.62f && sat >= 0.38f) else (v >= 0.82f && sat <= 0.28f)
        }
        val colCnt = IntArray(w)
        for (y in 0 until h) for (x in 0 until w) if (ink[y * w + x]) colCnt[x]++
        val gap = (h * 0.4f).toInt().coerceAtLeast(8)
        val pad = (h * 0.12f).toInt().coerceAtLeast(2)
        var best = -1L; var bs = 0; var be = 0
        var start = -1; var last = -1; var sum = 0L
        fun close() { if (start >= 0 && sum > best) { best = sum; bs = start; be = last } }
        for (x in 0 until w) {
            if (colCnt[x] >= 2) {
                if (start < 0) { start = x; sum = 0 }
                else if (x - last > gap) { close(); start = x; sum = 0 }
                last = x; sum += colCnt[x]
            }
        }
        close()
        if (best <= 0) return null
        var y0 = h; var y1 = -1
        for (y in 0 until h) for (x in bs..be) if (ink[y * w + x]) { if (y < y0) y0 = y; if (y > y1) y1 = y; break }
        if (y1 < 0) return null
        val x0c = (bs - pad).coerceAtLeast(0); val x1c = (be + pad + 1).coerceAtMost(w)
        val y0c = (y0 - pad).coerceAtLeast(0); val y1c = (y1 + pad + 1).coerceAtMost(h)
        if (x1c - x0c < 4 || y1c - y0c < 4) return null
        return Bitmap.createBitmap(src, x0c, y0c, x1c - x0c, y1c - y0c)
    }

    @Synchronized fun close() {
        try { session?.close() } catch (_: Throwable) {}
        session = null; env = null
    }
}
