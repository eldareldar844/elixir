package app.eurus.cr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Color
import com.googlecode.tesseract.android.TessBaseAPI
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * ML Kit умеет: латиница, китайский, японский, корейский, деванагари (офлайн).
 * Кириллицу и арабский ML Kit не умеет, их читает Tesseract (словари скачиваются один раз при первом запуске).
 */
/** Метка в Result.dbg: полоска пустая (на ней нет ни текста, ни тёмной обводки). */
const val OCR_BLANK = "blank"

class Ocr(private val dir: File) {
    class Result(
        /** Варианты ника/клана от самого вероятного к менее вероятному (до 3 штук). */
        val candidates: List<String>,
        /** Сырой текст от всех распознавателей (для проверки «Не в клане»). */
        val raw: List<String>,
        /** Чтение уверенное, повторный кадр не нужен. */
        val sure: Boolean = false,
        /** Чтение остановили раньше: латиница уверенная, остальные распознаватели не запускались. */
        val fast: Boolean = false,
        /** Сырой вывод каждого распознавателя (для диагностики). */
        val dbg: String = ""
    )

    private val latin = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val zh by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private val ja by lazy { TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()) }
    private val ko by lazy { TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()) }
    private val dv by lazy { TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build()) }

    // ---------- Tesseract: кириллица + арабский (+ eng, чтобы латиницу не читал как кириллицу) ----------
    // Чтобы добавить алфавит (укр, фарси, тайский, иврит, греческий): допиши код в tessLangs, например "ukr", "fas", "tha", "heb", "ell".
    private val tessLangs = listOf("rus", "ara", "eng")
    private val tessLangString get() = tessLangs.joinToString("+")
    private var api: TessBaseAPI? = null
    // Второй набор Tesseract: тайский, иврит, греческий (ML Kit и Paddle их не читают). Запускается только когда остальные
    // распознаватели не дали ничего внятного, поэтому обычный поиск не замедляется.
    private val tessExtraLangs = listOf("heb", "ben")   // тайский, греческий, тамильский, телугу читает Paddle (лучше); иврит и бенгальский только Tesseract
    private val tessExtraLangString get() = (tessExtraLangs + "eng").joinToString("+")
    private var apiX: TessBaseAPI? = null
    private fun minSize(lang: String) = if (lang in tessExtraLangs) 30_000L else 100_000L

    private fun dataFile(lang: String) = File(dir, "tessdata/$lang.traineddata")

    private val paddle = PaddleRec(File(dir, "paddle"))
    private val paddleTh = PaddleRec(File(dir, "paddle_thai"), "thai")
    private val paddleEl = PaddleRec(File(dir, "paddle_greek"), "greek")
    private val paddleAr = PaddleRec(File(dir, "paddle_arabic"), "arabic", true, "ar")
    private val paddleKo = PaddleRec(File(dir, "paddle_korean"), "korean")
    // Параллельные проходы Paddle для редких письменностей (см. read)
    private val extraPool = java.util.concurrent.Executors.newFixedThreadPool(4)
    private val paddleTa = PaddleRec(File(dir, "paddle_tamil"), "tamil")
    private val paddleTe = PaddleRec(File(dir, "paddle_telugu"), "telugu")
    // Китайская модель Paddle читает и японский (кану и иероглифы); весит 81 МБ, загружается в память только при первом использовании
    private val paddleZh = PaddleRec(File(dir, "paddle_chinese"), "chinese", false, "ch")
    private fun tessDataReady(): Boolean = tessLangs.all { dataFile(it).length() > 100_000 }
    private fun tessExtraReady(): Boolean = (tessExtraLangs + "eng").all { dataFile(it).length() > minSize(it) }

    /** Готов хотя бы один распознаватель кириллицы: Paddle (основной) или Tesseract (запасной, нужен для арабского). */
    fun tessReady(): Boolean = paddle.ready() || tessDataReady()

    /** Скачивает модели и словари: Tesseract (кириллица, арабский, иврит) и Paddle (кириллица, тайский, греческий, арабский, корейский, тамильский, телугу); около 155 МБ, один раз. Вызывать не из главного потока. */
    fun ensureTessData() {
        try { paddle.ensureFiles() } catch (_: Throwable) {}
        try { paddleTh.ensureFiles() } catch (_: Throwable) {}
        try { paddleEl.ensureFiles() } catch (_: Throwable) {}
        try { paddleAr.ensureFiles() } catch (_: Throwable) {}
        try { paddleKo.ensureFiles() } catch (_: Throwable) {}
        try { paddleTa.ensureFiles() } catch (_: Throwable) {}
        try { paddleTe.ensureFiles() } catch (_: Throwable) {}
        try { paddleZh.ensureFiles() } catch (_: Throwable) {}
        val http = OkHttpClient.Builder().callTimeout(120, TimeUnit.SECONDS).build()
        for (lang in tessLangs + tessExtraLangs) {
            val f = dataFile(lang)
            if (f.length() > minSize(lang)) continue
            try {
                f.parentFile?.mkdirs()
                val url = "https://github.com/tesseract-ocr/tessdata_fast/raw/main/$lang.traineddata"
                http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) return@use
                    val part = File(f.path + ".part")
                    r.body!!.byteStream().use { inp -> part.outputStream().use { out -> inp.copyTo(out) } }
                    if (part.length() > minSize(lang)) part.renameTo(f) else part.delete()
                }
            } catch (_: Exception) { /* попробуем при следующем запуске */ }
        }
    }

    private fun gray(src: Bitmap): List<Bitmap> {
        val s = 3
        val big = Bitmap.createScaledBitmap(src, src.width * s, src.height * s, true)
        val w = big.width; val h = big.height
        val px = IntArray(w * h); big.getPixels(px, 0, w, 0, 0, w, h); big.recycle()
        val g = IntArray(w * h); val hist = IntArray(256)
        for (i in px.indices) {
            val c = px[i]
            val v = ((c shr 16 and 255) * 299 + (c shr 8 and 255) * 587 + (c and 255) * 114) / 1000
            g[i] = v; hist[v]++
        }
        // порог Оцу
        val total = w * h; var sum = 0L
        for (i in 0..255) sum += i.toLong() * hist[i]
        var wB = 0; var sumB = 0L; var maxV = -1.0; var t = 127
        for (i in 0..255) {
            wB += hist[i]; if (wB == 0) continue
            val wF = total - wB; if (wF == 0) break
            sumB += i.toLong() * hist[i]
            val mB = sumB.toDouble() / wB; val mF = (sum - sumB).toDouble() / wF
            val v = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (v > maxV) { maxV = v; t = i }
        }
        fun mk(f: (Int) -> Int): Bitmap {
            val o = IntArray(w * h) { val v = f(g[it]); (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
            return Bitmap.createBitmap(o, w, h, Bitmap.Config.ARGB_8888)
        }
        // светлый текст на тёмном фоне -> тёмный на светлом, плюс два запасных варианта
        return listOf(mk { 255 - it }, mk { if (it > t) 0 else 255 }, mk { if (it > t) 255 else 0 })
    }

    /** (текст, уверенность 0..100) или null, если словари ещё не скачаны. Сначала один вариант картинки, остальные только если уверенность низкая или deep. */
    private fun tess(strip: Bitmap, deep: Boolean, nickLine: Boolean): Pair<String, Int>? {
        // Paddle читает кириллицу и латиницу заметно лучше Tesseract; Tesseract остаётся запасным (арабский, низкая уверенность)
        val p = try { paddle.read(strip, nickLine) } catch (_: Throwable) { null }
        if (p != null && p.second >= 60) return p
        val t = if (tessDataReady()) tessOnly(strip, deep) else null
        return when {
            p == null -> t
            t == null -> p
            p.second >= t.second -> p
            else -> t
        }
    }

    private fun tessOnly(strip: Bitmap, deep: Boolean, extra: Boolean = false): Pair<String, Int>? {
        if (if (extra) !tessExtraReady() else !tessDataReady()) return null
        synchronized(this) {
            val a = (if (extra) apiX else api) ?: TessBaseAPI().also {
                if (!it.init(dir.absolutePath, if (extra) tessExtraLangString else tessLangString)) { it.recycle(); return null }
                it.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SINGLE_LINE)
                if (extra) apiX = it else api = it
            }
            var best: Pair<String, Int>? = null
            val vs = gray(strip)
            for (i in vs.indices) {
                val v = vs[i]
                val cur = best
                val skip = i > 0 && !deep && cur != null && cur.second >= 60
                if (!skip) {
                    try {
                        a.setImage(v)
                        val t = (a.getUTF8Text() ?: "").replace(Regex("\\s+"), " ").trim()
                        val c = a.meanConfidence()
                        val now = best
                        if (t.isNotEmpty() && (now == null || c > now.second)) best = t to c
                    } catch (_: Exception) {
                    } finally { a.clear() }
                }
                v.recycle()
            }
            return best
        }
    }

    // ---------- главный вход ----------
    private fun clean(t: String) = t.replace(Regex("\\s+"), " ").trim()

    /**
     * Чёрный текст на белом. У ника это яркие насыщенные пиксели (розовый, жёлтый), у клана белые.
     * Фон арены и тёмный контур букв становятся белыми, и распознавателю остаётся чистая картинка.
     */
    private fun colorMask(src: Bitmap, nick: Boolean): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val o = IntArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            val mx = maxOf(r, maxOf(g, b)); val mn = minOf(r, minOf(g, b))
            val sat = if (mx == 0) 0f else (mx - mn).toFloat() / mx
            val v = mx / 255f
            val text = if (nick) (v >= 0.62f && sat >= 0.38f) else (v >= 0.82f && sat <= 0.28f)
            o[i] = if (text) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val bin = Bitmap.createBitmap(o, w, h, Bitmap.Config.ARGB_8888)
        val big = Bitmap.createScaledBitmap(bin, w * 3, h * 3, true)
        bin.recycle()
        // белые поля вокруг: распознаватели хуже читают текст, прижатый к краю
        val pad = 24
        val out = Bitmap.createBitmap(big.width + pad * 2, big.height + pad * 2, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        cv.drawColor(Color.WHITE)
        cv.drawBitmap(big, pad.toFloat(), pad.toFloat(), null)
        big.recycle()
        return out
    }

    /**
     * Одна строка (ник или название клана) -> варианты текста.
     * Сначала только латиница (по обычной и по очищенной картинке). Если она уверенная, остальные распознаватели
     * и Tesseract вообще не запускаются (fast = true). Иначе параллельно запускаются китайский, японский, корейский
     * и деванагари, а при необходимости Tesseract (кириллица, арабский).
     * retry = повторная попытка по другому кадру: латинскому распознавателю дополнительно отдаём обработанные картинки.
     * full = не останавливаться на латинице (повторное чтение, если по быстрому результату игрок не найден).
     */
    /** Число под строкой клана (кубки или медали соперника) или null, если его не видно. */
    fun readNumber(strip: Bitmap): Int? {
        val w = strip.width; val h = strip.height
        if (w < 16 || h < 12) return null
        val px = IntArray(w * h)
        strip.getPixels(px, 0, w, 0, 0, w, h)
        var dark = 0
        for (c in px) if (maxOf(c shr 16 and 255, c shr 8 and 255, c and 255) < 51) dark++
        if (dark * 1000 < w * h * 6) return null          // нет тёмной обводки: цифр в полоске нет
        val big = Bitmap.createScaledBitmap(strip, w * 3, h * 3, true)
        val mask = colorMask(strip, false)                // белые цифры
        val texts = ArrayList<String>()
        try { texts.add(Tasks.await(latin.process(InputImage.fromBitmap(big, 0)), 3, TimeUnit.SECONDS).text) } catch (_: Exception) {}
        try { texts.add(Tasks.await(latin.process(InputImage.fromBitmap(mask, 0)), 3, TimeUnit.SECONDS).text) } catch (_: Exception) {}
        big.recycle(); mask.recycle()
        var best = ""
        for (t in texts) for (m in Regex("[0-9OoIlSsBZ]{1,5}").findAll(t)) {
            if (m.value.none { it.isDigit() }) continue
            val s = m.value.map { when (it) { 'O', 'o' -> '0'; 'I', 'l' -> '1'; 'S', 's' -> '5'; 'B' -> '8'; 'Z' -> '2'; else -> it } }.joinToString("")
            if (s.length > best.length) best = s
        }
        val n = best.toIntOrNull() ?: return null
        return if (n in 0..15000) n else null
    }

    // Пустая полоска (на кадре клана нет текста): доля тёмных пикселей (обводка букв) в нижних 65% меньше 0,8%.
    // У настоящей строки клана она от 2,5%, у пустой около 0,2%. Читать из пустоты мусор и ждать по нему сайт незачем.
    /** Общая рамка всех строк, найденных ML Kit (в пикселях картинки, которую ему отдали). */
    private fun linesBox(t: Text): Rect? {
        var r: Rect? = null
        for (b in t.textBlocks) for (l in b.lines) {
            val bb = l.boundingBox ?: continue
            if (r == null) r = Rect(bb) else r.union(bb)
        }
        return r
    }

    /**
     * Где на полоске ника лежат буквы по цвету (те же пороги, что в colorMask): [левый край, правый край, высота строки] в пикселях полоски.
     * Нужно, чтобы понять, всё ли из написанного прочитал латинский распознаватель.
     */
    private fun inkSpan(src: Bitmap): IntArray? {
        val w = src.width; val h = src.height
        if (w < 16 || h < 12) return null
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        fun bright(c: Int): Boolean {
            val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            val mx = maxOf(r, maxOf(g, b)); val mn = minOf(r, minOf(g, b))
            val sat = if (mx == 0) 0f else (mx - mn).toFloat() / mx
            return mx / 255f >= 0.62f && sat >= 0.38f
        }
        fun dark(c: Int): Boolean = maxOf(c shr 16 and 255, maxOf(c shr 8 and 255, c and 255)) < 56
        // Буквы ника = тёмная обводка рядом с яркой цветной заливкой. Фон (розовая скатерть, торт) обводки не имеет,
        // поэтому не считается «непрочитанными буквами».
        val col = IntArray(w); val row = IntArray(h)
        for (y in 0 until h) for (x in 2 until w - 2) {
            if (!dark(px[y * w + x])) continue
            if (bright(px[y * w + x - 2]) || bright(px[y * w + x + 2])) { col[x]++; row[y]++ }
        }
        var l = -1; var rr = -1; var t = -1; var bt = -1
        for (x in 0 until w) if (col[x] >= 2) { if (l < 0) l = x; rr = x }
        for (y in 0 until h) if (row[y] >= 3) { if (t < 0) t = y; bt = y }
        if (l < 0 || t < 0) return null
        return intArrayOf(l, rr, bt - t + 1)
    }

    /** Сколько в строке иероглифов, каны и хангыля. Один знак рядом с латиницей почти всегда мусор («1Aed西»). */
    private fun cjkLen(s: String): Int = s.codePoints().filter { cp ->
        val sc = Character.UnicodeScript.of(cp)
        sc == Character.UnicodeScript.HAN || sc == Character.UnicodeScript.HIRAGANA || sc == Character.UnicodeScript.KATAKANA || sc == Character.UnicodeScript.HANGUL
    }.count().toInt()

    private fun isBlankStrip(strip: Bitmap): Boolean {
        val w = strip.width; val h = strip.height
        if (w < 16 || h < 12) return false
        val px = IntArray(w * h)
        strip.getPixels(px, 0, w, 0, 0, w, h)
        val lo = (h * 0.35f).toInt()
        var dark = 0
        for (y in lo until h) for (x in 0 until w) {
            val c = px[y * w + x]
            if (maxOf(c shr 16 and 255, c shr 8 and 255, c and 255) < 51) dark++
        }
        return dark * 1000 < w * (h - lo) * 8
    }

    fun read(strip: Bitmap, retry: Boolean = false, nickLine: Boolean = true, full: Boolean = false): Result {
        if (!nickLine && isBlankStrip(strip)) return Result(emptyList(), emptyList(), sure = false, fast = false, dbg = OCR_BLANK)
        val tStart = System.currentTimeMillis()
        fun el() = System.currentTimeMillis() - tStart   // для замеров времени этапов в debug.txt
        val big = Bitmap.createScaledBitmap(strip, strip.width * 2, strip.height * 2, true)
        val img = InputImage.fromBitmap(big, 0)
        fun await(t: Task<Text>): String =
            try { clean(Tasks.await(t, 5, TimeUnit.SECONDS).text) } catch (_: Exception) { "" }

        // Кириллица или арабский вместе с латиницей («Евгений_Pro»): латинский распознаватель рисует вместо них «похожие»
        // латинские буквы, и результат выглядит чисто латинским и уверенным. Paddle читает все эти алфавиты сразу, поэтому
        // для ника запускаем его параллельно с ML Kit (на скорость почти не влияет) и сверяем результаты.
        // Paddle читает копию полоски: если он не успеет, полоску можно спокойно освобождать, не дожидаясь его.
        val padCopy = if (nickLine && paddle.ready()) try { strip.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null } else null
        val padF = padCopy?.let { pc -> extraPool.submit(java.util.concurrent.Callable<Pair<String, Int>?> { try { paddle.read(pc, true) } catch (_: Throwable) { null } finally { try { pc.recycle() } catch (_: Throwable) {} } }) }
        val latTask = latin.process(img)
        val maskBmp = colorMask(strip, nickLine)
        val maskTask = latin.process(InputImage.fromBitmap(maskBmp, 0))
        var latBox: Rect? = null
        val lat = try {
            val tx = Tasks.await(latTask, 5, TimeUnit.SECONDS)
            latBox = linesBox(tx)
            clean(tx.text)
        } catch (_: Exception) { "" }
        val maskFirst = await(maskTask)
        val tMl = el()
        var maskT = maskFirst
        maskBmp.recycle()
        // Белый ник: цветная маска его не видит. Второй взгляд по маске белых букв (как у строки клана):
        // даёт ещё один вариант ника для поиска. На решение «чтение уверенное» не влияет, поэтому скорость та же.
        if (nickLine && maskFirst.isBlank()) {
            val wm = colorMask(strip, false)
            val w = await(latin.process(InputImage.fromBitmap(wm, 0)))
            wm.recycle()
            if (TextUtil.isCleanLatin(w) && TextUtil.plausible(w)) maskT = w
        }

        val latOk = TextUtil.isCleanLatin(lat) && TextUtil.plausible(lat)
        val maskOk = TextUtil.isCleanLatin(maskT) && TextUtil.plausible(maskT)
        // обе картинки дали примерно одно и то же = латиница уверенная
        val agree = latOk && maskOk && TextUtil.sim(lat, maskT) >= 0.75
        // Ник «日本語Eurus»: латинский распознаватель читает только «Eurus» и выглядит уверенным, а иероглифов не видит.
        // Если слева или справа от найденного латинского текста остаётся нечитанное место шириной с символ, в нике есть ещё буквы:
        // быстрый латинский путь не годится, подключаем китайский/японский/корейский распознаватели.
        val span = if (nickLine) inkSpan(strip) else null
        val lb = latBox
        val partialLat = span != null && lb != null && latOk && run {
            val bl = lb.left / 2f; val br = lb.right / 2f      // картинка для ML Kit увеличена вдвое
            val unit = span[2].toFloat()                        // высота букв примерно равна ширине одного иероглифа
            (bl - span[0]) > unit * 0.9f || (span[1] - br) > unit * 0.9f
        }
        var trEarly: Pair<String, Int>? = null
        var trDone = false
        if (!nickLine && tessReady()) {
            trEarly = try { tess(strip, retry || full, false) } catch (_: Throwable) { null }
            trDone = true
        }
        val te = trEarly
        val tPad0 = el()
        val pd = padF?.let { try { it.get(700L, TimeUnit.MILLISECONDS) } catch (_: Exception) { null } }
        val padWait = el() - tPad0
        // Букв на полоске заметно больше, чем прочитано («KIS｜蒸❤律师» читался как «KIS»): дочитываем хвост китайской моделью Paddle
        val tailSpan = span ?: inkSpan(strip)
        if (tailSpan != null && paddleZh.ready()) {
            val seenLen = maxOf(TextUtil.core(lat).length, TextUtil.core(pd?.first ?: "").length)
            if (seenLen >= 2 && (tailSpan[1] - tailSpan[0]) > tailSpan[2] * (seenLen * 1.2f + 3f)) {
                val z = try { paddleZh.read(strip, nickLine) } catch (_: Throwable) { null }
                if (z != null && z.second >= 60 && cjkLen(z.first) >= 2) {
                    big.recycle()
                    val tc = listOf(z.first, pd?.first ?: "", lat).filter { it.isNotBlank() && TextUtil.plausible(it) }
                    return Result(finish(tc, nickLine, 5), tc, sure = true, fast = false,
                        dbg = "lat=[$lat] mask=[$maskT] pad=[${pd?.first}]/${pd?.second} tail zhp=[${z.first}]/${z.second} ⏱${el()}ms")
                }
            }
        }
        val padScript = pd != null && pd.second >= 80 && TextUtil.hasCyrArab(pd.first) && TextUtil.plausible(pd.first)
        // Paddle уверенно (от 90) прочитал кириллицу/арабский: дальше распознаватели не нужны («Костян» читался 3,5 с вместо ~1 с)
        if (padScript && pd != null && pd.second >= 90 && nickLine && !full) {
            big.recycle()
            val pc = ArrayList<String>(); pc.add(pd.first)
            for (x in listOf(lat, maskT)) if (x.isNotBlank() && TextUtil.isCleanLatin(x) && TextUtil.plausible(x)) pc.add(x)
            return Result(finish(pc, true, 5), listOf(lat, maskT, pd.first).filter { it.isNotBlank() }, sure = true, fast = true,
                dbg = "lat=[$lat] mask=[$maskT] pad=[${pd.first}]/${pd.second} pad-fast padwait${padWait}ms ⏱${el()}ms")
        }
        val shortAgree = !nickLine && te != null && te.second >= 90 && TextUtil.core(te.first).length >= 2 && TextUtil.sim(lat, te.first) >= 0.9
        val latSure = latOk && ((TextUtil.core(lat).length >= 3 && (maskFirst.isBlank() || agree)) || shortAgree) && !partialLat && !padScript
        // два независимых распознавателя (ML Kit и Paddle) совпали на латинице: остальные не нужны
        val twoAgree = nickLine && latOk && !partialLat && !padScript && TextUtil.core(lat).length >= 3 &&
            pd != null && pd.second >= 85 && TextUtil.sim(lat, pd.first) >= 0.9
        // Подозрение «латиница прочитала не всё», а кириллицы/арабского нет: достаточно быстрых ML Kit (иероглифы), Tesseract и Paddle не нужны
        val partialOnly = partialLat && !padScript

        // Строку клана Tesseract читает всегда: латинский распознаватель любит выдавать кириллицу за латиницу
        // («PyccKne» вместо «Русские»). Если чисто кириллический результат Tesseract похож на латинский по скелету букв,
        // латиница была ошибкой: кириллический вариант идёт первым, латинский вторым (по обоим ищем клан).
        val cyrWins = latSure && te != null && te.second >= 55 && TextUtil.pureCyr(te.first) && TextUtil.sim(lat, te.first) >= 0.6
        // Латинский ник: чтение Paddle идёт вторым вариантом («AncientNatsu»: ML Kit ошибается в букве, Paddle нет)
        val padLat: String? = if (nickLine && pd != null && pd.second >= 80 && TextUtil.isCleanLatin(pd.first) && TextUtil.plausible(pd.first) &&
            TextUtil.skeleton(pd.first) != TextUtil.skeleton(lat)) pd.first else null
        val dbgHead = "lat=[$lat] mask=[$maskT]" + (if (partialLat) " partial" else "") + (if (pd != null) " pad=[${pd.first}]/${pd.second}" else "") + (if (padF != null) " padwait${padWait}ms" else "") + (if (te != null) " tess=[${te.first}]/${te.second}" else "")

        if ((latSure || twoAgree) && !full) {
            big.recycle()
            val fastC = ArrayList<String>()
            // Строка клана: уверенное чтение Tesseract/Paddle с кириллицей или арабским берём всегда, даже если латинское чтение на него
            // не похоже (латиница выдаёт кириллицу за «похожие» латинские буквы). Чисто кириллическое идёт первым, смешанное после латиницы.
            val teCyr = !nickLine && te != null && te.second >= 60 && TextUtil.hasCyrArab(te.first)
            val teLatSure = !nickLine && te != null && te.second >= 85 && TextUtil.isCleanLatin(te.first) && TextUtil.plausible(te.first)
            if (teLatSure && te != null) fastC.add(te.first)   // «team royal» (Tesseract 97) вместо «Geam royal» (ML Kit)
            if (cyrWins && te != null) fastC.add(te.first)
            else if (teCyr && te != null && TextUtil.pureCyr(te.first)) fastC.add(te.first)
            for (x in listOf(lat, maskT)) if (x.isNotBlank() && TextUtil.isCleanLatin(x) && TextUtil.plausible(x)) fastC.add(x)
            if (teCyr && te != null) fastC.add(te.first)
            if (padLat != null) fastC.add(if ((pd?.second ?: 0) >= 85) 0 else minOf(1, fastC.size), padLat)
            return Result(finish(fastC, nickLine, 5), listOf(lat, maskT).filter { it.isNotBlank() } + listOfNotNull(te?.first),
                sure = true, fast = true, dbg = dbgHead + " ⏱${el()}ms")
        }

        // латиница не уверенная: подключаем остальные распознаватели (параллельно)
        val tasks: Map<String, Task<Text>> = linkedMapOf(
            "zh" to zh.process(img), "ja" to ja.process(img), "ko" to ko.process(img), "dv" to dv.process(img)
        )
        val vars: List<Bitmap> = if (retry) gray(strip) else emptyList()
        val extraTasks = ArrayList<Task<Text>>()
        if (retry) for (i in 0..1) extraTasks.add(latin.process(InputImage.fromBitmap(vars[i], 0)))
        val txt = tasks.mapValues { (_, t) -> await(t) }
        val extra = extraTasks.map { await(it) }
        big.recycle(); for (v in vars) v.recycle()

        val zhT = txt["zh"].orEmpty(); val jaT = txt["ja"].orEmpty()
        val koT = txt["ko"].orEmpty(); val dvT = txt["dv"].orEmpty()

        // Tesseract нужен, только если латиница не справилась (кириллица и арабский ML Kit не читает)
        val tr: Pair<String, Int>? = if (trDone) trEarly else if ((!latSure && !partialOnly) || full) { try { tess(strip, retry || full, nickLine) } catch (_: Throwable) { null } } else null
        val tessSure = tr != null && tr.second >= 60 && TextUtil.hasCyrArab(tr.first)

        val ordered = ArrayList<String>()
        // 1) Tesseract уверенно увидел кириллицу/арабский
        if (tessSure && tr != null) ordered.add(tr.first)
        else if (cyrWins && te != null) ordered.add(te.first)
        // 2) чистая латиница идёт раньше азиатских алфавитов (их распознаватели на латинице любят выдавать мусор)
        if (latOk) ordered.add(lat)
        if (maskOk) ordered.add(maskT)
        // чтение Paddle (латиница тоже): надёжнее запасных распознавателей, но после чистого результата ML Kit
        if (tr != null && tr.second >= 60 && TextUtil.isCleanLatin(tr.first) && TextUtil.plausible(tr.first)) { if (!nickLine && tr.second >= 85) ordered.add(0, tr.first) else ordered.add(tr.first) }
        for (x in extra) if (TextUtil.isCleanLatin(x) && TextUtil.plausible(x)) ordered.add(x)
        // 3) азиатские алфавиты (заметная доля букв, без смеси разных алфавитов)
        // японский (есть кана) надёжнее корейского: корейский распознаватель на японском тексте выдаёт хангыль вперемешку с латиницей («b-FO에03습5»)
        val jaKana = TextUtil.hasKana(jaT) && !TextUtil.mixedScripts(jaT)
        val zhHan = TextUtil.hasHan(zhT) && !TextUtil.hasKana(zhT) && !TextUtil.mixedScripts(zhT)
        val koClean = TextUtil.hasHangul(koT) && !TextUtil.mixedScripts(koT) &&
            (!(jaKana || zhHan) || TextUtil.onlyScript(koT, Character.UnicodeScript.HANGUL))
        if (jaKana) ordered.add(jaT)
        if (koClean) ordered.add(koT)
        if (zhHan) ordered.add(zhT)
        // латиница прочитала только часть ника: полное чтение (иероглифы + латиница) важнее обрезка, ставим его первым
        val cjkReal = (jaKana && cjkLen(jaT) >= 2) || (zhHan && cjkLen(zhT) >= 2) || (koClean && cjkLen(koT) >= 2)
        if (partialLat) ordered.addAll(0, listOfNotNull(if (jaKana && cjkLen(jaT) >= 2) jaT else null, if (zhHan && cjkLen(zhT) >= 2) zhT else null, if (koClean && cjkLen(koT) >= 2) koT else null))
        // японский ник: «。イワンー» -> «イワン» (знаки по краям читаются как мусор), очищенный вариант идёт первым
        if (jaKana) { val jt = jaT.trim('。', '、', 'ー', '・', '.', ' ', '·'); if (jt != jaT && cjkLen(jt) >= 2) ordered.add(0, jt) }
        if (TextUtil.hasDeva(dvT) && !TextUtil.mixedScripts(dvT)) ordered.add(dvT)
        // 4) нечистая латиница и всё остальное от Tesseract
        if (!latOk) ordered.add(lat)
        if (!maskOk) ordered.add(maskT)
        if (tr != null) ordered.add(tr.first)

        // Тайский, иврит, греческий: отдельный проход Tesseract, только если ни один распознаватель не дал чистого результата
        var xt = ""
        var xt2 = ""
        var xt3 = ""
        var xt4 = ""
        var extraSure = false
        val anyClean = latOk || maskOk || tessSure || jaKana || koClean || zhHan ||
            (TextUtil.hasDeva(dvT) && !TextUtil.mixedScripts(dvT)) ||
            (tr != null && tr.second >= 60 && TextUtil.isCleanLatin(tr.first) && TextUtil.plausible(tr.first))
        // Дополнительные проходы (тайский, греческий, тамильский, телугу, арабский, корейский через Paddle; иврит и бенгальский через Tesseract).
        // Чтобы не тормозить поиск: на повторных кадрах их пропускаем (экран статичен, результат тот же), когда ML Kit уже прочитал иероглифы,
        // они не нужны, а сами модели идут параллельно, а не друг за другом.
        val cjkText = TextUtil.hasHan(zhT) || TextUtil.hasKana(jaT) || TextUtil.hasHangul(koT)
        val extrasOn = !retry && !cjkText
        // Индийские письмена ML Kit читает как деванагари и часто выдаёт за него мусор, поэтому проход включается и тогда, когда «деванагари» что-то прочитал
        val indicNeeded = extrasOn && (!anyClean || TextUtil.hasDeva(dvT))
        val arHint = tr != null && TextUtil.arabicLetters(tr.first) >= 2
        val weakClan = !nickLine && (pd == null || pd.second < 80)   // клан прочитан неуверенно: возможно, арабский или китайский
        val arabicNeeded = extrasOn && (arHint || !anyClean || weakClan)
        val koreanNeeded = !retry && (koClean || (!anyClean && !cjkText))
        // Ни один распознаватель ничего не прочитал (короткие ники из каны ML Kit часто пропускает): китайская модель Paddle читает и японский
        val chineseNeeded = !retry && ((!anyClean && !cjkText) || weakClan)
        class XR(val kind: Int, val text: String, val conf: Int)   // kind: 1 тайский/греческий/тамильский/телугу, 2 арабский, 3 корейский, 4 китайский/японский
        fun job(kind: Int, m: PaddleRec) = java.util.concurrent.Callable<XR?> {
            try { m.read(strip, nickLine)?.let { XR(kind, it.first, it.second) } } catch (_: Throwable) { null }
        }
        val jobs = ArrayList<java.util.concurrent.Callable<XR?>>()
        if (indicNeeded) {
            if (!anyClean) { if (paddleTh.ready()) jobs.add(job(1, paddleTh)); if (paddleEl.ready()) jobs.add(job(1, paddleEl)) }
            if (paddleTa.ready()) jobs.add(job(1, paddleTa))
            if (paddleTe.ready()) jobs.add(job(1, paddleTe))
        }
        if (arabicNeeded && paddleAr.ready()) jobs.add(job(2, paddleAr))
        if (koreanNeeded && paddleKo.ready()) jobs.add(job(3, paddleKo))
        if (chineseNeeded && paddleZh.ready()) jobs.add(job(4, paddleZh))
        if (el() > 3_500L) jobs.clear()   // уже долго: ищем с тем, что прочитано
        val tX0 = el()
        val xr: List<XR> = if (jobs.isEmpty()) emptyList()
            else try { extraPool.invokeAll(jobs, 3, TimeUnit.SECONDS).mapNotNull { f -> try { f.get() } catch (_: Throwable) { null } } } catch (_: Throwable) { emptyList() }
        val tX1 = el()

        if (indicNeeded) {
            var bx = xr.filter { it.kind == 1 && it.conf >= 50 && (TextUtil.hasThaiHebGreek(it.text) ||
                    (TextUtil.hasTamTel(it.text) && it.conf >= 65 && !TextUtil.hasLatinLetters(it.text))) }
                .maxByOrNull { it.conf }?.let { it.text to it.conf }
            if ((bx == null || bx.second < 70) && tessExtraReady()) {
                val tx = try { tessOnly(strip, retry || full, true) } catch (_: Throwable) { null }
                if (tx != null && tx.second >= 50 && TextUtil.hasThaiHebGreek(tx.first) && (bx == null || tx.second > bx.second)) bx = tx
            }
            if (bx != null && bx.second < 70 && (TextUtil.core(lat).length >= 4 || TextUtil.core(maskT).length >= 4)) bx = null   // «היו (62)» вместо «(C2)BLACK»
            if (bx != null) { xt = bx.first; ordered.add(0, bx.first); extraSure = bx.second >= 70 }
        }
        // Арабский: Tesseract читает его слабо на стилизованном шрифте, модель Paddle даёт второе чтение; в поиск идут оба
        xr.firstOrNull { it.kind == 2 && it.conf >= 40 && TextUtil.arabicLetters(it.text) >= 2 }?.let { pa ->
            if (pa.conf >= (tr?.second ?: 0)) ordered.add(0, pa.text) else ordered.add(pa.text)
            if (pa.conf >= 75) extraSure = true
            xt2 = pa.text
        }
        // Корейский: модель Paddle как второе чтение к ML Kit
        xr.firstOrNull { it.kind == 3 && it.conf >= 55 && TextUtil.hasHangul(it.text) }?.let { pk ->
            if (koClean && pk.conf < 85) ordered.add(pk.text) else ordered.add(0, pk.text)
            if (pk.conf >= 85 && pk.text.length >= 4) ordered.add(1, pk.text.dropLast(1))   // лишний слог в конце («해율이따깔이스» -> «해율이따깔이»)
            if (pk.conf >= 80) extraSure = true
            xt3 = pk.text
        }
        // Китайский/японский: идёт последним и ставится первым, раз остальные ничего внятного не прочитали
        xr.firstOrNull { it.kind == 4 && it.conf >= 55 && (TextUtil.hasHan(it.text) || TextUtil.hasKana(it.text)) }?.let { pz ->
            ordered.add(0, pz.text)
            if (pz.conf >= 80) extraSure = true
            xt4 = pz.text
        }

        if (nickLine && ordered.size > 1 && TextUtil.isCleanLatin(ordered[0])) {
            val firstLen = TextUtil.core(ordered[0]).length
            val better = ordered.drop(1).firstOrNull { x -> TextUtil.isCleanLatin(x) && TextUtil.plausible(x) && TextUtil.core(x).length >= firstLen + 3 && TextUtil.sim(ordered[0], x) < 0.6 }
            if (better != null) { ordered.remove(better); ordered.add(0, better) }
        }
        if (padLat != null) ordered.add(if ((pd?.second ?: 0) >= 85) 0 else minOf(1, ordered.size), padLat)
        val seen = HashSet<String>()
        val unique = ordered.filter { it.isNotBlank() && TextUtil.core(it).isNotEmpty() && seen.add(TextUtil.skeleton(it)) }
        // непохожее на ник (сплошные знаки) уходит в конец списка
        val cands = finish(unique.filter { TextUtil.plausible(it) } + unique.filter { !TextUtil.plausible(it) }, nickLine, 6)
        val raw = listOf(lat, maskT, zhT, jaT, koT, dvT, tr?.first.orEmpty(), xt, xt2, xt3, xt4).filter { it.isNotBlank() }
        val dbg = dbgHead + " zh=[$zhT] ja=[$jaT] ko=[$koT] dv=[$dvT]" + (if (tr != null && te == null) " tess=[${tr.first}]/${tr.second}" else "") +
            (if (xt.isNotEmpty()) " thhebel=[$xt]" else "") + (if (xt2.isNotEmpty()) " arab=[$xt2]" else "") + (if (xt3.isNotEmpty()) " kor=[$xt3]" else "") + (if (xt4.isNotEmpty()) " zhp=[$xt4]" else "") +
            // всё, что вернули дополнительные модели (вид:уверенность:текст), и время этапов: ML Kit, до моделей, модели, всего
            (if (xr.isNotEmpty()) " x=[" + xr.joinToString(",") { "${it.kind}:${it.conf}:${it.text}" } + "]" else "") +
            " ⏱ml$tMl pre$tX0 x${tX1 - tX0} all${el()}ms"
        return Result(cands, raw, tessSure || latSure || extraSure || (partialLat && cjkReal) ||
            // тревога partial оказалась ложной (иероглифов нет, латиница чистая): ник уверенный, второй кадр не нужен
            (partialOnly && !cjkReal && latOk && TextUtil.core(lat).length >= 3 && (maskFirst.isBlank() || agree)), dbg = dbg)
    }

    /** Убирает повторы; для ника добавляет варианты без мусора по краям (значок, рамка) после основных. */
    private fun finish(list: List<String>, nickLine: Boolean, max: Int): List<String> {
        val seen = HashSet<String>(); val out = ArrayList<String>()
        fun add(x: String) { if (x.isNotBlank() && TextUtil.core(x).isNotEmpty() && seen.add(TextUtil.skeleton(x))) out.add(x) }
        for (x in list) add(x)
        if (nickLine) for (x in list.take(2)) for (v in TextUtil.junkVariants(x)) add(v)
        return out.take(max)
    }

    /** Заранее загружает модели (латиница ML Kit, Paddle, Tesseract), чтобы первый поиск не тратил время на их запуск. */
    fun warm() {
        val b = Bitmap.createBitmap(160, 48, Bitmap.Config.ARGB_8888)
        try {
            b.eraseColor(Color.WHITE)
            try { Tasks.await(latin.process(InputImage.fromBitmap(b, 0)), 10, TimeUnit.SECONDS) } catch (_: Throwable) {}
            if (paddle.ready()) try { paddle.read(b, true) } catch (_: Throwable) {}
            if (tessDataReady()) try { tessOnly(b, false) } catch (_: Throwable) {}
        } finally { b.recycle() }
    }

    /** Прогрев корейской и арабской моделей Paddle (первое чтение редким алфавитом тратило ~3 с на загрузку модели). Китайская тяжёлая, её не греем. */
    fun warmMore() {
        val b = Bitmap.createBitmap(160, 48, Bitmap.Config.ARGB_8888)
        try {
            b.eraseColor(Color.WHITE)
            for (m in listOf(paddleKo, paddleAr)) if (m.ready()) try { m.read(b, true) } catch (_: Throwable) {}
        } finally { b.recycle() }
    }

    fun close() {
        try { latin.close() } catch (_: Throwable) {}
        for (r in listOf(zh, ja, ko, dv)) try { r.close() } catch (_: Throwable) {}
        try { paddle.close() } catch (_: Throwable) {}
        try { paddleTh.close() } catch (_: Throwable) {}
        try { paddleEl.close() } catch (_: Throwable) {}
        try { paddleAr.close() } catch (_: Throwable) {}
        try { paddleKo.close() } catch (_: Throwable) {}
        try { extraPool.shutdownNow() } catch (_: Throwable) {}
        try { paddleTa.close() } catch (_: Throwable) {}
        try { paddleTe.close() } catch (_: Throwable) {}
        try { paddleZh.close() } catch (_: Throwable) {}
        synchronized(this) {
            try { api?.recycle() } catch (_: Throwable) {}; api = null
            try { apiX?.recycle() } catch (_: Throwable) {}; apiX = null
        }
    }
}
