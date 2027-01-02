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
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.LinearLayout
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import android.webkit.WebViewClient
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Сколько ждём, пока Cloudflare на royaleapi.com пропустит скрытое окно (проверка обычно идёт 5-10 секунд)
// (это ожидание для фонового прогрева; во время самого поиска ждём меньше, см. SEARCH_CF_WAIT_MS)
private const val CF_WAIT_MS = 20_000L
// Во время поиска проверку Cloudflare ждём недолго: дальше поиск идёт без сайта
private const val SEARCH_CF_WAIT_MS = 6_000L
// Пропуск Cloudflare подтверждаем заново, если прошло больше 20 минут (пока оверлей открыт)
private const val WARM_REFRESH_MS = 20 * 60_000L
private val MODES = setOf("trophies", "league", "tournament", "challenge")
private const val SITE_DOWN_MS = 3 * 60_000L   // страница не загрузилась: столько сайт пропускаем
private const val DIRECT_OFF_MS = 10 * 60_000L  // Cloudflare не пропустил прямой запрос: столько идём только через окно
private const val RL_PAUSE_MS = 15 * 60_000L   // после ошибки 1015 на сайт не ходим столько
private const val SITE_GAP_RETRY_MS = 12_000L  // между повторами фонового поиска страницу сайта грузим не чаще
private const val SITE_QUERIES_PER_SEARCH = 3   // новых запросов к сайту за один поиск
private const val SITE_QUERIES_PER_MIN = 12     // и за минуту: иначе Cloudflare блокирует по частоте (1015)
private const val SITE_CACHE_MS = 3 * 60_000L   // повторное нажатие на того же соперника сайт не дёргает
private const val SITE_LOADS_PER_RUN = 2        // за один поиск страницу сайта грузим не больше раз (основной круг и круг с перечитанными вариантами ника)
// Потолок поиска от нажатия кнопки: игрока ищем до 8,5 с (не меньше 4 с на сам поиск), колоду добираем ещё 2 с
private const val SEARCH_BUDGET_MS = 8_500L
// Если колоду за потолок найти не удалось (сайт недоступен, не хватило времени, сбой сети), поиск идёт сам не дольше 4 минут
private const val RETRY_MAX_MS = 240_000L

class CaptureService : Service() {
    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadScheduledExecutor()
    private val ioPool = Executors.newCachedThreadPool()
    private val ocr by lazy { Ocr(java.io.File(filesDir, "tess")) }
    private var root: View? = null
    private var web: WebView? = null
    private var ovRoot: View? = null   // корневое окно оверлея (прячется, пока открыта проверка RoyaleApi)
    private var searchWeb: WebView? = null
    private var calib: View? = null
    @Volatile private var searchLoaded: String? = null
    private val extraBox = LinkedBlockingQueue<String>()
    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var api: ApiClient? = null
    private var region = floatArrayOf(0.09f, 0.045f, 0.47f, 0.09f)
    private var last: String? = null
    private var stable = 0
    private var emptyTicks = 0
    private var doneKey: String? = null
    @Volatile private var cfSkipUntil = 0L
    @Volatile private var rlUntil = 0L      // сайт заблокировал IP по частоте запросов (Cloudflare 1015): до этого времени запросов к нему нет
    @Volatile private var lastSiteMs = 0L
    @Volatile private var siteLoads = 0         // сколько раз страницу сайта загрузили в текущем поиске
    @Volatile private var siteGapMs = 0L        // пауза перед первой загрузкой в поиске (для повторов больше)
    @Volatile private var siteWhy = ""          // почему поиск по сайту не дал ответа (для debug.txt)
    @Volatile private var siteDownUntil = 0L   // сайт не загружался: до этого времени его не ждём
    @Volatile private var directOffUntil = 0L  // прямой запрос не прошёл: до этого времени только окно
    @Volatile private var directLoads = 0      // прямых поисков в текущем поиске
    @Volatile private var siteUa = ""          // user-agent скрытого окна (прямой запрос идёт с ним же)
    @Volatile private var searchReq = 0        // новых запросов к сайту в текущем поиске
    private val reqTimes = java.util.ArrayDeque<Long>()
    private val pageCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()
    private fun cached(q: String): String? = pageCache[q]?.takeIf { System.currentTimeMillis() - it.first < SITE_CACHE_MS }?.second
    // какие из вариантов можно запрашивать: запомненные бесплатно, новые в пределах лимитов
    private fun takeBudget(all: List<String>): List<String> = synchronized(reqTimes) {
        val now = System.currentTimeMillis()
        while (reqTimes.isNotEmpty() && now - reqTimes.peekFirst()!! > 60_000L) reqTimes.pollFirst()
        all.filter { q ->
            if (cached(q) != null) true
            else if (searchReq < SITE_QUERIES_PER_SEARCH && reqTimes.size < SITE_QUERIES_PER_MIN) { searchReq++; reqTimes.addLast(now); true }
            else false
        }.take(SITE_QUERIES_PER_SEARCH)
    }
    private val siteTrace = StringBuffer()     // что происходило с сайтом (для лога)
    private val netPool = Executors.newCachedThreadPool()
    private fun trace(s: String) { if (siteTrace.length < 20_000) siteTrace.append("  ").append(s).append('\n') }
    private fun debugOn() = getSharedPreferences("eurus", MODE_PRIVATE).let { it.getBoolean("dev", false) && it.getBoolean("debug", false) }
    private fun takeTrace(): String { val t = siteTrace.toString(); siteTrace.setLength(0); return if (t.isEmpty()) "" else "сайт:\n$t" }
    private fun rlMinutes(): Int = (((rlUntil - System.currentTimeMillis()) + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
    private fun rateLimitedNow() { rlUntil = System.currentTimeMillis() + RL_PAUSE_MS; cfSkipUntil = rlUntil; cfHit = true }
    @Volatile private var searchDeadline = Long.MAX_VALUE // до какого момента ищем игрока в текущем поиске
    @Volatile private var retryGen = 0          // увеличивается при каждом новом поиске: старые фоновые повторы останавливаются
    @Volatile private var retryActive = false
    private class RetryCtx(val nicks: List<String>, val clans: List<String>, val noClan: Boolean, val clanTag: String?, val shown: Int? = null, val raw: List<String> = emptyList())
    @Volatile private var lastTm = ""            // время этапов последнего поиска (для debug.txt)
    @Volatile private var lastNum: Int? = null   // число под кланом, прочитанное в последнем поиске (для debug.txt)
    @Volatile private var lastCtx: RetryCtx? = null
    @Volatile private var noClanSearch = false // у игрока нет клана: сайт единственный путь, ждём его до конца потолка
    @Volatile private var warmTs = 0L          // когда пропуск Cloudflare в последний раз подтверждён
    @Volatile private var cfWait = false       // в текущем поиске проверка не прошла за CF_WAIT_MS
    @Volatile private var searched = false     // уже был поиск: стартовые подсказки не затирают его результат
    @Volatile private var siteChecked = false  // доступ к сайту при запуске уже проверялся
    @Volatile private var cover: String? = null // чем закрыт ник на последнем кадре (ключ сообщения)
    @Volatile private var warming = false      // идёт прогрев: проверка Cloudflare в фоне
    @Volatile private var loadGen = 0          // счётчик загрузок страницы поиска (чтобы не усыпить окно, пока оно нужно)
    @Volatile private var cfHit = false        // в текущем поиске сайт просил проверку (или мы его пропустили из-за неё)
    @Volatile private var capForced = false    // пауза зеркала не сработала: держим запись постоянно, как раньше
    @Volatile private var destroyed = false
    @Volatile private var lastScript = -1      // алфавит последнего ника (для статистики выбора из списка)
    private val langListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
        when (key) {
            "lang" -> main.post { web?.evaluateJavascript("setLang('" + Lang.cur() + "')", null) }
            "o_alpha", "o_scale", "o_theme", "o_color" -> main.post { applyStyle() }
            "o_collapsed" -> main.post { applyCollapsed(sp.getBoolean("o_collapsed", false)) }
            "mode" -> main.post { web?.evaluateJavascript("try{curM='" + curMode() + "';buildModes()}catch(e){}", null) }
            "cf_open" -> main.post { ovRoot?.visibility = if (sp.getBoolean("cf_open", false)) View.GONE else View.VISIBLE }
            // проверка RoyaleApi пройдена в CheckActivity: пауза поиска по сайту снимается, повторы подхватят пропуск сами
            "cf_ok_ts" -> {
                cfSkipUntil = 0L; siteDownUntil = 0L; directOffUntil = 0L
                markWarm()
                if (!busy.get()) push(JSONObject().put("status", "hint").put("msg", Lang.t(if (retryActive) "cf_ok_retry" else "cf_ok_press")).put("retry", retryActive))
            }
            "save_power" -> exec.execute { if (powerSave()) { if (!busy.get()) captureOff() } else captureOn() }
            "ox", "oy" -> main.post {
                val lp = ovLp
                if (lp != null) {
                    val d = resources.displayMetrics.density
                    lp.x = sp.getInt("ox", (8 * d).toInt()); lp.y = sp.getInt("oy", (150 * d).toInt())
                    applyStyle()
                }
            }
            else -> {}
        }
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i == null) { stopSelf(); return START_NOT_STICKY }
        try {
        startFg()
        DebugLog.newSession()
        if (!Access.isAllowed(this)) { stopSelf(); return START_NOT_STICKY }
        val prefs = getSharedPreferences("eurus", MODE_PRIVATE)
        prefs.edit().putBoolean("cf_open", false).apply()   // если окно проверки закрылось аварийно, оверлей не должен остаться скрытым
        prefs.registerOnSharedPreferenceChangeListener(langListener)
        ApiClient.picks = getSharedPreferences("picks", MODE_PRIVATE)
        api = ApiClient(prefs.getString("token", "") ?: "")
        warmTs = prefs.getLong("warm_ts", 0L)
        prefs.getString("region", null)?.split(",")?.mapNotNull { it.trim().toFloatOrNull() }
            ?.takeIf { it.size == 4 }?.let { region = it.toFloatArray() }
        @Suppress("DEPRECATION")
        val data = i.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        showOverlay()
        main.postDelayed(warmTick, 5_000) // прогрев не сразу, чтобы не нагружать телефон во время загрузки игры
        startCapture(i.getIntExtra("code", 0), data)
        if (!prefs.getBoolean("calibrated", false)) {
            main.postDelayed({ push(JSONObject().put("status", "hint")
                .put("msg", Lang.t("hint_first"))) }, 1500)
        }
        // доступ к RoyaleAPI: токен проверяем сразу, сайт при первом прогреве
        Thread {
            val bad = api?.checkAccess() ?: return@Thread
            main.postDelayed({ if (!destroyed && !busy.get() && !searched) push(JSONObject().put("status", "hint").put("msg", Lang.t(bad))) }, 2_000)
        }.apply { isDaemon = true }.start()
        // модели скачиваются кнопкой в главном меню (Models.kt); здесь только загружаем их заранее, чтобы первый поиск не ждал запуска
        Thread { try { ocr.warm() } catch (_: Throwable) {}; try { ocr.warmMore() } catch (_: Throwable) {} }.start()
        Thread { try { IconCache.prefetchIfDue(this, { api?.cardIconUrls() ?: emptyList() }, { destroyed }) } catch (_: Throwable) {} }
            .apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start() // иконки всех карт, раз в неделю и только не на мобильном трафике
        } catch (e: Throwable) {
            try { java.io.File(filesDir, "crash.txt").writeText(android.util.Log.getStackTraceString(e)) } catch (_: Throwable) {}
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("eurus", "@eurusdeck", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "eurus").setContentTitle(Lang.t("notif_title"))
            .setContentText(Lang.t("notif_text")).setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(pi).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    // ---------- окно оверлея: размер, прозрачность, тема, цвет, значок в свёрнутом виде ----------
    private var ovLp: WindowManager.LayoutParams? = null
    private var ovMini: EdgeTab? = null
    private var ovCollapsed = false
    private var ovRight = false        // свёрнутая полоска у правого края (иначе у левого)
    private var ovToEdge = false       // при разворачивании поставить окно у того же края

    private fun ovPrefs() = getSharedPreferences("eurus", MODE_PRIVATE)
    /** Режим игры с главного экрана; читается при каждом поиске, поэтому смена режима действует сразу. */
    private fun curMode(): String = ovPrefs().getString("mode", "trophies")?.takeIf { it in MODES } ?: "trophies"
    /** Поиск, который идёт сейчас (его отменяют при новом поиске). */
    @Volatile private var runApi: ApiClient? = null
    /** Новый ApiClient на каждый поиск: режим, число, срок и флаг отмены у каждого поиска свои. Общие только кэши и потоки. */
    private fun freshApi(): ApiClient = ApiClient(ovPrefs().getString("token", "") ?: "").also { it.mode = curMode() }
    private fun ovScale() = ovPrefs().getInt("o_scale", 100).coerceIn(70, 140) / 100f
    private fun ovAlpha() = ovPrefs().getInt("o_alpha", 100).coerceIn(40, 100) / 100f
    private fun ovAccent(): Int = try { Color.parseColor(ovPrefs().getString("o_color", "#00F0FF")) } catch (_: Exception) { 0xFF00F0FF.toInt() }
    private fun styleJson(): String = JSONObject()
        .put("theme", ovPrefs().getString("o_theme", "dark"))
        .put("accent", String.format("#%06X", ovAccent() and 0xFFFFFF))
        .put("scale", ovScale().toDouble()).toString()

    /** Применяет настройки окна (размер, прозрачность, цвет) без записи в настройки. */
    private fun applyStyle() {
        val lp = ovLp ?: return
        val col = root ?: return
        val dm = resources.displayMetrics
        val sc = ovScale()
        val acc = ovAccent()
        val tabW = (30 * dm.density * sc).toInt()
        val tabH = (76 * dm.density * sc).toInt()
        lp.alpha = ovAlpha()
        ovMini?.layoutParams = LinearLayout.LayoutParams(tabW, tabH)
        ovMini?.setColor(acc)
        ovMini?.right = ovRight
        if (ovCollapsed) { lp.width = tabW; lp.height = WindowManager.LayoutParams.WRAP_CONTENT }
        else { lp.width = (220 * dm.density * sc).toInt(); lp.height = (262 * dm.density * sc).toInt() }
        val h = if (ovCollapsed) tabH else lp.height
        lp.x = lp.x.coerceIn(0, maxOf(0, dm.widthPixels - lp.width))
        // свёрнутая полоска и только что развёрнутое окно прижаты к своему краю
        if (ovCollapsed || ovToEdge) { lp.x = if (ovRight) maxOf(0, dm.widthPixels - lp.width) else 0; ovToEdge = false }
        lp.y = lp.y.coerceIn(0, maxOf(0, dm.heightPixels - h))
        web?.evaluateJavascript("setStyle(" + styleJson() + ")", null)
        try { wm.updateViewLayout(col, lp) } catch (_: Exception) {}
    }

    private fun applyCollapsed(c: Boolean) {
        if (!c && ovCollapsed) ovToEdge = true
        ovCollapsed = c
        web?.visibility = if (c) View.GONE else View.VISIBLE
        ovMini?.visibility = if (c) View.VISIBLE else View.GONE
        applyStyle()
    }

    /** side: true = правый край, false = левый, null = ближайший к окну. */
    private fun setCollapsed(c: Boolean, side: Boolean? = null) {
        if (c) {
            val lp = ovLp
            val sw = resources.displayMetrics.widthPixels
            ovRight = side ?: (lp != null && lp.x + lp.width / 2 > sw / 2)
            ovPrefs().edit().putBoolean("o_right", ovRight).apply()
        }
        ovPrefs().edit().putBoolean("o_collapsed", c).apply()
        applyCollapsed(c)
    }

    private fun showOverlay() {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val d = resources.displayMetrics.density
        fun dp(x: Int) = (x * d).toInt()
        val prefs = getSharedPreferences("eurus", MODE_PRIVATE)
        ovRight = prefs.getBoolean("o_right", false)
        val w = WebView(this).apply {
            setBackgroundColor(0)
            settings.javaScriptEnabled = true
            addJavascriptInterface(object { @android.webkit.JavascriptInterface fun scan() { exec.execute { scanOnce() } }; @android.webkit.JavascriptInterface fun calib() { startCalibration() }; @android.webkit.JavascriptInterface fun pick(tag: String) { exec.execute { pickDeck(tag) } }; @android.webkit.JavascriptInterface fun lang(): String = Lang.cur(); @android.webkit.JavascriptInterface fun style(): String = styleJson(); @android.webkit.JavascriptInterface fun check() { main.post { openCheck() } }; @android.webkit.JavascriptInterface fun mode(): String = curMode(); @android.webkit.JavascriptInterface fun setMode(m: String) { if (m in MODES) ovPrefs().edit().putString("mode", m).apply() } }, "Android")
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            webViewClient = object : WebViewClient() {
                // иконки карт отдаём из файлов на телефоне (при первом показе скачиваются и сохраняются)
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val r = request ?: return null
                    if (r.method != "GET") return null
                    val u = r.url.toString()
                    // иконки, которые лежат внутри приложения (assets/cards), например эво Королевы лучниц и Король варваров
                    if (u.startsWith(ApiClient.ICON_HOST) && u.endsWith(".png")) {
                        return try {
                            WebResourceResponse("image/png", null, 200, "OK",
                                mapOf("Access-Control-Allow-Origin" to "*"),
                                assets.open("cards/" + u.removePrefix(ApiClient.ICON_HOST)))
                        } catch (_: Throwable) { null }
                    }
                    return IconCache.response(applicationContext, u)
                }
            }
            val html = assets.open("overlay.html").bufferedReader().readText()
            loadDataWithBaseURL("https://eurus.local/", html, "text/html", "utf-8", null)
        }
        web = w
        val sw = WebView(this).apply {
            alpha = 0.01f
            visibility = View.GONE   // показываем только на время прогрева и поиска
            setBackgroundColor(0)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // обычный user-agent браузера без пометки WebView («; wv»): так Cloudflare реже требует проверку
            try { settings.userAgentString = settings.userAgentString.replace("; wv", "").replace(Regex("Version/\\d+\\.\\d+ "), "") } catch (_: Throwable) {}
            siteUa = settings.userAgentString
            // cookie сайта (в том числе cf_clearance, пропуск после проверки) принимаем и сохраняем
            try {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(this, true)
            } catch (_: Throwable) {}
            addJavascriptInterface(object { @android.webkit.JavascriptInterface fun done(j: String) { extraBox.offer(j) } }, "EB")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) { if (url != "about:blank") searchLoaded = url }
            }
        }
        searchWeb = sw
        // свёрнутое окно: тонкая полоска у края экрана, вытаскивается свайпом внутрь
        val mini = EdgeTab(this).apply { visibility = View.GONE }
        ovMini = mini
        val lp = WindowManager.LayoutParams(
            dp(220), dp(262), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = prefs.getInt("ox", dp(8)); y = prefs.getInt("oy", dp(150)) }
        ovLp = lp
        // Окно двигается свайпом за любое место: короткое нажатие (в том числе «ПОИСК») доходит до страницы как обычно,
        // а когда палец сдвинулся больше чем на 10 dp, окно перехватывает жест и едет за пальцем. Положение запоминается.
        // Утащить окно за левый или правый край: оно свернётся в полоску с той стороны.
        val svc = this
        val col = object : LinearLayout(svc) {
            private var sx = 0f; private var sy = 0f; private var ox = 0; private var oy = 0; private var dragging = false
            override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
                if (ovCollapsed) return false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; dragging = false }
                    MotionEvent.ACTION_MOVE -> if (!dragging && (Math.abs(e.rawX - sx) > dp(10) || Math.abs(e.rawY - sy) > dp(10))) dragging = true
                }
                return dragging
            }
            override fun onTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_MOVE -> if (dragging) {
                        lp.x = ox + (e.rawX - sx).toInt(); lp.y = oy + (e.rawY - sy).toInt()
                        try { wm.updateViewLayout(this, lp) } catch (_: Exception) {}
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                        dragging = false
                        prefs.edit().putInt("ox", lp.x).putInt("oy", lp.y).apply()
                        val sw = resources.displayMetrics.widthPixels
                        if (lp.x < -dp(40)) setCollapsed(true, false)
                        else if (lp.x + lp.width > sw + dp(40)) setCollapsed(true, true)
                    }
                }
                return true
            }
        }
        col.orientation = LinearLayout.VERTICAL
        col.addView(w); col.addView(mini)
        // полоска: свайп от края внутрь разворачивает окно, вертикальное движение двигает полоску вдоль края; простое касание ничего не делает
        run {
            var sx = 0f; var sy = 0f; var oy = 0; var mode = 0
            mini.setOnTouchListener { _, e ->
                val dx = e.rawX - sx; val dy = e.rawY - sy
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; oy = lp.y; mode = 0 }
                    MotionEvent.ACTION_MOVE -> {
                        val inward = if (ovRight) -dx else dx
                        if (mode == 0) {
                            if (inward > dp(22) && Math.abs(dx) > Math.abs(dy)) { mode = 2; setCollapsed(false) }
                            else if (Math.abs(dy) > dp(10) && Math.abs(dy) > Math.abs(dx)) mode = 1
                        }
                        if (mode == 1) {
                            val maxY = maxOf(0, resources.displayMetrics.heightPixels - mini.height)
                            lp.y = (oy + dy).toInt().coerceIn(0, maxY)
                            try { wm.updateViewLayout(col, lp) } catch (_: Exception) {}
                        }
                    }
                    MotionEvent.ACTION_UP -> if (mode == 1) prefs.edit().putInt("oy", lp.y).apply()
                }
                true
            }
            // зона полоски не должна отдавать касания системному жесту «Назад»
            mini.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
                if (Build.VERSION.SDK_INT >= 29) v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, r - l, b - t))
            }
        }
        root = col
        wm.addView(col, lp)
        ovRoot = col
        // Окно поиска: размером с обычный экран (с 1 пикселем проверка Cloudflare часто не проходит), почти прозрачное и не ловит нажатия,
        // поэтому игре не мешает
        val swLp = WindowManager.LayoutParams(
            dp(360), dp(640), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        try { wm.addView(sw, swLp) } catch (_: Throwable) {}
        applyCollapsed(prefs.getBoolean("o_collapsed", false))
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
        // Экономия батареи: зеркало создаём без поверхности (кадры никуда не копируются) и подключаем её только на время поиска
        vd = proj.createVirtualDisplay("eurus", dm.widthPixels, dm.heightPixels, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, if (powerSave()) null else r.surface, null, null)
    }

    private fun powerSave(): Boolean = !capForced && getSharedPreferences("eurus", MODE_PRIVATE).getBoolean("save_power", true)

    // Выбрасывает старые кадры из очереди, чтобы после паузы не прочитать ник прошлого соперника
    private fun drainReader() {
        try { var k = 0; while (k++ < 4) { val im = reader?.acquireLatestImage() ?: break; im.close() } } catch (_: Throwable) {}
    }

    /** Включает копирование кадров экрана (на время поиска). */
    private fun captureOn() {
        try { drainReader(); vd?.setSurface(reader?.surface) } catch (_: Throwable) {}
    }

    /** Ставит копирование кадров на паузу, если включена экономия батареи. */
    private fun captureOff() {
        if (!powerSave()) return
        try { vd?.setSurface(null); drainReader() } catch (_: Throwable) { capForced = true; try { vd?.setSurface(reader?.surface) } catch (_: Throwable) {} }
    }

    // Кадр экрана целиком через MediaProjection
    private fun acquireBitmap(): Bitmap? {
        val img = acquireImage() ?: return null
        val sw = img.width; val sh = img.height
        val full = try { toBitmap(img) } finally { img.close() }
        if (full.width == sw) return full
        val out = Bitmap.createBitmap(full, 0, 0, sw, sh)
        if (out !== full) full.recycle()
        return out
    }

    // Следующий кадр экрана. Если после включения зеркала кадр не пришёл, возвращаемся к постоянной записи.
    private fun acquireImage(): Image? {
        val ps = powerSave()
        var img: Image? = null
        for (k in 0 until (if (ps) 70 else 40)) {   // опрос каждые 30 мс (было 150): кадр отдаём сразу, как он пришёл; общий потолок тот же
            img = reader?.acquireLatestImage()
            if (img != null) break
            Thread.sleep(30)
        }
        if (img == null && ps) {
            capForced = true
            try { vd?.setSurface(null); vd?.setSurface(reader?.surface) } catch (_: Throwable) {}
            for (k in 0 until 40) {
                img = reader?.acquireLatestImage()
                if (img != null) break
                Thread.sleep(30)
            }
        }
        return img
    }

    // Короткая вибрация, когда колода найдена (можно выключить в настройках)
    private fun buzz() {
        try {
            if (!getSharedPreferences("eurus", MODE_PRIVATE).getBoolean("vibrate", true)) return
            val eff = VibrationEffect.createWaveform(longArrayOf(0, 180, 100, 180), -1)
            val v: Vibrator? = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java)?.defaultVibrator
                else getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (v == null || !v.hasVibrator()) return
            // Обычную вибрацию приложений система глушит в режиме «Не беспокоить» и в беззвучном режиме: вибрируем с атрибутами будильника
            if (Build.VERSION.SDK_INT >= 33) v.vibrate(eff, android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_ALARM))
            else v.vibrate(eff, android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        } catch (_: Throwable) {}
    }

    // Скрытое окно поиска: после поиска грузим пустую страницу и усыпляем (сайт с его скриптами не крутится в фоне)
    // Если проверка не прошла вовремя, даём странице ещё 30 с дойти до конца: пропуск сохранится для следующего поиска.
    private fun sleepSearch() {
        val g = loadGen
        val delay = if (cfWait) 30_000L else 0L
        main.postDelayed({
            if (destroyed || g != loadGen || warming) return@postDelayed // начался новый поиск или прогрев: окно ещё нужно
            try {
                searchWeb?.loadUrl("about:blank"); searchWeb?.onPause(); searchWin(false)
                CookieManager.getInstance().flush()
            } catch (_: Throwable) {}
        }, delay)
    }

    private fun searchWin(show: Boolean) {
        try { searchWeb?.visibility = if (show) View.VISIBLE else View.GONE } catch (_: Throwable) {}
    }

    // Есть ли у скрытого окна действующий пропуск Cloudflare (cookie cf_clearance)
    private fun hasClearance(): Boolean = try {
        CookieManager.getInstance().getCookie("https://royaleapi.com")?.contains("cf_clearance") == true
    } catch (_: Throwable) { false }

    // Прогрев: в фоне открываем поиск royaleapi.com и ждём, пока Cloudflare выдаст пропуск. К первому поиску проверка уже пройдена.
    private fun warmUp() {
        if (destroyed || warming || busy.get() || System.currentTimeMillis() < rlUntil) return
        warming = true
        val first = !siteChecked
        siteChecked = true
        Thread {
            var passed = false
            try {
                loadGen++
                searchLoaded = null
                val url = "https://royaleapi.com/player/search/results?q=" + URLEncoder.encode("eurus", "UTF-8")
                main.post { searchWin(true); searchWeb?.onResume(); searchWeb?.loadUrl(url) }
                val end = System.currentTimeMillis() + CF_WAIT_MS
                while (!destroyed && System.currentTimeMillis() < end) {
                    Thread.sleep(500)
                    if (searchLoaded == null) continue
                    val box = LinkedBlockingQueue<String>()
                    main.post { searchWeb?.evaluateJavascript(PAGE_JS) { box.offer(it ?: "") } }
                    val raw = box.poll(1500, TimeUnit.MILLISECONDS) ?: continue
                    val o = try { JSONObject(JSONArray("[$raw]").getString(0)) } catch (e: Exception) { continue }
                    if (o.optBoolean("rl")) { rateLimitedNow(); break }
                    if (!o.optBoolean("cf") && o.optBoolean("ok")) {
                        cfSkipUntil = 0L
                        try { CookieManager.getInstance().flush() } catch (_: Throwable) {}
                        markWarm()
                        passed = true
                        break
                    }
                }
            } catch (_: Throwable) {
            } finally {
                warming = false
                if (first && !passed && !destroyed && !busy.get() && !searched) {
                    val limited = System.currentTimeMillis() < rlUntil
                    push(JSONObject().put("status", "hint").put("msg", if (limited) Lang.t("rl_msg", rlMinutes()) else Lang.t("cf_need", "")))
                }
                if (!busy.get() && !destroyed) sleepSearch()
            }
        }.start()
    }

    private fun markWarm() {
        warmTs = System.currentTimeMillis()
        try { getSharedPreferences("eurus", MODE_PRIVATE).edit().putLong("warm_ts", warmTs).apply() } catch (_: Throwable) {}
    }

    // Раз в 4 минуты, пока оверлей открыт: греем соединение с API-прокси (чтобы первый запрос не тратил время на TLS)
    // и, если приложение не занято, обновляем пропуск Cloudflare (его нет или он подтверждён больше 20 минут назад)
    private val warmTick = object : Runnable {
        override fun run() {
            if (destroyed) return
            Thread { try { api?.warm() } catch (_: Throwable) {} }.apply { isDaemon = true }.start()
            if (!busy.get() && !warming && System.currentTimeMillis() >= rlUntil && (!hasClearance() || System.currentTimeMillis() - warmTs > WARM_REFRESH_MS ||
                    (!siteChecked && System.currentTimeMillis() - warmTs > 5 * 60_000L))) warmUp()
            main.postDelayed(this, 4 * 60_000L)
        }
    }

    private fun toBitmap(img: Image): Bitmap {
        val pl = img.planes[0]
        val pad = pl.rowStride - pl.pixelStride * img.width
        val bmp = Bitmap.createBitmap(img.width + pad / pl.pixelStride, img.height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(pl.buffer)
        return bmp
    }

    // Что видно на странице поиска: игроки есть / это результаты без игроков / это проверка Cloudflare (на любом языке)
    private val PAGE_JS = "(function(){var t=document.body?document.body.innerText:'';var ti=document.title;var n=document.querySelectorAll('a[href^=\\\"/player/\\\"]').length;" +
        "var cf=(n===0&&t.length<700&&/cloudflare|security|moment|момент|проверк|verify|human|robot/i.test(t+' '+document.title));" +
        "var ok=n>0||/possible match|no players|no results/i.test(t)||(!cf&&/Player Search/i.test(t));" +
        "var rl=/error 1015|you are being rate limited|banned you temporarily/i.test(t);" +
        "var res=n>0||/possible match|no players|no results/i.test(t);var rd=document.readyState;" +
        "return JSON.stringify({res:res,rd:rd,href:location.href,title:ti,ok:ok,cf:cf,rl:rl,txt:t});})()"

    // Скрытое окно открывает поиск royaleapi.com и отдаёт текст страницы с результатами. Если сайт показал проверку Cloudflare,
    // ждём до CF_WAIT_MS (она проходит сама за 5-10 секунд), но как только появились результаты, отдаём их сразу.
    // Результатами считается только страница с игроками или фразой «possible matches», проверка Cloudflare на русском тоже не результат.
    private fun fetchSearchText(nick: String): String? {
        val start = System.currentTimeMillis()
        // идёт прогрев: страница уже проходит проверку, её не перезагружаем, а ждём (недолго: поиск ограничен по времени)
        // без клана сайт ждём дольше (до потолка поиска минус запас на запасной поиск по топу), с кланом он только дополнение
        val waitMs = if (noClanSearch) 8_500L else SEARCH_CF_WAIT_MS
        val cap = if (noClanSearch) searchDeadline - 1_200L else searchDeadline
        while (warming && System.currentTimeMillis() - start < waitMs && System.currentTimeMillis() < cap) Thread.sleep(100)
        if (warming && !hasClearance()) {
            siteWhy = "прогрев идёт, проверка Cloudflare ещё не пройдена"
            cfWait = true; cfHit = true; cfSkipUntil = System.currentTimeMillis() + 8_000
            return null
        }
        if (siteLoads >= SITE_LOADS_PER_RUN) { siteWhy = "лимит загрузок за поиск"; return null }
        if (siteLoads == 0 && System.currentTimeMillis() - lastSiteMs < siteGapMs) { siteWhy = "слишком скоро после прошлой загрузки"; return null }   // частые запросы Cloudflare блокирует
        siteLoads++
        lastSiteMs = System.currentTimeMillis()
        searchLoaded = null
        loadGen++
        val url = "https://royaleapi.com/player/search/results?q=" + URLEncoder.encode(nick, "UTF-8")
        main.post { searchWin(true); searchWeb?.onResume(); searchWeb?.loadUrl(url) }
        val began = System.currentTimeMillis()
        val end = minOf(began + waitMs, cap)
        var sawCf = false
        var prevLen = -1       // пока сигнала «загружено» нет: берём страницу, когда результаты видны и текст перестал расти
        var mark = 2_000L      // снимки состояния окна для лога: на 2, 4, 6 и 8 секунде
        fun snapshot(label: String) {
            val b = LinkedBlockingQueue<String>()
            main.post { searchWeb?.evaluateJavascript(PAGE_JS) { b.offer(it ?: "") } }
            val r = b.poll(400, TimeUnit.MILLISECONDS)
            val o = try { JSONObject(JSONArray("[$r]").getString(0)) } catch (e: Exception) { null }
            if (o == null) trace("$label: окно не отвечает")
            else trace("$label: loaded=${searchLoaded != null} url=${o.optString("href")} title=[${o.optString("title").take(80)}] text=[${o.optString("txt").take(200).replace('\n', ' ')}]")
        }
        while (System.currentTimeMillis() < end) {
            Thread.sleep(250)
            if (debugOn() && System.currentTimeMillis() - began >= mark && mark <= 8_000L) { snapshot("${mark / 1000} с"); mark += 2_000L }
            val box = LinkedBlockingQueue<String>()
            main.post { searchWeb?.evaluateJavascript(PAGE_JS) { box.offer(it ?: "") } }
            val raw = box.poll(1500, TimeUnit.MILLISECONDS) ?: continue
            val o = try { JSONObject(JSONArray("[$raw]").getString(0)) } catch (e: Exception) { continue }
            val q = try { android.net.Uri.parse(o.optString("href")).getQueryParameter("q") } catch (e: Exception) { null }
            if (o.optBoolean("rl")) { siteWhy = "ошибка 1015 (частые запросы)"; rateLimitedNow(); return null }   // ошибка 1015: ждать нечего
            if (o.optBoolean("cf")) { sawCf = true; continue }   // проверка идёт: ждём, она проходит сама
            val len = o.optString("txt").length
            val ready = if (searchLoaded != null) o.optBoolean("ok") else o.optBoolean("res") && len == prevLen
            prevLen = len
            if (ready && q == nick) {
                if (sawCf) { cfSkipUntil = 0L; try { CookieManager.getInstance().flush() } catch (_: Throwable) {} }
                markWarm()
                trace("окно: готово за ${System.currentTimeMillis() - began} мс")
                return o.optString("txt")
            }
        }
        if (debugOn()) snapshot("конец ожидания ${System.currentTimeMillis() - began} мс")
        // страница так и не загрузилась, и ждали мы по-настоящему (а не обрезаны потолком поиска): сайт пока пропускаем
        if (!sawCf && searchLoaded == null && System.currentTimeMillis() - began >= 6_000L) siteDownUntil = System.currentTimeMillis() + SITE_DOWN_MS
        siteWhy = if (sawCf) "проверка Cloudflare не прошла за ${(System.currentTimeMillis() - began) / 1000} с" else if (searchLoaded == null) "страница не загрузилась за ${(System.currentTimeMillis() - began) / 1000} с" else "страница загрузилась, но результат поиска не распознан"
        if (sawCf) {                           // проверка не прошла за отведённое время: недолго не пробуем снова
            cfWait = true; cfHit = true
            cfSkipUntil = System.currentTimeMillis() + 8_000
        }
        return null
    }

    private var siteRun = 0

    // Прямой запрос к поиску сайта с cookie и user-agent скрытого окна, без загрузки страницы. null: не вышло.
    private fun httpSearchPage(q: String): String? {
        cached(q)?.let { trace("запомненный ответ"); return it }
        var con: java.net.HttpURLConnection? = null
        val t = System.currentTimeMillis()
        try {
            con = java.net.URL("https://royaleapi.com/player/search/results?q=" + URLEncoder.encode(q, "UTF-8")).openConnection() as java.net.HttpURLConnection
            con.connectTimeout = 1_000; con.readTimeout = 1_500
            if (siteUa.isNotEmpty()) con.setRequestProperty("User-Agent", siteUa)
            CookieManager.getInstance().getCookie("https://royaleapi.com")?.let { con.setRequestProperty("Cookie", it) }
            con.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            con.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            val code = con.responseCode
            val body = (if (code < 400) con.inputStream else con.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            trace("прямой запрос: код $code, ${body.length} симв., ${System.currentTimeMillis() - t} мс")
            if (code == 429 || Regex("error 1015|you are being rate limited", RegexOption.IGNORE_CASE).containsMatchIn(body)) { rateLimitedNow(); return null }
            if (code != 200) { directOffUntil = System.currentTimeMillis() + DIRECT_OFF_MS; return null }
            if (pageCache.size > 30) pageCache.clear()
            pageCache[q] = System.currentTimeMillis() to body
            return body
        } catch (e: Exception) {
            trace("прямой запрос: ${e.javaClass.simpleName} за ${System.currentTimeMillis() - t} мс")
            directOffUntil = System.currentTimeMillis() + 60_000L
            return null
        } finally { try { con?.disconnect() } catch (_: Throwable) {} }
    }

    // HTML разбирается тем же кодом, что и в окне (assets/site.js). null: это не страница результатов.
    private fun parseSitePage(html: String, js: String): List<ApiClient.SitePlayer>? {
        val box = LinkedBlockingQueue<String>()
        val code = js.trim() + "([],0," + JSONObject.quote(html) + ")"
        main.post { searchWeb?.onResume(); searchWeb?.evaluateJavascript(code) { box.offer(it ?: "") } }
        val raw = box.poll(1_200, TimeUnit.MILLISECONDS) ?: run { trace("разбор: окно не ответило"); return null }
        val arr = try { JSONArray(raw) } catch (_: Exception) { return null }
        val out = ArrayList<ApiClient.SitePlayer>()
        for (k in 0 until arr.length()) {
            val o = arr.getJSONObject(k)
            out.add(ApiClient.SitePlayer(o.optString("n"), "#" + o.getString("t"), o.optString("c"), o.optBoolean("b")))
        }
        if (out.isEmpty() && !Regex("possible match|no players|no results", RegexOption.IGNORE_CASE).containsMatchIn(html)) { trace("разбор: страница не распознана"); return null }
        return out
    }

    // Быстрый путь без окна: сначала первый запрос, остальные варианты ника параллельно. null: идём старым путём через окно.
    private fun directSearch(queries: List<String>, confident: (List<ApiClient.SitePlayer>) -> Boolean): ApiClient.SiteOut? {
        val now = System.currentTimeMillis()
        if (now < directOffUntil || directLoads >= SITE_LOADS_PER_RUN || !hasClearance()) return null
        if (directLoads == 0 && cached(queries[0]) == null && now - lastSiteMs < siteGapMs) return null
        directLoads++
        return try {
            val js = assets.open("site.js").bufferedReader().readText()
            val first = httpSearchPage(queries[0])?.let { parseSitePage(it, js) } ?: return null
            lastSiteMs = System.currentTimeMillis()
            markWarm()
            val players = LinkedHashMap<String, ApiClient.SitePlayer>()
            for (p in first) players[p.tag] = p
            if (first.isNotEmpty() && confident(first)) return ApiClient.SiteOut(first, Lang.t("s_fast", first.size))
            var answered = 1
            val cs = java.util.concurrent.ExecutorCompletionService<String?>(netPool)
            val rest = queries.drop(1)
            for (q in rest) cs.submit(java.util.concurrent.Callable<String?> { httpSearchPage(q) })
            val end = minOf(System.currentTimeMillis() + 3_000, searchDeadline - 700)   // запас, чтобы успеть отдать то, что пришло
            for (k in rest.indices) {
                val f = cs.poll(maxOf(end - System.currentTimeMillis(), 1L), TimeUnit.MILLISECONDS) ?: break
                val list = f.get()?.let { parseSitePage(it, js) } ?: continue
                answered++
                for (p in list) if (!players.containsKey(p.tag)) players[p.tag] = p
                if (players.isNotEmpty() && confident(players.values.toList())) break
            }
            ApiClient.SiteOut(players.values.toList(), Lang.t("s_n", players.size, answered, queries.size))
        } catch (e: Exception) {
            trace("прямой путь: ${e.javaClass.simpleName}")
            null
        }
    }

    // Сайт royaleapi.com через скрытое окно. Первый запрос загружается страницей (так проходит защита сайта),
    // остальные запросы выполняются из этой же страницы одновременно (assets/site.js).
    // confident(игроки): как только в любом ответе есть уверенное совпадение, остальные ответы не ждём.
    private fun siteSearch(all: List<String>, confident: (List<ApiClient.SitePlayer>) -> Boolean): ApiClient.SiteOut? {
        if (all.isEmpty()) return null
        if (System.currentTimeMillis() < cfSkipUntil) { cfHit = true; return null } // сайт просил проверку: не ждём впустую
        if (System.currentTimeMillis() >= searchDeadline) return null
        if (System.currentTimeMillis() < siteDownUntil) { siteWhy = "сайт не отвечает: нажми «Пройти проверку RoyaleAPI» в приложении"; trace(siteWhy); return null }
        val queries = takeBudget(all)
        if (queries.isEmpty()) { siteWhy = "лимит запросов к сайту, пауза до минуты"; trace(siteWhy); return null }
        directSearch(queries, confident)?.let { return it }
        val firstText = fetchSearchText(queries[0]) ?: return null
        val firstPlayers = ApiClient.parseSearchText(firstText)
        if (firstPlayers.isNotEmpty() && confident(firstPlayers))
            return ApiClient.SiteOut(firstPlayers, Lang.t("s_fast", firstPlayers.size))
        val players = LinkedHashMap<String, ApiClient.SitePlayer>()
        extraBox.clear()
        val rid = ++siteRun
        val js = assets.open("site.js").bufferedReader().readText() + "(" + JSONArray(queries).toString() + "," + rid + ");"
        main.post { searchWeb?.evaluateJavascript(js, null) }
        fun addList(list: JSONArray) {
            for (k in 0 until list.length()) {
                val o = list.getJSONObject(k)
                val tag = "#" + o.getString("t")
                if (!players.containsKey(tag)) {
                    players[tag] = ApiClient.SitePlayer(o.optString("n"), tag, o.optString("c"), o.optBoolean("b"))
                }
            }
        }
        val end = minOf(System.currentTimeMillis() + 5_000, searchDeadline - 300)
        var answered = 0; var early = false; var finished = false
        while (!finished && !early) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) break
            val j = extraBox.poll(left, TimeUnit.MILLISECONDS) ?: break
            try {
                val o = JSONObject(j)
                if (o.optInt("rid", -1) != rid) continue // запоздавший ответ прошлого поиска
                if (o.optBoolean("done")) {
                    val arr = o.optJSONArray("all")
                    if (arr != null) {
                        var n = 0
                        for (qi in 0 until arr.length()) { val l = arr.optJSONArray(qi) ?: continue; n++; addList(l) }
                        answered = n
                    }
                    finished = true
                } else {
                    val l = o.optJSONArray("r") ?: continue
                    answered++; addList(l)
                    if (players.isNotEmpty() && confident(players.values.toList())) early = true
                }
            } catch (_: Exception) {}
        }
        val note: String
        if (players.isEmpty()) {
            // разбор по разметке ничего не дал: берём текст первой страницы
            for (p in firstPlayers) players[p.tag] = p
            note = Lang.t("s_text", players.size) + (if (answered == 0) Lang.t("s_noans") else "")
        } else {
            note = Lang.t("s_n", players.size, answered, queries.size) + (if (early) Lang.t("s_early") else "")
        }
        return ApiClient.SiteOut(players.values.toList(), note)
    }

    // Пользователь выбрал игрока из списка вариантов
    // Кнопка в оверлее: открыть видимое окно проверки RoyaleApi (разрешение «поверх других окон» уже выдано, поэтому запуск из службы допустим)
    private fun openCheck() {
        try {
            startActivity(Intent(this, CheckActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
            push(JSONObject().put("status", "hint").put("msg", Lang.t("cf_open_fail")))
        }
    }

    private fun pickDeck(tag: String) {
        if (!busy.compareAndSet(false, true)) return
        try {
            push(JSONObject().put("status", "searching").put("nick", "…"))
            val t1 = System.currentTimeMillis()
            val deck = freshApi().deck(tag)
            val times = JSONObject().put("ocr", 0).put("find", System.currentTimeMillis() - t1)
            if (deck != null) { freshApi().remember(tag); Stats.report(this, 0, 1, -1, lastScript, mode = curMode()); buzz() }
            push(if (deck != null) JSONObject().put("status", "ok").put("deck", deck).put("t", times)
            else JSONObject().put("status", "error").put("msg", Lang.t("err_nobattles")))
        } catch (e: Exception) {
            push(JSONObject().put("status", "error").put("msg", e.message ?: Lang.t("err_generic")))
        } finally {
            busy.set(false)
        }
    }

    private fun push(o: JSONObject) {
        val js = o.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        main.post { web?.evaluateJavascript("render($js)", null) }
    }

    // Пустой серый значок клана (у игрока без клана) vs цветной значок. Не зависит от языка игры.
    // Пороги проверены на скриншотах 1080x2400: пустой ~0.1 цветных пикселей, настоящий ~0.58.
    private fun badgeEmpty(bmp: Bitmap, sw: Int, sh: Int): Boolean {
        // значок клана стоит слева от выбранной пользователем области
        val bx1 = region[0] - 0.005f
        if (bx1 < 0.02f) return false
        val x0 = (maxOf(region[0] - 0.085f, 0f) * sw).toInt(); val x1 = (bx1 * sw).toInt()
        val y0 = (region[1] * sh).toInt(); val y1 = ((region[1] + 0.04f) * sh).toInt().coerceAtMost(sh)
        var n = 0; var colorful = 0; var bright = 0
        for (yy in y0 until y1 step 2) for (xx in x0 until x1 step 2) {
            val c = bmp.getPixel(xx, yy)
            val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
            n++
            if (mx > 127 && (mx - mn) * 100 > 45 * mx) colorful++
            if (mx > 204) bright++
        }
        return n > 0 && colorful * 100 < 25 * n && bright * 100 < 10 * n
    }

    // ---------- выбор области ника и клана ----------
    private fun grabFrame(): Bitmap? {
        return acquireBitmap()
    }

    // Прячет окно, делает снимок экрана и показывает его на весь экран с рамкой, которую двигает пользователь
    private fun startCalibration() {
        main.post {
            if (calib != null) return@post
            root?.visibility = View.INVISIBLE
            exec.schedule(Runnable {
                captureOn()
                val bmp = try { grabFrame() } catch (e: Throwable) { null }
                if (!busy.get()) captureOff()
                main.post {
                    if (bmp == null) {
                        root?.visibility = View.VISIBLE
                        push(JSONObject().put("status", "error").put("msg", Lang.t("err_noframe")))
                    } else showCalib(bmp)
                }
            }, 400, TimeUnit.MILLISECONDS)
        }
    }

    @Suppress("DEPRECATION")
    private fun showCalib(bmp: Bitmap) {
        val dm = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(dm)
        val dd = dm.density
        fun dp(x: Int) = (x * dd).toInt()
        val frame = FrameLayout(this)
        frame.addView(ImageView(this).apply { setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_XY },
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val cv = CalibView(this, region)
        frame.addView(cv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val hint = TextView(this).apply {
            text = Lang.t("calib_hint")
            setTextColor(Color.WHITE); textSize = 13f
            setPadding(dp(16), dp(12), dp(16), dp(12)); setBackgroundColor(0xDD050A1F.toInt())
        }
        frame.addView(hint, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
            .apply { gravity = Gravity.CENTER_VERTICAL })
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val cancel = Button(this).apply { text = Lang.t("calib_cancel") }
        val save = Button(this).apply { text = Lang.t("calib_save") }
        bar.addView(cancel); bar.addView(save)
        frame.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT)
            .apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; bottomMargin = dp(120) })
        val lp = WindowManager.LayoutParams(
            dm.widthPixels, dm.heightPixels, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        fun close() {
            try { wm.removeView(frame) } catch (_: Exception) {}
            calib = null
            root?.visibility = View.VISIBLE
        }
        save.setOnClickListener {
            val r = cv.fractions()
            region = r
            getSharedPreferences("eurus", MODE_PRIVATE).edit()
                .putString("region", r.joinToString(",") { "%.4f".format(java.util.Locale.US, it) })
                .putBoolean("calibrated", true).apply()
            close()
            push(JSONObject().put("status", "hint").put("msg", Lang.t("hint_saved")))
        }
        cancel.setOnClickListener { close() }
        calib = frame
        wm.addView(frame, lp)
    }

    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)

    private class Frame(val nick: Bitmap, val clan: Bitmap, val noBadge: Boolean, val num: Bitmap? = null)

    // Один кадр экрана -> полоски ника и клана (+ есть ли значок клана)
    private fun grabStrips(withNum: Boolean = false): Frame? {
        val bmp = acquireBitmap() ?: return null
        val sw = bmp.width; val sh = bmp.height
        val x = (region[0] * sw).toInt(); val y = (region[1] * sh).toInt()
        val cw = ((region[2] - region[0]) * sw).toInt().coerceAtLeast(10)
        val ch = ((region[3] - region[1]) * sh).toInt().coerceAtLeast(10)
        val crop = Bitmap.createBitmap(bmp, x, y, minOf(cw, sw - x), minOf(ch, sh - y))
        val noBadge = badgeEmpty(bmp, sw, sh)
        // Число (кубки или медали) стоит сразу под строкой клана: берём полоску ниже рамки, левую половину по ширине
        val num: Bitmap? = if (withNum) try {
            val nw = (cw * 0.5f).toInt().coerceAtLeast(10)
            val ny = (y + ch - ch * 0.05f).toInt()
            val nh = (ch * 0.62f).toInt().coerceAtLeast(10)
            if (x + nw <= sw && ny + nh <= sh) Bitmap.createBitmap(bmp, x, ny, nw, nh) else null
        } catch (_: Throwable) { null } else null
        val own = ownWindowCovers(sw, sh)
        bmp.recycle()
        // Верхняя половина области = ник, нижняя = клан («Не в клане» у игрока без клана)
        val half = splitRow(crop).coerceIn(1, maxOf(1, crop.height - 1))
        lastCrop = crop.copy(Bitmap.Config.ARGB_8888, false)   // для запасного чтения через сервер
        val nickStrip = Bitmap.createBitmap(crop, 0, 0, crop.width, half)
        var clanStrip = Bitmap.createBitmap(crop, 0, half, crop.width, (crop.height - half).coerceAtLeast(1))
        cover = if (own) "cover_own" else if (!hasLetters(nickStrip) || lightPanel(nickStrip)) "cover_other" else null
        if (!hasLetters(clanStrip)) clanStrip = Bitmap.createBitmap(clanStrip.width, clanStrip.height, Bitmap.Config.ARGB_8888)
        crop.recycle()
        return Frame(nickStrip, clanStrip, noBadge, num)
    }

    // Наше окно (или свёрнутая полоска) лежит на строке ника
    private fun ownWindowCovers(sw: Int, sh: Int): Boolean {
        val v = ovRoot ?: return false
        if (v.visibility != View.VISIBLE || v.width == 0) return false
        val p = IntArray(2); v.getLocationOnScreen(p)
        val nick = android.graphics.Rect((region[0] * sw).toInt(), (region[1] * sh).toInt(),
            (region[2] * sw).toInt(), ((region[1] + region[3]) / 2 * sh).toInt())
        val x = android.graphics.Rect(p[0], p[1], p[0] + v.width, p[1] + v.height)
        if (!x.intersect(nick)) return false
        return x.width() * x.height() * 10 >= nick.width() * nick.height()
    }

    // Сплошная светлая плашка (уведомление, всплывающее окно): в обычной строке ника белого заметно меньше
    private fun lightPanel(b: Bitmap): Boolean {
        var n = 0; var light = 0
        for (y in 0 until b.height step 2) for (x in 0 until b.width step 2) {
            val c = b.getPixel(x, y)
            n++
            if (minOf(c shr 16 and 255, c shr 8 and 255, c and 255) > 225) light++
        }
        return n > 0 && light * 100 > 55 * n
    }

    // Строка, по которой область делится на ник (сверху) и клан (снизу): середина самой широкой «пустой» полосы между двумя строками текста.
    // Пустая строка = почти нет тёмных пикселей (у обоих текстов есть тёмная обводка). Выше полосы должен быть текст ника (не меньше 20% всех
    // тёмных пикселей), ниже текст клана (не меньше 15%). Если пустых строк нет (хвосты букв ника касаются клана), режем по самой «тонкой»
    // строке между ними. Если и её нет (например, тёмный фон), делим пополам, как раньше.
    // Буквы в игре белые или цветные с чёрной обводкой. Нет тёмных пикселей рядом со светлыми: это пустой фон
    @Volatile private var lastCrop: Bitmap? = null
    private val latinQuick by lazy {
        com.google.mlkit.vision.text.TextRecognition.getClient(com.google.mlkit.vision.text.latin.TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    // крайние столбцы, где есть буквы (тёмная обводка рядом со светлым)
    private fun inkColumns(b: Bitmap): Pair<Int, Int>? {
        val w = b.width; val h = b.height
        val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
        fun mx(c: Int) = maxOf(c shr 16 and 255, c shr 8 and 255, c and 255)
        fun light(c: Int) = mx(c) > 190
        val cols = (9 until w - 9).filter { x ->
            (0 until h).count { y -> val i = y * w + x; mx(px[i]) < 60 && (light(px[i - 7]) || light(px[i + 7])) } >= 6
        }
        return if (cols.isEmpty()) null else cols.first() to cols.last()
    }

    // Быстрое чтение латиницы: true, если строка прочитана уверенно и целиком латиницей
    private fun quickLatin(strip: Bitmap): Boolean {
        if (!Access.required()) return true   // без сервера Gemini недоступен: обычный путь
        return try {
            val big = Bitmap.createScaledBitmap(strip, strip.width * 3, strip.height * 3, true)
            val text = com.google.android.gms.tasks.Tasks.await(
                latinQuick.process(com.google.mlkit.vision.common.InputImage.fromBitmap(big, 0)), 1_500L, TimeUnit.MILLISECONDS)
            val line = text.textBlocks.flatMap { it.lines }.maxByOrNull { it.text.length } ?: return false
            val box = line.boundingBox ?: return false
            val ink = inkColumns(big) ?: return false
            // буквы за пределами прочитанного (иероглифы, эмодзи) — ник прочитан не весь
            line.confidence >= 0.6f && line.elements.all { it.confidence >= 0.5f } &&
                ink.second - box.right <= box.height() * 0.8 && box.left - ink.first <= box.height() * 1.5 &&
                line.text.count { it in 'a'..'z' || it in 'A'..'Z' } >= 3 && line.text.all { it.code < 0x250 }
        } catch (_: Exception) { false }
    }

    // Трудный ник читает Gemini через наш Worker: уходит только полоска с ником и кланом. Лимит на телефон считает сервер
    private fun cloudRead(): Pair<String, String>? {
        val img = lastCrop ?: return null
        if (!Access.required()) return null
        return try {
            val bytes = java.io.ByteArrayOutputStream().also { img.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()
            val url = Config.SUB_API.trimEnd('/') + "/ocr?d=" + Access.deviceId(this)
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 3000; c.readTimeout = 7000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "image/jpeg")
            c.outputStream.use { it.write(bytes) }
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            c.disconnect()
            val nick = o.optString("nick").trim()
            DebugLog.append(this, "gemini: nick=[$nick] clan=[${o.optString("clan")}] ${o.optString("error")}\n")
            if (nick.isEmpty()) null else nick to o.optString("clan").trim()
        } catch (e: Exception) { DebugLog.append(this, "gemini: ${e.message}\n"); null }
    }

    private fun hasLetters(b: Bitmap): Boolean {
        val w = b.width; val h = b.height
        val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
        fun mx(c: Int) = maxOf(c shr 16 and 255, c shr 8 and 255, c and 255)
        fun light(c: Int) = minOf(c shr 16 and 255, c shr 8 and 255, c and 255) > 170
        var n = 0
        for (y in 0 until h) for (x in 3 until w - 3) {
            val i = y * w + x
            if (mx(px[i]) < 80 && (light(px[i - 2]) || light(px[i + 2]) || light(px[i - 3]) || light(px[i + 3]))) if (++n >= 12) return true
        }
        return false
    }

    private fun splitRow(crop: Bitmap): Int = keepNickWhole(crop, rawSplitRow(crop))

    // Граница не должна резать буквы ника: если цветные буквы продолжаются ниже неё, опускаем границу под них
    private fun keepNickWhole(crop: Bitmap, half: Int): Int {
        val w = crop.width; val h = crop.height
        if (h < 16 || w < 16 || half < 3 || half >= h - 3) return half
        val px = IntArray(w * h)
        crop.getPixels(px, 0, w, 0, 0, w, h)
        fun mx(c: Int) = maxOf(c shr 16 and 255, c shr 8 and 255, c and 255)
        fun mn(c: Int) = minOf(c shr 16 and 255, c shr 8 and 255, c and 255)
        fun color(c: Int) = mx(c) >= 158 && (mx(c) - mn(c)) * 100 >= mx(c) * 38
        fun white(c: Int) = mn(c) > 205
        fun count(y: Int, test: (Int) -> Boolean): Int {
            var n = 0
            for (x in 3 until w - 3) {
                val i = y * w + x
                if (mx(px[i]) < 80 && (test(px[i - 2]) || test(px[i + 2]) || test(px[i - 3]) || test(px[i + 3]))) n++
            }
            return n
        }
        val row = IntArray(h) { count(it, ::color) }
        if ((half - 3 until half).none { row[it] >= 4 } || (half until half + 3).none { row[it] >= 4 }) return half
        var end = half; var gap = 0; var peak = 1; var y = half - 3
        while (y < h && gap < 2) {
            peak = maxOf(peak, row[y])
            if (y >= half) {
                if (row[y] >= 4 && row[y] * 5 >= peak) { end = y; gap = 0 } else gap++
            }
            y++
        }
        var cut = end + 3
        val wh = IntArray(h) { count(it, ::white) }
        for (j in half + 4 until minOf(cut, h)) if (wh[j] >= 8 && wh[j - 1] < 3 && wh[j - 2] < 3) { cut = j - 1; break }
        return if (cut * 100 <= h * 76 && (cut - half) * 100 <= h * 35) cut else half
    }

    private fun rawSplitRow(crop: Bitmap): Int {
        val w = crop.width; val h = crop.height
        val fallback = (h / 2).coerceAtLeast(1)
        if (h < 16 || w < 16) return fallback
        val px = IntArray(w * h)
        crop.getPixels(px, 0, w, 0, 0, w, h)
        val cnt = IntArray(h)
        for (yy in 0 until h) {
            var n = 0; var x = 0
            while (x < w) {
                val c = px[yy * w + x]
                if (maxOf(c shr 16 and 255, c shr 8 and 255, c and 255) < 51) n++
                x += 2
            }
            cnt[yy] = n
        }
        val pre = IntArray(h + 1)
        for (i in 0 until h) pre[i + 1] = pre[i] + cnt[i]
        val tot = pre[h]
        val thr = maxOf(2, w / 200)
        var firstText = -1; var lastText = -1
        for (yy in 0 until h) if (cnt[yy] > thr) { if (firstText < 0) firstText = yy; lastText = yy }
        if (firstText < 0 || tot == 0) return fallback
        val lo = (h * 0.25f).toInt(); val hi = (h * 0.78f).toInt()
        var bestLen = 0; var bestMid = -1
        var y = lo
        while (y < hi) {
            if (cnt[y] <= thr) {
                val s0 = y
                while (y < hi && cnt[y] <= thr) y++
                val enough = pre[s0] * 5 >= tot && (tot - pre[y]) * 100 >= tot * 15
                if (firstText < s0 && lastText >= y && enough && y - s0 > bestLen) { bestLen = y - s0; bestMid = (s0 + y - 1) / 2 }
            } else y++
        }
        if (bestLen >= 1 && bestMid in 1 until h) return bestMid
        // пустых строк нет: самая «тонкая» строка между двумя текстами (сумма по трём соседним строкам)
        var vy = -1; var vv = Int.MAX_VALUE
        for (yy in lo until hi) {
            val sm = cnt[maxOf(0, yy - 1)] + cnt[yy] + cnt[minOf(h - 1, yy + 1)]
            if (sm < vv) { vv = sm; vy = yy }
        }
        if (vy > 0) {
            var ma = 0; var mb = 0
            for (yy in 0 until vy) ma = maxOf(ma, cnt[yy])
            for (yy in vy until h) mb = maxOf(mb, cnt[yy])
            if (vv * 5 <= 6 * minOf(ma, mb) && pre[vy] * 5 >= tot && (tot - pre[vy]) * 100 >= tot * 15) return vy
        }
        return fallback
    }

    // Объединяет варианты из нескольких кадров: чаще встречающиеся выше, при равенстве сохраняется исходный порядок
    private fun mergeCands(lists: List<List<String>>): List<String> {
        val first = LinkedHashMap<String, String>()
        val count = HashMap<String, Int>()
        for (l in lists) for (c in l) {
            val k = TextUtil.skeleton(c)
            if (k.isEmpty()) continue
            if (!first.containsKey(k)) first[k] = c
            count[k] = (count[k] ?: 0) + 1
        }
        return first.keys.sortedByDescending { count[it] ?: 0 }.map { first[it].orEmpty() }.take(6)
    }

    // Полное чтение ника и/или клана всеми распознавателями по свежему кадру (латиница, китайский, японский, корейский, деванагари,
    // кириллица, арабский). Возвращает только варианты, которых ещё нет в known*. Ник и клан читаются параллельно.
    private fun rereadAll(knownNicks: List<String>, knownClans: List<String>, doNick: Boolean, doClan: Boolean): ApiClient.Extra {
        val fr = grabStrips() ?: return ApiClient.Extra(emptyList(), emptyList())
        var clanDone = true
        try {
            val cf = if (doClan) ioPool.submit(java.util.concurrent.Callable<List<String>> { ocr.read(fr.clan, true, false, true).candidates }) else null
            val nicks = if (doNick) {
                val have = knownNicks.map { TextUtil.skeleton(it) }.toSet()
                ocr.read(fr.nick, true, true, true).candidates.filter { TextUtil.skeleton(it) !in have }
            } else emptyList()
            val clans = try {
                val have = knownClans.map { TextUtil.skeleton(it) }.toSet()
                cf?.get(6, TimeUnit.SECONDS)?.filter { TextUtil.skeleton(it) !in have && !TextUtil.isNoClan(listOf(it)) } ?: emptyList()
            } catch (_: Exception) { clanDone = false; emptyList<String>() }
            return ApiClient.Extra(nicks, clans)
        } finally {
            fr.nick.recycle()
            if (clanDone) fr.clan.recycle() // если клан ещё читается, полоску не трогаем
        }
    }

    // Фоновые повторы: поиск идёт сам, пока игрок не найдётся (или не пройдёт RETRY_MAX_MS). Новый поиск по кнопке отменяет повторы.
    private fun startRetry(c: RetryCtx) {
        val gen = ++retryGen
        // отдельный поток: пул распознавания (ioPool) занят чтением кадров нового поиска
        Thread(Runnable {
            retryActive = true
            try {
                val end = System.currentTimeMillis() + RETRY_MAX_MS
                var tries = 0
                while (!destroyed && gen == retryGen && System.currentTimeMillis() < end) {
                    // паузы растут: сначала часто, потом реже
                    val pause = when { tries == 0 -> 1_500L; tries < 3 -> 2_500L; tries < 6 -> 5_000L; else -> 10_000L }
                    try { Thread.sleep(pause) } catch (_: InterruptedException) { return@Runnable }
                    if (gen != retryGen || destroyed) return@Runnable
                    if (System.currentTimeMillis() < rlUntil) {
                        push(JSONObject().put("status", "hint").put("msg", Lang.t("rl_msg", rlMinutes())).put("retry", false))
                        return@Runnable
                    }
                    if (!busy.compareAndSet(false, true)) continue
                    try {
                        if (gen != retryGen) return@Runnable
                        tries++
                        cfHit = false; cfWait = false
                        searchReq = 0; siteLoads = 0; directLoads = 0; siteGapMs = SITE_GAP_RETRY_MS; siteWhy = ""; siteTrace.setLength(0)   // повтор: страницу сайта не чаще, чем раз в SITE_GAP_RETRY_MS
                        val t1 = System.currentTimeMillis()
                        val sd = t1 + 7_000L
                        searchDeadline = sd
                        noClanSearch = true
                        val out = try {
                            freshApi().also { runApi = it; it.rawClans = c.raw }.lookup(c.nicks, c.clans, c.noClan, c.clanTag, sd, sd + 2_000L, null, c.shown) { q, ok -> siteSearch(q, ok) }
                        } catch (e: Exception) {
                            val m = e.message ?: ""
                            if (debugOn()) DebugLog.append(this, "повтор $tries: ошибка $m\n")
                            if (m.startsWith("API 401") || m.startsWith("API 403")) return@Runnable  // токен или IP не подходят: повторять бессмысленно
                            continue
                        }
                        if (debugOn()) DebugLog.append(this, "повтор $tries: " + (if (out.deck != null) "deck " + out.deck.optString("player") else "вариантов ${out.choices.size}") +
                            " | ${out.diag} | ${System.currentTimeMillis() - t1} ms" + (if (siteWhy.isNotEmpty()) "  site: $siteWhy" else "") + "\n" + takeTrace() + "\n")
                        if (gen != retryGen) return@Runnable
                        val times = JSONObject().put("ocr", 0).put("find", System.currentTimeMillis() - t1)
                        if (out.deck != null) { push(JSONObject().put("status", "ok").put("deck", out.deck).put("t", times)); buzz(); return@Runnable }
                        if (out.choices.isNotEmpty()) {
                            val arr = JSONArray()
                            for (ch in out.choices) arr.put(JSONObject().put("n", ch.name).put("c", ch.clan).put("t", ch.tag).put("m", if (ch.maybe) Lang.t("d_maybe") else "").put("h", ch.other))
                            val ro = out.choices.all { it.roster }
                            buzz()
                            push(JSONObject().put("status", "choose").put("all", Lang.t("d_showall")).put("none", Lang.t("d_noinclan")).put("nick", c.nicks[0]).put("choices", arr)
                                .put("roster", ro).put("clan", if (ro) out.choices[0].clan else "").put("diag", out.diag).put("t", times))
                            return@Runnable
                        }
                        if (out.noBattles) return@Runnable  // игрок найден, но у него нет боёв: повторять нечего
                        // Все пути ответили, а совпадений нет: тот же запрос даст тот же результат. Повторяем, только если что-то не успело
                        // или не ответило (не хватило времени, сайт недоступен).
                        if (!(out.incomplete || out.cf)) break
                        if (cfHit && !warming) warmUp()    // сайт просил проверку: заодно пробуем её пройти
                    } finally { busy.set(false) }
                }
                if (gen == retryGen && !destroyed) {
                    if (cfHit && System.currentTimeMillis() < rlUntil) push(JSONObject().put("status", "hint").put("msg", Lang.t("rl_msg", rlMinutes())).put("retry", false))
                    else if (cfHit) push(JSONObject().put("status", "hint").put("msg", Lang.t("cf_need", c.nicks[0])).put("retry", false))
                    else push(JSONObject().put("status", "notfound").put("nick", c.nicks[0]).put("clan", c.clans.firstOrNull() ?: "")
                        .put("noClan", c.noClan).put("retry", false))
                    sleepSearch()
                }
            } finally { retryActive = false }
        }).apply { isDaemon = true }.start()
    }

    // Один поиск по нажатию кнопки: кадр -> чтение ника и клана -> поиск игрока -> колода или список вариантов
    private fun scanOnce() {
        // новый поиск отменяет фоновые повторы и ждёт, пока они отпустят поиск
        retryGen++
        if (retryActive) { runApi?.cancel(); var w = 0; while (busy.get() && w < 40) { Thread.sleep(100); w++ } }
        lastCtx = null
        if (!busy.compareAndSet(false, true)) return
        try {
            if (!Access.isAllowed(this)) {
                push(JSONObject().put("status", "error").put("msg", Lang.t("err_sub")))
                return
            }
            if (!getSharedPreferences("eurus", MODE_PRIVATE).getBoolean("calibrated", false)) {
                push(JSONObject().put("status", "hint").put("msg", Lang.t("hint_calib")))
                startCalibration()
                return
            }
            push(JSONObject().put("status", "searching").put("nick", "…"))
            cfHit = false
            cfWait = false
            searchReq = 0; siteLoads = 0; directLoads = 0; siteGapMs = 3_000L; siteWhy = ""; siteTrace.setLength(0)   // новый поиск по кнопке: пауза минимальная
            api?.drainNotes()                                   // заметки прошлых поисков в диагностике только путают
            captureOn()
            val t0 = System.currentTimeMillis()
            val nickLists = ArrayList<List<String>>()
            val clanLists = ArrayList<List<String>>()
            val clanRaw = ArrayList<String>()
            var noBadge = false
            var gotFrame = false
            var fastNick = false
            var prevRaw: Set<String>? = null
            var fastClan = false
            searched = true
            var clanBlank = false   // полоска клана пустая: клана нет или он не на кадре
            var shownNum: Int? = null   // число под кланом (кубки или медали)
            val needNum = curMode() !in setOf("tournament", "challenge")   // в Турнире и Испытании число не проверяется, читать его незачем
            val tm = StringBuilder()    // время этапов для debug.txt
            val dbgOn = getSharedPreferences("eurus", MODE_PRIVATE).let { it.getBoolean("dev", false) && it.getBoolean("debug", false) }
            val dbg = StringBuilder()
        // Сначала быстрая латиница. Если она не уверена, сразу Gemini; долгие модели остаются запасными (Gemini не ответил)
        var cloudDone = false
        grabStrips(needNum)?.let { fr ->
            if (!quickLatin(fr.nick)) {
                // трудный ник: Gemini и местные модели стартуют вместе, при сбое Gemini ждать заново не нужно
                val cloudF = ioPool.submit(java.util.concurrent.Callable<Pair<String, String>?> { cloudRead() })
                val nickF = ioPool.submit(java.util.concurrent.Callable { ocr.read(fr.nick, false, true) })
                val clanF = ioPool.submit(java.util.concurrent.Callable { ocr.read(fr.clan, false, false) })
                if (dbgOn) {
                    val at = java.text.SimpleDateFormat("HH-mm-ss", java.util.Locale.US).format(java.util.Date(t0))
                    DebugLog.saveImage(this, fr.nick, "${at}_nick.png"); DebugLog.saveImage(this, fr.clan, "${at}_clan.png")
                    dbg.append("фото: ${at}_nick.png, ${at}_clan.png\n")
                }
                val g = try { cloudF.get(7_500L, TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
                if (g != null) {
                    cloudDone = true
                    nickF.cancel(true); clanF.cancel(true)
                    nickLists.add(listOf(g.first))
                    if (g.second.isNotEmpty()) { clanLists.add(listOf(g.second)); clanRaw.add(g.second) }
                    tm.append("gemini ${System.currentTimeMillis() - t0}; ")
                } else {
                    val nickR = try { nickF.get(6_000L, TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
                    if (nickR != null && nickR.candidates.isNotEmpty()) {
                        cloudDone = true   // кадр уже прочитан, Gemini повторно не спрашиваем
                        nickLists.add(nickR.candidates)
                        if (nickR.fast) fastNick = true
                        val clanR = try { clanF.get(3_000L, TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
                        if (clanR != null) { clanLists.add(clanR.candidates); clanRaw.addAll(clanR.raw); if (clanR.fast) fastClan = true }
                        tm.append("local ${System.currentTimeMillis() - t0}; ")
                    }
                }
                if (cloudDone) {
                    gotFrame = true; noBadge = fr.noBadge
                    if (needNum) shownNum = fr.num?.let { try { ocr.readNumber(it) } catch (_: Throwable) { null } }
                }
            }
            // полоски не освобождаем вручную: отменённое чтение может ещё работать с ними
        }
        // До трёх кадров: следующий берём, только если ник прочитан неуверенно
        if (!cloudDone) for (attempt in 0 until 3) {
                val tg0 = System.currentTimeMillis()
                val fr = grabStrips(needNum && shownNum == null)
                if (fr == null) {
                    if (!gotFrame) {
                        Stats.report(this, 0, 0, Stats.R_NR, mode = curMode())
                        push(JSONObject().put("status", "error").put("msg", Lang.t("err_noframe")))
                        return
                    }
                    break
                }
                gotFrame = true
                tm.append("f${attempt + 1}: grab ${System.currentTimeMillis() - tg0}")
                if (attempt == 0) noBadge = fr.noBadge
                val retry = attempt > 0
                // Строку клана читаем всегда: по тексту надёжнее отличить «Не в клане» от настоящего клана, чем по значку
                val needClan = attempt == 0 || (clanLists.all { it.isEmpty() } && !TextUtil.isNoClan(clanRaw))
                val clanF = if (needClan) ioPool.submit(java.util.concurrent.Callable { ocr.read(fr.clan, retry, false) }) else null
                // число под кланом читается параллельно с ником и кланом (раньше шло после ника отдельным шагом)
                val numBmp = fr.num
                var numLate = false
                val numF = if (needNum && shownNum == null && numBmp != null)
                    ioPool.submit(java.util.concurrent.Callable<Int?> { try { ocr.readNumber(numBmp) } catch (_: Throwable) { null } }) else null
                val tn0 = System.currentTimeMillis()
                val nickR = ocr.read(fr.nick, retry, true)
                tm.append(", nick ${System.currentTimeMillis() - tn0}")
                val tc0 = System.currentTimeMillis()
                // ник уверенный: клан ждём недолго, иначе поиск стартует без него (тогда сайт пойдёт сразу)
                var clanLate = false
                val clanR = try { clanF?.get(if (nickR.sure) 4_500L else 6_000L, TimeUnit.MILLISECONDS) } catch (_: Exception) { clanLate = true; clanF?.cancel(true); null }
                tm.append(", clanwait ${System.currentTimeMillis() - tc0}; ")
                if (numF != null) {
                    val tu0 = System.currentTimeMillis()
                    shownNum = try { numF.get(1_500L, TimeUnit.MILLISECONDS) } catch (_: Exception) { numLate = true; numF.cancel(true); null }
                    tm.append("num ${System.currentTimeMillis() - tu0}; ")
                }
                if (dbgOn) {
                    dbg.append("#${attempt + 1} nick: ${nickR.dbg}\n")
                    if (clanR != null) dbg.append("#${attempt + 1} clan: ${clanR.dbg}\n")
                    if (attempt == 0) {
                        val at = java.text.SimpleDateFormat("HH-mm-ss", java.util.Locale.US).format(java.util.Date(t0))
                        DebugLog.saveImage(this, fr.nick, "${at}_nick.png"); DebugLog.saveImage(this, fr.clan, "${at}_clan.png")
                        dbg.append("фото: ${at}_nick.png, ${at}_clan.png\n")
                    }
                }
                if (!numLate) fr.num?.recycle(); fr.nick.recycle(); if (!clanLate) fr.clan.recycle() // если распознаватель ещё читает полоску клана, её не трогаем
                // повторный кадр дал те же варианты, что и предыдущий: ещё один ничего не изменит
                val rawSk = nickR.raw.map { TextUtil.skeleton(it) }.toSet()
                val same = attempt > 0 && prevRaw != null && rawSk == prevRaw
                prevRaw = rawSk
                nickLists.add(nickR.candidates)
                if (nickR.fast) fastNick = true
                if (clanR != null) { clanLists.add(clanR.candidates); clanRaw.addAll(clanR.raw); if (clanR.fast) fastClan = true; if (clanR.dbg == OCR_BLANK) clanBlank = true }
                // два кадра с чем-то прочитанным хватает; третий нужен, только если пока ничего не прочитано
                if (nickR.sure || same || (attempt >= 1 && nickLists.any { it.isNotEmpty() })) break
                // чтение уже заняло много времени и хоть что-то есть: идём искать, следующий кадр не снимаем
                if (System.currentTimeMillis() - t0 > 2_500L && nickLists.any { it.isNotEmpty() }) break
                Thread.sleep(80)
            }
            // Клан есть, если прочитан осмысленный текст (и это не «Не в клане»). Значок решает, только когда текст не читается.
            val clanTexts = mergeCands(clanLists).filterNot { TextUtil.isNoClan(listOf(it)) }
            val noClan = TextUtil.isNoClan(clanRaw) || (clanTexts.isEmpty() && noBadge)
            // «Не в клане» никогда не считаем ни ником, ни кланом
            // Цифра могла потеряться на кадре («809» вместо «8092»): если число короче 4 цифр или не прочитано, читаем ещё раз по свежему кадру
            // и берём более длинное
            val n1 = shownNum
            if (needNum && curMode() == "trophies" && (n1 == null || n1 < 100 || n1 in 500..999)) {   // 100..499: это 14000+, перечитывать незачем   // в Лиге второй кадр ради числа не снимаем
                val tu1 = System.currentTimeMillis()
                val fr2 = try { grabStrips(true) } catch (_: Throwable) { null }
                if (fr2 != null) {
                    try {
                        val n2 = fr2.num?.let { ocr.readNumber(it) }
                        if (n2 != null && (n1 == null || n2.toString().length > n1.toString().length)) shownNum = n2
                    } catch (_: Throwable) {}
                    fr2.num?.recycle(); fr2.nick.recycle(); fr2.clan.recycle()
                }
                tm.append("num2 ${System.currentTimeMillis() - tu1}; ")
            }
            var nicks = mergeCands(nickLists).filterNot { TextUtil.isNoClan(listOf(it)) }
            // черта «|» после короткой приставки читается как I или l: «CPI ERNESTO» = «CP | ERNESTO»
            nicks.firstOrNull()?.let { n0 ->
                Regex("^([A-Z]{2,3})[Il] (.+)$").find(n0)?.let { m -> nicks = listOf(n0, m.groupValues[1] + " | " + m.groupValues[2]) + nicks.drop(1) }
            }
            nicks.firstOrNull()?.let { n0 ->
                Regex("^(.*\\S )?([IiLl1TU|]{5,})$").find(n0)?.let { m ->
                    if (m.groupValues[2].count { it in "Il1|i" } >= 3) nicks = listOf(n0, m.groupValues[1] + "1".repeat(m.groupValues[2].length)) + nicks.drop(1)
                }
            }
            // в строке клана тег вместо названия («Клан: #8ROJOVPL»): ищем клан прямо по тегу
            val clanTag = if (noClan) null else TextUtil.extractClanTag(clanRaw)
            val clans = if (noClan || clanTag != null) emptyList() else clanTexts
            val tOcr = System.currentTimeMillis() - t0
            val hint = if (ocr.tessReady()) "" else Lang.t("hint_tess")
            if (nicks.isEmpty() && !cloudDone) cloudRead()?.let { nicks = listOf(it.first) }
            if (nicks.isEmpty()) {
                Stats.report(this, 0, 0, Stats.R_NN, mode = curMode())
                if (dbgOn) DebugLog.append(this, "${dbg}ник не прочитан\n\n")
                push(JSONObject().put("status", "error").put("hint", hint)
                    .put("msg", Lang.t(cover ?: "err_nonick")))
                return
            }
            push(JSONObject().put("status", "searching").put("nick", nicks[0]))
            val t1 = System.currentTimeMillis()
            // Потолок поиска. Если ник прочитан быстрым способом (только латиница), полное перечитывание
            // всеми распознавателями идёт параллельно поиску и подключается, только если игрок не найден.
            val sd = maxOf(t0 + SEARCH_BUDGET_MS, System.currentTimeMillis() + (if (clans.isNotEmpty() || clanTag != null) 7_000L else 4_000L))   // с известным кланом сайт идёт после клана, ему нужно время
            searchDeadline = sd
            noClanSearch = true   // сайт теперь полноценный запасной путь и при известном клане: ждём его как без клана
            lastCtx = RetryCtx(nicks, clans, noClan, clanTag, shownNum, clanRaw.toList())
            lastNum = shownNum
            val nicksNow = nicks
            val clansNow = clans
            // клан читался быстро (только латиница) или не прочитан совсем: заново всеми распознавателями, там могут быть иероглифы или кириллица
            val doClan = !noClan && clanTag == null && !clanBlank && (fastClan || clans.isEmpty())
            val moreF = if (fastNick || doClan) ioPool.submit(java.util.concurrent.Callable<ApiClient.Extra> { rereadAll(nicksNow, clansNow, fastNick, doClan) }) else null
            val tl0 = System.currentTimeMillis()
            var out = freshApi().also { runApi = it; it.rawClans = clanRaw.toList() }.lookup(nicks, clans, noClan, clanTag, sd, sd + 2_000L, moreF, shownNum) { q, ok -> siteSearch(q, ok) }
            // перед отказом по слабому сходству читаем ник ещё раз с нового кадра
            if (out.deck == null && out.choices.any { it.maybe } && (moreF == null || moreF.isDone)) {
                val again = try { rereadAll(nicks, clans, true, false).nicks } catch (_: Exception) { emptyList<String>() }
                if (again.isNotEmpty()) {
                    val sd2 = System.currentTimeMillis() + 5_000L
                    searchDeadline = sd2
                    val second = freshApi().also { runApi = it; it.rawClans = clanRaw.toList() }.lookup((again + nicks).distinct(), clans, noClan, clanTag, sd2, sd2 + 2_000L, null, shownNum) { q, ok -> siteSearch(q, ok) }
                    if (second.deck != null) out = second
                }
            }
            // колоды нет и это не просто тёзки с точно таким ником: перечитываем ник через Gemini и ищем ещё раз
        val exact = out.choices.any { !it.maybe && TextUtil.core(it.name).isNotEmpty() && TextUtil.core(it.name) == TextUtil.core(nicks[0]) }
        if (out.deck == null && !exact && !cloudDone) cloudRead()?.let { (gNick, gClan) ->
            val free = noClan || (gClan.isNotEmpty() && TextUtil.isNoClan(listOf(gClan)))
            val gClans = if (free) emptyList<String>() else (listOf(gClan).filter { it.isNotEmpty() } + clans).distinct()
            if (gNick != nicks[0] || gClans.firstOrNull() != clans.firstOrNull()) {
                val sd3 = System.currentTimeMillis() + 6_000L
                searchDeadline = sd3
                val third = freshApi().also { runApi = it; it.rawClans = clanRaw.toList() }.lookup((listOf(gNick) + nicks).distinct(), gClans, free, clanTag, sd3, sd3 + 2_000L, null, shownNum) { q, ok -> siteSearch(q, ok) }
                if (third.deck != null || (out.choices.isEmpty() && third.choices.isNotEmpty())) out = third
            }
        }
        tm.append("lookup ${System.currentTimeMillis() - tl0}")
            lastTm = tm.toString()
            moreF?.cancel(false)
            if (out.nicksUsed.isNotEmpty()) nicks = out.nicksUsed
            val times = JSONObject().put("ocr", tOcr).put("find", System.currentTimeMillis() - t1)
            if (dbgOn) writeDebug(dbg, nicks, clans, clanTag, noClan, out, tOcr, System.currentTimeMillis() - t1)
            val script = Stats.scriptOf(nicks[0])
            lastScript = script
            val reason = when {
                out.deck != null -> -1
                out.choices.isNotEmpty() -> Stats.R_CH
                cfHit -> if (cfWait) Stats.R_CT else Stats.R_CF
                else -> Stats.R_NF
            }
            Stats.report(this, 1, if (out.deck != null) 1 else 0, reason, script, mode = curMode())
            when {
                out.deck != null -> { push(JSONObject().put("status", "ok").put("deck", out.deck).put("t", times)); buzz() }
                out.choices.isNotEmpty() -> {
                    val arr = JSONArray()
                    for (c in out.choices) arr.put(JSONObject().put("n", c.name).put("c", c.clan).put("t", c.tag).put("m", if (c.maybe) Lang.t("d_maybe") else "").put("h", c.other))
                    val ro = out.choices.all { it.roster }
                    buzz()
                    push(JSONObject().put("status", "choose").put("all", Lang.t("d_showall")).put("none", Lang.t("d_noinclan")).put("nick", nicks[0]).put("choices", arr)
                        .put("roster", ro).put("clan", if (ro) out.choices[0].clan else "")
                        .put("diag", out.diag).put("t", times))
                }
                // сайт просил проверку: это не «игрока нет», а «сайт временно недоступен»
                cfHit -> {
                    if (System.currentTimeMillis() < rlUntil) push(JSONObject().put("status", "hint").put("msg", Lang.t("rl_msg", rlMinutes())).put("retry", false))
                    else push(JSONObject().put("status", "hint").put("msg", Lang.t("cf_need", nicks[0])).put("retry", true))
                    if (System.currentTimeMillis() >= rlUntil) lastCtx?.let { startRetry(it) }
                }
                else -> {
                    val again = (out.incomplete || out.cf) && !out.noBattles   // повтор имеет смысл, только если поиск не был завершён
                    push(JSONObject().put("status", "notfound").put("nick", nicks[0])
                        .put("clan", clans.firstOrNull() ?: "").put("noClan", noClan).put("hint", cover?.let { Lang.t(it) } ?: hint)
                        .put("retry", again).put("diag", out.diag).put("t", times))
                    if (again) lastCtx?.let { startRetry(it) }
                }
            }
        } catch (e: Exception) {
            val m = e.message ?: Lang.t("err_generic")
            if (debugOn()) DebugLog.append(this, "ошибка поиска: ${e.javaClass.simpleName} $m\n" + takeTrace() + "\n")
            // сбой сети или API при уже прочитанном нике: повторяем сами (кроме ошибок токена или IP)
            val again = lastCtx != null && !m.startsWith("API 401") && !m.startsWith("API 403")
            push(JSONObject().put("status", "error").put("msg", m).put("retry", again))
            if (again) lastCtx?.let { startRetry(it) }
        } finally {
            captureOff()
            sleepSearch()
            busy.set(false)
        }
    }

    private fun writeDebug(ocrLog: StringBuilder, nicks: List<String>, clans: List<String>, tag: String?, noClan: Boolean,
                           out: ApiClient.Outcome, tOcr: Long, tFind: Long) {
        try {
            val sb = StringBuilder()
            sb.append("== ").append(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())).append(" v").append(Access.versionName(this)).append('\n')
            sb.append(ocrLog)
            sb.append("nicks=").append(nicks).append(" clans=").append(clans).append(" tag=").append(tag).append(" noClan=").append(noClan).append(" num=").append(lastNum).append('\n')
            sb.append("queries=").append(TextUtil.queryVariants(nicks)).append('\n')
            sb.append("mode=").append(curMode()).append(if (siteWhy.isNotEmpty()) "  site: $siteWhy" else "").append('\n')
            api?.drainNotes()?.takeIf { it.isNotEmpty() }?.let { sb.append("clanapi: ").append(it).append('\n') }
            sb.append("result=").append(if (out.deck != null) "deck " + out.deck.optString("player") else "choices " + out.choices.joinToString { it.name + String.format(java.util.Locale.US, "(%.2f)", it.score) })
                .append(" | ").append(out.diag).append(" | ocr ").append(tOcr).append(" ms, find ").append(tFind).append(" ms\n")
            out.deck?.optJSONObject("stats")?.optString("raw")?.let { sb.append("pol: ").append(it).append('\n') }
            if (lastTm.isNotEmpty()) sb.append("tm: ").append(lastTm).append('\n')
            sb.append(takeTrace())
            sb.append('\n')
            DebugLog.append(this, sb.toString())
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        try { getSharedPreferences("eurus", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(langListener) } catch (_: Throwable) {}
        destroyed = true
        main.removeCallbacksAndMessages(null)
        try { Stats.flush(applicationContext) } catch (_: Throwable) {}
        exec.shutdownNow()
        ioPool.shutdownNow()
        netPool.shutdownNow()
        try { ocr.close() } catch (_: Throwable) {}
        vd?.release(); reader?.close(); projection?.stop()
        root?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        calib?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        searchWeb?.let { try { wm.removeView(it) } catch (_: Exception) {}; try { it.destroy() } catch (_: Throwable) {} }
        super.onDestroy()
    }
}
