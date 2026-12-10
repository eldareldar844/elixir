package app.eurus.cr

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ApiClient(private val token: String) {
    /** Вариант на выбор, если уверенного совпадения нет. */
    class Choice(val name: String, val clan: String, val tag: String, val score: Double)
    /** deck != null: игрок найден. Иначе choices (до 4 вариантов) и diag (что происходило при поиске). */
    class Outcome(val deck: JSONObject?, val choices: List<Choice>, val diag: String, val cf: Boolean = false)
    class SitePlayer(val name: String, val tag: String, val clanName: String, val banned: Boolean)
    /** cf = сайт просит проверку Cloudflare (игроков нет, нужна ручная проверка). */
    class SiteOut(val players: List<SitePlayer>, val note: String, val cf: Boolean = false)

    private class Mem(val name: String, val tag: String, val clanName: String, val strong: Boolean)
    private class ClanRef(val tag: String, val name: String, val strong: Boolean)
    private class ClanHit(val tag: String?, val choices: List<Choice>, val clans: Int, val members: Int)
    private class Ranked(val total: Double, val sim: Double, val p: SitePlayer)

    private val base = "https://proxy.royaleapi.dev/v1"
    private val http = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).build()
    private val pool = Executors.newFixedThreadPool(8)
    private val cache = ConcurrentHashMap<String, Pair<Long, String>>()

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // Один повтор при обрыве связи или таймауте; ошибки самого API (403, 404...) не повторяем
    private fun get(path: String): String {
        cache[path]?.let { if (System.currentTimeMillis() - it.first < 300_000) return it.second }
        var last: java.io.IOException? = null
        for (attempt in 0 until 2) {
            try {
                val req = Request.Builder().url(base + path)
                    .header("Authorization", "Bearer ${token.filter { !it.isWhitespace() }}")
                    .header("User-Agent", "eurus-cr/0.1").header("Accept", "application/json").build()
                http.newCall(req).execute().use { r ->
                    val body = r.body!!.string()
                    if (!r.isSuccessful) {
                        val why = try { JSONObject(body).optString("reason") + " " + JSONObject(body).optString("message") } catch (_: Exception) { "" }
                        throw RuntimeException("API ${r.code} ${why.trim()} $path".take(120))
                    }
                    cache[path] = System.currentTimeMillis() to body
                    return body
                }
            } catch (e: java.io.IOException) {
                last = e
            }
        }
        throw RuntimeException(Lang.t("e_net", last?.message ?: Lang.t("e_drop")))
    }

    // 404 и 400 не считаем фатальной ошибкой: просто «ничего не найдено»
    private fun getOrNull(path: String): String? =
        try { get(path) } catch (e: RuntimeException) {
            if (e.message?.contains("API 404") == true || e.message?.contains("API 400") == true) null else throw e
        }

    // Все кланы с похожим названием (до 3 страниц по 100 на запрос), лучшие по сходству и размеру, не больше 80.
    // Запросы: целое название, самое длинное слово, начало 6 и 4 символа и т.д.; как только найден почти точный клан, остальные запросы не нужны.
    private fun clanCandidates(clan: String): List<ClanRef> {
        val thr = TextUtil.threshold(clan, 0.6)
        val found = ArrayList<Pair<Double, JSONObject>>()
        val seen = HashSet<String>()
        for (q in TextUtil.clanQueryVariants(clan)) {
            var strongHere = false
            var after: String? = null
            for (page in 0 until 3) {
                val path = "/clans?name=${enc(q)}&limit=100" + (if (after != null) "&after=${enc(after)}" else "")
                val body = getOrNull(path) ?: (if (page == 0) getOrNull("/clans?name=${enc(q)}&limit=10") else null) ?: break
                val obj = JSONObject(body)
                val items = obj.getJSONArray("items")
                for (i in 0 until items.length()) {
                    val c = items.getJSONObject(i)
                    val cs = TextUtil.sim(c.getString("name"), clan)
                    if (cs >= thr && seen.add(c.getString("tag"))) { found.add(cs to c); if (cs >= 0.85) strongHere = true }
                }
                val cursor = obj.optJSONObject("paging")?.optJSONObject("cursors")?.optString("after", "") ?: ""
                after = if (cursor.isEmpty()) null else cursor
                if (items.length() < 100 || after == null) break
            }
            if (strongHere) break
        }
        return found
            .sortedWith(compareByDescending<Pair<Double, JSONObject>> { it.first }.thenByDescending { it.second.optInt("members") })
            .take(80).map { ClanRef(it.second.getString("tag"), it.second.getString("name"), it.first >= 0.85) }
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
            for (ch in TextUtil.TAG_ALPHA) cs.submit(Callable<ClanRef?> { try { one(tag + ch) } catch (_: Exception) { null } })
            for (k in 0 until TextUtil.TAG_ALPHA.length) { val r = try { cs.take().get() } catch (_: Exception) { null }; if (r != null) return r }
        }
        return null
    }

    // Участники найденных кланов проверяются параллельно; как только есть уверенное совпадение, остальных не ждём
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
                        out.add(Mem(m.getString("name"), m.getString("tag"), c.name, c.strong))
                    }
                }
                out
            }))
        }
        var best = 0.0; var bestTag: String? = null
        val scored = ArrayList<Pair<Double, Mem>>()
        var members = 0
        var err: Exception? = null
        for (k in clans.indices) {
            val list = try { cs.take().get() } catch (e: Exception) { err = e; continue }
            for (m in list) {
                members++
                var top = 0.0
                for (n in nicks) {
                    val s = TextUtil.sim(m.name, n)
                    if (s > top) top = s
                    if (s >= TextUtil.threshold(n, 0.7) && s > best) { best = s; bestTag = m.tag }
                }
                if (top >= 0.55) scored.add(top to m)
            }
            if (best >= 0.92) break
        }
        for (f in futs) f.cancel(true) // уверенное совпадение найдено: оставшиеся кланы не проверяем
        val e0 = err
        if (bestTag == null && members == 0 && e0 != null) throw RuntimeException(e0.cause?.message ?: e0.message ?: Lang.t("e_api"))
        if (bestTag != null) return ClanHit(bestTag, emptyList(), clans.size, members)
        val sorted = scored.sortedByDescending { it.first }
        // ник прочитан плохо, но в клане с почти точным названием один участник заметно ближе остальных
        if (nicks.any { TextUtil.core(it).length >= 4 } && sorted.isNotEmpty() && sorted[0].second.strong &&
            sorted[0].first >= 0.55 && (sorted.size == 1 || sorted[0].first - sorted[1].first >= 0.15)) {
            return ClanHit(sorted[0].second.tag, emptyList(), clans.size, members)
        }
        val ch = sorted.take(6).map { Choice(it.second.name, it.second.clanName, it.second.tag, it.first) }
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
                val s = TextUtil.sim(m.optString("name"), nick)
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
        val w = o.optInt("wins", -1); val l = o.optInt("losses", -1)
        return JSONObject()
            .put("trophies", o.optInt("trophies", -1))
            .put("league", league)
            .put("medals", if (league >= 10) (pol?.optInt("trophies", -1) ?: -1) else -1)
            .put("wr", if (w >= 0 && l >= 0 && w + l > 0) Math.round(w * 100.0 / (w + l)).toInt() else -1)
    }

    private fun lastDeck(tag: String): JSONObject? {
        val pf = pool.submit(Callable<String?> { try { getOrNull("/players/${enc(tag)}") } catch (_: Exception) { null } })
        val log = JSONArray(get("/players/${enc(tag)}/battlelog"))
        if (log.length() == 0) return null
        // Дуэль пропускаем: в ней карты нескольких колод идут одним списком (и это не обычная колода игрока).
        // Берём самый свежий бой, где у игрока ровно 8 карт и режим не Дуэль; если такого нет, берём первый бой и только его первые 8 карт.
        var b = log.getJSONObject(0)
        var me = b.getJSONArray("team").getJSONObject(0)
        var src = me.getJSONArray("cards")
        var picked = false
        for (j in 0 until log.length()) {
            val bj = log.getJSONObject(j)
            val mj = bj.optJSONArray("team")?.optJSONObject(0) ?: continue
            val cj = mj.optJSONArray("cards") ?: continue
            val modeJ = (bj.optJSONObject("gameMode")?.optString("name", "") ?: "") + " " + bj.optString("type", "")
            if (cj.length() == 8 && !modeJ.contains("duel", ignoreCase = true)) { b = bj; me = mj; src = cj; picked = true; break }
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
        // Если в колоде эво Королевы лучниц: 1-й слот всегда обычная карта, во 2-м слоте может быть и эво, и герой.
        val aqEvo = slots.any { it.name == AQ && it.kind == KIND_EVO }
        for ((i, s) in slots.withIndex()) {
            val isAq = s.name == AQ && s.kind == KIND_EVO
            if (isAq) { if (i > 2) s.kind = KIND_NORMAL; continue }
            when (i) {
                0 -> if (s.kind == KIND_HERO || aqEvo) s.kind = KIND_NORMAL
                1 -> if (s.kind == KIND_EVO && !aqEvo) s.kind = KIND_NORMAL   // при эво Королевы лучниц во 2-м слоте может быть и эво, и герой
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
        val stats = try { parseStats(pf.get(8, TimeUnit.SECONDS)) } catch (_: Exception) { null }
        return JSONObject().put("player", me.optString("name")).put("clan", me.optJSONObject("clan")?.optString("name") ?: "")
            .put("stats", stats ?: JSONObject.NULL)
            .put("mode", b.optJSONObject("gameMode")?.optString("name") ?: "")
            .put("avg", if (n > 0) Math.round(sum * 10.0 / n) / 10.0 else JSONObject.NULL)
            .put("cards", cards).put("towers", towers)
    }

    /** Колода по известному тегу (когда пользователь выбрал игрока из списка). */
    fun deck(tag: String): JSONObject? = lastDeck(tag)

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
            for (n in nicks) { val v = TextUtil.sim(x.name, n); if (v > s) s = v }
            if (s < 0.5) continue
            val hasClan = x.clanName.isNotEmpty()
            var bonus = 0.0
            if (noClan) { if (!hasClan) bonus = 0.25 }
            else if (clan.isNotBlank() && hasClan && TextUtil.sim(x.clanName, clan) >= TextUtil.threshold(clan, 0.6)) bonus = 0.3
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
    private val tagCache = ConcurrentHashMap<String, String>()
    private fun cacheKey(nicks: List<String>, clans: List<String>): String {
        val n = TextUtil.skeleton(nicks.firstOrNull() ?: "")
        return if (n.length < 3) "" else n + "|" + TextUtil.skeleton(clans.firstOrNull() ?: "")
    }

    /**
     * nicks / clans: варианты распознавания от лучшего к худшему. clans пуст, если у игрока нет клана.
     * site(запросы): поиск на royaleapi.com; первый запрос загружается страницей, остальные идут из неё одновременно.
     */
    fun lookup(nicks: List<String>, clans: List<String>, noClan: Boolean, clanTag: String? = null,
               site: (List<String>, (List<SitePlayer>) -> Boolean) -> SiteOut?): Outcome {
        val ckey = cacheKey(nicks, clans)
        if (ckey.isNotEmpty()) tagCache[ckey]?.let { t ->
            val d = try { lastDeck(t) } catch (_: Exception) { null }
            if (d != null) return Outcome(d, emptyList(), Lang.t("d_mem"))
        }
        val diag = ArrayList<String>()
        val choices = ArrayList<Choice>()
        var tag: String? = null
        var cf = false
        val clan0 = clans.firstOrNull() ?: ""

        // сайт стартует сразу, параллельно клану (результат ждём, только если клан не нашёл игрока)
        val qs = TextUtil.queryVariants(nicks)
        // Если у игрока есть клан, сайт стартует с задержкой 1,5 с: чаще всего игрока находит клан, и тогда сайт отменяется, не успев начаться
        val haveClan = clanTag != null || clan0.isNotEmpty()
        val siteF = if (qs.isEmpty()) null else pool.submit(Callable<SiteOut?> {
            try {
                if (haveClan) Thread.sleep(1500)
                site(qs) { ps -> strictTag(ps, nicks, clan0, noClan) != null }
            } catch (_: Exception) { null }
        })

        // 1) клан -> участники (по тегу, если в строке клана прочитан тег; иначе по названию)
        if (clanTag != null) {
            val ref = clanByTag(clanTag)
            if (ref != null) {
                val hit = scanClans(nicks, listOf(ref))
                diag.add(Lang.t("d_tag", ref.tag.removePrefix("#"), hit.members))
                if (hit.tag != null) tag = hit.tag else choices.addAll(hit.choices)
            } else diag.add(Lang.t("d_tag", clanTag, 0))
        }
        if (tag == null) for (c in clans.take(2)) {
            val hit = scanClans(nicks, clanCandidates(c))
            diag.add(Lang.t("d_clan", c.take(14), hit.clans, hit.members))
            if (hit.tag != null) { tag = hit.tag; break }
            choices.addAll(hit.choices)
        }

        // 2) сайт: запросы только с начала ника
        if (tag == null) {
            val out = try { siteF?.get(35, TimeUnit.SECONDS) } catch (_: Exception) { siteF?.cancel(true); null }
            if (out == null || out.cf) {
                cf = out?.cf == true
                diag.add(Lang.t(if (cf) "d_cf" else "d_nosite"))
                tag = nicks.firstOrNull()?.let { findTagByNick(it) }
            } else {
                diag.add(out.note)
                val ranked = rankSite(out.players, nicks, clan0, noClan)
                val top = ranked.firstOrNull()
                if (top != null && top.sim >= TextUtil.threshold(nicks[0], 0.8) &&
                    (ranked.size == 1 || top.total - ranked[1].total >= 0.12)) {
                    tag = top.p.tag
                } else {
                    for (r in ranked.take(6)) if (r.sim >= 0.6) choices.add(Choice(r.p.name, r.p.clanName, r.p.tag, r.total))
                }
            }
        } else siteF?.cancel(true)

        val deck = tag?.let { lastDeck(it) }
        if (deck != null && tag != null && ckey.isNotEmpty()) {
            if (tagCache.size > 200) tagCache.clear()
            tagCache[ckey] = tag
        }
        if (tag != null && deck == null) diag.add(Lang.t("err_nobattles"))
        val uniq = choices.sortedByDescending { it.score }.distinctBy { it.tag }.take(4)
        return Outcome(deck, if (deck != null) emptyList() else uniq, diag.joinToString(" · "), cf)
    }
}
