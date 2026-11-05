package app.eurus.cr

import java.text.Normalizer
import java.util.Locale

/**
 * Всё, что связано с «грязными» ником и кланом из OCR:
 * любые алфавиты, эмодзи/символы, похожие буквы (А/A, о/o, н/h ...).
 */
object TextUtil {
    // Похожие по начертанию символы -> один «скелет».
    // OCR для латиницы читает кириллицу как «He B KnaHe», поэтому сравниваем скелеты.
    private val HOMO: Map<Int, Int> = (
        "а=a в=b г=r е=e ё=e к=k л=n м=m н=h о=o п=n р=p с=c т=t у=y х=x ь=b я=r ч=4 ш=w б=6 " +
        "α=a ε=e ι=l κ=k ν=v ο=o ρ=p τ=t υ=u χ=x η=n ı=l 0=o 1=l i=l 5=s"
        ).split(" ").associate { it[0].code to it[2].code }

    private fun cps(s: String): IntArray = s.codePoints().toArray()

    // Символы, которые в никах стоят вместо букв (OCR читает $ как S, © как C): считаем их буквами.
    private val SYM: Map<Int, Int> = mapOf(
        '$'.code to 's'.code, '\u00A9'.code to 'c'.code, '@'.code to 'a'.code, '\u20AC'.code to 'e'.code,
        '\u00A3'.code to 'l'.code, '\u00A5'.code to 'y'.code, '\u00A2'.code to 'c'.code, '\u00A7'.code to 's'.code
    )

    // Мелкие значки-суффиксы (™ ℠ ®) OCR обычно не видит, поэтому выбрасываем их до нормализации (иначе NFKC превратит ™ в «TM»).
    private fun stripMarks(s: String) = s.replace("\u2122", "").replace("\u2120", "").replace("\u00AE", "")

    /** Только буквы и цифры любого алфавита, NFKC (𝓔𝓾𝓻𝓾𝓼 -> eurus), нижний регистр. $ © @ € £ ¥ читаются как буквы, ™ ® и эмодзи выброшены. */
    fun core(s: String): String {
        val n = Normalizer.normalize(stripMarks(s), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val sb = StringBuilder()
        for (cp in cps(n)) {
            val m = SYM[cp] ?: cp
            if (Character.isLetterOrDigit(m)) sb.appendCodePoint(m)
        }
        return sb.toString()
    }

    fun skeleton(s: String): String {
        val sb = StringBuilder()
        for (cp in cps(core(s))) sb.appendCodePoint(HOMO[cp] ?: cp)
        return sb.toString()
    }

    private fun lev(a: IntArray, b: IntArray): Int {
        var prev = IntArray(b.size + 1) { it }
        for (i in 1..a.size) {
            val cur = IntArray(b.size + 1); cur[0] = i
            for (j in 1..b.size)
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.size]
    }

    private fun simSk(x: String, y: String): Double {
        val a = cps(x); val b = cps(y)
        val m = maxOf(a.size, b.size)
        if (a.isEmpty() || b.isEmpty()) return 0.0 // нечего сравнивать (ник из одних эмодзи) -> не совпадение
        return 1.0 - lev(a, b).toDouble() / m
    }

    private fun hasRtl(s: String): Boolean = cps(s).any {
        val d = Character.getDirectionality(it)
        d == Character.DIRECTIONALITY_RIGHT_TO_LEFT || d == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
    }

    private fun rev(s: String): String { val a = cps(s); a.reverse(); return String(a, 0, a.size) }

    /** 0..1. Для арабского/иврита учитывает, что OCR мог отдать строку в обратном порядке. */
    fun sim(a: String, b: String): Double {
        val x = skeleton(a); val y = skeleton(b)
        var best = simSk(x, y)
        if (hasRtl(x) || hasRtl(y)) best = maxOf(best, simSk(rev(x), y), simSk(x, rev(y)))
        return best
    }

    // ---- алфавиты ----
    private fun scriptCount(s: String, vararg sc: Character.UnicodeScript): Int =
        cps(s).count { Character.isLetter(it) && Character.UnicodeScript.of(it) in sc }

    private fun letterCount(s: String): Int = cps(s).count { Character.isLetter(it) }

    /** Есть заметная доля букв этого алфавита (не случайная галлюцинация модели на одном символе). */
    fun hasScript(s: String, vararg sc: Character.UnicodeScript): Boolean {
        val k = scriptCount(s, *sc)
        return k >= 1 && k * 4 >= letterCount(s)
    }

    fun hasHangul(s: String) = hasScript(s, Character.UnicodeScript.HANGUL)
    fun hasKana(s: String) = hasScript(s, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA)
    fun hasHan(s: String) = hasScript(s, Character.UnicodeScript.HAN)
    fun hasDeva(s: String) = hasScript(s, Character.UnicodeScript.DEVANAGARI)
    fun hasCyrArab(s: String) = scriptCount(s, Character.UnicodeScript.CYRILLIC, Character.UnicodeScript.ARABIC) >= 2

    private fun isLatinLike(s: String): Boolean =
        cps(s).none { Character.isLetter(it) && Character.UnicodeScript.of(it) != Character.UnicodeScript.LATIN }

    /** Чистая латиница (с диакритикой), цифры, пробелы и знаки: ни одной буквы другого алфавита, минимум 2 буквы. */
    fun isCleanLatin(s: String): Boolean {
        val c = cps(s)
        if (c.count { Character.isLetter(it) } < 2) return false
        return c.all { !Character.isLetter(it) || Character.UnicodeScript.of(it) == Character.UnicodeScript.LATIN }
    }

    /** Два разных нелатинских алфавита в одной строке (хангыль+иероглифы и т.п.) = мусор распознавателя. Китайские иероглифы вместе с кана нормальны. */
    fun mixedScripts(s: String): Boolean {
        val fam = HashSet<String>()
        for (cp in cps(s)) {
            if (!Character.isLetter(cp)) continue
            val sc = Character.UnicodeScript.of(cp)
            if (sc == Character.UnicodeScript.LATIN) continue
            fam.add(if (sc == Character.UnicodeScript.HIRAGANA || sc == Character.UnicodeScript.KATAKANA || sc == Character.UnicodeScript.HAN) "ja" else sc.name)
        }
        return fam.size >= 2
    }

    /** Похоже на настоящий ник, а не на мусор распознавателя (например «sy, | - |»). */
    fun plausible(s: String): Boolean {
        val alnum = core(s).length
        val total = s.count { !it.isWhitespace() }
        return alnum >= 3 && alnum * 100 >= total * 35
    }

    // Символы, которые OCR путает; в запросах к сайту подставляем наиболее вероятную замену
    private val FLIP: Map<Char, Char> = mapOf(
        '1' to 'l', 'l' to '1', 'I' to 'l', '0' to 'o', 'O' to 'o', 'o' to '0', '5' to 's', 'S' to '5', '8' to 'b', 'B' to '8'
    )
    private val RISKY_SPLIT = Regex("[1lI|i0Oo5S8B\\s]+")

    /**
     * Запросы для поиска на сайте. Сайт ищет по части ника, поэтому одна неверная буква ломает запрос целиком.
     * Даём целый ник, варианты с заменой похожих символов и «безопасные» куски без подозрительных символов.
     */
    fun queryVariants(nicks: List<String>, max: Int = 6): List<String> {
        val out = LinkedHashSet<String>()
        fun add(q: String?) {
            val t = q?.trim().orEmpty()
            if (t.isNotEmpty() && core(t).length >= 3) out.add(t)
        }
        for ((idx, n) in nicks.take(2).withIndex()) {
            val q = searchQuery(n) ?: continue
            add(q)
            if (idx > 0) continue
            var flips = 0
            for (i in q.indices) {
                val alt = FLIP[q[i]] ?: continue
                add(q.substring(0, i) + alt + q.substring(i + 1))
                flips++
                if (flips >= 3) break
            }
            q.split(RISKY_SPLIT).filter { it.length >= 4 }.maxByOrNull { it.length }?.let { add(it) }
            q.split(' ').filter { it.length >= 4 }.maxByOrNull { it.length }?.let { add(it) }
            if (q.length >= 8) add(q.dropLast(2))
        }
        return out.take(max)
    }

    /** Для не-латиницы OCR менее точен, порог сходства мягче. */
    fun threshold(nick: String, base: Double): Double = if (isLatinLike(nick)) base else base - 0.15

    /** Строка для поиска: буквы/цифры любых алфавитов, всё остальное -> пробел. null, если искать нечего. */
    fun searchQuery(s: String): String? {
        val n = Normalizer.normalize(stripMarks(s), Normalizer.Form.NFKC)
        val sb = StringBuilder(); var space = true
        for (cp in cps(n)) {
            if (Character.isLetterOrDigit(cp)) { sb.appendCodePoint(cp); space = false }
            else if (!space) { sb.append(' '); space = true }
        }
        val q = sb.toString().trim()
        return if (core(q).isNotEmpty()) q else null
    }

    // Вторая строка у игрока без клана. Русская проверена по скриншотам, остальные языки ловит значок (см. CaptureService.badgeEmpty).
    private val NO_CLAN = listOf("не в клане", "no clan", "not in a clan")

    fun isNoClan(texts: List<String>): Boolean =
        texts.any { t -> t.isNotBlank() && NO_CLAN.any { sim(t, it) >= 0.72 } }
}
