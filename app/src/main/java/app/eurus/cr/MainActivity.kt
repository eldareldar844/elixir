package app.eurus.cr

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import android.widget.ScrollView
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
    private lateinit var areaStatus: TextView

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
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { toast("Не удалось открыть ссылку") }
    }

    private fun copy(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("Скопировано")
    }

    // ---------- экран ----------
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = Color.parseColor("#050A1F")
        window.navigationBarColor = Color.parseColor("#0A1A3F")

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(26), dp(18), dp(24))
        }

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
            text = "Колода соперника прямо в бою"; setTextColor(Color.parseColor("#8FA3C7")); textSize = 13f
        })
        head.addView(titles)
        col.addView(head)

        // обновление
        updCard = card().apply {
            background = shape(Color.parseColor("#33FF9F1C"), 16, Color.parseColor("#99FF9F1C"), 1)
            visibility = View.GONE
        }
        updText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f }
        updCard.addView(heading("Доступно обновление"))
        updCard.addView(updText)
        updCard.addView(button("Обновить в канале", true) { openUrl(Config.CHANNEL_URL) })
        col.addView(updCard)

        // подписка
        subCard = card()
        subCard.addView(heading("Подписка на канал"))
        subStatus = TextView(this).apply { textSize = 13.5f; setPadding(0, dp(5), 0, 0) }
        subCard.addView(subStatus)
        subCard.addView(note("Приложение бесплатное, нужна только подписка на ${Config.CHANNEL_NAME}."))
        subCard.addView(button("Подписаться и подтвердить", true) {
            val link = if (Config.BOT.isNotBlank()) "https://t.me/${Config.BOT}?start=${Access.deviceId(this)}" else Config.CHANNEL_URL
            openUrl(link)
        })
        subCard.addView(button("Проверить ещё раз", false) {
            Access.refresh(this) {
                refreshUi()
                toast(if (Access.isSubscribed(this)) "Подписка подтверждена" else "Подписка не найдена")
            }
        })
        col.addView(subCard)

        // токен
        val tokCard = card()
        tokCard.addView(heading("Токен Clash Royale API"))
        token = EditText(this).apply {
            setText(prefs.getString("token", "")); setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#55688F")); hint = "Вставь токен сюда"; setSingleLine()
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
        val linkText = SpannableString("Получить токен: $linkWord")
        val ls = linkText.indexOf(linkWord)
        linkText.setSpan(URLSpan(Config.DEV_URL), ls, ls + linkWord.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        tokCard.addView(TextView(this).apply {
            text = linkText; textSize = 13.5f; setLinkTextColor(cyan)
            movementMethod = LinkMovementMethod.getInstance(); setPadding(0, dp(10), 0, 0)
        })
        tokCard.addView(note("My Account → Create New Key. В поле IP-адресов ключа укажи:"))
        tokCard.addView(TextView(this).apply {
            text = "${Config.PROXY_IP}   (нажми, чтобы скопировать)"; setTextColor(cyan); textSize = 13.5f
            setPadding(0, dp(4), 0, 0); isClickable = true
            setOnClickListener { copy("ip", Config.PROXY_IP) }
        })
        col.addView(tokCard)

        // область ника
        val areaCard = card()
        areaCard.addView(heading("Область ника и клана"))
        areaStatus = TextView(this).apply { textSize = 13.5f; setPadding(0, dp(5), 0, 0) }
        areaCard.addView(areaStatus)
        areaCard.addView(note("Настраивается один раз под твой экран: в бою нажми значок рамки в окне eurus deck и выдели ник и клан соперника."))
        col.addView(areaCard)

        // кнопки
        col.addView(button("Запустить", true) { start() }.also {
            (it.layoutParams as LinearLayout.LayoutParams).topMargin = dp(18)
        })
        col.addView(button("Остановить", false) { stopService(Intent(this, CaptureService::class.java)) })
        col.addView(button("Как работает?", false) { showHelp() })

        // сообщение об ошибке, если приложение падало
        val crash = java.io.File(filesDir, "crash.txt")
        if (crash.exists()) {
            val cc = card()
            cc.addView(heading("Сообщение об ошибке"))
            cc.addView(TextView(this).apply {
                text = crash.readText().take(900); textSize = 9f; setTextColor(Color.parseColor("#FFAAAA"))
                setTextIsSelectable(true); setPadding(0, dp(6), 0, 0)
            })
            cc.addView(button("Очистить", false) { crash.delete(); recreate() })
            col.addView(cc)
        }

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
            text = "Наш Telegram-канал  ${Config.CHANNEL_NAME}"; setTextColor(Color.WHITE)
            textSize = 15f; typeface = Typeface.DEFAULT_BOLD; setPadding(dp(10), 0, 0, 0)
        })
        col.addView(tg)

        col.addView(TextView(this).apply {
            text = "Версия ${Access.versionName(this@MainActivity)}"; setTextColor(Color.parseColor("#55688F"))
            textSize = 11f; gravity = Gravity.CENTER; setPadding(0, dp(14), 0, 0)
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
    }

    private fun refreshUi() {
        val req = Access.required()
        subCard.visibility = if (req) View.VISIBLE else View.GONE
        if (req) {
            val ok = Access.isSubscribed(this)
            subStatus.text = if (ok) "Подписка подтверждена" else "Нужна подписка на ${Config.CHANNEL_NAME}"
            subStatus.setTextColor(Color.parseColor(if (ok) "#4ADE80" else "#FF6B7A"))
        }
        val upd = Access.updateAvailable(this)
        updCard.visibility = if (upd) View.VISIBLE else View.GONE
        if (upd) {
            var s = "Новая версия ${Access.latestName(this)}"
            if (Access.notes(this).isNotBlank()) s += "\n" + Access.notes(this)
            if (Access.updateRequired(this)) s += "\nЭта версия больше не поддерживается."
            updText.text = s
        }
        val ready = prefs.getBoolean("calibrated", false)
        areaStatus.text = if (ready) "Настроена" else "Пока не настроена"
        areaStatus.setTextColor(Color.parseColor(if (ready) "#4ADE80" else "#FFB84D"))
    }

    // ---------- запуск ----------
    private fun start() {
        prefs.edit().putString("token", token.text.toString().filter { !it.isWhitespace() }).apply()
        if (Access.updateRequired(this)) {
            toast("Вышла новая версия, скачай её в канале")
            openUrl(Config.CHANNEL_URL)
            return
        }
        if (!Access.isSubscribed(this)) {
            toast("Подпишись на ${Config.CHANNEL_NAME} и нажми «Проверить ещё раз»")
            return
        }
        if (token.text.toString().isBlank()) {
            toast("Сначала вставь токен Clash Royale API")
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("Разреши показ поверх других окон и нажми «Запустить» ещё раз")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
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

    // ---------- «Как работает?» ----------
    private fun showHelp() {
        val tv = TextView(this).apply {
            text = HELP; setTextColor(Color.parseColor("#DCE6FF")); textSize = 14f
            setPadding(dp(20), dp(8), dp(20), dp(6)); setLineSpacing(0f, 1.15f)
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Как работает?")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Понятно", null)
            .show()
    }

    companion object {
        private const val HELP =
            "1. Подпишись на канал @eurusdeck и подтверди подписку на главном экране.\n\n" +
            "2. Получи токен Clash Royale API на developer.clashroyale.com (My Account → Create New Key) и вставь его в приложение. В поле IP-адресов ключа укажи 45.79.218.79.\n\n" +
            "3. Нажми «Запустить», разреши показ поверх других окон и запись экрана, затем открой Clash Royale.\n\n" +
            "4. Первый раз: в бою нажми значок рамки в окне eurus deck, выдели рамкой ник и клан соперника и нажми «Сохранить». Это делается один раз, чтобы приложение работало на любом экране.\n\n" +
            "5. Когда в бою виден ник соперника, нажми ПОИСК. Через пару секунд появится его последняя сыгранная колода: карты, их стоимость и средний эликсир. Окно можно перетащить за верхнюю полоску, тап по ней сворачивает окно.\n\n" +
            "Точность\n" +
            "Если у соперника есть клан и ник читается чётко, колода находится примерно в 95% случаев.\n\n" +
            "Когда может не найти\n" +
            "• у игрока нет клана, а ник очень распространённый: похожих игроков много, приложение выберет наиболее подходящего или не найдёт никого;\n" +
            "• ник состоит из эмодзи или редких символов, которые не читаются;\n" +
            "• аккаунт совсем новый и ещё не попал в базу;\n" +
            "• нет интернета или соединение медленное;\n" +
            "• токен введён неверно или у ключа указан другой IP.\n\n" +
            "Важно: показывается колода из последнего сыгранного боя игрока. Если он недавно сменил колоду, она может отличаться от текущей.\n\n" +
            "Если ник читается неверно, нажми значок рамки в окне и выдели область заново."
    }
}
