package app.eurus.cr

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ApiClient(private val token: String) {
    /** Вариант на выбор, если уверенного совпадения нет. */
    // roster = участник клана из списка «кто из них?» (ник не прочитан), а не вариант по сходству имени
    class Choice(val name: String, val clan: String, val tag: String, val score: Double, val roster: Boolean = false, val maybe: Boolean = false, val other: Boolean = false)
    /** deck != null: игрок найден. Иначе choices (до 4 вариантов) и diag (что происходило при поиске). */
    /** Варианты ника и клана, прочитанные заново всеми распознавателями (готовятся параллельно первому поиску). */
    class Extra(val nicks: List<String>, val clans: List<String>)
    class Outcome(val deck: JSONObject?, val choices: List<Choice>, val diag: String, val cf: Boolean = false,
                  /** Если игрока нашли по перечитанному нику: какие варианты ника использовались (иначе пусто). */
                  val nicksUsed: List<String> = emptyList(),
                  /** Игрок найден, но у него пустая история боёв (колоды нет). */
                  val noBattles: Boolean = false,
                  /** Что-то не успело или не ответило (нет времени, сайт недоступен): повтор поиска может помочь. */
                  val incomplete: Boolean = false)
    class SitePlayer(val name: String, val tag: String, val clanName: String, val banned: Boolean)
    /** cf = сайт просит проверку Cloudflare (игроков нет, нужна ручная проверка). */
    class SiteOut(val players: List<SitePlayer>, val note: String, val cf: Boolean = false)

    private class Mem(val name: String, val tag: String, val clanName: String, val strong: Boolean, val lastSeen: String = "", val trophies: Int = -1)
    private class ClanRef(val tag: String, val name: String, val strong: Boolean)
    private class ClanHit(val tag: String?, val choices: List<Choice>, val clans: Int, val members: Int, val alts: List<String> = emptyList())
    private class Ranked(val total: Double, val sim: Double, val p: SitePlayer)

    private val base = "https://proxy.royaleapi.dev/v1"
    // Общий потолок поиска ~10 с, поэтому один запрос не держим дольше 3 с (плюс один быстрый повтор)
    // Время, после которого новые запросы не начинаем (ставится в lookup и deck)
    @Volatile private var hardDeadline = Long.MAX_VALUE
    // Отмена текущего поиска (новый поиск по кнопке): новые запросы не начинаем, ожидание прерываем
    @Volatile private var cancelled = false
    @Volatile private var shownNum: Int? = null   // число под кланом на экране в текущем поиске
    fun cancel() { cancelled = true }
    /** Строка клана со всеми знаками, как прочитана с экрана. */
    @Volatile var rawClans: List<String> = emptyList()
    /** Режим игры, выбранный на главном экране: "trophies" (Кубки), "league" (Лига), "tournament" (Турнир). */
    @Volatile var mode: String = "trophies"
    /** Типы боёв в журнале API, которые относятся к выбранному режиму. */
    private fun modeTypes(): Set<String> = when (mode) {
        "league" -> setOf("pathoflegend")
        "tournament" -> setOf("tournament")
        "challenge" -> setOf("challenge")
        else -> setOf("pvp")
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // Что ответил API на поиск клана (для файла диагностики): список dbgNotes лежит в companion
    fun drainNotes(): String { synchronized(dbgNotes) { val r = dbgNotes.joinToString("; "); dbgNotes.clear(); return r } }

    // Один быстрый повтор при обрыве связи или таймауте; ошибки самого API (403, 404...) не повторяем.
    // Если общий потолок поиска близко, запрос получает только оставшееся время.
    private fun get(path: String): String {
        cache[path]?.let { if (System.currentTimeMillis() - it.first < 300_000) return it.second }
        var last: java.io.IOException? = null
        for (attempt in 0 until 3) {
            val rem = hardDeadline - System.currentTimeMillis()
            if (rem < 400 || cancelled) break
            if (attempt > 0 && last != null) try { Thread.sleep(120) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }   // настоящий обрыв связи: повторяем, пока есть время
            val client = if (rem < 3000) http.newBuilder().callTimeout(rem, TimeUnit.MILLISECONDS).build() else http
            try {
                val req = Request.Builder().url(base + path)
                    .header("Authorization", "Bearer ${token.filter { !it.isWhitespace() }}")
                    .header("User-Agent", "eurus-cr/0.1").header("Accept", "application/json").build()
                client.newCall(req).execute().use { r ->
                    val body = r.body!!.string()
                    if (!r.isSuccessful) {
                        val why = try { JSONObject(body).optString("reason") + " " + JSONObject(body).optString("message") } catch (_: Exception) { "" }
                        throw RuntimeException("API ${r.code} ${why.trim()} $path".take(120))
                    }
                    if (body.length > 2) cache[path] = System.currentTimeMillis() to body   // пустой ответ («[]») не запоминаем
                    return body
                }
            } catch (e: java.io.IOException) {
                last = e
            }
        }
        throw RuntimeException(Lang.t("e_net", last?.message ?: Lang.t("e_drop")))
    }

    /** Греет соединение с прокси заранее: первый запрос после простоя заметно медленнее остальных (TLS). */
    fun warm() {
        try {
            val req = Request.Builder().url(base + "/clans?name=eurus&limit=1")
                .header("Authorization", "Bearer ${token.filter { !it.isWhitespace() }}")
                .header("User-Agent", "eurus-cr/0.1").header("Accept", "application/json").build()
            http.newCall(req).execute().use { }
        } catch (_: Exception) {}
    }

    /** Проверка доступа при запуске. null: всё в порядке, иначе ключ сообщения. */
    fun checkAccess(): String? = try {
        val req = Request.Builder().url(base + "/clans?name=eurus&limit=1")
            .header("Authorization", "Bearer ${token.filter { !it.isWhitespace() }}")
            .header("User-Agent", "eurus-cr/0.1").header("Accept", "application/json").build()
        http.newBuilder().callTimeout(8, TimeUnit.SECONDS).build().newCall(req).execute().use { r ->
            when {
                r.isSuccessful -> null
                r.code == 401 || r.code == 403 -> "start_token"
                else -> "start_api"
            }
        }
    } catch (_: Exception) { "start_api" }

    // 404 и 400 не считаем фатальной ошибкой: просто «ничего не найдено»
    private fun getOrNull(path: String): String? =
        try { get(path) } catch (e: RuntimeException) {
            if (e.message?.contains("API 404") == true || e.message?.contains("API 400") == true) null else throw e
        }

    // Все кланы с похожим названием: варианты названия запрашиваем параллельно, только первая страница (100 кланов).
    // Лучшие по сходству и размеру, не больше 15. Как только найден почти точный клан, остальные ответы не ждём.
    private fun clanCandidates(clan: String, limit: Int = 15, deep: Boolean = false): List<ClanRef> {
        val thr = TextUtil.threshold(clan, 0.6)
        // название с «!!» и прочими знаками: ищем его и так, и такие кланы проверяем первыми
        val exact = rawClans.map { it.trim() }.filter { TextUtil.core(it) == TextUtil.core(clan) && TextUtil.searchQuery(it) != it }.distinct()
        val variants = (TextUtil.clanQueryVariants(clan) + exact.take(3)).distinct()
        if (variants.isEmpty()) return emptyList()
        fun fetch(q: String): List<Pair<Double, JSONObject>> {
            val body = try { getOrNull("/clans?name=${enc(q)}&limit=100") ?: getOrNull("/clans?name=${enc(q)}&limit=10") }
                catch (e: RuntimeException) { if (e.message?.contains("interrupted") != true && !Thread.currentThread().isInterrupted && !cancelled) dbgNotes.add("${q.take(10)} -> ${e.message?.take(40)}"); throw e }
            if (body == null) { dbgNotes.add("${q.take(10)} -> API 400/404"); return emptyList() }
            val first = JSONObject(body)
            val items = first.getJSONArray("items")
            // первая страница заполнена: берём ещё до двух (только для основного запроса и пока есть время)
            if (deep && q == variants[0] && items.length() == 100) {
                var after = first.optJSONObject("paging")?.optJSONObject("cursors")?.optString("after").orEmpty()
                var page = 1
                while (after.isNotEmpty() && page < 3 && !cancelled && hardDeadline - System.currentTimeMillis() > 2_500) {
                    val next = try { JSONObject(getOrNull("/clans?name=${enc(q)}&limit=100&after=${enc(after)}") ?: break) } catch (_: Exception) { break }
                    val more = next.getJSONArray("items")
                    for (i in 0 until more.length()) items.put(more.getJSONObject(i))
                    after = next.optJSONObject("paging")?.optJSONObject("cursors")?.optString("after").orEmpty()
                    page++
                }
            }
            val out = ArrayList<Pair<Double, JSONObject>>()
            for (i in 0 until items.length()) {
                val c = items.getJSONObject(i)
                val cs = TextUtil.clanSim(c.getString("name"), clan)
                if (cs >= thr) out.add(cs to c)
            }
            dbgNotes.add("${q.take(10)} -> ${items.length()} в API, ${out.size} подошло")
            return out
        }
        val cs = ExecutorCompletionService<List<Pair<Double, JSONObject>>>(pool)
        val futs = ArrayList<Future<List<Pair<Double, JSONObject>>>>()
        for (q in variants) futs.add(cs.submit(Callable<List<Pair<Double, JSONObject>>> { fetch(q) }))
        val found = ArrayList<Pair<Double, JSONObject>>()
        val seen = HashSet<String>()
        var err: Exception? = null
        for (k in variants.indices) {
            val r = try { cs.take().get() } catch (e: java.util.concurrent.ExecutionException) { err = (e.cause as? Exception) ?: e; continue }
            var strongHere = false
            for ((sc, c) in r) if (seen.add(c.getString("tag"))) { found.add(sc to c); if (sc >= 0.85) strongHere = true }
            if (strongHere && exact.isEmpty()) break
        }
        for (f in futs) f.cancel(true)
        val e0 = err
        if (found.isEmpty() && e0 != null) throw (e0 as? RuntimeException ?: RuntimeException(e0.message ?: Lang.t("e_api")))
        val sorted = found
            .sortedWith(compareByDescending<Pair<Double, JSONObject>> { it.first + (if (exact.any { e -> e.equals(it.second.getString("name"), true) }) 0.1 else 0.0) + (if (it.second.getString("name") == clan) 0.04 else if (it.second.getString("name").equals(clan, true)) 0.02 else 0.0) }.thenByDescending { it.second.optInt("members") })
        // «Destino ~運命~»: прочиталась только латиница, а одноимённых латинских кланов больше лимита. Такие берём сверх лимита.
        fun cjk(t: String) = TextUtil.hasHan(t) || TextUtil.hasKana(t) || TextUtil.hasHangul(t)
        val extra = if (cjk(clan)) emptyList() else sorted.drop(limit)
            .filter { it.first >= 0.85 && cjk(it.second.getString("name")) }.take(5)
        return (sorted.take(limit) + extra).map { ClanRef(it.second.getString("tag"), it.second.getString("name"), it.first >= 0.85) }
    }

    // Клан по тегу из строки «Клан: #8ROJOVPL». OCR мог потерять последний символ: пробуем дописать любой из 14 допустимых.
    private fun clanByTag(tag: String): ClanRef? {
        fun one(t: String): ClanRef? {
            val body = getOrNull("/clans/${enc("#$t")}") ?: return null
            val o = JSONObject(body)
            return ClanRef(o.optString("tag", "#$t"), o.optString("name"), true)
        }
        one(tag)?.let { return it }
        if (tag.length in 6..9) {
            val cs = ExecutorCompletionService<ClanRef?>(pool)
            val futs = ArrayList<Future<ClanRef?>>()
            for (ch in TextUtil.TAG_ALPHA) futs.add(cs.submit(Callable<ClanRef?> { try { one(tag + ch) } catch (_: Exception) { null } }))
            for (k in 0 until TextUtil.TAG_ALPHA.length) {
                val r = try { cs.take().get() } catch (_: Exception) { null }
                if (r != null) { for (f in futs) f.cancel(true); return r }
            }
        }
        return null
    }

    // Участники найденных кланов проверяются параллельно; как только есть уверенное совпадение, остальных не ждём
    @Volatile private var looseTag: String? = null   // игрок, найденный в клане мягким сравнением

    // Ник прочитан с искажениями (LOO0 вместо LOOOO, без иероглифов): годится, только если в клане такой один
    private fun looseSame(name: String, read: String): Boolean {
        val full = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC).lowercase()
        fun key(s: String) = s.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
            .map { if (it == 'o') '0' else if (it == 'i' || it == 'l') '1' else it }.joinToString("")
        fun squeeze(s: String) = s.fold("") { acc, c -> if (acc.lastOrNull() == c) acc else acc + c }
        val a = key(full); val b = key(java.text.Normalizer.normalize(read, java.text.Normalizer.Form.NFKC))
        if (a.length < 4 || b.length < 4) return false
        if (a == b || (squeeze(a) == squeeze(b) && kotlin.math.abs(a.length - b.length) <= 1)) return true
        val otherLetters = full.any { it.isLetter() && it.code > 0x2E7F }
        return otherLetters && (a.contains(b) || (b.length >= 7 && a.startsWith(b.take(3)) && a.endsWith(b.takeLast(4))))
    }

    private fun scanClans(nicks: List<String>, clans: List<ClanRef>): ClanHit {
        if (clans.isEmpty()) return ClanHit(null, emptyList(), 0, 0)
        val cs = ExecutorCompletionService<List<Mem>>(pool)
        val futs = ArrayList<java.util.concurrent.Future<List<Mem>>>()
        for (c in clans) {
            futs.add(cs.submit(Callable<List<Mem>> {
                val body = getOrNull("/clans/${enc(c.tag)}/members")
                val out = ArrayList<Mem>()
                if (body != null) {
                    val ms = JSONObject(body).getJSONArray("items")
                    for (j in 0 until ms.length()) {
                        val m = ms.getJSONObject(j)
                        out.add(Mem(m.getString("name"), m.getString("tag"), c.name, c.strong, m.optString("lastSeen", ""), m.optInt("trophies", -1)))
                    }
                }
                out
            }))
        }
        var best = 0.0; var bestTag: String? = null
        val matched = HashMap<String, Double>()   // все участники, чей ник подошёл: на случай тёзок в соседних кланах
        var stopAt = Long.MAX_VALUE
        val scored = ArrayList<Pair<Double, Mem>>()
        val rosterAll = ArrayList<Mem>()          // участники клана с почти точным названием (для списка «кто из них?»)
        val strongClans = clans.count { it.strong }
        var members = 0
        var err: Exception? = null
        for (k in clans.indices) {
            val fut = cs.poll(maxOf(minOf(hardDeadline, stopAt) - System.currentTimeMillis(), 50L), TimeUnit.MILLISECONDS) ?: break
            val list = try { fut.get() } catch (e: Exception) { err = e; continue }
            for (m in list) {
                members++
                if (m.strong) rosterAll.add(m)
                var top = 0.0
                for (n in nicks) {
                    val s = TextUtil.nickSim(m.name, n)
                    if (s > top) top = s
                    // название клана совпало не точно: игрок оттуда засчитывается, только если и ник почти совпал
                    val need = if (m.strong) TextUtil.threshold(n, 0.7) else maxOf(TextUtil.threshold(n, 0.7), 0.82)
                    if (s >= need) matched[m.tag] = maxOf(matched[m.tag] ?: 0.0, s)
                    if (s >= need && s > best) { best = s; bestTag = m.tag }
                }
                // игрок из клана с непохожим названием показываем, только если ник почти совпал
                if (top >= 0.55 && (m.strong || top >= 0.75)) scored.add(top to m)
            }
            // уверенное совпадение есть: остальные кланы ещё недолго ждём, чтобы знать запасных (тёзок)
            if (best >= 0.92 && stopAt == Long.MAX_VALUE) stopAt = System.currentTimeMillis() + 1200
        }
        dbgNotes.add("кланы (${clans.size}): " + clans.take(6).joinToString { it.name.take(14) } + ", участников $members")
        for (f in futs) f.cancel(true) // уверенное совпадение найдено: оставшиеся кланы не проверяем
        if (bestTag == null) {
            val close = rosterAll.filter { m -> nicks.any { looseSame(m.name, it) } }.distinctBy { it.tag }
            if (close.size == 1) { bestTag = close[0].tag; looseTag = bestTag; dbgNotes.add("в клане по похожему нику: ${close[0].name}") }
        }
        val e0 = err
        if (bestTag == null && members == 0 && e0 != null) throw RuntimeException(e0.cause?.message ?: e0.message ?: Lang.t("e_api"))
        // Число на экране: среди участников уверенно найденных кланов отбираем тех, у кого кубки дают именно это число.
        // Число важнее имени: игрок с другим числом точно не соперник. Если игрока с таким числом нет (лига, где число это медали),
        // решает имя, а проверка по профилю идёт после.
        val shown = if (mode == "trophies") shownNum else null   // в Лиге и Турнире число на экране не равно кубкам профиля
        if (shown != null) {
            val fit = rosterAll.filter { trophyFits(shown, it.trophies) }.distinctBy { it.tag }
            dbgNotes.add("число $shown -> ${fit.size} подошло")
            if (fit.isNotEmpty()) {
                val sf = fit.map { m -> var top = 0.0; for (n in nicks) top = maxOf(top, TextUtil.nickSim(m.name, n)); m to top }.sortedByDescending { it.second }
                val best0 = sf[0]
                // Малое число (до 1000) может быть турнирными кубками или медалями, а не кубками профиля: тогда игроку нужно хоть какое-то
                // сходство имени (от 0,3), иначе число совпало бы случайно. От 1000 число уверенно выбирает игрока.
                val trust = shown >= 1000
                val unique = if (sf.size == 1) (trust || best0.second >= 0.3) else (best0.second >= 0.35 && best0.second - sf[1].second >= 0.1)
                if (unique) return ClanHit(best0.first.tag, emptyList(), clans.size, members,
                    sf.drop(1).filter { it.second >= maxOf(0.85, best0.second - 0.06) }.map { it.first.tag })
                // несколько игроков с таким числом, а имя не помогает: показываем их списком (только для больших чисел)
                if (sf.size > 1 && trust) return ClanHit(null, sf.take(12).map { Choice(it.first.name, it.first.clanName, it.first.tag, it.second, true) }, clans.size, members)
            }
        }
        if (bestTag != null) return ClanHit(bestTag, emptyList(), clans.size, members,
            matched.entries.filter { it.key != bestTag && it.value >= maxOf(0.85, best - 0.06) }.sortedByDescending { it.value }.take(4).map { it.key })
        val sorted = scored.sortedByDescending { it.first }
        // ник прочитан плохо, но в клане с почти точным названием один участник заметно ближе остальных
        if (nicks.any { TextUtil.core(it).length >= 4 } && sorted.isNotEmpty() && sorted[0].second.strong &&
            sorted[0].first >= 0.55 && (sorted.size == 1 || sorted[0].first - sorted[1].first >= 0.15)) {
            return ClanHit(sorted[0].second.tag, emptyList(), clans.size, members, sorted.drop(1).filter { it.first >= maxOf(0.85, sorted[0].first - 0.06) }.take(3).map { it.second.tag })
        }
        val ch = sorted.take(6).map { Choice(it.second.name, it.second.clanName, it.second.tag, it.first) }
        // Ник не читается, но клан найден уверенно (название почти совпало, и такой клан один): показываем его участников.
        // Сначала те, чьё имя хоть чем-то похоже на прочитанное, затем те, кто заходил в игру недавно (соперник сейчас играет).
        if (ch.isEmpty() && strongClans == 1 && rosterAll.size in 2..80) {
            val roster = rosterAll.map { m ->
                var top = 0.0
                for (n in nicks) top = maxOf(top, TextUtil.nickSim(m.name, n))
                Triple(m, if (top >= 0.35) top else 0.0, m.lastSeen)
            }.sortedWith(compareByDescending<Triple<Mem, Double, String>> { it.second }.thenByDescending { it.third })
                .take(12).map { Choice(it.first.name, it.first.clanName, it.first.tag, it.second, true) }
            return ClanHit(null, roster, clans.size, members)
        }
        return ClanHit(null, ch, clans.size, members)
    }

    // Запасной вариант, если сайт недоступен: ищем ник среди топа Path of Legends
    private fun findTagByNick(nick: String): String? {
        val paths = listOf(
            "/locations/global/pathoflegend/players?limit=1000",
            "/locations/57000000/pathoflegend/players?limit=1000",
            "/locations/global/rankings/players?limit=1000"
        )
        for (p in paths) {
            val body = getOrNull(p) ?: continue
            val items = JSONObject(body).getJSONArray("items")
            var best = 0.0; var tag: String? = null
            for (i in 0 until items.length()) {
                val m = items.getJSONObject(i)
                val s = TextUtil.nickSim(m.optString("name"), nick)
                if (s > best) { best = s; tag = m.optString("tag") }
            }
            return if (best >= TextUtil.threshold(nick, 0.85)) tag else null
        }
        return null
    }

    // Кубки, лига Path of Legends (10 = Абсолютный чемпион: тогда показываем медали) и процент побед игрока
    private fun parseStats(body: String?): JSONObject? {
        if (body == null) return null
        val o = JSONObject(body)
        val pol = o.optJSONObject("currentPathOfLegendSeasonResult")
        val league = pol?.optInt("leagueNumber", 0) ?: 0
        val medals = pol?.optInt("trophies", -1) ?: -1
        // рекорд за все сезоны Path of Legends
        val best = o.optJSONObject("bestPathOfLegendSeasonResult")
        val bl = best?.optInt("leagueNumber", 0) ?: 0
        val bm = best?.optInt("trophies", -1) ?: -1
        val w = o.optInt("wins", -1); val l = o.optInt("losses", -1)
        return JSONObject()
            .put("trophies", o.optInt("trophies", -1))
            .put("league", league)
            .put("medals", if (medals > 0) medals else -1)
            .put("bestLeague", bl)
            .put("bestMedals", if (bm > 0) bm else -1)
            .put("wr", if (w >= 0 && l >= 0 && w + l > 0) Math.round(w * 100.0 / (w + l)).toInt() else -1)
            .put("raw", "cur=" + (pol?.toString() ?: "-") + " best=" + (best?.toString() ?: "-"))
    }

    private fun lastDeck(tag: String): JSONObject? {
        val pf = orch.submit(Callable<String?> { try { getOrNull("/players/${enc(tag)}") } catch (_: Exception) { null } })
        val log = JSONArray(get("/players/${enc(tag)}/battlelog"))
        var fromProfile = false
        var b = JSONObject()
        var me = JSONObject()
        var src = JSONArray()
        var picked = false
        var modeMiss = false   // в журнале нет боёв выбранного режима: показана колода из другого режима
        if (log.length() == 0) {
            // История боёв пуста (новый аккаунт или бои не попали в журнал): показываем текущую колоду из профиля игрока
            val prof = try { pf.get(3, TimeUnit.SECONDS)?.let { JSONObject(it) } } catch (_: Exception) { null } ?: return null
            val cd = prof.optJSONArray("currentDeck")
            if (cd == null || cd.length() == 0) return null
            me = JSONObject().put("name", prof.optString("name")).put("clan", prof.optJSONObject("clan"))
                .put("supportCards", prof.optJSONArray("currentDeckSupportCards"))
            src = cd; picked = true; fromProfile = true
        } else {
            // Дуэль пропускаем: в ней карты нескольких колод идут одним списком (и это не обычная колода игрока).
            // Берём самый свежий бой, где у игрока ровно 8 карт и режим не Дуэль; если такого нет, берём первый бой и только его первые 8 карт.
            b = log.getJSONObject(0)
            me = b.getJSONArray("team").getJSONObject(0)
            src = me.getJSONArray("cards")
            // Проход 0: только бои выбранного режима (Кубки / Лига / Турнир). Проход 1: любой режим, если нужного в журнале нет.
            val want = modeTypes()
            for (pass in 0..1) {
                if (picked) break
                for (j in 0 until log.length()) {
                    val bj = log.getJSONObject(j)
                    val mj = bj.optJSONArray("team")?.optJSONObject(0) ?: continue
                    val cj = mj.optJSONArray("cards") ?: continue
                    val modeJ = (bj.optJSONObject("gameMode")?.optString("name", "") ?: "") + " " + bj.optString("type", "")
                    if (pass == 0 && bj.optString("type", "").lowercase() !in want) continue
                    if (cj.length() == 8 && !modeJ.contains("duel", ignoreCase = true)) { b = bj; me = mj; src = cj; picked = true; modeMiss = pass == 1; break }
                }
            }
        }
        val srcLen = if (picked) src.length() else minOf(src.length(), 8)
        val cards = JSONArray(); var sum = 0; var n = 0
        // Сначала определяем вид каждой карты (обычная / эво / герой), потом приводим к правилам слотов.
        class Slot(val c: JSONObject, var kind: Int, val name: String)
        val slots = ArrayList<Slot>()
        for (i in 0 until srcLen) {
            val c = src.getJSONObject(i)
            val name = c.getString("name")
            val icons = c.optJSONObject("iconUrls")
            val el = c.optInt("evolutionLevel", 0)
            val hasEvo = !icons?.optString("evolutionMedium", "").isNullOrEmpty()
            val hasHero = !icons?.optString("heroMedium", "").isNullOrEmpty()
            // API ставит evolutionLevel > 0 и у эво, и у героев: 1 = эво, 2 = герой.
            // Если у карты есть только один из двух вариантов иконки, берём его без догадок.
            val kind = when {
                name == AQ && el > 0 -> KIND_EVO            // эво Королевы лучниц
                name == BK && el > 0 -> KIND_HERO
                el <= 0 -> KIND_NORMAL
                hasHero && !hasEvo -> KIND_HERO
                hasEvo && !hasHero -> KIND_EVO
                el >= 2 -> KIND_HERO
                else -> KIND_EVO
            }
            slots.add(Slot(c, kind, name))
        }
        // Правила слотов: 1-й = эво или обычная; 2-й = герой или обычная; 3-й = герой, эво или обычная; остальные только обычные.
        // Эво Королевы лучниц занимает слот героя, поэтому 1-й слот при ней всегда обычная карта.
        val aqEvo = slots.any { it.name == AQ && it.kind == KIND_EVO }
        for ((i, s) in slots.withIndex()) {
            val isAq = s.name == AQ && s.kind == KIND_EVO
            if (isAq) { if (i > 2) s.kind = KIND_NORMAL; continue }
            when (i) {
                0 -> if (s.kind == KIND_HERO || aqEvo) s.kind = KIND_NORMAL
                // при эво Королевы лучниц в 3-м слоте во 2-м может стоять и эво
                1 -> if (s.kind == KIND_EVO && !(slots.getOrNull(2)?.let { it.name == AQ && it.kind == KIND_EVO } ?: false)) s.kind = KIND_NORMAL
                2 -> {}
                else -> s.kind = KIND_NORMAL
            }
        }
        for (s in slots) {
            val c = s.c
            val icons = c.optJSONObject("iconUrls")
            val api = when (s.kind) {
                KIND_EVO -> icons?.optString("evolutionMedium", "")
                KIND_HERO -> icons?.optString("heroMedium", "")
                else -> ""
            }.orEmpty().ifEmpty { icons?.optString("medium", "").orEmpty() }
            // Новые карты: если иконки нет в API, берём картинку из приложения
            val icon = when {
                s.name == AQ && s.kind == KIND_EVO -> ICON_AQ_EVO
                s.name == BK && s.kind == KIND_HERO -> ICON_BK_HERO
                else -> api
            }
            val cost = c.optInt("elixirCost", 0)
            if (cost > 0) { sum += cost; n++ }
            // API отдаёт уровень в шкале редкости (у эпиков 11 = 16 в игре): приводим к игровому через maxLevel
            val raw = c.optInt("level", 0); val mx = c.optInt("maxLevel", 0)
            val lvl = if (raw > 0 && mx > 0) (raw + LEVEL_CAP - mx).coerceIn(1, LEVEL_CAP) else 0
            cards.put(JSONObject().put("name", s.name).put("level", raw).put("lvl", lvl)
                .put("evo", s.kind == KIND_EVO).put("hero", s.kind == KIND_HERO).put("cost", cost).put("icon", icon))
        }
        val towers = JSONArray()
        me.optJSONArray("supportCards")?.let { for (i in 0 until it.length()) towers.put(it.getJSONObject(i).getString("name")) }
        val stats = try { parseStats(pf.get(2, TimeUnit.SECONDS)) } catch (_: Exception) { null }
        return JSONObject().put("player", me.optString("name")).put("clan", me.optJSONObject("clan")?.optString("name") ?: "")
            .put("stats", stats ?: JSONObject.NULL)
            .put("mode", b.optJSONObject("gameMode")?.optString("name") ?: "")
            .put("avg", if (n > 0) Math.round(sum * 10.0 / n) / 10.0 else JSONObject.NULL)
            .put("cards", cards).put("towers", towers).put("fromProfile", fromProfile).put("modeMiss", modeMiss).put("form", recentForm(log))
    }

    /** Колода по известному тегу (когда пользователь выбрал игрока из списка). */
    /** Результаты последних 5 завершённых боёв выбранного режима: ✅ победа, ❌ поражение (ничья не показывается). Первым идёт самый свежий. */
    private fun recentForm(log: org.json.JSONArray): String {
        // сначала бои выбранного режима; если их нет, то любые соревновательные (иначе при неверно выбранном режиме строка пустая)
        for (want in listOf(modeTypes(), setOf("pvp", "pathoflegend", "tournament", "challenge"))) {
            val sb = StringBuilder(); var n = 0
            for (j in 0 until log.length()) {
                if (n >= 5) break
                val b = log.optJSONObject(j) ?: continue
                if (b.optString("type", "").lowercase() !in want) continue
                val my = b.optJSONArray("team")?.optJSONObject(0)?.optInt("crowns", -1) ?: -1
                val op = b.optJSONArray("opponent")?.optJSONObject(0)?.optInt("crowns", -1) ?: -1
                if (my < 0 || op < 0 || my == op) continue
                sb.append(if (my > op) "✅" else "❌"); n++
            }
            if (sb.isNotEmpty()) return sb.toString()
        }
        return ""
    }

    fun deck(tag: String): JSONObject? { hardDeadline = System.currentTimeMillis() + 8_000; return lastDeck(tag) }

    /** Адреса иконок всех карт (обычные и эволюции), чтобы заранее положить их в кэш на телефоне. */
    fun cardIconUrls(): List<String> {
        val items = JSONObject(get("/cards")).optJSONArray("items") ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0 until items.length()) {
            val ic = items.optJSONObject(i)?.optJSONObject("iconUrls") ?: continue
            for (k in listOf("medium", "evolutionMedium", "heroMedium")) {
                val u = ic.optString(k, "")
                if (u.startsWith("https://")) out.add(u)
            }
        }
        return out.toList()
    }

    companion object {
        // Общее для всех поисков: клиент, потоки и кэши. Сам ApiClient создаётся заново на каждый поиск (см. freshApi в CaptureService),
        // поэтому режим, число под кланом, срок и флаг отмены у каждого поиска свои и не путаются при повторе и новом поиске.
        private val http = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).callTimeout(3, TimeUnit.SECONDS)
            .connectionPool(okhttp3.ConnectionPool(4, 10, TimeUnit.MINUTES)).build()
        // Запросы кланов и участников: не больше 6 одновременно, иначе прокси отвечает 429
        private val pool = Executors.newFixedThreadPool(6)
        // Пути поиска (клан, сайт) и профиль игрока идут отдельно от pool, чтобы запросы кланов их не вытесняли
        private val orch = Executors.newCachedThreadPool()
        private val cache = ConcurrentHashMap<String, Pair<Long, String>>()
        private val tagCache = ConcurrentHashMap<String, String>()
        /** Выбранные вручную игроки: сохраняются и после перезапуска. */
        @Volatile var picks: android.content.SharedPreferences? = null
        @Volatile private var lastKey = ""   // ник+клан последнего поиска
        private val dbgNotes = java.util.Collections.synchronizedList(ArrayList<String>())
        /** Максимальный уровень карты в игре (с ноября 2025 это 16). */
        const val LEVEL_CAP = 16

        private const val KIND_NORMAL = 0
        private const val KIND_EVO = 1
        private const val KIND_HERO = 2
        private const val AQ = "Archer Queen"
        private const val BK = "Barbarian King"
        /** Иконки лежат в assets/cards, оверлей получает их через shouldInterceptRequest (CaptureService). */
        const val ICON_HOST = "https://eurus.local/cards/"
        private const val ICON_AQ_EVO = ICON_HOST + "archer_queen_evo.png"
        private const val ICON_BK_HERO = ICON_HOST + "barbarian_king_hero.png"

        /** Разбор текста страницы поиска royaleapi.com: имя, тег, клан, «Banned». Запасной путь, если разбор по разметке не сработал. */
        fun parseSearchText(text: String): List<SitePlayer> {
            val tagRe = Regex("^#[0289PYLQGRJCUV]{3,12}$")
            val clanRe = Regex("^(.+?)\\s+#[0289PYLQGRJCUV]{3,12}$")
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val out = ArrayList<SitePlayer>()
            for (i in lines.indices) {
                if (!tagRe.matches(lines[i])) continue
                if (i >= 2 && tagRe.matches(lines[i - 2]) && !tagRe.matches(lines[i - 1])) continue // тег клана
                var banned = false
                var k = i - 1
                if (k >= 0 && lines[k].equals("Banned", true)) { banned = true; k-- }
                if (k < 0) continue
                var name = lines[k]
                if (name.endsWith(" Banned")) { banned = true; name = name.removeSuffix(" Banned").trim() }
                val l1 = lines.getOrNull(i + 1)
                val l2 = lines.getOrNull(i + 2)
                val clanName = when {
                    l1 == null || tagRe.matches(l1) -> ""
                    clanRe.matches(l1) -> clanRe.find(l1)!!.groupValues[1]
                    l2 != null && tagRe.matches(l2) -> l1
                    else -> ""
                }
                out.add(SitePlayer(name, lines[i], clanName, banned))
            }
            return out
        }
    }

    // Совпадение ника с учётом клана: бонус за тот же клан (или за «без клана», если клана нет)
    private fun rankSite(players: List<SitePlayer>, nicks: List<String>, clan: String, noClan: Boolean): List<Ranked> {
        val res = ArrayList<Ranked>()
        for (x in players) {
            if (x.banned) continue
            var s = 0.0
            for (n in nicks) { val v = TextUtil.nickSim(x.name, n); if (v > s) s = v }
            if (s < 0.5) continue
            val hasClan = x.clanName.isNotEmpty()
            var bonus = 0.0
            if (noClan) { if (!hasClan) bonus = 0.25 }
            else if (clan.isNotBlank() && hasClan && TextUtil.clanSim(x.clanName, clan) >= TextUtil.threshold(clan, 0.6)) bonus = 0.3
            res.add(Ranked(s + bonus, s, x))
        }
        return res.sortedByDescending { it.total }
    }

    // «Уверенное» совпадение для раннего выхода: почти точное имя и явный отрыв от остальных
    private fun strictTag(players: List<SitePlayer>, nicks: List<String>, clan: String, noClan: Boolean): String? {
        val ranked = rankSite(players, nicks, clan, noClan)
        val top = ranked.firstOrNull() ?: return null
        val n0 = nicks.firstOrNull() ?: return null
        return if (top.sim >= maxOf(0.9, TextUtil.threshold(n0, 0.8)) && (ranked.size == 1 || top.total - ranked[1].total >= 0.12)) top.p.tag else null
    }

    // Уже найденные игроки: повторная встреча с тем же соперником открывается без поиска
    private fun cacheKey(nicks: List<String>, clans: List<String>): String {
        val n = TextUtil.skeleton(nicks.firstOrNull() ?: "")
        return if (n.length < 3) "" else n + "|" + TextUtil.skeleton(clans.firstOrNull() ?: "")
    }

    // Число под строкой клана на экране совпадает с кубками игрока строго (без допуска): до 14000 кубков число то же, от 14000 до 14500
    // показывается кубки минус 14000, от 14500 до 15000 кубки минус 14500.
    // В игре после 14000 кубков число на экране идёт заново с 0 до 500, а API отдаёт таким игрокам ровно 14000 (проверено по логам):
    // число до 500 включительно подходит игроку с 14000 и больше, выбрать одного из них по числу нельзя, решает сходство ника.
    private fun trophyFits(n: Int, t: Int): Boolean {
        if (t < 0) return false
        if (n <= 500 && t >= 14000) return true
        val shownT = if (t < 14000) t else if (t < 14500) t - 14000 else t - 14500
        return shownT == n
    }

    // Проверка найденного игрока по числу: true или false, если число подходит или нет; null, если сверять нечем.
    // В лиге число это медали (до 4000), они берутся из профиля.
    private fun numberFits(n: Int, stats: JSONObject?): Boolean? {
        if (stats == null) return null
        if (mode == "tournament" || mode == "challenge") return null   // кубки турнира и испытания в профиле не хранятся: сверить нечем
        val t = stats.optInt("trophies", -1); val med = stats.optInt("medals", -1); val league = stats.optInt("league", 0)
        // в лигах без медалей на экране «Лига N»: читается одна цифра. Совпавшая лига игрока не подтверждает (таких много),
        // а несовпавшая отсеивает
        if (mode == "league" && n in 1..7) return if (league > 0 && league != n) false else null
        if (t < 0 && med < 0) return null
        if (mode == "trophies") return if (t < 0) null else trophyFits(n, t)
        if (trophyFits(n, t)) return true
        if (n <= 4000) {
            if (med >= 0 && med == n) return true
            if (med < 0 && league > 0) return null   // игрок в лиге, а медалей в профиле нет: сверить нечем
        }
        return false
    }

    // Лига, число это медали, а в профиле их нет (или профиль не загрузился): сверить нечем
    private fun noMedals(n: Int, stats: JSONObject?): Boolean =
        mode == "league" && n in 8..4000 && (stats == null || stats.optInt("medals", -1) < 0)

    // Ник почти точно и клан совпали с прочитанными на экране
    private fun sameNickClan(name: String, clan: String, nicks: List<String>, clans: List<String>): Boolean =
        clan.isNotBlank() && clan != "—" && nicks.any { TextUtil.nickSim(name, it) >= 0.9 } &&
            clans.any { TextUtil.clanSim(clan, it) >= TextUtil.threshold(it, 0.6) }

    // Кубки и лига: игрок показывается, только если число в профиле подходит. «Лига N» сравнивается по номеру лиги
    private fun strictFits(n: Int, stats: JSONObject?): Boolean = when {
        mode != "trophies" && mode != "league" -> true
        mode == "league" && n in 1..7 -> stats?.optInt("league", 0) == n
        else -> numberFits(n, stats) == true
    }

    private class Round(val tag: String?, val choices: List<Choice>, val diag: List<String>, val cf: Boolean, val alts: List<String> = emptyList(), val incomplete: Boolean = false)

    /**
     * Один круг поиска игрока: клан и сайт идут параллельно, побеждает первый уверенный ответ.
     * Клан прочитан: сначала ищем через API, сайт стартует, если клан не нашёл игрока или не ответил за 3 с.
     * Клан не прочитан или игрок без клана: сайт стартует сразу.
     * Круг заканчивается, когда есть победитель, оба пути закончились или наступил searchDeadline.
     */
    /** Тег клана из неточных чтений строки клана: перебираем варианты (до 30) и проверяем, какой из них существует. */
    private fun recoverClanTag(reads: List<String>): String? {
        val cand = LinkedHashSet<String>()
        for (r in reads) { for (v in TextUtil.tagVariants(r, 18)) { cand.add(v); if (cand.size >= 30) break }; if (cand.size >= 30) break }
        if (cand.isEmpty()) return null
        val cs = ExecutorCompletionService<String?>(pool)
        val futs = cand.map { t -> cs.submit(Callable<String?> { if (cancelled) null else try { if (clanByTag(t) != null) t else null } catch (_: Exception) { null } }) }
        var res: String? = null
        for (k in cand.indices) { val r = try { cs.take().get() } catch (_: Exception) { null }; if (r != null) { res = r; break } }
        for (f in futs) f.cancel(true)
        dbgNotes.add("тег клана без #: проверено ${cand.size}, " + (res?.let { "найден $it" } ?: "не найден"))
        return res
    }

    /** Лига: число на экране = кубки Path of Legends, они есть в профиле. Из кандидатов берём того, у кого оно совпало (если такой один). */
    private fun pickByLeagueNumber(cands: List<Choice>, shown: Int): String? {
        val top = cands.sortedByDescending { it.score }.distinctBy { it.tag }.take(8)
        if (top.isEmpty()) return null
        val futs = top.map { c -> orch.submit(Callable<Pair<String, Boolean?>> {
            val d = try { lastDeck(c.tag) } catch (_: Exception) { null }
            c.tag to (d?.let { numberFits(shown, it.optJSONObject("stats")) })
        }) }
        val ok = ArrayList<String>()
        for (f in futs) { val r = try { f.get(3, TimeUnit.SECONDS) } catch (_: Exception) { null } ?: continue; if (r.second == true) ok.add(r.first) }
        for (f in futs) f.cancel(true)
        return if (ok.size == 1) ok[0] else null
    }

    private fun round(nicks: List<String>, clansIn: List<String>, noClan: Boolean, clanTag: String?, searchDeadline: Long,
                      site: (List<String>, (List<SitePlayer>) -> Boolean) -> SiteOut?): Round {
        val clans = TextUtil.cleanClans(clansIn).flatMap { c -> listOfNotNull(c, TextUtil.clanFix(c)) }.distinct()
        val diag = java.util.Collections.synchronizedList(ArrayList<String>())
        val choices = java.util.Collections.synchronizedList(ArrayList<Choice>())
        val clan0 = clans.firstOrNull() ?: ""
        val qs = TextUtil.queryVariants(nicks)
        val haveClan = clanTag != null || clan0.isNotEmpty()
        val winner = AtomicReference<String?>(null)
        val cfFlag = AtomicBoolean(false)
        val siteFail = AtomicBoolean(false)
        val clanErr = AtomicReference<Exception?>(null)
        val fatal = AtomicReference<Exception?>(null)
        val alts = java.util.Collections.synchronizedList(ArrayList<String>())  // запасные игроки (тёзки), если у главного нет колоды
        val clanDone = CountDownLatch(1)
        val events = LinkedBlockingQueue<Int>()
        if (!haveClan) clanDone.countDown()

        // Путь 1: клан -> участники (по тегу, если в строке клана прочитан тег; иначе по названию)
        val clanF: Future<*>? = if (!haveClan) null else orch.submit(Runnable {
            try {
                if (clanTag != null) {
                    val ref = clanByTag(clanTag)
                    if (ref != null) {
                        val hit = scanClans(nicks, listOf(ref))
                        diag.add(Lang.t("d_tag", ref.tag.removePrefix("#"), hit.members))
                        if (hit.tag != null) { winner.compareAndSet(null, hit.tag); alts.addAll(hit.alts) } else choices.addAll(hit.choices)
                    } else diag.add(Lang.t("d_tag", clanTag, 0))
                }
                var anyClans = clanTag != null
                if (winner.get() == null) for (c in clans.take(3)) {
                    var hit = scanClans(nicks, clanCandidates(c))
                    diag.add(Lang.t("d_clan", c.take(14), hit.clans, hit.members))
                    if (hit.clans > 0) anyClans = true
                    // Число от 1000 уверенно выбирает игрока, но в первых 15 кланах его нет: у названия много однофамильцев, смотрим следующие (до 40)
                    if (hit.tag == null && hit.clans >= 15 && !cancelled) {
                        val big = mode == "trophies" && (shownNum ?: 0) >= 1000   // такое число выбирает игрока точно: можно смотреть до 100 кланов
                        var seenClans = 0; var seenMembers = 0
                        for (part in clanCandidates(c, if (big) 100 else 40, true).drop(15).chunked(25)) {
                            if (cancelled || winner.get() != null || hardDeadline - System.currentTimeMillis() < 1_500) break
                            val h2 = scanClans(nicks, part)
                            seenClans += h2.clans; seenMembers += h2.members
                            if (h2.tag != null) { hit = h2; break }
                        }
                        if (seenClans > 0) diag.add(Lang.t("d_clan", c.take(14), seenClans, seenMembers))
                    }
                    if (hit.tag != null) { winner.compareAndSet(null, hit.tag); alts.addAll(hit.alts); break }
                    choices.addAll(hit.choices)
                }
                // По названию ни одного клана: возможно, в строке клана тег без «#» (корейская подпись «클랜 #Q2P0QCYJ» и т. п.)
                if (winner.get() == null && !anyClans && !cancelled) {
                    val rt = recoverClanTag(clansIn)
                    val ref = rt?.let { clanByTag(it) }
                    if (ref != null) {
                        val hit = scanClans(nicks, listOf(ref))
                        diag.add(Lang.t("d_tag", ref.tag.removePrefix("#"), hit.members))
                        if (hit.tag != null) { winner.compareAndSet(null, hit.tag); alts.addAll(hit.alts) } else choices.addAll(hit.choices)
                    }
                }
            } catch (e: Exception) {
                if (e !is InterruptedException) {
                    clanErr.set(e)
                    val m = e.message ?: ""
                    if (m.startsWith("API 401") || m.startsWith("API 403")) fatal.set(e) // токен или IP не подходят: ждать сайт бессмысленно
                }
            } finally {
                clanDone.countDown()
                events.offer(1)
            }
        })

        // Путь 2: сайт. Если клан известен, сайт только запасной путь: ждём клан (до 6 с), и если API игрока там не нашёл, идём на сайт.
        // Сайт royaleapi.com блокирует частые запросы (Cloudflare 1015), поэтому за один поиск страница грузится не больше двух раз.
        val siteF: Future<*>? = if (qs.isEmpty()) null else orch.submit(Runnable {
            try {
                if (haveClan) clanDone.await(2_500, TimeUnit.MILLISECONDS)
                if (winner.get() != null || cancelled) return@Runnable
                val out = site(qs) { ps -> strictTag(ps, nicks, clan0, noClan) != null }
                if (winner.get() != null) return@Runnable
                if (out == null || out.cf) {
                    val isCf = out != null && out.cf
                    cfFlag.set(isCf)
                    if (!haveClan) siteFail.set(true)   // при известном клане сайт запасной: его сбой не повод повторять поиск снова и снова
                    diag.add(Lang.t(if (isCf) "d_cf" else "d_nosite"))
                    // Путь 3 (запасной): ник среди топа Path of Legends
                    val t = nicks.firstOrNull()?.let { findTagByNick(it) }
                    if (t != null) winner.compareAndSet(null, t)
                } else {
                    diag.add(out.note)
                    val ranked = rankSite(out.players, nicks, clan0, noClan)
                    val top = ranked.firstOrNull()
                    if (top != null && top.sim >= TextUtil.threshold(nicks[0], 0.8) &&
                        (ranked.size == 1 || top.total - ranked[1].total >= 0.12)) {
                        winner.compareAndSet(null, top.p.tag)
                        for (r in ranked.drop(1).take(3)) if (r.sim >= maxOf(0.85, top.sim - 0.06)) alts.add(r.p.tag)
                    } else {
                        for (r in ranked.take(6)) if (r.sim >= 0.6) choices.add(Choice(r.p.name, r.p.clanName, r.p.tag, r.total))
                    }
                }
            } catch (_: Exception) {
            } finally {
                events.offer(2)
            }
        })

        val expected = (if (clanF != null) 1 else 0) + (if (siteF != null) 1 else 0)
        var got = 0
        var late = false
        while (got < expected && winner.get() == null && fatal.get() == null && !cancelled) {
            val left = searchDeadline - System.currentTimeMillis()
            if (left <= 0) { late = true; break }
            if (events.poll(minOf(left, 200L), TimeUnit.MILLISECONDS) != null) got++
        }
        clanF?.cancel(true); siteF?.cancel(true)
        fatal.get()?.let { throw (it as? RuntimeException ?: RuntimeException(it.message ?: Lang.t("e_api"))) }
        val ch = synchronized(choices) { ArrayList(choices) }
        // ошибка API (токен, лимиты, сеть) показывается, только если больше ничего не нашлось
        val ce = clanErr.get()
        if (winner.get() == null && ch.isEmpty() && ce != null) throw (ce as? RuntimeException ?: RuntimeException(ce.message ?: Lang.t("e_api")))
        val dg = synchronized(diag) { ArrayList(diag) }
        if (late && winner.get() == null) dg.add(Lang.t("d_late"))
        return Round(winner.get(), ch, dg, cfFlag.get(), synchronized(alts) { ArrayList(alts) }, late || siteFail.get())
    }

    /**
     * nicks / clans: варианты распознавания от лучшего к худшему. clans пуст, если у игрока нет клана.
     * site(запросы): поиск на royaleapi.com; первый запрос загружается страницей, остальные идут из неё одновременно.
     * searchDeadline: когда прекращаем искать игрока (после этого отдаём лучшее, что есть); finalDeadline: когда прекращаем любые запросы.
     * more: перечитанные другими распознавателями варианты ника (готовятся параллельно поиску). Если по основным вариантам
     * игрок не найден и время осталось, поиск повторяется с ними в том же вызове.
     */
    fun remember(tag: String) {
        if (lastKey.isEmpty() || tag.isEmpty()) return
        tagCache[lastKey] = tag
        picks?.let { p ->
            val e = p.edit()
            if (p.all.size >= 500) e.clear()
            e.putString(lastKey, tag).apply()
        }
    }

    fun lookup(nicksRead: List<String>, clansRead: List<String>, noClan: Boolean, clanTag: String?,
               searchDeadline: Long, finalDeadline: Long, more: Future<Extra>?, shown: Int?,
               site: (List<String>, (List<SitePlayer>) -> Boolean) -> SiteOut?): Outcome {
        // значки вокруг ника читаются буквой (♡JORGE -> VJORGE), а буквы вразрядку (L O O O O) надо склеить
        val cleaned = nicksRead.flatMap { n ->
            val t = n.trim().trim { !it.isLetterOrDigit() }
            listOfNotNull(
                t.replace(" ", "").takeIf { Regex("(\\S )+\\S").matches(t) && t.length >= 5 },
                Regex("^[oOvV] ?(?=\\p{Lu}{3})").find(t)?.let { t.substring(it.value.length) },
                t.takeIf { it != n && it.length >= 3 })
        }
        val nicks = (nicksRead + cleaned).filter { it.isNotBlank() }.distinct()
        // «099» это обрезанное «09999»: если другое прочтение начинается с первого и длиннее, ищем сначала по нему
        val first = clansRead.firstOrNull() ?: ""
        val fuller = clansRead.drop(1).firstOrNull { first.length >= 2 && it.length > first.length &&
            (it.startsWith(first) || (it.endsWith(first) && it.dropLast(first.length).trim().let { p -> p.isNotEmpty() && p.all { ch -> ch.isDigit() } })) }
        val ordered = if (fuller == null) clansRead else listOf(fuller) + clansRead.filter { it != fuller }
        // «_» часто читается точкой или пропадает (Clash_UA): в конец списка добавляем варианты с подчёркиванием
        val underscored = ordered.map { it.replace(Regex("(?<=\\p{L})[.](?=\\p{L})"), "_").replace(Regex("(?<=\\p{Ll})(?=\\p{Lu}{2})"), "_") }
        val clans = (ordered + underscored).distinct()
        hardDeadline = finalDeadline
        cancelled = false
        shownNum = shown
        val ckey = cacheKey(nicks, clans)
        lastKey = ckey
        if (ckey.isNotEmpty()) (tagCache[ckey] ?: picks?.getString(ckey, null))?.let { t ->
            val d = try { lastDeck(t) } catch (_: Exception) { null }
            if (d != null && (shown == null || numberFits(shown, d.optJSONObject("stats")) != false ||
                    noMedals(shown, d.optJSONObject("stats")))) return Outcome(d, emptyList(), Lang.t("d_mem"))
            if (d != null) tagCache.remove(ckey)   // число на экране не совпало: запомненный игрок не тот
        }
        val r1 = round(nicks, clans, noClan, clanTag, searchDeadline, site)
        var tag = r1.tag
        var found: List<Choice> = r1.choices
        var diag: List<String> = r1.diag
        var cf = r1.cf
        var used: List<String> = emptyList()
        var alts: List<String> = r1.alts
        var incomplete = r1.incomplete
        if (tag == null && more != null) {
            val left = searchDeadline - System.currentTimeMillis()
            if (left > 2500) {
                val extra = try { more.get(minOf(left - 2000, 2500L), TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
                if (extra != null && (extra.nicks.isNotEmpty() || extra.clans.isNotEmpty())) {
                    val allN = (extra.nicks + nicks).take(4)
                    val allC = if (noClan) clans else (extra.clans + clans).distinctBy { TextUtil.skeleton(it) }.take(3)
                    val r2 = round(allN, allC, noClan, clanTag, searchDeadline, site)
                    diag = diag + r2.diag
                    cf = cf || r2.cf
                    if (r2.tag != null || r2.choices.isNotEmpty()) { tag = r2.tag; found = r2.choices; used = allN; alts = r2.alts }
                    incomplete = incomplete || r2.incomplete
                }
            }
        }
        if (tag == null && shown != null && mode == "league" && found.isNotEmpty()) {
            val lg = pickByLeagueNumber(found, shown)   // без лямбды: tag нельзя менять внутри замыкания, иначе проверки tag != null ниже перестают работать
            if (lg != null) { tag = lg; dbgNotes.add("Лига: игрок выбран по числу $shown (кубки Path of Legends)") }
        }
        fun otherAbc(s: String) = s.filter {
            Character.UnicodeScript.of(it.code) in setOf(Character.UnicodeScript.HANGUL, Character.UnicodeScript.HAN,
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.ARABIC,
                Character.UnicodeScript.HEBREW, Character.UnicodeScript.THAI)
        }.toSet()
        val mixed = nicks.filter { n -> n.count { it in 'a'..'z' || it in 'A'..'Z' } >= 3 && otherAbc(n).size >= 2 }
        // вторая часть должна прочитаться в основном варианте или хотя бы дважды, иначе это может быть мусор
        val needPart = mixed.size >= 2 || mixed.firstOrNull() == nicks.firstOrNull() && mixed.isNotEmpty()
        val secondPart = mixed.flatMap { otherAbc(it) }.toSet()
        fun hasBothParts(name: String) = !needPart || name.any { it in secondPart }
        var deck = tag?.let { lastDeck(it) }
        // У найденного игрока пустая история боёв: вероятно, это тёзка из соседнего клана. Пробуем следующих по сходству.
        if (deck == null && tag != null) for (a in alts) {
            if (a == tag) continue
            val d = try { lastDeck(a) } catch (_: Exception) { null }
            if (d != null) { deck = d; tag = a; break }
        }
        // Проверка по числу под кланом (кубки или медали): если у найденного игрока такого числа быть не может, это не тот игрок
        var numNote: String? = null
        var verified = false
        if (shown != null && deck != null) {
            val ok = numberFits(shown, deck.optJSONObject("stats"))
            // В турнирах и некоторых режимах на экране число, не связанное с кубками профиля (например, турнирные кубки): игрока с
            // почти точно совпавшим именем (от 0,9) число не отклоняет.
            val readNicks = if (used.isNotEmpty()) used else nicks
            val pname = deck.optString("player")
            val nameSim = readNicks.maxOfOrNull { TextUtil.nickSim(pname, it) } ?: 0.0
            val dClan = deck.optString("clan")
            val wrongClan = shown >= 1000 && mode == "trophies" &&
                (if (noClan) dClan.isNotBlank() else clans.isNotEmpty() && clans.none { TextUtil.clanSim(dClan, it) >= TextUtil.threshold(it, 0.6) })
            if (ok == false && (nameSim < 0.9 || wrongClan)) {
                val bad = tag
                var d2: JSONObject? = null; var t2: String? = null
                for (a in alts) {
                    if (a == bad) continue
                    val d = try { lastDeck(a) } catch (_: Exception) { null } ?: continue
                    if (numberFits(shown, d.optJSONObject("stats")) != false) { d2 = d; t2 = a; break }
                }
                if (d2 != null) { deck = d2; tag = t2; verified = true }
                else if (nameSim >= 0.75 && shown >= 1000 && !wrongClan) { deck.put("numMiss", true) }   // ник почти совпал, а число нет (возможно, выбран не тот режим): колоду показываем с пометкой
                else { numNote = Lang.t("d_numbad", shown); found = listOf(Choice(pname, deck.optString("clan"), tag ?: "", nameSim)); deck = null; tag = null }
            } else verified = ok == true
        }
        var nsim = 1.0
        if (deck != null) {
            val pn = deck.optString("player")
            nsim = (if (used.isNotEmpty()) used else nicks).maxOfOrNull { TextUtil.nickSim(pn, it) } ?: 0.0
            dbgNotes.add("сходство ника с найденным «$pn»: " + String.format(java.util.Locale.US, "%.2f", nsim) + if (verified) ", число подтвердило" else "")
            // Слабое сходство без подтверждения числом: это вероятнее тёзка из того же клана, показываем список «Кто это?»
            // Число не спасает совсем непохожий ник (оно совпадает и у соклановцев). Разные цифры в никах (jaco04 и Jacop10) это разные игроки.
            val readDigits = (nicks.firstOrNull() ?: "").filter { it.isDigit() }
            val nameDigits = pn.filter { it.isDigit() }
            val otherDigits = !verified && readDigits.length >= 2 && nameDigits.length >= 2 && readDigits != nameDigits
            // Числа на экране нет, проверить нечем: для латинского ника нужно сходство от 0.85 (Felal и fersito это 0.73).
            // Исключение: прочитано начало ника целиком (Eat DaBis у Eat_Da_Biscuit).
            val weak = !verified && shown == null && nsim < 0.85 &&
                (nicks.firstOrNull() ?: "").any { it in 'a'..'z' || it in 'A'..'Z' } &&
                nicks.none { n -> TextUtil.core(n).let { r -> r.length >= 5 && TextUtil.core(pn).startsWith(r) &&
                    pn.count { it.isDigit() } <= n.count { it.isDigit() } } }
            val main = nicks.firstOrNull() ?: ""
            val otherScript = !verified && main.count { it in '\u0400'..'\u04FF' } >= 3 &&
                pn.none { it in '\u0400'..'\u04FF' } && TextUtil.nickSim(pn, main) < 0.7
            val scrap = TextUtil.core(pn).length <= 2 && TextUtil.core(pn) != TextUtil.core(main)
            // число не подтвердило игрока: нужно сходство не меньше 0.75
            val unsure = !verified && nsim < TextUtil.threshold(main, 0.75)
            // первые слова ника совпали, а вторые совсем разные (Papi Ares и Papi Yeison): это другой игрок даже при совпавшем числе
            fun words(s: String) = s.split(Regex("[\\s_]+")).map { TextUtil.core(it) }.filter { it.length >= 3 }
            val foundWords = words(pn)
            val pairs = nicks.map { words(it) }.filter { it.size >= 2 }
            val otherWord = foundWords.size >= 2 && pairs.isNotEmpty() &&
                pairs.all { TextUtil.sim(it[0], foundWords[0]) >= 0.7 && TextUtil.sim(it[1], foundWords[1]) < 0.5 }
            val foreign = otherWord || otherScript || scrap || otherDigits || nsim < TextUtil.threshold(main, 0.45)
            // значки над буквами читаются с обеих сторон и ни одного общего нет (ÂNDRËS и Andrés): это другой игрок
            fun marks(s: String): Set<String> = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
                .let { t -> (1 until t.length).filter { Character.getType(t[it]) == Character.NON_SPACING_MARK.toInt() && t[it - 1] in 'a'..'z' }.map { t.substring(it - 1, it + 1) }.toSet() }
            val foundMarks = marks(pn)
            val otherMarks = !verified && foundMarks.isNotEmpty() &&
                nicks.any { val m = marks(it); m.size >= 2 && m.intersect(foundMarks).isEmpty() }
            val fromClan = tag != null && tag == looseTag
            val deckClan = deck.optString("clan")
            val otherClan = !verified && !noClan && !fromClan &&
                (clans.firstOrNull() ?: "").count { it in 'a'..'z' || it in 'A'..'Z' || it.isDigit() } >= 4 &&
                clans.none { TextUtil.clanSim(deckClan, it) >= TextUtil.threshold(it, 0.5) }
            if (fromClan) {
                // найден в клане с экрана: сходство ника здесь не проверяем
            } else if (!hasBothParts(pn)) {
                found = emptyList(); deck = null; tag = null
            } else if (foreign || weak || unsure || otherMarks || otherClan) {
                found = if (!foreign && nsim >= 0.7) listOf(Choice(pn, deck.optString("clan"), tag ?: "", nsim, maybe = true)) else emptyList()
                deck = null; tag = null
            }
        }
        if (deck != null && tag != null && ckey.isNotEmpty() && (shown == null || verified) && (verified || nsim >= 0.6)) {
            if (tagCache.size > 200) tagCache.clear()
            tagCache[ckey] = tag
        }
        dbgNotes.add("режим=$mode число=${shown ?: "нет"}")
        deck?.let { d -> d.optJSONObject("stats")?.let { dbgNotes.add("найден ${d.optString("player")}: кубки в API ${it.optInt("trophies", -1)}, клан ${d.optString("clan")}") } }
        val dg = ArrayList(diag)
        if (numNote != null) dg.add(numNote)
        if (tag != null && deck == null) dg.add(Lang.t("err_nobattles"))
        val got = deck
        if (got != null && tag != looseTag && !noClan &&
            (clans.firstOrNull() ?: "").count { it in 'a'..'z' || it in 'A'..'Z' } >= 4 &&
            clans.none { TextUtil.clanSim(got.optString("clan"), it) >= TextUtil.threshold(it, 0.5) }) {
            found = listOf(Choice(got.optString("name"), got.optString("clan"), tag ?: "", 1.0, maybe = true)); deck = null; tag = null
        }
        // найденная колода: число на экране обязано подходить, а при «нет клана» игрок не должен быть в клане
        deck?.let { dk ->
            val wrongNum = shown != null && parseStats(getOrNull("/players/${enc(tag ?: "")}")).let { st ->
                !strictFits(shown, st) && !(!noClan && noMedals(shown, st) &&
                    sameNickClan(dk.optString("player"), dk.optString("clan"), nicks + used, clans))
            }
            val hasClan = dk.optString("clan").let { it.isNotBlank() && it != "—" && !TextUtil.isNoClan(listOf(it)) }
            if (wrongNum || (noClan && hasClan)) { found = emptyList(); deck = null; tag = null }
        }
        var real = found.filter { !it.roster }.sortedByDescending { it.score }.distinctBy { it.tag }
        var roster = found.filter { it.roster }.distinctBy { it.tag }
        // на экране «нет клана»: игроков с кланом убираем (если без клана никого нет, список остаётся как был)
        if (noClan) {
            fun free(l: List<Choice>) = l.filter { it.clan.isBlank() || it.clan == "—" || TextUtil.isNoClan(listOf(it.clan)) }
            real = free(real); roster = free(roster)
        }
        real = real.filter { hasBothParts(it.name) }
        roster = roster.filter { hasBothParts(it.name) }
        // список участников клана: для латинского ника тоже без совсем непохожих
        if ((nicks.firstOrNull() ?: "").count { it in 'a'..'z' || it in 'A'..'Z' } >= 3)
            roster = roster.filter { c -> nicks.any { TextUtil.nickSim(c.name, it) >= TextUtil.threshold(it, 0.45) } }
        // совсем непохожие ники в список не попадают (сомнительный, «возможно, он», остаётся и стоит первым)
        val readNicks = nicks + used
        real = real.filter { c -> c.maybe || readNicks.any { TextUtil.nickSim(c.name, it) >= TextUtil.threshold(it, 0.45) } }
            .sortedByDescending { it.maybe }
        // клан на экране: игроки из похожего клана (и сомнительный «возможно, он») идут первыми, остальные прячутся под «Показать всех»
        fun free(c: Choice) = c.clan.isBlank() || c.clan == "—" || TextUtil.isNoClan(listOf(c.clan))
        val anyFree = real.any { free(it) }
        fun inClan(c: Choice) = c.maybe || noClan || (clans.isEmpty() && (!anyFree || free(c))) ||
            (c.clan.isNotBlank() && c.clan != "—" && clans.any { TextUtil.clanSim(c.clan, it) >= TextUtil.threshold(it, 0.6) })
        real = real.sortedByDescending { inClan(it) }
        // число на экране (кубки, медали или лига): убираем тех, у кого оно в профиле не подходит
        if (deck == null && shown != null) {
            fun byNumber(l: List<Choice>): List<Choice> {
                val end = System.currentTimeMillis() + 4_000L
                val kept = ArrayList<Choice>()
                var checked = 0
                for (part in l.take(40).chunked(10)) {
                    if (cancelled || System.currentTimeMillis() >= end) break
                    val futs = part.map { c -> orch.submit(Callable<Boolean?> {
                        try {
                            val st = parseStats(getOrNull("/players/${enc(c.tag)}"))
                            strictFits(shown, st) || (!noClan && noMedals(shown, st) && sameNickClan(c.name, c.clan, nicks + used, clans))
                        } catch (_: Exception) { null }
                    }) }
                    part.forEachIndexed { i, c ->
                        val fit = try { futs[i].get(maxOf(1L, end - System.currentTimeMillis()), TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
                        if (fit == true) kept.add(c)
                    }
                    for (f in futs) f.cancel(true)
                    checked += part.size
                }
                return kept   // непроверенные и неподходящие не показываются
            }
            if (real.isNotEmpty()) real = byNumber(real) else roster = byNumber(roster)
        }
        val (mine, rest) = real.partition { inClan(it) }
        val uniq = if (real.isNotEmpty()) mine.take(4)
            else roster.take(12)
        return Outcome(deck, if (deck != null) emptyList() else uniq, dg.joinToString(" · "), cf, used, tag != null && deck == null, incomplete)
    }
}
