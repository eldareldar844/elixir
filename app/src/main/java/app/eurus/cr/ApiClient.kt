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
        val req = Request.Builder().url(base + path).header("Authorization", "Bearer ${token.trim()}").header("User-Agent", "eurus-cr/0.1").header("Accept", "application/json").build()
        http.newCall(req).execute().use { r ->
            val body = r.body!!.string()
            if (!r.isSuccessful) {
                val why = try { JSONObject(body).optString("reason") + " " + JSONObject(body).optString("message") } catch (_: Exception) { "" }
                throw RuntimeException("API ${r.code} ${why.trim()}".take(110))
            }
            cache[path] = System.currentTimeMillis() to body
            return body
        }
    }

    private fun sim(a: String, b: String): Double {
        val x = a.trim().lowercase(); val y = b.trim().lowercase()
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
        val clans = JSONObject(get("/clans?name=${enc(clan)}&limit=10")).getJSONArray("items")
        var best = 0.0; var tag: String? = null
        for (i in 0 until clans.length()) {
            val c = clans.getJSONObject(i)
            if (sim(c.getString("name"), clan) < 0.6) continue
            val ms = JSONObject(get("/clans/${enc(c.getString("tag"))}/members")).getJSONArray("items")
            for (j in 0 until ms.length()) {
                val m = ms.getJSONObject(j)
                val s = sim(m.getString("name"), nick)
                if (s > best) { best = s; tag = m.getString("tag") }
            }
        }
        return if (best >= 0.7) tag else null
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

    // Игрок без клана: официальный API не ищет по нику, поэтому ищем среди топа Path of Legends
    private fun findTagByNick(nick: String): String? {
        val items = JSONObject(get("/locations/global/pathoftrophy/rankings/players?limit=1000")).getJSONArray("items")
        var best = 0.0; var tag: String? = null
        for (i in 0 until items.length()) {
            val m = items.getJSONObject(i)
            val s = sim(m.getString("name"), nick)
            if (s > best) { best = s; tag = m.getString("tag") }
        }
        return if (best >= 0.85) tag else null
    }

    fun lookup(nick: String, clan: String): JSONObject? {
        val tag = (if (clan.isBlank()) null else findTag(nick, clan)) ?: findTagByNick(nick)
        return tag?.let { lastDeck(it) }
    }
}
