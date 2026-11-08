package app.eurus.cr

import android.content.Context
import android.net.ConnectivityManager
import android.webkit.WebResourceResponse
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Иконки карт на телефоне: один раз скачали, дальше показываем из файла (быстро и при слабом интернете).
 * Две части: оверлей берёт иконки через WebView (response), а в фоне при хорошей сети (не мобильный трафик)
 * раз в неделю докачиваются иконки всех карт (prefetchIfDue).
 */
object IconCache {
    private fun dir(ctx: Context): File = File(ctx.applicationContext.filesDir, "icons").also { it.mkdirs() }

    private fun fileOf(ctx: Context, url: String): File {
        val h = MessageDigest.getInstance("SHA-1").digest(url.toByteArray())
        return File(dir(ctx), h.joinToString("") { "%02x".format(it) } + ".png")
    }

    /** Картинка карты с серверов Clash Royale (api-assets.clashroyale.com и т. п.). */
    fun isIcon(url: String): Boolean = try {
        val u = URL(url)
        u.protocol == "https" && u.host.endsWith("clashroyale.com") && u.path.endsWith(".png")
    } catch (_: Exception) { false }

    fun cached(ctx: Context, url: String): Boolean = fileOf(ctx, url).let { it.exists() && it.length() > 0 }

    /** Файл иконки: из кэша или скачивает (до ~8 секунд). null, если не вышло. */
    fun file(ctx: Context, url: String): File? {
        val f = fileOf(ctx, url)
        if (f.exists() && f.length() > 0) return f
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 6000; c.readTimeout = 8000
            if (c.responseCode != 200) { c.disconnect(); return null }
            val tmp = File(f.parentFile, f.name + "." + Thread.currentThread().id + ".tmp")
            c.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
            c.disconnect()
            if (tmp.length() in 1..1_500_000L && tmp.renameTo(f)) f else { tmp.delete(); null }
        } catch (_: Throwable) { null }
    }

    /** Для WebView: иконка из кэша (при первом показе скачивается). Не иконка или ошибка: null, и WebView грузит сам. */
    fun response(ctx: Context, url: String): WebResourceResponse? {
        if (!isIcon(url)) return null
        val f = file(ctx, url) ?: return null
        return try {
            WebResourceResponse("image/png", null, 200, "OK",
                mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "max-age=31536000"), f.inputStream())
        } catch (_: Throwable) { null }
    }

    /**
     * Докачивает иконки всех карт, если прошла неделя и сеть не мобильная. Работает в фоновом потоке вызывающего.
     * stop() вернёт true, когда нужно прерваться (служба остановлена).
     */
    fun prefetchIfDue(ctx: Context, urlsProvider: () -> List<String>, stop: () -> Boolean) {
        val app = ctx.applicationContext
        val p = app.getSharedPreferences("eurus", Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - p.getLong("icons_ts", 0L) < 7L * 86400_000L) return
        val metered = try { app.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true } catch (_: Throwable) { true }
        if (metered) return
        val urls = try { urlsProvider() } catch (_: Throwable) { return }
        if (urls.isEmpty()) return
        var fails = 0
        for (u in urls.take(500)) {
            if (stop()) return
            if (cached(app, u)) continue
            if (file(app, u) == null) { if (++fails >= 5) return } else fails = 0
            try { Thread.sleep(60) } catch (_: InterruptedException) { return }
        }
        p.edit().putLong("icons_ts", System.currentTimeMillis()).apply()
    }
}
