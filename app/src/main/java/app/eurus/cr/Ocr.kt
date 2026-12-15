package app.eurus.cr

import android.graphics.Bitmap
import android.graphics.Canvas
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
    private val paddleTa = PaddleRec(File(dir, "paddle_tamil"), "tamil")
    private val paddleTe = PaddleRec(File(dir, "paddle_telugu"), "telugu")
    private fun tessDataReady(): Boolean = tessLangs.all { dataFile(it).length() > 100_000 }
    private fun tessExtraReady(): Boolean = (tessExtraLangs + "eng").all { dataFile(it).length() > minSize(it) }

    /** Готов хотя бы один распознаватель кириллицы: Paddle (основной) или Tesseract (запасной, нужен для арабского). */
    fun tessReady(): Boolean = paddle.ready() || tessDataReady()

    /** Скачивает модели и словари: Tesseract (кириллица, арабский, иврит) и Paddle (кириллица, тайский, греческий, арабский, корейский, тамильский, телугу); около 75 МБ, один раз. Вызывать не из главного потока. */
    fun ensureTessData() {
        try { paddle.ensureFiles() } catch (_: Throwable) {}
        try { paddleTh.ensureFiles() } catch (_: Throwable) {}
        try { paddleEl.ensureFiles() } catch (_: Throwable) {}
        try { paddleAr.ensureFiles() } catch (_: Throwable) {}
        try { paddleKo.ensureFiles() } catch (_: Throwable) {}
        try { paddleTa.ensureFiles() } catch (_: Throwable) {}
        try { paddleTe.ensureFiles() } catch (_: Throwable) {}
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
    fun read(strip: Bitmap, retry: Boolean = false, nickLine: Boolean = true, full: Boolean = false): Result {
        val big = Bitmap.createScaledBitmap(strip, strip.width * 2, strip.height * 2, true)
        val img = InputImage.fromBitmap(big, 0)
        fun await(t: Task<Text>): String =
            try { clean(Tasks.await(t, 5, TimeUnit.SECONDS).text) } catch (_: Exception) { "" }

        val latTask = latin.process(img)
        val maskBmp = colorMask(strip, nickLine)
        val maskTask = latin.process(InputImage.fromBitmap(maskBmp, 0))
        val lat = await(latTask)
        val maskFirst = await(maskTask)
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
        val latSure = latOk && TextUtil.core(lat).length >= 3 && (maskFirst.isBlank() || agree)

        // Строку клана Tesseract читает всегда: латинский распознаватель любит выдавать кириллицу за латиницу
        // («PyccKne» вместо «Русские»). Если чисто кириллический результат Tesseract похож на латинский по скелету букв,
        // латиница была ошибкой: кириллический вариант идёт первым, латинский вторым (по обоим ищем клан).
        var trEarly: Pair<String, Int>? = null
        var trDone = false
        if (!nickLine && tessReady()) {
            trEarly = try { tess(strip, retry || full, false) } catch (_: Throwable) { null }
            trDone = true
        }
        val te = trEarly
        val cyrWins = latSure && te != null && te.second >= 55 && TextUtil.pureCyr(te.first) && TextUtil.sim(lat, te.first) >= 0.6
        val dbgHead = "lat=[$lat] mask=[$maskT]" + (if (te != null) " tess=[${te.first}]/${te.second}" else "")

        if (latSure && !full) {
            big.recycle()
            val fastC = ArrayList<String>()
            // Строка клана: уверенное чтение Tesseract/Paddle с кириллицей или арабским берём всегда, даже если латинское чтение на него
            // не похоже (латиница выдаёт кириллицу за «похожие» латинские буквы). Чисто кириллическое идёт первым, смешанное после латиницы.
            val teCyr = !nickLine && te != null && te.second >= 60 && TextUtil.hasCyrArab(te.first)
            if (cyrWins && te != null) fastC.add(te.first)
            else if (teCyr && te != null && TextUtil.pureCyr(te.first)) fastC.add(te.first)
            for (x in listOf(lat, maskT)) if (x.isNotBlank() && TextUtil.isCleanLatin(x) && TextUtil.plausible(x)) fastC.add(x)
            if (teCyr && te != null) fastC.add(te.first)
            return Result(finish(fastC, nickLine, 5), listOf(lat, maskT).filter { it.isNotBlank() } + listOfNotNull(te?.first),
                sure = true, fast = true, dbg = dbgHead)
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
        val tr: Pair<String, Int>? = if (trDone) trEarly else if (!latSure || full) { try { tess(strip, retry || full, nickLine) } catch (_: Throwable) { null } } else null
        val tessSure = tr != null && tr.second >= 60 && TextUtil.hasCyrArab(tr.first)

        val ordered = ArrayList<String>()
        // 1) Tesseract уверенно увидел кириллицу/арабский
        if (tessSure && tr != null) ordered.add(tr.first)
        else if (cyrWins && te != null) ordered.add(te.first)
        // 2) чистая латиница идёт раньше азиатских алфавитов (их распознаватели на латинице любят выдавать мусор)
        if (latOk) ordered.add(lat)
        if (maskOk) ordered.add(maskT)
        // чтение Paddle (латиница тоже): надёжнее запасных распознавателей, но после чистого результата ML Kit
        if (tr != null && tr.second >= 60 && TextUtil.isCleanLatin(tr.first) && TextUtil.plausible(tr.first)) ordered.add(tr.first)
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
        if (TextUtil.hasDeva(dvT) && !TextUtil.mixedScripts(dvT)) ordered.add(dvT)
        // 4) нечистая латиница и всё остальное от Tesseract
        if (!latOk) ordered.add(lat)
        if (!maskOk) ordered.add(maskT)
        if (tr != null) ordered.add(tr.first)

        // Тайский, иврит, греческий: отдельный проход Tesseract, только если ни один распознаватель не дал чистого результата
        var xt = ""
        var xt2 = ""
        var xt3 = ""
        var extraSure = false
        val anyClean = latOk || maskOk || tessSure || jaKana || koClean || zhHan ||
            (TextUtil.hasDeva(dvT) && !TextUtil.mixedScripts(dvT)) ||
            (tr != null && tr.second >= 60 && TextUtil.isCleanLatin(tr.first) && TextUtil.plausible(tr.first))
        // Тайский, греческий, тамильский, телугу, иврит, бенгальский. Индийские письмена ML Kit читает как деванагари и часто выдаёт
        // за него мусор, поэтому проход включается и тогда, когда «деванагари» что-то прочитал.
        val indicNeeded = !anyClean || TextUtil.hasDeva(dvT)
        if (indicNeeded && (paddleTh.ready() || paddleEl.ready() || paddleTa.ready() || paddleTe.ready() || tessExtraReady())) {
            val xs = ArrayList<Pair<String, Int>>()
            if (!anyClean) {
                try { paddleTh.read(strip, nickLine)?.let { xs.add(it) } } catch (_: Throwable) {}
                try { paddleEl.read(strip, nickLine)?.let { xs.add(it) } } catch (_: Throwable) {}
            }
            try { paddleTa.read(strip, nickLine)?.let { xs.add(it) } } catch (_: Throwable) {}
            try { paddleTe.read(strip, nickLine)?.let { xs.add(it) } } catch (_: Throwable) {}
            var bx = xs.filter { it.second >= 50 && (TextUtil.hasThaiHebGreek(it.first) || TextUtil.hasTamTel(it.first)) }.maxByOrNull { it.second }
            if ((bx == null || bx.second < 70) && tessExtraReady()) {
                val tx = try { tessOnly(strip, retry || full, true) } catch (_: Throwable) { null }
                if (tx != null && tx.second >= 50 && TextUtil.hasThaiHebGreek(tx.first) && (bx == null || tx.second > bx.second)) bx = tx
            }
            if (bx != null) { xt = bx.first; ordered.add(0, bx.first); extraSure = bx.second >= 70 }
        }

        // Арабский: Tesseract читает его слабо на стилизованном шрифте, модель Paddle даёт второе чтение; в поиск идут оба
        val arHint = tr != null && TextUtil.hasArabic(tr.first)
        if (arHint || !anyClean) {
            val pa = try { paddleAr.read(strip, nickLine) } catch (_: Throwable) { null }
            if (pa != null && pa.second >= 50 && TextUtil.hasArabic(pa.first)) {
                if (pa.second >= (tr?.second ?: 0)) ordered.add(0, pa.first) else ordered.add(pa.first)
                if (pa.second >= 75) extraSure = true
                xt2 = pa.first
            }
        }

        // Корейский: модель Paddle как второе чтение к ML Kit (если тот что-то прочитал или ничего чистого не вышло)
        if (koClean || !anyClean) {
            val pk = try { paddleKo.read(strip, nickLine) } catch (_: Throwable) { null }
            if (pk != null && pk.second >= 55 && TextUtil.hasHangul(pk.first)) {
                if (koClean) ordered.add(pk.first) else ordered.add(0, pk.first)
                if (pk.second >= 80) extraSure = true
                xt3 = pk.first
            }
        }

        val seen = HashSet<String>()
        val unique = ordered.filter { it.isNotBlank() && TextUtil.core(it).isNotEmpty() && seen.add(TextUtil.skeleton(it)) }
        // непохожее на ник (сплошные знаки) уходит в конец списка
        val cands = finish(unique.filter { TextUtil.plausible(it) } + unique.filter { !TextUtil.plausible(it) }, nickLine, 6)
        val raw = listOf(lat, maskT, zhT, jaT, koT, dvT, tr?.first.orEmpty(), xt, xt2, xt3).filter { it.isNotBlank() }
        val dbg = dbgHead + " zh=[$zhT] ja=[$jaT] ko=[$koT] dv=[$dvT]" + (if (tr != null && te == null) " tess=[${tr.first}]/${tr.second}" else "") +
            (if (xt.isNotEmpty()) " thhebel=[$xt]" else "") + (if (xt2.isNotEmpty()) " arab=[$xt2]" else "") + (if (xt3.isNotEmpty()) " kor=[$xt3]" else "")
        return Result(cands, raw, tessSure || latSure || extraSure, dbg = dbg)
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

    fun close() {
        try { latin.close() } catch (_: Throwable) {}
        for (r in listOf(zh, ja, ko, dv)) try { r.close() } catch (_: Throwable) {}
        try { paddle.close() } catch (_: Throwable) {}
        try { paddleTh.close() } catch (_: Throwable) {}
        try { paddleEl.close() } catch (_: Throwable) {}
        try { paddleAr.close() } catch (_: Throwable) {}
        try { paddleKo.close() } catch (_: Throwable) {}
        try { paddleTa.close() } catch (_: Throwable) {}
        try { paddleTe.close() } catch (_: Throwable) {}
        synchronized(this) {
            try { api?.recycle() } catch (_: Throwable) {}; api = null
            try { apiX?.recycle() } catch (_: Throwable) {}; apiX = null
        }
    }
}
