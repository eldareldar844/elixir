package app.eurus.cr

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Подписка на канал и версии приложения. Всё проверяется через Worker (worker/worker.js). */
object Access {
    private const val GRACE_MS = 3L * 24 * 3600 * 1000   // сколько работаем без связи с сервером

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("eurus", Context.MODE_PRIVATE)

    fun required(): Boolean = Config.SUB_API.isNotBlank()

    /** Короткий ID телефона (12 символов), по нему бот привязывает подписку */
    fun deviceId(ctx: Context): String {
        val aid = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
        val h = MessageDigest.getInstance("SHA-256").digest(("eurus-deck|$aid").toByteArray())
        return h.take(6).joinToString("") { "%02X".format(it) }
    }

    @Suppress("DEPRECATION")
    fun versionCode(ctx: Context): Long = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
    } catch (e: Exception) { 0L }

    fun versionName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (e: Exception) { "" }

    fun isSubscribed(ctx: Context): Boolean =
        !required() || (System.currentTimeMillis() - prefs(ctx).getLong("sub_ts", 0L) < GRACE_MS)

    fun latestName(ctx: Context): String = prefs(ctx).getString("latest_name", "") ?: ""
    fun notes(ctx: Context): String = prefs(ctx).getString("notes", "") ?: ""
    fun updateAvailable(ctx: Context): Boolean = required() && prefs(ctx).getLong("latest", 0L) > versionCode(ctx) && newerName(latestName(ctx), versionName(ctx))

    // Номер сборки в /release мог быть указан неверно: если название версии не новее установленной, баннер не нужен
    private fun newerName(latest: String, mine: String): Boolean {
        if (!latest.contains('.')) return true
        val a = latest.split('.').map { p -> p.filter { it.isDigit() }.toIntOrNull() ?: 0 }
        val b = mine.split('.').map { p -> p.filter { it.isDigit() }.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }
    fun updateRequired(ctx: Context): Boolean = required() && prefs(ctx).getLong("min_ver", 0L) > versionCode(ctx)

    fun isAllowed(ctx: Context): Boolean = isSubscribed(ctx) && !updateRequired(ctx)

    /** Спрашивает сервер о подписке и версии. Без связи остаётся прошлый результат. done вызывается в главном потоке. */
    fun refresh(ctx: Context, done: () -> Unit) {
        if (!required()) { done(); return }
        val app = ctx.applicationContext
        Stats.flush(app)
        Thread {
            try {
                val u = URL(Config.SUB_API.trimEnd('/') + "/check?d=" + deviceId(app) + "&v=" + versionCode(app))
                val c = u.openConnection() as HttpURLConnection
                c.connectTimeout = 6000; c.readTimeout = 6000
                val j = JSONObject(c.inputStream.bufferedReader().readText())
                prefs(app).edit()
                    .putLong("sub_ts", if (j.optBoolean("ok")) System.currentTimeMillis() else 0L)
                    .putLong("latest", j.optLong("latest")).putString("latest_name", j.optString("name"))
                    .putLong("min_ver", j.optLong("min")).putString("notes", j.optString("notes"))
                    .apply()
            } catch (e: Exception) {
                // нет связи: остаётся прошлый результат
            }
            Handler(Looper.getMainLooper()).post { done() }
        }.start()
    }
}
