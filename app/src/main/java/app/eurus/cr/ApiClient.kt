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
        try { get(path) } catch (e: RuntimeException) { if (e.message?.contains("API 404") == true) null else throw e }

    private fun sim(a: String, b: String): Double {
        val x = a.replace(" ", "").trim().lowercase(); val y = b.replace(" ", "").trim().lowercase()
        val m = maxOf(x.length, y.length)
        if (m == 0) return 1.0
        var prev = IntArray(y.length + 1) { it }
        for (i in 1..x.length) {
            val cur = IntArray(y.length + 1); cur[0] = i
            for (j in 1..y.length)
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (x[i - 1] == y[j - 1]) 0 else 1)
            prev = cur
        }
        return 1.0 - prev[y.length].toDouble() / m
    }

    private fun findTag(nick: String, clan: String): String? {
        if (clan.length < 3) return null
        val queries = listOf(clan, clan.split(" ").maxByOrNull { it.length } ?: clan).filter { it.length >= 3 }.distinct()
        var best = 0.0; var tag: String? = null
        val seen = HashSet<String>()
        for (q in queries) {
            val clans = JSONObject(getOrNull("/clans?name=${enc(q)}&limit=10") ?: continue).getJSONArray("items")
            for (i in 0 until clans.length()) {
                val c = clans.getJSONObject(i)
                if (sim(c.getString("name"), clan) < 0.6 || !seen.add(c.getString("tag"))) continue
                val ms = JSONObject(getOrNull("/clans/${enc(c.getString("tag"))}/members") ?: continue).getJSONArray("items")
                for (j in 0 until ms.length()) {
                    val m = ms.getJSONObject(j)
                    val s = sim(m.getString("name"), nick)
                    if (s > best) { best = s; tag = m.getString("tag") }
                }
            }
        }
        return if (best >= 0.7) tag else null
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
                val s = sim(m.optString("name"), nick)
                if (s > best) { best = s; tag = m.optString("tag") }
            }
            return if (best >= 0.85) tag else null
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
                .put("evo", evo).put("icon", icon))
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

    // Выбор игрока из результатов поиска royaleapi.com: совпадение ника + бонус за совпадение клана
    private fun pickFromSearch(text: String, nick: String, clan: String): String? {
        var best = 0.0; var tag: String? = null
        for (x in parseSearch(text)) {
            if (x.banned) continue
            var s = sim(x.name, nick)
            if (s < 0.8) continue
            val hasClan = x.clanName.isNotEmpty()
            s += if (clan.isBlank()) { if (!hasClan) 0.3 else 0.0 }
                 else if (hasClan && sim(x.clanName, clan) >= 0.6) 0.3 else 0.0
            if (s > best) { best = s; tag = x.tag }
        }
        return tag
    }

    fun lookup(nick: String, clan: String, web: (String) -> String?): JSONObject? {
        var tag = if (clan.isBlank()) null else findTag(nick, clan)
        if (tag == null) {
            val t = web(nick)
            tag = if (t != null) pickFromSearch(t, nick, clan) else findTagByNick(nick)
        }
        return tag?.let { lastDeck(it) }
    }
}
