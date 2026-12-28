package app.eurus.cr

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL

/**
 * Анонимная статистика использования: случайный номер установки, число поисков и найденных колод,
 * причины неудач и разбивка по алфавиту ника (только номер алфавита, самих ников не отправляется).
 * Счётчики копятся на телефоне и уходят пачками (по 10 поисков или раз в пару часов), чтобы не расходовать
 * дневной лимит записей Cloudflare. Ошибки сети молча игнорируются, неотправленное остаётся до следующего раза.
 */
object Stats {
    // алфавит ника
    const val LAT = 0; const val CYR = 1; const val ARA = 2; const val ASI = 3; const val OTH = 4
    // причины неудач
    const val R_CF = 0      // игрок не найден: сайт поиска просил проверку
    const val R_NF = 1      // ник прочитан, игрок не найден
    const val R_CH = 2      // нашлись только варианты на выбор
    const val R_NN = 3      // ник не прочитан
    const val R_NR = 4      // нет кадра экрана
    const val R_CT = 5      // сайт просил проверку, и она не прошла за 20 секунд

    private const val CHUNK = 10                       // столько же принимает воркер за один запрос
    private const val EVERY_MS = 2L * 3600_000L        // не реже, чем раз в 2 часа (при наличии новых данных)
    private const val N = 2 + 6 + 10 + 36              // s, f, 6 причин, 5 алфавитов x 2, 4 режима x (поиски, найдено, выбрано из списка, 6 причин)
    private val MODE_KEYS = listOf("trophies", "league", "challenge", "tournament")
    private val lock = Any()
    @Volatile private var sending = false
    @Volatile private var lastTry = 0L              // не чаще раза в 2 минуты пытаемся отправить, если сеть плохая

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("eurus_stats", Context.MODE_PRIVATE)
    private fun key(i: Int) = "p$i"

    /** Номер алфавита по большинству букв ника. */
    fun scriptOf(s: String): Int {
        var lat = 0; var cyr = 0; var ara = 0; var asi = 0
        for (ch in s) {
            val c = ch.code
            when {
                c in 0x41..0x5A || c in 0x61..0x7A || c in 0xC0..0x24F -> lat++
                c in 0x400..0x52F -> cyr++
                c in 0x600..0x6FF || c in 0x750..0x77F || c in 0xFB50..0xFDFF || c in 0xFE70..0xFEFF -> ara++
                c in 0x900..0x97F || c in 0x1100..0x11FF || c in 0x3040..0x30FF ||
                    c in 0x3400..0x4DBF || c in 0x4E00..0x9FFF || c in 0xAC00..0xD7AF -> asi++
            }
        }
        val m = maxOf(maxOf(lat, cyr), maxOf(ara, asi))
        if (m == 0) return OTH
        return when {
            lat == m -> LAT
            cyr == m -> CYR
            ara == m -> ARA
            else -> ASI
        }
    }

    /**
     * Записывает результат поиска. searches/found: как раньше. reason: R_* или -1.
     * script: LAT..OTH или -1; тогда поиск и найденное засчитываются и в этот алфавит.
     */
    fun report(ctx: Context, searches: Int, found: Int, reason: Int = -1, script: Int = -1, mode: String = "") {
        if (!Access.required()) return
        if (searches == 0 && found == 0 && reason < 0) return
        val p = prefs(ctx)
        var sendNow = false
        synchronized(lock) {
            val e = p.edit()
            fun add(i: Int, d: Int) { if (d != 0) e.putInt(key(i), p.getInt(key(i), 0) + d) }
            add(0, searches); add(1, found)
            if (reason in 0..5) add(2 + reason, 1)
            if (script in 0..4) { add(8 + script * 2, searches); add(9 + script * 2, found) }
            val mi = MODE_KEYS.indexOf(mode)
            if (mi >= 0) {
                val base = 18 + mi * 9
                // «ник не прочитан» и «нет кадра» приходят без поиска, но для режима это тоже поиск
                add(base, if (searches == 0 && (reason == R_NN || reason == R_NR)) 1 else searches)
                if (searches > 0) add(base + 1, found) else add(base + 2, found)
                if (reason in 0..5) add(base + 3 + reason, 1)
            }
            e.apply()
            // новые значения сразу видны при чтении из того же объекта настроек
            val now = System.currentTimeMillis()
            val due = p.getInt(key(0), 0) >= CHUNK || p.getInt(key(1), 0) >= CHUNK || now - p.getLong("ts", 0L) >= EVERY_MS
            sendNow = due && now - lastTry >= 120_000L
        }
        if (sendNow) flush(ctx)
    }

    /** Отправляет накопленное (при закрытии оверлея и при открытии приложения). */
    fun flush(ctx: Context) {
        if (!Access.required()) return
        val app = ctx.applicationContext
        synchronized(lock) { if (sending) return; sending = true }
        lastTry = System.currentTimeMillis()
        Thread {
            try {
                val id = Access.deviceId(app)
                val url = Config.SUB_API.trimEnd('/') + "/stat"
                var rounds = 0
                while (rounds++ < 40) {
                    val chunk = take(app) ?: break
                    if (!send(url, id, chunk)) break
                    synchronized(lock) { subtract(app, chunk) }
                }
            } catch (_: Throwable) {
            } finally {
                sending = false
            }
        }.start()
    }

    // Что отправить за один запрос: из каждого счётчика не больше CHUNK. null, если копить нечего.
    private fun take(ctx: Context): IntArray? = synchronized(lock) {
        val p = prefs(ctx)
        val out = IntArray(N) { minOf(p.getInt(key(it), 0), CHUNK) }
        if (out.all { it == 0 }) null else out
    }

    private fun subtract(ctx: Context, sent: IntArray) {
        val p = prefs(ctx)
        val e = p.edit()
        for (i in 0 until N) if (sent[i] != 0) e.putInt(key(i), maxOf(0, p.getInt(key(i), 0) - sent[i]))
        e.putLong("ts", System.currentTimeMillis())
        e.apply()
    }

    private fun send(url: String, id: String, c: IntArray): Boolean {
        return try {
            val x = (2..7).joinToString(",") { c[it].toString() }
            val a = (8..17).joinToString(",") { c[it].toString() }
            val g = (18 until N).joinToString(",") { c[it].toString() }
            val body = "{\"d\":\"$id\",\"s\":${c[0]},\"f\":${c[1]},\"x\":[$x],\"a\":[$a],\"g\":[$g]}"
            val con = URL(url).openConnection() as HttpURLConnection
            con.requestMethod = "POST"; con.connectTimeout = 6000; con.readTimeout = 6000; con.doOutput = true
            con.setRequestProperty("content-type", "application/json")
            con.outputStream.use { it.write(body.toByteArray()) }
            val ok = con.responseCode in 200..299
            con.disconnect()
            ok
        } catch (_: Throwable) { false }
    }
}
