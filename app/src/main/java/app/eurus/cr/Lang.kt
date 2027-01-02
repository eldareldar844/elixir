package app.eurus.cr

import android.content.Context
import java.util.Locale

/** Язык интерфейса RU / EN. Выбор хранится в настройках, по умолчанию берётся из системы. */
object Lang {
    @Volatile private var app: Context? = null
    fun init(ctx: Context) { app = ctx.applicationContext }
    private fun prefs() = app?.getSharedPreferences("eurus", Context.MODE_PRIVATE)

    fun cur(): String {
        val s = prefs()?.getString("lang", null)
        if (s == "ru" || s == "en") return s
        return if (Locale.getDefault().language in setOf("ru", "uk", "be", "kk")) "ru" else "en"
    }

    fun set(l: String) { prefs()?.edit()?.putString("lang", l)?.apply() }

    fun t(key: String, vararg a: Any?): String {
        val p = S[key] ?: return key
        val s = if (cur() == "ru") p.first else p.second
        return if (a.isEmpty()) s else String.format(s, *a)
    }

    private val S: Map<String, Pair<String, String>> = mapOf(
        // ---------- главный экран ----------
        "tagline" to ("Колода соперника прямо в бою" to "Opponent's deck right in the match"),
        "upd_title" to ("Доступно обновление" to "Update available"),
        "upd_btn" to ("Скачать обновление" to "Download update"),
        "upd_new" to ("Новая версия %s" to "New version %s"),
        "upd_unsupported" to ("Эта версия больше не поддерживается." to "This version is no longer supported."),
        "sub_title" to ("Подписка на канал" to "Channel subscription"),
        "sub_note" to ("Приложение бесплатное, нужна только подписка на %s." to "The app is free, you only need to subscribe to %s."),
        "sub_btn" to ("Подписаться и подтвердить" to "Subscribe and confirm"),
        "sub_recheck" to ("Проверить ещё раз" to "Check again"),
        "sub_ok" to ("Подписка подтверждена" to "Subscription confirmed"),
        "sub_no" to ("Подписка не найдена" to "Subscription not found"),
        "sub_need" to ("Нужна подписка на %s" to "Subscription to %s required"),
        "tok_title" to ("Токен Clash Royale API" to "Clash Royale API token"),
        "tok_hint" to ("Вставь токен сюда" to "Paste the token here"),
        "tok_get" to ("Получить токен: " to "Get a token: "),
        "tok_note" to ("My Account → Create New Key. В поле IP-адресов ключа укажи:" to "My Account → Create New Key. In the key's IP address field enter:"),
        "tok_ip" to ("%s   (нажми, чтобы скопировать)" to "%s   (tap to copy)"),
        "area_title" to ("Область ника и клана" to "Nick and clan area"),
        "area_note" to ("Настраивается один раз под твой экран: в бою нажми значок рамки в окне eurus deck и выдели ник и клан соперника." to
            "Set up once for your screen: in a match tap the frame icon in the eurus deck window and select the opponent's nick and clan."),
        "area_ok" to ("Настроена" to "Configured"),
        "area_no" to ("Пока не настроена" to "Not configured yet"),
        "mode_title" to ("Режим игры" to "Game mode"),
        "mode_trophies" to ("Кубки" to "Trophies"),
        "mode_league" to ("Лига" to "League"),
        "mode_challenge" to ("Испытание" to "Challenge"),
        "mode_tournament" to ("Турнир" to "Tournament"),
        "mode_note" to ("Выбери режим, в котором сейчас играешь: от него зависит, как проверяется число под кланом и какая колода показывается. Можно менять в любой момент, даже когда приложение запущено." to
            "Pick the mode you are playing right now: it decides how the number under the clan is checked and which deck is shown. You can change it any time, even while the app is running."),
        "cf_title" to ("Проверка RoyaleApi" to "RoyaleApi check"),
        "d_showall" to ("Показать всех" to "Show all"),
        "d_noinclan" to ("В клане не найден" to "Not found in this clan"),
        "d_maybe" to ("возможно, он" to "maybe him"),
        "cf_btn" to ("Пройти проверку RoyaleAPI" to "Pass the RoyaleAPI check"),
        "cf_close" to ("Закрыть" to "Close"),
        "cf_ok" to ("Проверка пройдена" to "Check passed"),
        "cf_no" to ("Не пройдена или устарела" to "Not passed or expired"),
        "cf_wait" to ("Если появится галочка «Подтвердите, что вы человек», нажми на неё. Окно закроется само." to
            "If a “Verify you are human” box appears, tap it. The window closes by itself."),
        "cf_note" to ("Сайт royaleapi.com иногда просит подтвердить, что ты не бот. Пройди проверку здесь: после этого поиск работает без задержек. Если сайт запросит её снова, оверлей напишет об этом." to
            "royaleapi.com sometimes asks you to confirm you are not a bot. Pass the check here and search works without delays. If the site asks again, the overlay tells you."),
        "cf_need" to ("Пройди проверку RoyaleApi в приложении" to "Pass the RoyaleApi check in the app"),
        "cf_ok_retry" to ("Проверка пройдена, ищу дальше…" to "Check passed, searching…"),
        "cf_ok_press" to ("Проверка пройдена. Нажми ПОИСК" to "Check passed. Tap SEARCH"),
        "cf_open_fail" to ("Не удалось открыть проверку. Открой eurus deck и нажми «Пройти проверку»" to
            "Could not open the check. Open eurus deck and tap “Pass the check”"),
        "m_title" to ("Модели распознавания текста" to "Text recognition models"),
        "m_note" to ("Нужны, чтобы читать ники на кириллице, арабском, корейском, китайском и других языках. Весят около 155 МБ, скачиваются один раз, лучше через Wi-Fi. Уже скачанное заново не качается." to
            "Needed to read nicks in Cyrillic, Arabic, Korean, Chinese and other scripts. About 155 MB, downloaded once, Wi-Fi is better. Files already downloaded are not fetched again."),
        "m_btn" to ("Скачать модели" to "Download models"),
        "m_btn_more" to ("Докачать оставшиеся" to "Download the rest"),
        "m_cancel" to ("Остановить загрузку" to "Stop download"),
        "m_state" to ("Загружено файлов: %d из %d" to "Files downloaded: %d of %d"),
        "m_core_need" to ("Основная модель не загружена: без неё приложение не запустится" to "The main model is missing: the app cannot start without it"),
        "m_all" to ("Все модели загружены" to "All models downloaded"),
        "m_prep" to ("Подготовка…" to "Preparing…"),
        "m_prog" to ("Скачано %s из %s МБ (%d%%)" to "Downloaded %s of %s MB (%d%%)"),
        "m_cur" to ("Сейчас: %s" to "Now: %s"),
        "m_err" to ("Не удалось скачать файлов: %d. Проверь интернет и нажми кнопку ещё раз." to "Could not download %d files. Check your internet and tap the button again."),
        "m_stopped" to ("Загрузка остановлена, готовые файлы сохранены." to "Download stopped, finished files are kept."),
        "toast_models" to ("Сначала скачай модели распознавания" to "Download the recognition models first"),
        "mg_cyr" to ("Кириллица" to "Cyrillic"),
        "mg_thai" to ("Тайский" to "Thai"),
        "mg_greek" to ("Греческий" to "Greek"),
        "mg_arabic" to ("Арабский" to "Arabic"),
        "mg_korean" to ("Корейский" to "Korean"),
        "mg_tamil" to ("Тамильский" to "Tamil"),
        "mg_telugu" to ("Телугу" to "Telugu"),
        "mg_zh" to ("Китайский и японский" to "Chinese and Japanese"),
        "mg_tess" to ("Словари Tesseract" to "Tesseract dictionaries"),
        "rl_msg" to ("RoyaleApi временно заблокировал поиск по частоте запросов. Подожди около %d мин, поиск через клан работает" to
            "RoyaleApi temporarily blocked searching for too many requests. Wait about %d min, clan search still works"),
        "cf_rl" to ("Сайт временно заблокировал IP по частоте запросов (ошибка 1015). Подожди 10–15 минут, окно можно закрыть." to
            "The site temporarily blocked your IP for too many requests (error 1015). Wait 10–15 minutes, you can close this window."),
        "btn_start" to ("Запустить" to "Start"),
        "btn_stop" to ("Остановить" to "Stop"),
        "btn_help" to ("Как работает?" to "How it works"),
        "err_title" to ("Сообщение об ошибке" to "Error message"),
        "btn_clear" to ("Очистить" to "Clear"),
        "tg_btn" to ("Наш Telegram-канал  %s" to "Our Telegram channel  %s"),
        "version" to ("Версия %s" to "Version %s"),
        "toast_link" to ("Не удалось открыть ссылку" to "Could not open the link"),
        "toast_copied" to ("Скопировано" to "Copied"),
        "toast_update" to ("Вышла новая версия, скачай её в боте" to "A new version is out, download it from the bot"),
        "toast_sub" to ("Подпишись на %s и нажми «Проверить ещё раз»" to "Subscribe to %s and tap “Check again”"),
        "toast_token" to ("Сначала вставь токен Clash Royale API" to "Paste your Clash Royale API token first"),
        "toast_overlay" to ("Разреши показ поверх других окон и нажми «Запустить» ещё раз" to "Allow display over other apps and tap “Start” again"),
        "help_title" to ("Как работает?" to "How it works"),
        "help_ok" to ("Понятно" to "Got it"),
        "dbg_title" to ("Диагностика" to "Diagnostics"),
        "dbg_on" to ("Сохранять лог и фото: ВКЛ" to "Save log and photos: ON"),
        "dbg_off" to ("Сохранять лог и фото: ВЫКЛ" to "Save log and photos: OFF"),
        "dbg_note" to ("Включи, сделай поиск и нажми «Скачать»: полный лог и фото ника и клана сохранятся одним ZIP в «Загрузки». Пришли этот файл разработчику." to
            "Turn on, run a search and tap “Download”: the full log with nick and clan photos is saved as one ZIP to Downloads. Send that file to the developer."),
        "dbg_save" to ("Скачать" to "Download"),
        "dbg_empty" to ("Пока нет данных" to "No data yet"),
        "ov_title" to ("Окно оверлея" to "Overlay window"),
        "ov_note" to ("Изменения применяются сразу. Положение запоминается: перетащи окно за верхнюю полоску. Тап по полоске сворачивает окно в значок, тап по значку возвращает его." to
            "Changes apply instantly. The position is remembered: drag the window by the top strip. A tap on the strip collapses the window into an icon, a tap on the icon restores it."),
        "ov_alpha" to ("Прозрачность: %d%%" to "Opacity: %d%%"),
        "ov_size" to ("Размер: %d%%" to "Size: %d%%"),
        "ov_theme" to ("Тема" to "Theme"),
        "ov_dark" to ("Тёмная" to "Dark"),
        "ov_light" to ("Светлая" to "Light"),
        "ov_color" to ("Цвет" to "Color"),
        "ov_reset" to ("Сбросить окно" to "Reset window"),
        "pw_on" to ("Экономия батареи: ВКЛ" to "Battery saver: ON"),
        "pw_off" to ("Экономия батареи: ВЫКЛ" to "Battery saver: OFF"),
        "pw_note" to ("Экран снимается только во время поиска, остальное время запись приостановлена. Если кадр не приходит, приложение само вернётся к постоянной записи." to
            "The screen is captured only while searching and paused the rest of the time. If no frame arrives, the app falls back to continuous capture."),
        "vib_on" to ("Вибрация при найденной колоде: ВКЛ" to "Vibrate when a deck is found: ON"),
        "vib_off" to ("Вибрация при найденной колоде: ВЫКЛ" to "Vibrate when a deck is found: OFF"),
        "site_busy" to ("Сайт поиска временно недоступен (проверка защиты). Прочитано: %s. Попробуй ещё раз через несколько секунд." to
            "The search site is temporarily unavailable (bot check). Read: %s. Try again in a few seconds."),
        "lang_label" to ("Язык" to "Language"),
        "help_body" to (
            "1. Подпишись на канал @eurusdeck и подтверди подписку на главном экране.\n\n" +
            "2. Получи токен Clash Royale API на developer.clashroyale.com (My Account → Create New Key) и вставь его в приложение. В поле IP-адресов ключа укажи 45.79.218.79.\n\n" +
            "3. Нажми «Запустить», разреши показ поверх других окон и запись экрана, затем открой Clash Royale.\n\n" +
            "4. Первый раз: в бою нажми значок рамки в окне eurus deck, выдели рамкой ник и клан соперника и нажми «Сохранить». Это делается один раз, чтобы приложение работало на любом экране.\n\n" +
            "5. Когда в бою виден ник соперника, нажми ПОИСК. Через пару секунд появится его последняя сыгранная колода: карты, их стоимость и средний эликсир. Окно можно перетащить за верхнюю полоску, тап по ней сворачивает окно в значок с логотипом, тап по значку возвращает его. Размер, прозрачность, тему и цвет окна можно изменить в главном меню.\n\n" +
            "Точность\n" +
            "Если у соперника есть клан и ник читается чётко, колода находится примерно в 95% случаев.\n\n" +
            "Когда может не найти\n" +
            "• у игрока нет клана, а ник очень распространённый: похожих игроков много, приложение выберет наиболее подходящего или не найдёт никого;\n" +
            "• ник состоит из эмодзи или редких символов, которые не читаются;\n" +
            "• аккаунт совсем новый и ещё не попал в базу;\n" +
            "• нет интернета или соединение медленное;\n" +
            "• токен введён неверно или у ключа указан другой IP;\n" +
            "• сайт royaleapi.com просит проверку на робота: тогда он пропускается и игрок показывается как не найденный.\n\n" +
            "Важно: показывается колода из последнего сыгранного боя игрока. Если он недавно сменил колоду, она может отличаться от текущей.\n\n" +
            "Если ник читается неверно, нажми значок рамки в окне и выдели область заново.\n\nСтатистика: приложение анонимно отправляет случайный номер установки и число поисков и найденных колод. Ники, кланы и данные игры не отправляются."
            to
            "1. Subscribe to the @eurusdeck channel and confirm the subscription on the main screen.\n\n" +
            "2. Get a Clash Royale API token at developer.clashroyale.com (My Account → Create New Key) and paste it into the app. In the key's IP address field enter 45.79.218.79.\n\n" +
            "3. Tap “Start”, allow display over other apps and screen recording, then open Clash Royale.\n\n" +
            "4. First time: in a match tap the frame icon in the eurus deck window, select the opponent's nick and clan with the frame and tap “Save”. You do this once so the app works on any screen.\n\n" +
            "5. When the opponent's nick is visible in a match, tap SEARCH. In a couple of seconds you will see their last played deck: cards, their cost and the average elixir. You can drag the window by the top strip, a tap on it collapses the window into a logo icon and a tap on the icon restores it. Size, opacity, theme and color of the window can be changed in the main menu.\n\n" +
            "Accuracy\n" +
            "If the opponent has a clan and the nick is read clearly, the deck is found in about 95% of cases.\n\n" +
            "When it may fail\n" +
            "• the player has no clan and the nick is very common: there are many similar players, the app will pick the best match or find nobody;\n" +
            "• the nick consists of emoji or rare symbols that cannot be read;\n" +
            "• the account is brand new and not in the database yet;\n" +
            "• there is no internet or the connection is slow;\n" +
            "• the token is wrong or the key has a different IP;\n" +
            "• royaleapi.com asks for a robot check: the site is then skipped and the player is shown as not found.\n\n" +
            "Important: the deck from the player's last played battle is shown. If they changed the deck recently, it may differ from the current one.\n\n" +
            "If the nick is read incorrectly, tap the frame icon in the window and select the area again.\n\nStatistics: the app anonymously sends a random installation ID and the number of searches and found decks. Nicks, clans and game data are not sent."
        ),

        // ---------- оверлей и служба ----------
        "notif_title" to ("@eurusdeck работает" to "@eurusdeck is running"),
        "notif_text" to ("Нажми, чтобы открыть и остановить" to "Tap to open and stop"),
        "hint_first" to ("Первый запуск: открой бой и нажми значок рамки, чтобы выделить ник и клан соперника" to
            "First launch: open a match and tap the frame icon to select the opponent's nick and clan"),
        "err_sub" to ("Открой приложение и подтверди подписку на @eurusdeck" to "Open the app and confirm your @eurusdeck subscription"),
        "hint_calib" to ("Сначала выдели область: нажми значок рамки и обведи ник и клан соперника" to
            "Select the area first: tap the frame icon and outline the opponent's nick and clan"),
        "err_noframe" to ("нет кадра экрана, попробуй ещё раз" to "no screen frame, try again"),
        "calib_hint" to ("Растяни рамку так, чтобы внутри остались только ник и клан соперника.\nСдвинуть: тяни за середину. Изменить размер: тяни за углы и стороны." to
            "Stretch the frame so that only the opponent's nick and clan stay inside.\nMove: drag the middle. Resize: drag the corners and sides."),
        "calib_cancel" to ("ОТМЕНА" to "CANCEL"),
        "calib_save" to ("СОХРАНИТЬ" to "SAVE"),
        "hint_saved" to ("Область сохранена. Когда виден ник соперника, нажми ПОИСК" to "Area saved. When the opponent's nick is visible, tap SEARCH"),
        "cover_own" to ("окно eurus deck закрывает ник: передвинь его и нажми ПОИСК" to "the eurus deck window covers the nick: move it and tap SEARCH"),
        "cover_other" to ("похоже, ник закрыт баннером или окном: закрой его и нажми ПОИСК" to "the nick seems to be covered by a banner or popup: close it and tap SEARCH"),
        "start_token" to ("RoyaleAPI не принял токен: проверь токен и IP в приложении" to "RoyaleAPI rejected the token: check the token and IP in the app"),
        "start_api" to ("нет доступа к RoyaleAPI: проверь интернет или VPN" to "cannot reach RoyaleAPI: check your internet or VPN"),
        "err_nonick" to ("ник не распознан (возможно, только эмодзи/символы). Нажми ПОИСК ещё раз" to
            "nick not recognized (maybe only emoji/symbols). Tap SEARCH again"),
        "hint_tess" to ("кириллица/арабский: модели не скачаны (главное меню → Модели распознавания)" to "Cyrillic/Arabic: models not downloaded (main menu → Text recognition models)"),
        "err_nobattles" to ("у игрока нет боёв в истории" to "the player has no battles in history"),
        "err_generic" to ("ошибка" to "error"),
        "verify_title" to ("Пройди проверку сайта, затем нажми «ГОТОВО»" to "Pass the site check, then tap “DONE”"),
        "verify_done" to ("ГОТОВО" to "DONE"),
        "verify_ok" to ("Проверка завершена. Нажми ПОИСК" to "Check finished. Tap SEARCH"),

        // ---------- поиск (диагностика в оверлее) ----------
        "d_mem" to ("из памяти" to "from cache"),
        "d_clan" to ("клан «%s»: %d шт., игроков %d" to "clan “%s”: %d found, %d players"),
        "d_tag" to ("тег клана #%s: игроков %d" to "clan tag #%s: %d players"),
        "d_nosite" to ("сайт недоступен" to "site unavailable"),
        "d_late" to ("не уложились во время поиска" to "ran out of search time"),
        "d_numbad" to ("число на экране (%d) не совпало с найденным игроком" to "the number on screen (%d) does not match the found player"),
        "d_cf" to ("сайт: нужна проверка" to "site: verification needed"),
        "e_net" to ("нет связи с сервером API (%s)" to "no connection to the API server (%s)"),
        "e_drop" to ("обрыв" to "dropped"),
        "e_api" to ("ошибка API" to "API error"),
        "s_fast" to ("сайт: быстрый ответ, %d игр." to "site: quick reply, %d players"),
        "s_text" to ("сайт (текст): %d" to "site (text): %d"),
        "s_noans" to (", запросы не ответили" to ", requests got no reply"),
        "s_n" to ("сайт: %d игр., ответов %d из %d" to "site: %d players, %d of %d replies"),
        "s_early" to (" (не ждали остальные)" to " (did not wait for the rest)")
    )
}
