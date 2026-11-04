package app.eurus.cr

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var token: EditText
    private lateinit var region: EditText
    private val prefs by lazy { getSharedPreferences("eurus", MODE_PRIVATE) }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val d = resources.displayMetrics.density
        val p = (20 * d).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(p, p, p, p)
            setBackgroundColor(Color.parseColor("#070b1a"))
        }
        fun label(t: String, size: Float, color: String) = TextView(this).apply {
            text = t; textSize = size; setTextColor(Color.parseColor(color))
        }
        root.addView(label("tg: @eurusdeck", 26f, "#00f0ff"))
        if (License.isActivated(this)) {
            root.addView(label("Активировано", 12f, "#66aa88"))
        } else {
            root.addView(label("Активация", 16f, "#ff6677"))
            root.addView(label("Отправь этот ID продавцу и вставь полученный код:", 12f, "#8fd8ff"))
            root.addView(TextView(this).apply {
                text = License.prettyId(this@MainActivity); textSize = 22f
                setTextColor(Color.parseColor("#00f0ff")); setTextIsSelectable(true)
            })
            root.addView(Button(this).apply {
                text = "КОПИРОВАТЬ ID"
                setOnClickListener {
                    val cm = getSystemService(android.content.ClipboardManager::class.java)
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("id", License.prettyId(this@MainActivity)))
                    Toast.makeText(this@MainActivity, "ID скопирован", Toast.LENGTH_SHORT).show()
                }
            })
            val codeInput = EditText(this).apply {
                setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); hint = "код активации"
            }
            root.addView(codeInput)
            root.addView(Button(this).apply {
                text = "АКТИВИРОВАТЬ"
                setOnClickListener {
                    if (License.activate(this@MainActivity, codeInput.text.toString())) recreate()
                    else Toast.makeText(this@MainActivity, "Неверный код", Toast.LENGTH_SHORT).show()
                }
            })
        }
        root.addView(label("Токен Clash Royale API", 13f, "#8fd8ff"))
        token = EditText(this).apply {
            setText(prefs.getString("token", "")); setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY); hint = "eyJ0eXAi..."; setSingleLine()
        }
        root.addView(token)
        root.addView(label("Область ника/клана (x1,y1,x2,y2 в долях экрана)", 13f, "#8fd8ff"))
        region = EditText(this).apply {
            setText(prefs.getString("region", "0.09,0.045,0.47,0.09")); setTextColor(Color.WHITE); setSingleLine()
        }
        root.addView(region)
        root.addView(Button(this).apply {
            text = "ЗАПУСТИТЬ ОВЕРЛЕЙ"; setOnClickListener { start() }
        })
        root.addView(Button(this).apply {
            text = "ОСТАНОВИТЬ"; setOnClickListener { stopService(Intent(this@MainActivity, CaptureService::class.java)) }
        })
        root.addView(label("Запусти оверлей, затем открой Clash Royale. Окно можно перетащить за верхнюю полоску, тап по ней сворачивает окно.", 12f, "#66aa88"))
        val cf = java.io.File(filesDir, "crash.txt")
        if (cf.exists()) {
            root.addView(label("Последний сбой (сделай скриншот и пришли):", 13f, "#ff6677"))
            root.addView(TextView(this).apply {
                text = cf.readText().take(1800); textSize = 9f
                setTextColor(Color.parseColor("#ffaaaa")); setTextIsSelectable(true)
            })
            root.addView(Button(this).apply { text = "Очистить"; setOnClickListener { cf.delete(); recreate() } })
        }
        setContentView(android.widget.ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#070b1a")); addView(root)
        })
    }

    private fun start() {
        if (!License.isActivated(this)) {
            Toast.makeText(this, "Сначала активируй приложение", Toast.LENGTH_LONG).show()
            return
        }
        prefs.edit().putString("token", token.text.toString().trim())
            .putString("region", region.text.toString().trim()).apply()
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Разреши показ поверх других окон и нажми запуск ещё раз", Toast.LENGTH_LONG).show()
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
}
