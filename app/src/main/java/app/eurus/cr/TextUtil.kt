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
        "α=a ε=e ι=l κ=k ν=v ο=o ρ=p τ=t υ=u χ=x η=n ı=l 0=o 1=l i=l 5=s 2=z"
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
    // Латинские буквы с диакритикой для сравнения сводятся к обычным (ü -> u, ş -> s, ñ -> n, ă -> a, ệ -> e): OCR часто теряет значок
    // или добавляет лишний, а в нике игрока он есть. Другие письменности не трогаем: у них знаки меняют смысл.
    private val LAT_EXTRA = mapOf('đ'.code to "d", 'ð'.code to "d", 'ł'.code to "l", 'ø'.code to "o", 'ß'.code to "ss", 'æ'.code to "ae",
        'œ'.code to "oe", 'ħ'.code to "h", 'þ'.code to "th", 'ŧ'.code to "t", 'ı'.code to "i")
    private fun appendFolded(sb: StringBuilder, cp: Int) {
        if (cp < 0x80 || Character.UnicodeScript.of(cp) != Character.UnicodeScript.LATIN) { sb.appendCodePoint(cp); return }
        val low = Character.toLowerCase(cp)
        LAT_EXTRA[low]?.let { r -> sb.append(if (low != cp) r.replaceFirstChar { it.uppercaseChar() } else r); return }
        val d = Normalizer.normalize(String(Character.toChars(cp)), Normalizer.Form.NFD)
        for (ch in d) if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) sb.append(ch)
    }
    /** Строка без диакритики латинских букв (знаки, цифры и другие письменности остаются как есть). */
    fun foldAccents(s: String): String {
        val sb = StringBuilder()
        for (cp in cps(Normalizer.normalize(s, Normalizer.Form.NFC))) appendFolded(sb, cp)
        return sb.toString()
    }
    fun core(s: String): String {
        val n = Normalizer.normalize(stripMarks(s), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val sb = StringBuilder()
        for (cp in cps(n)) {
            val m = SYM[cp] ?: cp
            if (Character.isLetterOrDigit(m)) appendFolded(sb, m)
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

    private fun lcs(a: IntArray, b: IntArray): Int {
        var prev = IntArray(b.size + 1)
        for (i in 1..a.size) {
            val cur = IntArray(b.size + 1)
            for (j in 1..b.size)
                cur[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else maxOf(prev[j], cur[j - 1])
            prev = cur
        }
        return prev[b.size]
    }

    /** OCR потерял несколько букв длинного ника: общая подпоследовательность / короткая строка, со штрафом за разницу длин. */
    private fun fuzzySk(x: String, y: String): Double {
        val a = cps(x); val b = cps(y)
        val mn = minOf(a.size, b.size); val mx = maxOf(a.size, b.size)
        if (mn < 6 || mn * 2 < mx) return 0.0
        return lcs(a, b).toDouble() / mn * Math.sqrt(mn.toDouble() / mx) * 0.95
    }

    /** 0..1. Для арабского/иврита учитывает, что OCR мог отдать строку в обратном порядке. fuzzy: учитывать потерянные буквы. */
    // Арабский письмо без точек и вариантов алифа: OCR их часто теряет или путает, поэтому для сравнения буквы сводятся к «остову»
    private val AR_FOLD = HashMap<Int, Int>().apply {
        for ((base, others) in listOf('ا' to "أإآٱ", 'ب' to "تثنيىئ", 'ج' to "حخ", 'د' to "ذ", 'ر' to "ز", 'س' to "ش",
                'ص' to "ض", 'ط' to "ظ", 'ع' to "غ", 'ف' to "ق", 'ه' to "ة", 'و' to "ؤ"))
            for (c in others) put(c.code, base.code)
    }
    private fun arFold(s: String): String {
        val sb = StringBuilder()
        for (cp in cps(s)) { if (cp == 0x640) continue; sb.appendCodePoint(AR_FOLD[cp] ?: cp) }
        return sb.toString()
    }
    /** Число букв арабского письма (для запуска арабской модели достаточно двух). */
    fun arabicLetters(s: String): Int = scriptCount(s, Character.UnicodeScript.ARABIC)
    fun hasArabic(s: String): Boolean {
        val n = letterCount(s)
        return n >= 2 && scriptCount(s, Character.UnicodeScript.ARABIC) * 100 >= n * 60
    }
    fun sim(a: String, b: String, fuzzy: Boolean = true): Double {
        val x = skeleton(a); val y = skeleton(b)
        var best = simSk(x, y)
        if (fuzzy) best = maxOf(best, fuzzySk(x, y))
        if (hasRtl(x) || hasRtl(y)) {
            best = maxOf(best, simSk(rev(x), y), simSk(x, rev(y)))
            val fx = arFold(x); val fy = arFold(y)
            if (fx != x || fy != y) {
                var f = maxOf(simSk(fx, fy), simSk(rev(fx), fy), simSk(fx, rev(fy)))
                if (fuzzy) f = maxOf(f, fuzzySk(fx, fy))
                best = maxOf(best, f - 0.06)
            }
        }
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
    /** Все буквы строки принадлежат одному алфавиту (без латиницы и цифр-вставок среди букв). */
    fun onlyScript(s: String, sc: Character.UnicodeScript): Boolean {
        val letters = cps(s).filter { Character.isLetter(it) }
        return letters.isNotEmpty() && letters.all { Character.UnicodeScript.of(it) == sc }
    }

    /** Тайский, иврит или греческий: основная часть букв (их читает только дополнительный проход Tesseract). */
    fun hasThaiHebGreek(s: String): Boolean {
        val n = letterCount(s)
        return n >= 2 && scriptCount(s, Character.UnicodeScript.THAI, Character.UnicodeScript.HEBREW, Character.UnicodeScript.GREEK, Character.UnicodeScript.BENGALI) * 100 >= n * 60
    }
    /** Тамильская или телугу (их читают модели Paddle). */
    fun hasTamTel(s: String): Boolean {
        val n = letterCount(s)
        return n >= 2 && scriptCount(s, Character.UnicodeScript.TAMIL, Character.UnicodeScript.TELUGU) * 100 >= n * 60
    }
    /**
     * Сходство имени игрока из API с прочитанным ником. Эмодзи и значки в начале, в конце или между словами OCR читает как одну-две
     * лишние буквы, поэтому допускаем лишнюю букву с края прочитанного ника (с небольшим штрафом).
     */
    // Декоративные «шрифты» из букв других алфавитов (ɳ вместо n, ԃ вместо d): на экране они читаются как обычная латиница
    private val DECO: Map<Char, Char> = listOf(
        "a" to "ȺⱥĄąɑα", "b" to "ɓβҍ", "c" to "ƈȼςϲ", "d" to "ԃɗɖժđ", "e" to "ҽɛєεɇ", "f" to "ƒʄ", "g" to "ɠǥ",
        "h" to "ɦħհ", "i" to "ɨιí", "j" to "ʝɉ", "k" to "ƙκ", "l" to "ʅɭŀƖ", "m" to "ɱʍ", "n" to "ɳηղɲռ", "o" to "σօøØ",
        "p" to "ρƥ", "q" to "զʠ", "r" to "ɾɼɽг", "s" to "ʂѕ", "t" to "ƚʈτ", "u" to "υʊμմ", "v" to "ʋѵν", "w" to "ɯաω",
        "x" to "χҳ", "y" to "ყʏɣ", "z" to "ȥʐ"
    ).flatMap { (plain, fancy) -> fancy.map { it to plain[0] } }.toMap()

    private fun deco(name: String): String? {
        if (name.none { it in DECO }) return null
        val out = name.map { DECO[it] ?: it }.joinToString("")
        // настоящие греческие, армянские и прочие ники целиком в латиницу не превращаются: их не трогаем
        return if (out.all { !it.isLetter() || it.code < 0x250 }) out else null
    }

    fun nickSim(apiName: String, read: String): Double {
        // ник из одних знаков: сравниваем сами знаки, ( и <, ) и > считаем одинаковыми
        if (core(apiName).isEmpty()) {
            fun sym(s: String) = s.filterNot { it.isWhitespace() }.replace('<', '(').replace('>', ')')
            val a = sym(apiName)
            if (a.length >= 2 && a == sym(read)) return 1.0
        }
        var best = maxOf(sim(apiName, read), wildSim(apiName, read) - 0.04)
        if (read.any { it in 'a'..'z' || it in 'A'..'Z' }) deco(apiName)?.let { best = maxOf(best, sim(it, read) - 0.05) }
        val a = cps(core(read))
        if (a.size >= 5) {
            fun sub(from: Int, to: Int): String { val sb = StringBuilder(); for (i in from until to) sb.appendCodePoint(a[i]); return sb.toString() }
            best = maxOf(best, sim(apiName, sub(1, a.size)) - 0.05, sim(apiName, sub(0, a.size - 1)) - 0.05)
            if (a.size >= 7) best = maxOf(best, sim(apiName, sub(1, a.size - 1)) - 0.08)
        }
        return best
    }
    /**
     * Сходство для имён, в которых есть знаки и эмодзи. Каждый такой знак в имени игрока считается «подстановкой»: OCR мог прочитать
     * вместо него от нуля до двух лишних букв (™ как «TM», © как «O», ⚡ как «I»). Без этого имя из знаков почти не похоже на прочитанное.
     * Для имён без знаков или с меньше чем тремя буквами возвращает 0 (там работает обычное сравнение).
     */
    fun wildSim(apiName: String, read: String): Double {
        val a = ArrayList<Int>()   // код буквы или -1 для подстановки
        for (cp in cps(Normalizer.normalize(apiName, Normalizer.Form.NFC))) {
            val t = Character.getType(cp)
            if (Character.isWhitespace(cp) || t == Character.NON_SPACING_MARK.toInt() || t == Character.ENCLOSING_MARK.toInt() ||
                t == Character.COMBINING_SPACING_MARK.toInt() || t == Character.FORMAT.toInt()) continue
            if (Character.isLetterOrDigit(cp)) { for (ch in skeleton(String(Character.toChars(cp)))) a.add(ch.code) }
            else if (a.isEmpty() || a.last() != -1) a.add(-1)
        }
        val letters = a.count { it != -1 }
        if (letters < 3 || -1 !in a) return 0.0
        val b = skeleton(read)
        val n = a.size; val m = b.length
        if (m == 0) return 0.0
        // стоимость в четвертях: ошибка буквы 4, прочитанный знак вместо подстановки 1 (до двух подряд)
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (j in 1..m) dp[0][j] = 4 * j
        for (i in 1..n) {
            dp[i][0] = if (a[i - 1] == -1) dp[i - 1][0] else dp[i - 1][0] + 4
            for (j in 1..m) {
                val best: Int
                if (a[i - 1] == -1) {
                    var x = dp[i - 1][j]
                    x = minOf(x, dp[i - 1][j - 1] + 1)
                    if (j >= 2) x = minOf(x, dp[i - 1][j - 2] + 2)
                    best = minOf(x, dp[i][j - 1] + 4)
                } else {
                    best = minOf(dp[i - 1][j - 1] + (if (a[i - 1] == b[j - 1].code) 0 else 4), dp[i - 1][j] + 4, dp[i][j - 1] + 4)
                }
                dp[i][j] = best
            }
        }
        return maxOf(0.0, 1.0 - dp[n][m].toDouble() / (4.0 * maxOf(letters, m, 1)))
    }
    fun hasLatinLetters(s: String): Boolean = s.codePoints().anyMatch { Character.isLetter(it) && Character.UnicodeScript.of(it) == Character.UnicodeScript.LATIN }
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
    private fun scriptFam(cp: Int): String {
        val sc = Character.UnicodeScript.of(cp)
        return if (sc == Character.UnicodeScript.HIRAGANA || sc == Character.UnicodeScript.KATAKANA || sc == Character.UnicodeScript.HAN) "ja" else sc.name
    }
    /**
     * Сходство названия клана из API с прочитанным. Если прочитана только часть алфавитов (например, латиница, а иероглифы в названии
     * не прочитаны), сравниваем ещё и с той частью названия, что записана прочитанными алфавитами.
     */
    fun clanSim(apiName: String, read: String): Double {
        val full = sim(apiName, read)
        val fam = HashSet<String>()
        read.codePoints().forEach { cp -> if (Character.isLetter(cp)) { val f = scriptFam(cp); if (f != "COMMON" && f != "INHERITED") fam.add(f) } }
        if (fam.isEmpty()) return full
        val sb = StringBuilder()
        apiName.codePoints().forEach { cp -> if (!Character.isLetter(cp) || scriptFam(cp) in fam || scriptFam(cp) == "COMMON" || scriptFam(cp) == "INHERITED") sb.appendCodePoint(cp) }
        val proj = sb.toString().trim()
        if (core(proj).length < 3 || proj == apiName) return full
        return maxOf(full, sim(proj, read) - 0.05)
    }
    fun mixedScripts(s: String): Boolean {
        val fam = HashSet<String>()
        for (cp in cps(s)) {
            if (!Character.isLetter(cp)) continue
            val sc = Character.UnicodeScript.of(cp)
            // «общие» знаки (например, знак долгого звука «ー» в катакане) не считаются отдельной письменностью
            if (sc == Character.UnicodeScript.LATIN || sc == Character.UnicodeScript.COMMON || sc == Character.UnicodeScript.INHERITED) continue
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
        '1' to 'l', 'l' to '1', 'I' to 'l', '0' to 'o', 'O' to 'o', 'o' to '0', '5' to 's', 'S' to '5', '8' to 'b', 'B' to '8', 'C' to 'G', 'G' to 'C', 'Z' to '2', 'z' to '2', '2' to 'z'
    )
    private val RISKY_SPLIT = Regex("[1lI|i0Oo5S8B\\s]+")

    /**
     * Запросы для поиска на сайте. Сайт ищет только по НАЧАЛУ ника (elqdar2004 находится по «elqdar», но не по «qdar2004»),
     * поэтому все варианты начинаются с начала строки: целый ник, замены похожих символов, первое слово, начало 6 и 4 символа.
     * Единственное исключение: вариант без первого символа (мусор от значка или рамки часто попадает в начало).
     */
    fun queryVariants(nicks: List<String>, max: Int = 9): List<String> {
        val out = LinkedHashSet<String>()
        fun add(q: String?) {
            val t = q?.trim().orEmpty()
            if (t.isNotEmpty() && core(t).length >= 3) out.add(t)
        }
        // Сначала сами чтения и они же без последнего знака («HulkH» -> «Hulk»), чтобы варианты первого не заняли все места
        val base = nicks.take(3).mapNotNull { searchQuery(it) }
        base.forEach { add(it) }
        base.take(2).filter { core(it).length >= 6 }.forEach { add(it.dropLast(1)) }
        for ((idx, n) in nicks.take(3).withIndex()) {
            val q = searchQuery(n) ?: continue
            add(q)
            // ник читается без диакритики, а запрос по сайту может быть чувствителен к ней: пробуем и свёрнутый вариант
            foldAccents(q).let { if (it != q) add(it) }
            if (idx > 0) continue
            var flips = 0
            for (i in q.indices) {
                val alt = FLIP[q[i]] ?: continue
                add(q.substring(0, i) + alt + q.substring(i + 1))
                flips++
                if (flips >= 3) break
            }
            q.split(' ').firstOrNull()?.takeIf { it.length >= 3 }?.let { add(it) }
            // Эмодзи и значки между словами или внутри ника в запрос не попадают (они становятся пробелом или пропадают), а в имени игрока
            // они есть, и поиск по целой строке ничего не находит. Поэтому ищем ещё по отдельным словам и по половинам строки.
            q.split(' ').filter { core(it).length >= 3 }.sortedByDescending { it.length }.take(2).forEach { add(it) }
            if (' ' !in q && core(q).length >= 7) { val h = q.length / 2; add(q.take(h)); add(q.drop(h)) }
            if (q.length >= 7) add(q.take(6))
            if (q.length >= 5) add(q.take(4))
            if (q.length >= 5) add(q.drop(1))
        }
        return out.take(max)
    }

    /** Запросы для поиска клана по названию: целое, самое длинное слово, начало 6 и 4 символа, без первого и без двух последних символов. */
    fun clanQueryVariants(clan: String, max: Int = 6): List<String> {
        val q = searchQuery(clan) ?: return emptyList()
        val out = LinkedHashSet<String>()
        fun add(x: String?) { val t = x?.trim().orEmpty(); if (t.length >= 3 && core(t).length >= 3) out.add(t) }
        add(q)
        add(q.split(' ').maxByOrNull { it.length })
        q.split(' ').filter { core(it).length >= 3 }.sortedByDescending { it.length }.drop(1).take(1).forEach { add(it) }
        if (' ' !in q && core(q).length >= 7) { val h = q.length / 2; add(q.take(h)); add(q.drop(h)) }
        if (q.length >= 7) add(q.take(6))
        if (q.length >= 5) add(q.take(4))
        // иероглифы: сервис ищет от 3 символов, а названия без пробелов длинные, поэтому пробуем и самое короткое начало
        if (q.length >= 4 && !isLatinLike(q)) add(q.take(3))
        if (q.length >= 5) add(q.drop(1))
        if (q.length >= 6) add(q.dropLast(2))
        return out.take(if (isLatinLike(q)) max else max + 1)
    }

    /**
     * Строки клана, по которым есть смысл искать: без мусора распознавателя («c», «27/5 02 58215212») и без почти одинаковых повторов.
     * Если не осталось ни одной, поиск сразу идёт по сайту, не тратя время на пустые запросы к API.
     */
    fun cleanClans(list: List<String>): List<String> {
        val out = ArrayList<String>()
        for (c in list) {
            val k = core(c)
            if (k.length < 3) continue
            if (k.length >= 6 && k.count { it.isLetter() } < 3 && k.count { it.isDigit() } * 100 > k.length * 45 && !c.trim().matches(Regex("\\d+\\s*[xX×]\\s*\\d+"))) continue
            if (!plausible(c)) continue
            if (out.any { sim(it, c) >= 0.96 }) continue   // варианты чтения («German» и «Cerman») оставляем оба: по каждому ищем клан
            out.add(c)
        }
        return out
    }

    /** Варианты ника без «мусора» по краям: хвостовой значок («Yues/i |» -> «Yues»), лишняя первая буква от рамки («LeMRe» -> «eMRe»). */
    fun junkVariants(s: String): List<String> {
        val out = LinkedHashSet<String>()
        val v1 = s.trim().trimEnd { !it.isLetterOrDigit() }
        val v2 = v1.replace(Regex("[^\\p{L}\\p{N}]\\p{L}$"), "").trimEnd { !it.isLetterOrDigit() }
        val t = s.trim()
        val v3 = if (t.length >= 5 && t[0] in "LlIi|1[]!") t.drop(1).trimStart { !it.isLetterOrDigit() } else ""
        for (v in listOf(v1, v2, v3)) if (v != s.trim() && core(v).length >= 3) out.add(v)
        return out.toList()
    }

    // ---- тег клана вместо названия («Клан: #8ROJOVPL»; OCR читает «KnaH: #8ROJOVP») ----
    const val TAG_ALPHA = "0289PYLQGRJCUV"

    /** Тег клана из строки клана без «#», исправляя похожие символы (O→0, B→8). null, если тега нет. */
    /** Исправление типичных ошибок чтения названия клана: «AlIStar» -> «AllStar» (большая I между строчными), «Gu0 Clan» -> «Guo Clan». */
    fun clanFix(c: String): String? {
        val sb = StringBuilder(); var changed = false
        for (i in c.indices) {
            val ch = c[i]
            val prevL = i > 0 && c[i - 1].isLetter(); val nextL = i < c.length - 1 && c[i + 1].isLetter()
            if (ch == 'I' && prevL && nextL && c[i - 1].isLowerCase()) { sb.append('l'); changed = true }
            else if (ch == '0' && prevL && nextL) { sb.append('o'); changed = true }
            else sb.append(ch)
        }
        return if (changed) sb.toString() else null
    }

    /**
     * Варианты тега клана из неточного чтения строки клана без «#» и слова «Клан» («HO2POQCYJ» = «#Q2P0QCYJ»).
     * Тег состоит только из 0289PYLQGRJCUV, поэтому O/0/D -> 0 или Q, V -> V/U/Y и т. д.; лишние знаки по краям отбрасываем окнами длины 8 и 9.
     */
    fun tagVariants(raw: String, limit: Int = 24): List<String> {
        val s = raw.filter { it.isLetterOrDigit() }.uppercase()
        if (s.length < 8) return emptyList()
        fun opts(c: Char): List<Char> = when (c) {
            'O', '0', 'D' -> listOf('0', 'Q'); 'Q' -> listOf('Q', '0')
            'V' -> listOf('V', 'U', 'Y'); 'U' -> listOf('U', 'V'); 'Y' -> listOf('Y', 'V')
            'B' -> listOf('8'); 'Z' -> listOf('2'); 'I', '1', 'L' -> listOf('L')
            else -> listOf(c)
        }
        val out = LinkedHashSet<String>()
        for (len in intArrayOf(8, 9)) for (st in 0..(s.length - len)) {
            var acc = listOf("")
            var ok = true
            for (ch in s.substring(st, st + len)) {
                val o = opts(ch).filter { it in TAG_ALPHA }
                if (o.isEmpty()) { ok = false; break }
                acc = acc.flatMap { p -> o.map { p + it } }
                if (acc.size > 64) acc = acc.take(64)
            }
            if (ok) out.addAll(acc)
            if (out.size >= limit) break
        }
        return out.take(limit)
    }

    fun extractClanTag(texts: List<String>): String? {
        val re = Regex("#\\s*([A-Za-z0-9]{5,11})")
        for (t in texts) {
            val m = re.find(t) ?: continue
            val fixed = m.groupValues[1].uppercase().map { c -> when (c) { 'O', 'D' -> '0'; 'B' -> '8'; 'Z' -> '2'; else -> c } }.joinToString("")
            if (fixed.all { it in TAG_ALPHA }) return fixed
        }
        return null
    }

    /** Почти только кириллица (для выбора между латинским «PyccKne» и настоящим «Русские»). */
    fun pureCyr(s: String): Boolean {
        val n = letterCount(s)
        return n >= 3 && scriptCount(s, Character.UnicodeScript.CYRILLIC) * 100 >= n * 85
    }

    /** Для не-латиницы OCR менее точен, порог сходства мягче. */
    fun threshold(nick: String, base: Double): Double = if (isLatinLike(nick)) base else base - 0.15

    /** Строка для поиска: буквы/цифры любых алфавитов, всё остальное -> пробел. null, если искать нечего. */
    fun searchQuery(s: String): String? {
        val n = Normalizer.normalize(stripMarks(s.replace('İ', 'I').replace('ı', 'i')), Normalizer.Form.NFKC)
        val sb = StringBuilder(); var space = true
        for (cp in cps(n)) {
            val t = Character.getType(cp)
            // знаки, стоящие при букве (тайские гласные и тона, матры деванагари), остаются в слове, иначе оно распадётся на куски
            val mark = !space && (t == Character.NON_SPACING_MARK.toInt() || t == Character.COMBINING_SPACING_MARK.toInt())
            if (Character.isLetterOrDigit(cp) || mark) { sb.appendCodePoint(cp); space = false }
            else if (!space) { sb.append(' '); space = true }
        }
        val q = sb.toString().trim()
        return if (core(q).isNotEmpty()) q else null
    }

    // Вторая строка у игрока без клана. Русская проверена по скриншотам, остальные языки ловит значок (см. CaptureService.badgeEmpty).
    private val NO_CLAN = listOf("не в клане", "no clan", "not in a clan", "pas de clan", "sin clan", "sem clã", "kein clan", "senza clan", "klansız", "tanpa klan", "bez klanu", "클랜 없음", "クランなし", "无部落", "沒有部落")

    fun isNoClan(texts: List<String>): Boolean =
        texts.any { t -> t.isNotBlank() && NO_CLAN.any { sim(t, it, false) >= 0.72 } }
}
