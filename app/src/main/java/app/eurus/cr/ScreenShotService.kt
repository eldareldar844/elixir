package app.eurus.cr

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Снимки экрана через службу специальных возможностей (Android 11+).
 * Это не MediaProjection, поэтому не конфликтует с системной записью экрана.
 * Служба ничего не читает с экрана, кроме самого снимка, и не отправляет его никуда.
 */
class ScreenShotService : AccessibilityService() {
    private val ex = Executors.newSingleThreadExecutor()

    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onUnbind(intent: Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { instance = null; ex.shutdown(); super.onDestroy() }

    /** Один снимок экрана (блокирует поток, вызывать не из главного). null, если не вышло. */
    private fun shoot(): Bitmap? {
        if (Build.VERSION.SDK_INT < 30) return null
        repeat(8) {
            val latch = CountDownLatch(1)
            val out = AtomicReference<Bitmap?>(null)
            val err = AtomicInteger(0)
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, ex, object : TakeScreenshotCallback {
                    override fun onSuccess(r: ScreenshotResult) {
                        try {
                            val hb = r.hardwareBuffer
                            val hw = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                            out.set(hw?.copy(Bitmap.Config.ARGB_8888, false))
                            hw?.recycle()
                            hb.close()
                        } catch (_: Throwable) { err.set(1) } finally { latch.countDown() }
                    }
                    override fun onFailure(errorCode: Int) { err.set(errorCode); latch.countDown() }
                })
            } catch (_: Throwable) { return null }
            if (!latch.await(3, TimeUnit.SECONDS)) return null
            out.get()?.let { return it }
            // 2 = нет доступа у службы, 4 = нет экрана: повторять бесполезно
            if (err.get() == 2 || err.get() == 4) return null
            // 3 = слишком частые снимки (система пускает примерно раз в секунду): ждём и пробуем ещё
            Thread.sleep(400)
        }
        return null
    }

    companion object {
        @Volatile private var instance: ScreenShotService? = null
        fun isRunning(): Boolean = instance != null
        fun capture(): Bitmap? = instance?.shoot()
    }
}
