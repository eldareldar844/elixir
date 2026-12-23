package app.eurus.cr

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.URLSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("eurus", MODE_PRIVATE) }
    private val den by lazy { resources.displayMetrics.density }
    private fun dp(v: Int): Int = (v * den).toInt()

    private val cyan = Color.parseColor("#00F0FF")
    private val blue = Color.parseColor("#0077FE")
    private val tgBlue = Color.parseColor("#29B6F6")

    private lateinit var token: EditText
    private lateinit var updCard: LinearLayout
    private lateinit var updText: TextView
    private lateinit var subCard: LinearLayout
    private lateinit var subStatus: TextView
    private var shownMode = "trophies"   // режим, с которым нарисован экран: если в оверлее его сменили, экран перерисуем
    private lateinit var modelStatus: TextView
    private lateinit var modelBar: ProgressBar
    private lateinit var modelBtn: TextView
    private val uiH = Handler(Looper.getMainLooper())
    private val modelDir by lazy { java.io.File(filesDir, "tess") }
    private val modelTick = object : Runnable {
        override fun run() {
            refreshModels()
            if (Models.running) uiH.postDelayed(this, 300)
        }
    }

    // ---------- заготовки интерфейса ----------
    private fun shape(fill: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusDp * den
            if (strokeColor != 0) setStroke(dp(strokeDp).coerceAtLeast(1), strokeColor)
        }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = shape(Color.parseColor("#CC0E1A3D"), 16, Color.parseColor("#3300F0FF"), 1)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
    }

    private fun heading(t: String) = TextView(this).apply {
        text = t; setTextColor(Color.WHITE); textSize = 15f; typeface = Typeface.DEFAULT_BOLD
    }

    private fun note(t: String) = TextView(this).apply {
        text = t; setTextColor(Color.parseColor("#8FA3C7")); textSize = 12.5f; setPadding(0, dp(5), 0, 0)
    }

    private fun pressFeedback(v: View) {
        v.setOnTouchListener { view, e ->
            if (e.action == MotionEvent.ACTION_DOWN) view.alpha = 0.7f
            else if (e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) view.alpha = 1f
            false
        }
    }

    /** Скачивание обновления: из бота (если он указан в Config), иначе из канала. */
    private fun updateUrl(): String = if (Config.BOT.isNotBlank()) "https://t.me/${Config.BOT}?start=download" else Config.CHANNEL_URL

    private fun button(t: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = t.uppercase(); gravity = Gravity.CENTER; textSize = 13.5f; typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.06f
        if (primary) {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(cyan, blue)).apply { cornerRadius = 14 * den }
            setTextColor(Color.parseColor("#031022"))
        } else {
            background = shape(Color.TRANSPARENT, 14, cyan, 1)
            setTextColor(cyan)
        }
        layoutParams = LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(10) }
        isClickable = true
        setOnClickListener { onClick() }
        pressFeedback(this)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun openUrl(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { toast(Lang.t("toast_link")) }
    }

    private fun copy(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        toast(Lang.t("toast_copied"))
    }

    // ---------- модели распознавания текста ----------
    private fun modelCard(): LinearLayout {
        val c = card()
        c.addView(heading(Lang.t("m_title")))
        modelStatus = TextView(this).apply { textSize = 13.5f; setPadding(0, dp(5), 0, 0) }
        c.addView(modelStatus)
        modelBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(cyan)
            layoutParams = LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(10) }
        }
        c.addView(modelBar)
        modelBtn = button(Lang.t("m_btn"), true) {
            if (Models.running) Models.stop()
            else {
                Models.start(modelDir)
                uiH.removeCallbacks(modelTick); uiH.post(modelTick)
            }
        }
        c.addView(modelBtn)
        refreshModels()
        return c
    }

    private fun refreshModels() {
        val all = Models.items(modelDir)
        val ready = all.count { it.ready() }
        val core = all.filter { it.core }.all { it.ready() }
        if (Models.running) {
            modelBar.visibility = View.VISIBLE
            val total = Models.totalBytes; val done = Models.doneBytes
            if (Models.current.isEmpty() || total <= 0) {
                modelBar.isIndeterminate = true
                modelStatus.text = Lang.t("m_prep")
            } else {
                modelBar.isIndeterminate = false
                modelBar.progress = (done * 1000 / total).toInt().coerceIn(0, 990)
                modelStatus.text = Lang.t("m_prog", Models.mb(done), Models.mb(total), (done * 100 / total).toInt().coerceIn(0, 99)) +
                    "\n" + Lang.t("m_cur", Models.current)
            }
            modelStatus.setTextColor(Color.WHITE)
            modelBtn.text = Lang.t("m_cancel").uppercase()
            modelBtn.visibility = View.VISIBLE
        } else {
            modelBar.visibility = View.GONE
            modelBar.isIndeterminate = false
            if (ready == all.size) {
                modelStatus.text = Lang.t("m_all")
                modelStatus.setTextColor(Color.parseColor("#4ADE80"))
                modelBtn.visibility = View.GONE
            } else {
                var s = Lang.t("m_state", ready, all.size)
                if (!core) s += "\n" + Lang.t("m_core_need")
                if (Models.failed > 0) s += "\n" + Lang.t("m_err", Models.failed) else if (Models.stopped) s += "\n" + Lang.t("m_stopped")
                modelStatus.text = s
                modelStatus.setTextColor(Color.parseColor(if (core) "#FFB84D" else "#FF6B7A"))
                modelBtn.text = Lang.t(if (ready == 0) "m_btn" else "m_btn_more").uppercase()
                modelBtn.visibility = View.VISIBLE
            }
        }
    }

    // ---------- экран ----------
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs.edit().putBoolean("save_power", true).putBoolean("vibrate", true).remove("o_theme").remove("o_color").apply()
        window.statusBarColor = Color.parseColor("#050A1F")
        window.navigationBarColor = Color.parseColor("#0A1A3F")

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(26), dp(18), dp(24))
        }

        // переключатель языка RU | EN
        val langRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
        }
        langRow.addView(TextView(this).apply {
            text = Lang.t("lang_label") + "  "; setTextColor(Color.parseColor("#8FA3C7")); textSize = 12f
        })
        for (code in listOf("ru", "en")) {
            val on = Lang.cur() == code
            langRow.addView(TextView(this).apply {
                text = code.uppercase(); gravity = Gravity.CENTER; textSize = 13f; typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (on) Color.parseColor("#031022") else cyan)
                background = if (on) shape(cyan, 10) else shape(Color.TRANSPARENT, 10, cyan, 1)
                layoutParams = LinearLayout.LayoutParams(dp(52), dp(34)).apply { leftMargin = dp(6) }
                isClickable = true
                setOnClickListener { if (!on) { Lang.set(code); recreate() } }
                pressFeedback(this)
            })
        }
        col.addView(langRow)

        // шапка
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(ImageView(this).apply {
            setImageResource(R.drawable.logo)
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, 16 * den) }
            }
        })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0)
        }
        titles.addView(TextView(this).apply {
            text = "EURUS DECK"; setTextColor(cyan); textSize = 24f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.12f
        })
        titles.addView(TextView(this).apply {
            text = Lang.t("tagline"); setTextColor(Color.parseColor("#8FA3C7")); textSize = 13f
        })
        head.addView(titles)
        col.addView(head)

        val modelsCard = modelCard()
        if (!Models.allReady(modelDir)) col.addView(modelsCard)

        // режим игры: Кубки / Лига / Турнир
        val modeCard = card()
        modeCard.addView(heading(Lang.t("mode_title")))
        val curMode = prefs.getString("mode", "trophies") ?: "trophies"
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
        }
        shownMode = curMode
        for ((key, label) in listOf("trophies" to "mode_trophies", "league" to "mode_league", "tournament" to "mode_tournament", "challenge" to "mode_challenge")) {
            val on = curMode == key
            modeRow.addView(TextView(this).apply {
                text = Lang.t(label); gravity = Gravity.CENTER; textSize = 11.5f; typeface = Typeface.DEFAULT_BOLD; maxLines = 1
                setTextColor(if (on) Color.parseColor("#031022") else cyan)
                background = if (on) shape(cyan, 12) else shape(Color.TRANSPARENT, 12, cyan, 1)
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(4) }
                isClickable = true
                setOnClickListener { if (!on) { prefs.edit().putString("mode", key).apply(); recreate() } }
                pressFeedback(this)
            })
        }
        modeCard.addView(modeRow)
        col.addView(modeCard)

        // обновление
        updCard = card().apply {
            background = shape(Color.parseColor("#33FF9F1C"), 16, Color.parseColor("#99FF9F1C"), 1)
            visibility = View.GONE
        }
        updText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f }
        updCard.addView(heading(Lang.t("upd_title")))
        updCard.addView(updText)
        updCard.addView(button(Lang.t("upd_btn"), true) { openUrl(updateUrl()) })
        col.addView(updCard)

        // подписка
        subCard = card()
        subCard.addView(heading(Lang.t("sub_title")))
        subStatus = TextView(this).apply { textSize = 13.5f; setPadding(0, dp(5), 0, 0) }
        subCard.addView(subStatus)
        subCard.addView(note(Lang.t("sub_note", Config.CHANNEL_NAME)))
        subCard.addView(button(Lang.t("sub_btn"), true) {
            val link = if (Config.BOT.isNotBlank()) "https://t.me/${Config.BOT}?start=${Access.deviceId(this)}" else Config.CHANNEL_URL
            openUrl(link)
        })
        subCard.addView(button(Lang.t("sub_recheck"), false) {
            Access.refresh(this) {
                refreshUi()
                toast(Lang.t(if (Access.isSubscribed(this)) "sub_ok" else "sub_no"))
            }
        })
        col.addView(subCard)

        // токен
        val tokCard = card()
        tokCard.addView(heading(Lang.t("tok_title")))
        token = EditText(this).apply {
            setText(prefs.getString("token", "")); setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#55688F")); hint = Lang.t("tok_hint"); setSingleLine()
            textSize = 13f
            background = shape(Color.parseColor("#0A1330"), 10, Color.parseColor("#3300F0FF"), 1)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { prefs.edit().putString("token", s.toString().filter { !it.isWhitespace() }).apply() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        tokCard.addView(token)
        val linkWord = "developer.clashroyale.com"
        val linkText = SpannableString(Lang.t("tok_get") + linkWord)
        val ls = linkText.indexOf(linkWord)
        linkText.setSpan(URLSpan(Config.DEV_URL), ls, ls + linkWord.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        tokCard.addView(TextView(this).apply {
            text = linkText; textSize = 13.5f; setLinkTextColor(cyan)
            movementMethod = LinkMovementMethod.getInstance(); setPadding(0, dp(10), 0, 0)
        })
        tokCard.addView(note(Lang.t("tok_note")))
        tokCard.addView(TextView(this).apply {
            text = Lang.t("tok_ip", Config.PROXY_IP); setTextColor(cyan); textSize = 13.5f
            setPadding(0, dp(4), 0, 0); isClickable = true
            setOnClickListener { copy("ip", Config.PROXY_IP) }
        })
        col.addView(tokCard)
        if (Models.allReady(modelDir)) col.addView(modelsCard)

        // проверка RoyaleApi (Cloudflare): только кнопка
        // второстепенная кнопка: ниже, тёмная, с жёлтой рамкой и без капса, чтобы не путать с «Запустить»
        col.addView(button(Lang.t("cf_btn"), false) { startActivity(Intent(this, CheckActivity::class.java)) }.also {
            val amber = Color.parseColor("#FFB84D")
            it.text = "🛡  " + Lang.t("cf_btn")
            it.letterSpacing = 0f; it.textSize = 13f; it.typeface = Typeface.DEFAULT
            it.background = shape(Color.parseColor("#14213F"), 10, amber, 1)
            it.setTextColor(amber)
            (it.layoutParams as LinearLayout.LayoutParams).apply { topMargin = dp(12); height = dp(40) }
        })

        // кнопки
        col.addView(button(Lang.t("btn_start"), true) { start() }.also {
            (it.layoutParams as LinearLayout.LayoutParams).topMargin = dp(18)
        })
        col.addView(button(Lang.t("btn_stop"), false) { stopService(Intent(this, CaptureService::class.java)) })

        // сообщение об ошибке, если приложение падало
        val crash = java.io.File(filesDir, "crash.txt")
        if (crash.exists()) {
            val cc = card()
            cc.addView(heading(Lang.t("err_title")))
            cc.addView(TextView(this).apply {
                text = crash.readText().take(900); textSize = 9f; setTextColor(Color.parseColor("#FFAAAA"))
                setTextIsSelectable(true); setPadding(0, dp(6), 0, 0)
            })
            cc.addView(button(Lang.t("btn_clear"), false) { crash.delete(); recreate() })
            col.addView(cc)
        }

        // окно оверлея: прозрачность и размер (применяется сразу, служба слушает настройки)
        val ovCard = card()
        ovCard.addView(heading(Lang.t("ov_title")))
        fun slider(labelKey: String, key: String, lo: Int, hi: Int, def: Int) {
            val cur = prefs.getInt(key, def).coerceIn(lo, hi)
            val lbl = TextView(this).apply {
                setTextColor(Color.parseColor("#B8C7E6")); textSize = 13f; setPadding(0, dp(10), 0, 0); text = Lang.t(labelKey, cur)
            }
            val sb = SeekBar(this).apply {
                this.max = hi - lo; progress = cur - lo
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                        lbl.text = Lang.t(labelKey, p + lo)
                        if (fromUser) prefs.edit().putInt(key, p + lo).apply()
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            ovCard.addView(lbl); ovCard.addView(sb)
        }
        slider("ov_alpha", "o_alpha", 40, 100, 100)
        slider("ov_size", "o_scale", 70, 140, 100)
        col.addView(ovCard)

        // диагностика: видна только после секретного жеста (7 нажатий на строку «Версия»)
        val dbgCard = card()
        dbgCard.addView(heading(Lang.t("dbg_title")))
        dbgCard.addView(note(Lang.t("dbg_note")))
        val dbgBtn = button(Lang.t(if (prefs.getBoolean("debug", false)) "dbg_on" else "dbg_off"), false) {}
        dbgBtn.setOnClickListener {
            val now = !prefs.getBoolean("debug", false)
            prefs.edit().putBoolean("debug", now).apply()
            dbgBtn.text = Lang.t(if (now) "dbg_on" else "dbg_off").uppercase()
        }
        dbgCard.addView(dbgBtn)
        dbgCard.addView(button(Lang.t("dbg_save"), false) { saveLog() })
        if (prefs.getBoolean("dev", false)) col.addView(dbgCard)

        // канал
        val tg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            background = shape(tgBlue, 14)
            layoutParams = LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(22) }
            isClickable = true
            setOnClickListener { openUrl(Config.CHANNEL_URL) }
            pressFeedback(this)
        }
        tg.addView(ImageView(this).apply {
            setImageResource(R.drawable.tg); layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
        })
        tg.addView(TextView(this).apply {
            text = Lang.t("tg_btn", Config.CHANNEL_NAME); setTextColor(Color.WHITE)
            textSize = 15f; typeface = Typeface.DEFAULT_BOLD; setPadding(dp(10), 0, 0, 0)
        })
        col.addView(tg)

        col.addView(TextView(this).apply {
            text = Lang.t("version", Access.versionName(this@MainActivity)); setTextColor(Color.parseColor("#55688F"))
            textSize = 11f; gravity = Gravity.CENTER; setPadding(0, dp(14), 0, 0)
            var taps = 0; var lastTap = 0L
            setOnClickListener {
                val now = System.currentTimeMillis()
                taps = if (now - lastTap < 1500) taps + 1 else 1
                lastTap = now
                if (taps >= 7) {
                    taps = 0
                    val on = !prefs.getBoolean("dev", false)
                    prefs.edit().putBoolean("dev", on).apply()
                    if (!on) prefs.edit().putBoolean("debug", false).apply()
                    recreate()
                }
            }
        })

        setContentView(ScrollView(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#050A1F"), Color.parseColor("#0A1A3F")))
            isFillViewport = true
            addView(col)
        })
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        Access.refresh(this) { refreshUi() }
        if ((prefs.getString("mode", "trophies") ?: "trophies") != shownMode) { recreate(); return }
        refreshModels()
        if (Models.running) { uiH.removeCallbacks(modelTick); uiH.post(modelTick) }
    }

    override fun onPause() {
        uiH.removeCallbacks(modelTick)
        super.onPause()
    }

    private fun refreshUi() {
        val req = Access.required()
        subCard.visibility = if (req) View.VISIBLE else View.GONE
        if (req) {
            val ok = Access.isSubscribed(this)
            subStatus.text = if (ok) Lang.t("sub_ok") else Lang.t("sub_need", Config.CHANNEL_NAME)
            subStatus.setTextColor(Color.parseColor(if (ok) "#4ADE80" else "#FF6B7A"))
        }
        val upd = Access.updateAvailable(this)
        updCard.visibility = if (upd) View.VISIBLE else View.GONE
        if (upd) {
            var s = Lang.t("upd_new", Access.latestName(this))
            if (Access.notes(this).isNotBlank()) s += "\n" + Access.notes(this)
            if (Access.updateRequired(this)) s += "\n" + Lang.t("upd_unsupported")
            updText.text = s
        }
    }

    // ---------- запуск ----------
    private fun start() {
        prefs.edit().putString("token", token.text.toString().filter { !it.isWhitespace() }).apply()
        if (Access.updateRequired(this)) {
            toast(Lang.t("toast_update"))
            openUrl(updateUrl())
            return
        }
        if (!Access.isSubscribed(this)) {
            toast(Lang.t("toast_sub", Config.CHANNEL_NAME))
            return
        }
        if (!Models.coreReady(modelDir)) {
            toast(Lang.t("toast_models"))
            return
        }
        if (token.text.toString().isBlank()) {
            toast(Lang.t("toast_token"))
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast(Lang.t("toast_overlay"))
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        startProjection()
    }

    private fun startProjection() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), 100)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 100 && res == RESULT_OK && data != null) {
            startForegroundService(
                Intent(this, CaptureService::class.java).putExtra("code", res).putExtra("data", data)
            )
            moveTaskToBack(true)
        }
    }

    // Лог и фото одним ZIP в «Загрузки» (на Android 9 и старше в папку приложения)
    private fun saveLog() {
        fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
        if (DebugLog.isEmpty(this)) { toast(Lang.t("dbg_empty")); return }
        try {
            val name = "eurus-debug-" + java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".zip"
            if (Build.VERSION.SDK_INT >= 29) {
                val v = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/zip")
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw java.io.IOException("insert")
                (contentResolver.openOutputStream(uri) ?: throw java.io.IOException("open")).use { DebugLog.zip(this, it) }
                toast("Download/$name")
            } else {
                val f = java.io.File(getExternalFilesDir(null), name)
                f.outputStream().use { DebugLog.zip(this, it) }
                toast(f.absolutePath)
            }
        } catch (e: Exception) { toast("ZIP: ${e.message}") }
    }

}
