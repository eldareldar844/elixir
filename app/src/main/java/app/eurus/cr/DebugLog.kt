package app.eurus.cr

import android.content.Context
import java.io.File

/** Лог диагностики: полный, без обрезки. Хранятся два запуска оверлея: текущий (debug.txt) и прошлый (debug_prev.txt). */
object DebugLog {
    @Volatile private var fresh = true   // ближайшая запись начинает новый запуск

    /** Вызывается при запуске оверлея. Файлы сдвигаются только при первой записи: запуск без поисков не вытесняет старый лог. */
    @Synchronized fun newSession() { fresh = true }

    @Synchronized fun append(ctx: Context, text: String) {
        try {
            val cur = File(ctx.filesDir, "debug.txt")
            if (fresh) {
                val prev = File(ctx.filesDir, "debug_prev.txt")
                if (cur.exists()) { prev.delete(); cur.renameTo(prev) }
                val at = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US).format(java.util.Date())
                cur.writeText("##### запуск $at v${Access.versionName(ctx)}\n")
                fresh = false
            }
            cur.appendText(text)
        } catch (_: Throwable) {}
    }

    /** Оба сохранённых запуска, старый сверху. */
    fun all(ctx: Context): String = listOf("debug_prev.txt", "debug.txt")
        .map { File(ctx.filesDir, it) }.filter { it.exists() }
        .joinToString("\n") { try { it.readText() } catch (_: Throwable) { "" } }
}
