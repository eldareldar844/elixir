package app.eurus.cr

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

/**
 * Видимое окно проверки Cloudflare на royaleapi.com. Скрытое окно поиска в оверлее невидимо и нажать в нём галочку нельзя,
 * поэтому, если сайт просит подтвердить, что ты не бот, проверку проходят здесь. Cookie (cf_clearance) общие на всё приложение,
 * а user-agent такой же, как у скрытого окна поиска: тогда пропуск действует и там.
 */
class CheckActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var finished = false
    private lateinit var status: TextView
    private val prefs by lazy { getSharedPreferences("eurus", MODE_PRIVATE) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val cyan = Color.parseColor("#00F0FF")

    private val poll = object : Runnable {
        override fun run() {
            if (finished || isFinishing) return
            web?.evaluateJavascript(JS) { raw ->
                if (finished) return@evaluateJavascript
                val o = try { JSONObject(JSONArray("[$raw]").getString(0)) } catch (_: Exception) { null }
                if (o != null && o.optBoolean("rl")) {
                    status.text = Lang.t("cf_rl"); status.setTextColor(Color.parseColor("#FFB84D"))
                } else if (o != null && o.optBoolean("ok") && !o.optBoolean("cf")) passed()
            }
            h.postDelayed(this, 800)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = Color.parseColor("#050A1F")
        window.navigationBarColor = Color.parseColor("#0A1A3F")
        // пока окно открыто, оверлей прячется (он закрывал бы часть страницы)
        prefs.edit().putBoolean("cf_open", true).apply()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050A1F"))
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(6), dp(10))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        texts.addView(TextView(this).apply {
            text = Lang.t("cf_title"); setTextColor(Color.WHITE); textSize = 16f; typeface = Typeface.DEFAULT_BOLD
        })
        status = TextView(this).apply {
            text = Lang.t("cf_wait"); setTextColor(Color.parseColor("#8FA3C7")); textSize = 12.5f
        }
        texts.addView(status)
        bar.addView(texts)
        bar.addView(TextView(this).apply {
            text = Lang.t("cf_close").uppercase(); setTextColor(cyan); textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(10), dp(14), dp(10)); isClickable = true
            setOnClickListener { finish() }
        })
        root.addView(bar)

        val w = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // тот же user-agent, что у скрытого окна поиска (CaptureService): пропуск Cloudflare привязан к нему
            try { settings.userAgentString = settings.userAgentString.replace("; wv", "").replace(Regex("Version/\\d+\\.\\d+ "), "") } catch (_: Throwable) {}
            try {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(this, true)
            } catch (_: Throwable) {}
            webViewClient = WebViewClient()
        }
        web = w
        root.addView(w, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        w.loadUrl(URL)
        h.postDelayed(poll, 1500)
    }

    private fun passed() {
        if (finished) return
        finished = true
        try { CookieManager.getInstance().flush() } catch (_: Throwable) {}
        // служба оверлея слушает этот ключ: сбрасывает паузу поиска и обновляет окно
        prefs.edit().putLong("cf_ok_ts", System.currentTimeMillis()).apply()
        status.text = Lang.t("cf_ok"); status.setTextColor(Color.parseColor("#4ADE80"))
        Toast.makeText(this, Lang.t("cf_ok"), Toast.LENGTH_SHORT).show()
        h.postDelayed({ finish() }, 700)
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        prefs.edit().putBoolean("cf_open", false).apply()
        try { CookieManager.getInstance().flush() } catch (_: Throwable) {}
        web?.let { try { (it.parent as? ViewGroup)?.removeView(it); it.destroy() } catch (_: Throwable) {} }
        web = null
        super.onDestroy()
    }

    companion object {
        private const val URL = "https://royaleapi.com/player/search/results?q=eurus"
        // Тот же разбор страницы, что PAGE_JS в CaptureService: cf = проверка Cloudflare, ok = обычная страница поиска
        private const val JS = """(function(){var t=document.body?document.body.innerText:'';var n=document.querySelectorAll('a[href^="/player/"]').length;var cf=(n===0&&t.length<700&&/cloudflare|security|moment|момент|проверк|verify|human|robot/i.test(t+' '+document.title));var ok=n>0||/possible matches|no players|no results/i.test(t)||(!cf&&/Player Search/i.test(t));var rl=/error 1015|you are being rate limited|banned you temporarily/i.test(t);return JSON.stringify({ok:ok,cf:cf,rl:rl});})()"""
    }
}
