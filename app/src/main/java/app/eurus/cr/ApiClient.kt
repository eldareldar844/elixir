package app.eurus.cr

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class ApiClient(private val token: String) {
    private val base = "https://proxy.royaleapi.dev/v1"
    private val http = OkHttpClient.Builder().callTimeout(6, TimeUnit.SECONDS).build()
    private val cache = HashMap<String, Pair<Long, String>>()

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(path: String): String {
        cache[path]?.let { if (System.currentTimeMillis() - it.first < 300_000) return it.second }
        val req = Request.Builder().url(base + path)
            .header("Authorization", "Bearer ${token.trim()}")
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
    }

    // 404 не считаем фатальной ошибкой: просто «ничего не найдено»
    private fun getOrNull(path: String): String? =
        try { get(path) } catch (e: RuntimeException) { if (e.message?.contains("API 404") == true || e.message?.contains("API 400") == true) null else throw e }

    private fun clanQueries(clan: String): List<String> {
        val q = TextUtil.searchQuery(clan) ?: return emptyList()
        return listOf(q, q.split(" ").maxByOrNull { it.length } ?: q).filter { it.length >= 3 }.distinct()
    }

    // Ищем клан по названию и в его составе игрока, больше всего похожего на любой из вариантов ника.
    // Если ник прочитан плохо, но в клане с почти точным названием один участник заметно ближе остальных, берём его.
    private fun findTag(nicks: List<String>, clan: String): String? {
        var best = 0.0; var tag: String? = null
        val soft = ArrayList<Pair<Double, String>>()
        val seen = HashSet<String>()
        val clanThr = TextUtil.threshold(clan, 0.6)
        for (q in clanQueries(clan)) {
            val clans = JSONObject(getOrNull("/clans?name=${enc(q)}&limit=10") ?: continue).getJSONArray("items")
            for (i in 0 until clans.length()) {
                val c = clans.getJSONObject(i)
                val cs = TextUtil.sim(c.getString("name"), clan)
                if (cs < clanThr || !seen.add(c.getString("tag"))) continue
                val strong = cs >= 0.85
                val ms = JSONObject(getOrNull("/clans/${enc(c.getString("tag"))}/members") ?: continue).getJSONArray("items")
                for (j in 0 until ms.length()) {
                    val m = ms.getJSONObject(j)
                    var top = 0.0
                    for (n in nicks) {
                        val s = TextUtil.sim(m.getString("name"), n)
                        if (s > top) top = s
                        if (s >= TextUtil.threshold(n, 0.7) && s > best) { best = s; tag = m.getString("tag") }
                    }
                    if (strong) soft.add(top to m.getString("tag"))
                }
            }
        }
        if (tag != null) return tag
        if (nicks.any { TextUtil.core(it).length >= 4 }) {
            val sorted = soft.sortedByDescending { it.first }
            if (sorted.isNotEmpty() && sorted[0].first >= 0.45 && (sorted.size == 1 || sorted[0].first - sorted[1].first >= 0.15)) {
                return sorted[0].second
            }
        }
        return null
    }

    // Игрок без клана: официальный API не ищет по нику, поэтому ищем среди топов Path of Legends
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

    private fun lastDeck(tag: String): JSONObject? {
        val log = JSONArray(get("/players/${enc(tag)}/battlelog"))
        if (log.length() == 0) return null
        val b = log.getJSONObject(0)
        val me = b.getJSONArray("team").getJSONObject(0)
        val src = me.getJSONArray("cards")
        val cards = JSONArray(); var sum = 0; var n = 0
        for (i in 0 until src.length()) {
            val c = src.getJSONObject(i)
            val icons = c.optJSONObject("iconUrls")
            val evo = c.optInt("evolutionLevel", 0) > 0
            val icon = (if (evo) icons?.optString("evolutionMedium", "") else "").orEmpty()
                .ifEmpty { icons?.optString("medium", "").orEmpty() }
            val cost = c.optInt("elixirCost", 0)
            if (cost > 0) { sum += cost; n++ }
            cards.put(JSONObject().put("name", c.getString("name")).put("level", c.optInt("level"))
                .put("evo", evo).put("cost", cost).put("icon", icon))
        }
        val towers = JSONArray()
        me.optJSONArray("supportCards")?.let { for (i in 0 until it.length()) towers.put(it.getJSONObject(i).getString("name")) }
        return JSONObject().put("player", me.optString("name")).put("clan", me.optJSONObject("clan")?.optString("name") ?: "")
            .put("mode", b.optJSONObject("gameMode")?.optString("name") ?: "")
            .put("avg", if (n > 0) Math.round(sum * 10.0 / n) / 10.0 else JSONObject.NULL)
            .put("cards", cards).put("towers", towers)
    }

    private class Cand(val name: String, val tag: String, val clanName: String, val banned: Boolean)

    private fun parseSearch(text: String): List<Cand> {
        val tagRe = Regex("^#[0289PYLQGRJCUV]{3,12}$")
        val clanRe = Regex("^(.+?)\\s+#[0289PYLQGRJCUV]{3,12}$")
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val out = ArrayList<Cand>()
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
            out.add(Cand(name, lines[i], clanName, banned))
        }
        return out
    }

    // Выбор игрока из результатов поиска royaleapi.com: совпадение ника (любой вариант) + бонус за совпадение клана
    private fun pickFromSearch(text: String, nicks: List<String>, clan: String): String? {
        var best = 0.0; var tag: String? = null
        for (x in parseSearch(text)) {
            if (x.banned) continue
            var s = 0.0
            for (n in nicks) {
                val v = TextUtil.sim(x.name, n)
                if (v >= TextUtil.threshold(n, 0.8) && v > s) s = v
            }
            if (s == 0.0) continue
            val hasClan = x.clanName.isNotEmpty()
            s += if (clan.isBlank()) { if (!hasClan) 0.3 else 0.0 }
                 else if (hasClan && TextUtil.sim(x.clanName, clan) >= TextUtil.threshold(clan, 0.6)) 0.3 else 0.0
            if (s > best) { best = s; tag = x.tag }
        }
        return tag
    }

    // nicks / clans: варианты распознавания от лучшего к худшему. clans пуст, если у игрока нет клана.
    fun lookup(nicks: List<String>, clans: List<String>, web: (String) -> String?): JSONObject? {
        var tag: String? = null
        for (c in clans) { tag = findTag(nicks, c); if (tag != null) break }
        if (tag == null) {
            val clan = clans.firstOrNull() ?: ""
            for (n in nicks.take(2)) {
                val q = TextUtil.searchQuery(n) ?: continue
                val t = web(q)
                tag = if (t != null) pickFromSearch(t, nicks, clan) else findTagByNick(n)
                if (tag != null) break
            }
        }
        return tag?.let { lastDeck(it) }
    }
}
