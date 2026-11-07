package app.eurus.cr

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL

/**
 * Анонимная статистика использования: случайный номер установки, число поисков и найденных колод.
 * Ников, кланов и данных игры не отправляется. Ошибки сети молча игнорируются.
 */
object Stats {
    fun report(ctx: Context, searches: Int, found: Int) {
        if (!Access.required()) return
        val id = Access.deviceId(ctx)
        val base = Config.SUB_API
        Thread {
            try {
                val c = URL("$base/stat").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.connectTimeout = 6000; c.readTimeout = 6000; c.doOutput = true
                c.setRequestProperty("content-type", "application/json")
                c.outputStream.use { it.write("""{"d":"$id","s":$searches,"f":$found}""".toByteArray()) }
                c.responseCode
                c.disconnect()
            } catch (_: Throwable) {}
        }.start()
    }
}
