package app.eurus.cr

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Загрузка моделей распознавания текста (Paddle и Tesseract) по кнопке в главном меню, с прогрессом.
 * Папки и имена файлов должны совпадать с Ocr.kt (paddle, paddle_thai, ... и tessdata); папка dir = filesDir/tess.
 */
object Models {
    class Item(val group: String, val file: File, val urls: List<String>, val min: Long, val est: Long, val core: Boolean) {
        fun ready(): Boolean = file.length() > min
    }

    @Volatile var running = false
        private set
    @Volatile var totalBytes = 0L
        private set
    @Volatile var doneBytes = 0L
        private set
    @Volatile var current = ""
        private set
    @Volatile var failed = 0
        private set
    @Volatile var stopped = false
        private set
    @Volatile private var cancel = false

    private const val HF = "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/"
    private const val TESS = "https://github.com/tesseract-ocr/tessdata_fast/raw/main/"

    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    fun mb(b: Long): String = String.format(Locale.US, "%.1f", b / 1_048_576.0)

    fun items(dir: File): List<Item> {
        class P(val folder: String, val lang: String, val alt: String?, val label: String, val est: Long, val core: Boolean)
        val ps = listOf(
            P("paddle", "eslav", null, Lang.t("mg_cyr"), 8_000_000L, true),
            P("paddle_thai", "thai", null, Lang.t("mg_thai"), 8_000_000L, false),
            P("paddle_greek", "greek", null, Lang.t("mg_greek"), 8_000_000L, false),
            P("paddle_arabic", "arabic", "ar", Lang.t("mg_arabic"), 8_000_000L, false),
            P("paddle_korean", "korean", null, Lang.t("mg_korean"), 13_000_000L, false),
            P("paddle_tamil", "tamil", null, Lang.t("mg_tamil"), 8_000_000L, false),
            P("paddle_telugu", "telugu", null, Lang.t("mg_telugu"), 8_000_000L, false),
            P("paddle_chinese", "chinese", "ch", Lang.t("mg_zh"), 81_000_000L, false)
        )
        val out = ArrayList<Item>()
        for (p in ps) {
            val bases = (listOf(p.lang) + listOfNotNull(p.alt)).map { HF + it + "/" }
            out.add(Item(p.label, File(dir, p.folder + "/dict.txt"), bases.map { it + "dict.txt" }, 100L, 100_000L, p.core))
            out.add(Item(p.label, File(dir, p.folder + "/rec.onnx"), bases.map { it + "rec.onnx" }, 1_000_000L, p.est, p.core))
        }
        for ((lang, min) in listOf("rus" to 100_000L, "ara" to 100_000L, "eng" to 100_000L, "heb" to 30_000L, "ben" to 30_000L))
            out.add(Item(Lang.t("mg_tess"), File(dir, "tessdata/$lang.traineddata"), listOf(TESS + lang + ".traineddata"), min, 2_000_000L, false))
        return out
    }

    /** Основная модель (кириллица): без неё приложение не запускается. */
    fun coreReady(dir: File): Boolean = items(dir).filter { it.core }.all { it.ready() }
    fun allReady(dir: File): Boolean = items(dir).all { it.ready() }

    fun stop() { cancel = true }

    @Synchronized fun start(dir: File) {
        if (running) return
        running = true; cancel = false; stopped = false; failed = 0; doneBytes = 0L; totalBytes = 0L; current = ""
        Thread {
            try {
                val todo = items(dir).filter { !it.ready() }
                // размеры файлов узнаём заранее, чтобы прогресс шёл по байтам, а не по числу файлов
                var total = 0L
                for (item in todo) { if (cancel) break; total += size(item); totalBytes = total }
                for (item in todo) {
                    if (cancel) break
                    current = item.group
                    if (!download(item) && !cancel) failed++
                }
            } catch (_: Throwable) {
            } finally {
                stopped = cancel
                running = false
                current = ""
            }
        }.apply { isDaemon = true }.start()
    }

    private fun size(item: Item): Long {
        for (u in item.urls) {
            if (cancel) break
            try {
                http.newCall(Request.Builder().url(u).head().build()).execute().use { r ->
                    val n = r.header("Content-Length")?.toLongOrNull() ?: -1L
                    if (r.isSuccessful && n > 0) return n
                }
            } catch (_: Exception) {}
        }
        return item.est
    }

    private fun download(item: Item): Boolean {
        item.file.parentFile?.mkdirs()
        for (u in item.urls) {
            if (cancel) return false
            val part = File(item.file.path + ".part")
            try {
                http.newCall(Request.Builder().url(u).build()).execute().use { r ->
                    if (!r.isSuccessful) return@use
                    var got = 0L
                    r.body!!.byteStream().use { inp ->
                        part.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (!cancel) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                got += n
                                doneBytes += n
                            }
                        }
                    }
                    if (!cancel && part.length() > item.min) part.renameTo(item.file) else { part.delete(); doneBytes -= got }
                }
            } catch (_: Exception) {
                try { part.delete() } catch (_: Throwable) {}
            }
            if (item.ready()) return true
        }
        return item.ready()
    }
}
