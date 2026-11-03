package app.eurus.cr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.widget.LinearLayout
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import android.webkit.WebViewClient
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CaptureService : Service() {
    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadScheduledExecutor()
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var root: View? = null
    private var web: WebView? = null
    private var searchWeb: WebView? = null
    @Volatile private var searchLoaded: String? = null
    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var api: ApiClient? = null
    private var region = floatArrayOf(0.09f, 0.045f, 0.47f, 0.09f)
    private var last: String? = null
    private var stable = 0
    private var emptyTicks = 0
    private var doneKey: String? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i == null) { stopSelf(); return START_NOT_STICKY }
        try {
        startFg()
        val prefs = getSharedPreferences("eurus", MODE_PRIVATE)
        api = ApiClient(prefs.getString("token", "") ?: "")
        prefs.getString("region", null)?.split(",")?.mapNotNull { it.trim().toFloatOrNull() }
            ?.takeIf { it.size == 4 }?.let { region = it.toFloatArray() }
        @Suppress("DEPRECATION")
        val data = i.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        showOverlay()
        startCapture(i.getIntExtra("code", 0), data)
        } catch (e: Throwable) {
            try { java.io.File(filesDir, "crash.txt").writeText(android.util.Log.getStackTraceString(e)) } catch (_: Throwable) {}
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("eurus", "eurus cr", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "eurus").setContentTitle("eurus cr работает")
            .setContentText("Нажми, чтобы открыть и остановить").setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(pi).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    private fun showOverlay() {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val d = resources.displayMetrics.density
        fun dp(x: Int) = (x * d).toInt()
        val prefs = getSharedPreferences("eurus", MODE_PRIVATE)
        val handle = View(this).apply {
            setBackgroundColor(0x6600F0FF)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(14))
        }
        val w = WebView(this).apply {
            setBackgroundColor(0)
            settings.javaScriptEnabled = true
            addJavascriptInterface(object { @android.webkit.JavascriptInterface fun scan() { exec.execute { scanOnce() } } }, "Android")
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            val html = assets.open("overlay.html").bufferedReader().readText()
            loadDataWithBaseURL("https://eurus.local/", html, "text/html", "utf-8", null)
        }
        web = w
        val sw = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) { searchLoaded = url }
            }
        }
        searchWeb = sw
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(handle); addView(w); addView(sw) }
        val full = dp(215)
        val lp = WindowManager.LayoutParams(
            dp(220), full, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = prefs.getInt("ox", dp(8)); y = prefs.getInt("oy", dp(150)) }
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false; var collapsed = false
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    if (Math.abs(e.rawX - sx) > 12 || Math.abs(e.rawY - sy) > 12) moved = true
                    if (moved) { lp.x = ox + (e.rawX - sx).toInt(); lp.y = oy + (e.rawY - sy).toInt(); wm.updateViewLayout(col, lp) }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) prefs.edit().putInt("ox", lp.x).putInt("oy", lp.y).apply()
                    else { collapsed = !collapsed; lp.height = if (collapsed) dp(14) else full; wm.updateViewLayout(col, lp) }
                }
            }
            true
        }
        root = col
        wm.addView(col, lp)
    }

    private fun startCapture(code: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = mpm.getMediaProjection(code, data)
        proj.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopSelf() } }, main)
        projection = proj
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        val r = ImageReader.newInstance(dm.widthPixels, dm.heightPixels, PixelFormat.RGBA_8888, 2)
        reader = r
        vd = proj.createVirtualDisplay("eurus", dm.widthPixels, dm.heightPixels, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null)
    }

    private fun toBitmap(img: Image): Bitmap {
        val pl = img.planes[0]
        val pad = pl.rowStride - pl.pixelStride * img.width
        val bmp = Bitmap.createBitmap(img.width + pad / pl.pixelStride, img.height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(pl.buffer)
        return bmp
    }

    // Скрытое окно открывает поиск royaleapi.com и отдаёт текст страницы (до 10 секунд)
    private fun fetchSearchText(nick: String): String? {
        searchLoaded = null
        val url = "https://royaleapi.com/player/search/results?q=" + URLEncoder.encode(nick, "UTF-8")
        main.post { searchWeb?.loadUrl(url) }
        val end = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end) {
            Thread.sleep(500)
            if (searchLoaded == null) continue
            val box = LinkedBlockingQueue<String>()
            main.post { searchWeb?.evaluateJavascript("document.body ? document.body.innerText : ''") { box.offer(it ?: "") } }
            val raw = box.poll(1500, TimeUnit.MILLISECONDS) ?: continue
            val txt = try { JSONArray("[$raw]").getString(0) } catch (e: Exception) { continue }
            val low = txt.lowercase()
            if (txt.length > 150 && !low.contains("just a moment") && !low.contains("checking your browser")
                && !low.contains("verify you are human")) return txt
        }
        return null
    }

    private fun push(o: JSONObject) { main.post { web?.evaluateJavascript("render($o)", null) } }

    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)

    // Один поиск по нажатию кнопки: скриншот -> OCR -> поиск игрока -> колода
    private fun scanOnce() {
        if (!busy.compareAndSet(false, true)) return
        try {
            push(JSONObject().put("status", "searching").put("nick", "…"))
            var img: Image? = null
            for (k in 0 until 8) {
                img = reader?.acquireLatestImage()
                if (img != null) break
                Thread.sleep(150)
            }
            if (img == null) { push(JSONObject().put("status", "error").put("msg", "нет кадра экрана, попробуй ещё раз")); return }
            val sw = img.width; val sh = img.height
            val bmp = try { toBitmap(img) } finally { img.close() }
            val x = (region[0] * sw).toInt(); val y = (region[1] * sh).toInt()
            val cw = ((region[2] - region[0]) * sw).toInt().coerceAtLeast(10)
            val ch = ((region[3] - region[1]) * sh).toInt().coerceAtLeast(10)
            val crop = Bitmap.createBitmap(bmp, x, y, minOf(cw, sw - x), minOf(ch, sh - y))
            val big = Bitmap.createScaledBitmap(crop, crop.width * 2, crop.height * 2, true)
            val text = Tasks.await(recognizer.process(InputImage.fromBitmap(big, 0))).text
            bmp.recycle(); crop.recycle(); big.recycle()
            val lines = text.lines().map { it.trim() }.filter { it.length >= 2 }
            val nick = lines.getOrNull(0)
            if (nick == null || nick.length < 2) {
                push(JSONObject().put("status", "error").put("msg", "ник не распознан, нажми ПОИСК в бою"))
                return
            }
            val clan = lines.getOrNull(1) ?: ""
            push(JSONObject().put("status", "searching").put("nick", nick))
            val deck = api!!.lookup(nick, clan) { fetchSearchText(it) }
            push(if (deck != null) JSONObject().put("status", "ok").put("deck", deck)
            else JSONObject().put("status", "notfound").put("nick", nick).put("clan", clan))
        } catch (e: Exception) {
            push(JSONObject().put("status", "error").put("msg", e.message ?: "ошибка"))
        } finally {
            busy.set(false)
        }
    }

    override fun onDestroy() {
        exec.shutdownNow()
        vd?.release(); reader?.close(); projection?.stop()
        root?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        super.onDestroy()
    }
}
