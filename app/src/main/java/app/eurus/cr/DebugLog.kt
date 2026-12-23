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
                val img = File(ctx.filesDir, "debug_img"); val imgPrev = File(ctx.filesDir, "debug_img_prev")
                imgPrev.deleteRecursively()
                if (img.exists()) img.renameTo(imgPrev)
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

    /** Кадр ника или клана: лежит внутри приложения (не в галерее) и стирается вместе со своим запуском. */
    @Synchronized fun saveImage(ctx: Context, bmp: android.graphics.Bitmap, name: String) {
        try {
            append(ctx, "")   // сначала сдвинуть старый запуск, иначе кадр уедет вместе с ним
            val dir = File(ctx.filesDir, "debug_img").apply { mkdirs() }
            File(dir, name).outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        } catch (_: Throwable) {}
    }

    fun isEmpty(ctx: Context) = !File(ctx.filesDir, "debug.txt").exists() && !File(ctx.filesDir, "debug_prev.txt").exists()

    /** ZIP: полный лог обоих запусков и все кадры. */
    @Synchronized fun zip(ctx: Context, out: java.io.OutputStream) {
        java.util.zip.ZipOutputStream(out).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("log.txt")); z.write(all(ctx).toByteArray()); z.closeEntry()
            for ((dir, folder) in listOf("debug_img_prev" to "prev", "debug_img" to "last"))
                File(ctx.filesDir, dir).listFiles()?.sortedBy { it.name }?.forEach { f ->
                    z.putNextEntry(java.util.zip.ZipEntry("$folder/${f.name}")); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
                }
        }
    }
}
