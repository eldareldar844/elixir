# Сервер проверки подписки и обновлений (бесплатно, Cloudflare)

Телефон при этом держать включённым не нужно. Нужно один раз всё настроить.

## 1. Бот
1. В Telegram открой @BotFather → `/newbot` → придумай имя. Запиши **токен** и **имя бота** (без @).
2. Добавь бота в канал @eurusdeck как **администратора** (права можно не давать, нужна только возможность видеть участников).
3. Узнай свой числовой Telegram ID у бота @userinfobot.

## 2. Worker
1. dash.cloudflare.com → Workers & Pages → Create → Create Worker → имя `eurusdeck` → Deploy.
2. Edit code → удали всё → вставь содержимое `worker.js` → Deploy.
3. Storage & Databases → KV → Create → имя `eurusdeck`.
4. Worker → Settings → Bindings → Add → KV namespace → имя переменной `KV` → выбери созданный.
5. Worker → Settings → Variables and Secrets → добавь:
   - `BOT_TOKEN` (Secret): токен бота
   - `WEBHOOK_SECRET` (Secret): любая строка из букв и цифр
   - `ADMIN_ID` (Text): твой Telegram ID
   - `CHANNEL` (Text): `@eurusdeck`
   - `BOT_USERNAME` (Text): имя бота без @
6. Скопируй адрес воркера (вид `https://eurusdeck.ИМЯ.workers.dev`).

## 3. Webhook
Открой в браузере (подставь свои значения):

`https://api.telegram.org/botТОКЕН/setWebhook?url=https://АДРЕС_ВОРКЕРА/tg&secret_token=WEBHOOK_SECRET`

В ответе должно быть `"ok":true`.

## 4. Приложение
В файле `app/src/main/java/app/eurus/cr/Config.kt` впиши адрес воркера в `SUB_API` и имя бота в `BOT`, затем `git push`.
Пока `SUB_API` пустой, проверка подписки выключена, и приложение работает для всех.

## 5. Выпуск обновлений
После каждой сборки в GitHub Actions скачай `eurusdeck.apk` из Releases, выложи в канал, а боту напиши:

`/release НОМЕР 1.НОМЕР Что нового`

НОМЕР = номер сборки (число в названии релиза «eurus deck 17» или в Actions). Приложения у людей покажут кнопку «Обновить», которая ведёт в канал.
`/min НОМЕР` запрещает запуск версий старше указанной, `/min 0` снимает запрет.
